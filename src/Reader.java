package local.yunus.ink;

import android.app.*;
import android.content.*;
import android.content.pm.ActivityInfo;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** 管理书籍和阅读位置。内层 Paper 负责绘制页面、菜单和处理触摸。 */
public class Reader extends Activity
{
  private static final int REQUEST_BOOKS = 1;
  private static final int REQUEST_SETTINGS = 2;

  private static final int READING = 0;
  private static final int QUICK_JUMP = 1;
  private static final int CONTENTS = 2;
  private static final int STYLE = 3;
  private static final int CUSTOM_LAYOUT = 4;
  private static final int ORIENTATION = 5;

  // 读文件、重新分页和渲染共用一条工作线程，避免并发访问同一本书的 PDF 页面。
  final ExecutorService work = Executors.newSingleThreadExecutor();

  // 大纲单独打开文档，不复用渲染器。即使解析缓慢也不能挡住翻页和下一本书。
  final ExecutorService outlineWorker = Executors.newSingleThreadExecutor();
  Future<?> outlineTask;

  SharedPreferences prefs;
  Paper paper;
  Book book;
  String key = "";
  Typeset type;

  int page;
  int mode;
  int tocPage;
  int jumpStartAnchor;
  float zoom = 1, dx, dy;
  boolean marks, loading;
  String message = "打开本地书籍";

  final Bookmarks bookmarks = new Bookmarks();
  BookStore store;
  final ExecutorService imports = Executors.newSingleThreadExecutor();
  volatile boolean destroyed;
  final Set<Book.Entry> folded = new HashSet<>();
  final List<Book.Entry> visible = new ArrayList<>();

  final PageRenderer renderer = new PageRenderer(work);

  long openedAt;
  boolean awaitingFirstPage;
  boolean readingOutline;
  volatile int revision;
  volatile int layoutGeneration;
  int readingAnchor;
  long reflowStarted;

  int clamp(int n, int lo, int hi) { return Math.max(lo, Math.min(hi, n)); }

  @Override public void onCreate(Bundle state)
  {
    super.onCreate(state);
    prefs = getSharedPreferences("ink", 0);
    type = new Typeset(prefs);
    store = new BookStore(this, prefs);
    pdfContrast = prefs.getInt("pdfContrast", 2);
    contrast = prefs.getInt("contrast", 2);

    com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(this);
    if (Build.VERSION.SDK_INT >= 33)
      getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::back);

    paper = new Paper();
    setContentView(paper);
    immersive();

    Uri u = getIntent().getData();
    if (u == null) {
      shelf();
      if (!prefs.getBoolean("grantsChecked", false)) {
        imports.execute(() -> importBooks(store.missingGrants(), true));
      }
    }
    if (u != null) {
      if ((getIntent().getFlags() &
           Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
        try {
          store.takePermission(u);
        } catch (SecurityException ignored) {
        }
      }
      Uri uri = u;
      paper.post(() -> open(uri));
    }
  }

  boolean onShelf, spread;
  Shelf activeShelf;
  int contrast, pdfContrast;
  PdfLayout pdfLayout = PdfLayout.normal();

  void turn(int direction)
  {
    if (book.pdf != null && pdfLayout.kind == PdfLayout.COLUMNS) {
      // 每页按左、右两栏编号，跨页翻栏时仍能用同一套前进和后退逻辑。
      int next = page * 2 + pdfLayout.column +
                 direction * (prefs.getBoolean("reverse", false) ? -1 : 1);
      if (next < 0 || next >= 2 * book.count)
        return;
      pdfLayout = new PdfLayout(PdfLayout.COLUMNS, next % 2, pdfLayout.margins);
      dx = dy = 0;
      renderer.clear();
      go(next / 2);
      return;
    }

    int step = spread ? 2 : 1;
    int delta = prefs.getBoolean("reverse", false) ? -direction : direction;
    if (delta > 0 && page + step >= book.count)
      return;
    go(page + step * delta);
  }

  void readingSettings()
  {
    mode = READING;
    paper.invalidate();
    startActivityForResult(new Intent(this, ReadingSettings.class),
                           REQUEST_SETTINGS);
  }

  static final int[] ORIENTATIONS = {
    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
    ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
    ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
  };
  int direction;

  void orient(int index)
  {
    int target = ORIENTATIONS[index];
    if (getRequestedOrientation() != target)
      setRequestedOrientation(target);
  }

  void applyBookDirection()
  {
    // 双页横屏单独记忆，退出双页后仍能恢复这本书的单页方向。
    int chosen = prefs.getInt(key + "#direction", 0);
    direction =
      book.pdf != null && spread
        ? prefs.getInt(key + "#spreadDirection", (chosen % 2 == 1 ? chosen : 1))
        : chosen;
    orient(direction);
  }

  void selectDirection(int index)
  {
    mode = READING;
    boolean leaveSpread = book.pdf != null && spread && index % 2 == 0;
    if (leaveSpread)
      spread = false;
    boolean doublePdf = book.pdf != null && spread;

    SharedPreferences.Editor edit = prefs.edit().putInt(
      key + (doublePdf ? "#spreadDirection" : "#direction"), index);
    if (leaveSpread)
      edit.putBoolean(key + "#spread", false);
    if (index % 2 == 1)
      edit.putInt(key + "#spreadDirection", index);
    edit.apply();

    dx = dy = 0;
    zoom = 1;
    applyBookDirection();
    if (book.pdf != null)
      reflow(page);
    else
      paper.invalidate();
  }

  void shelf() { shelf(""); }

  void shelf(String status)
  {
    layoutGeneration++;
    if (outlineTask != null)
      outlineTask.cancel(true);
    revision++;

    folded.clear();
    visible.clear();
    Book previous = book;
    book = null;
    paper.last = paper.second = null;
    renderer.clear();
    if (previous != null)
      work.execute(previous::close);

    mode = READING;
    onShelf = true;
    orient(0);
    showShelf(status);
  }

  void showShelf(String status)
  {
    activeShelf = new Shelf(this, status);
    setContentView(activeShelf);
  }

  void back()
  {
    if (onShelf) {
      if (activeShelf != null && activeShelf.cancelRemoval())
        return;
      finish();
      return;
    }
    if (loading) {
      loading = false;
      shelf();
      return;
    }

    if (mode == CONTENTS && paper.tocLayout.editing) {
      paper.editToc(-1, 0);
      return;
    }
    if (mode == CUSTOM_LAYOUT || mode == ORIENTATION) {
      mode = STYLE;
      paper.invalidate();
      return;
    }
    if (mode != READING) {
      mode = READING;
      paper.invalidate();
    } else
      shelf();
  }

  void immersive() { getWindow().getDecorView().setSystemUiVisibility(5894); }

  @Override public void onWindowFocusChanged(boolean has)
  {
    super.onWindowFocusChanged(has);
    if (has)
      immersive();
  }

  void pick()
  {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                 .addCategory(Intent.CATEGORY_OPENABLE)
                 .setType("*/*");
    i.putExtra(Intent.EXTRA_MIME_TYPES,
               new String[] { "application/pdf",
                              "text/plain",
                              "application/epub+zip",
                              "application/octet-stream" });
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
               android.provider.DocumentsContract.buildDocumentUri(
                 "com.android.externalstorage.documents", "primary:Documents"));
    startActivityForResult(i, REQUEST_BOOKS);
  }

  @Override protected void onActivityResult(int req, int code, Intent i)
  {
    super.onActivityResult(req, code, i);
    if (req == REQUEST_SETTINGS) {
      if (book != null && !loading &&
          book.height !=
            paper.getHeight() -
              (prefs.getBoolean("footer", true) ? Math.round(20 * paper.u) : 0))
        reflow(readingAnchor);
      else
        paper.invalidate();
      return;
    }

    if (req != REQUEST_BOOKS || code != RESULT_OK || i == null)
      return;
    LinkedHashSet<Uri> files = new LinkedHashSet<>();
    ClipData clip = i.getClipData();
    if (clip != null)
      for (int j = 0; j < clip.getItemCount(); j++)
        files.add(clip.getItemAt(j).getUri());
    else if (i.getData() != null)
      files.add(i.getData());
    files.remove(null);
    if (files.isEmpty())
      return;

    if (files.size() == 1) {
      Uri uri = files.iterator().next();
      try {
        store.takePermission(uri);
      } catch (SecurityException ignored) {
      }
      open(uri);
      return;
    }
    showShelf("正在检查 " + files.size() + " 本书…");
    imports.execute(() -> importBooks(files, false));
  }

  // 批量导入逐本验证，不与当前页面的渲染队列争用同一线程。
  void importBooks(Set<Uri> files, boolean recovery)
  {
    int accepted = 0;
    long date = System.currentTimeMillis();
    for (Uri uri : files) {
      if (destroyed)
        return;
      if (store.register(uri, recovery, date--, () -> destroyed))
        accepted++;
    }
    if (destroyed)
      return;
    if (recovery)
      prefs.edit().putBoolean("grantsChecked", true).apply();
    if (recovery && accepted == 0)
      return;
    String result = (recovery ? "已恢复 " : "已加入书架 ") + accepted + " 本" +
                    (accepted == files.size()
                       ? ""
                       : "，跳过 " + (files.size() - accepted) + " 本");
    runOnUiThread(() -> {
      if (!destroyed && onShelf)
        showShelf(result);
    });
  }

  void failed(int token, Throwable error)
  {
    android.util.Log.e("Ink", "Reading failed", error);
    runOnUiThread(() -> {
      if (isDestroyed() || revision != token)
        return;
      loading = false;
      String reason = error instanceof BookCache.Limit ? error.getMessage()
                      : error instanceof SecurityException
                        ? "文件授权失效，请重新选择文件"
                      : error instanceof OutOfMemoryError
                        ? "内存不足，无法加载这本书"
                        : "无法读取文件，请检查格式或重新选择";
      shelf(reason);
    });
  }

  void open(Uri u)
  {
    if (!"content".equals(u.getScheme()))
      return;

    layoutGeneration++;
    loading = true;
    if (onShelf) {
      onShelf = false;
      activeShelf = null;
      setContentView(paper);
    }
    mode = READING;
    message = "正在打开…";
    paper.invalidate();

    int token = ++revision;
    openedAt = SystemClock.elapsedRealtime();
    awaitingFirstPage = true;
    readingOutline = false;

    paper.last = paper.second = null;
    folded.clear();
    visible.clear();
    Book before = book;
    book = null;
    renderer.clear();

    work.execute(() -> {
      try {
        if (before != null)
          before.close();

        if (token != revision)
          return;
        Book b = store.read(u, () -> revision != token);
        android.util.Log.i(
          "Ink",
          "Parsed in " + (SystemClock.elapsedRealtime() - openedAt) + " ms");

        runOnUiThread(() -> {
          if (isDestroyed() || revision != token) {
            b.close();
            return;
          }

          book = b;
          pdfLayout = PdfLayout.normal();
          paper.tone();
          key = u.toString();
          spread = prefs.getBoolean(key + "#spread", false);
          applyBookDirection();

          zoom = 1;
          if (b.pdf != null) {
            pdfLayout = PdfLayout.restore(prefs, key, spread);
            zoom =
              Math.max(1f, Math.min(3f, prefs.getFloat(key + "#pdfZoom", 1f)));
          }
          dx = dy = 0;

          folded.clear();
          reflow(store.restore(key, b, bookmarks));
        });
      } catch (Exception | OutOfMemoryError e) {
        failed(token, e);
      }
    });
  }

  void reflow(int anchor) { reflow(anchor, READING); }

  void reflow(int anchor, int panel)
  {
    if (isDestroyed() || book == null)
      return;
    int w = paper.getWidth(), h = paper.getHeight();
    if (w <= 0 || h <= 0) {
      Book pending = book;
      paper.postDelayed(() -> {
        if (book == pending)
          reflow(anchor, panel);
      }, 80);
      return;
    }

    int token = ++revision;
    int generation = ++layoutGeneration;
    reflowStarted = SystemClock.elapsedRealtime();
    Typeset config = new Typeset(type);
    renderer.clear();
    loading = true;
    message = "正在排版…";
    paper.invalidate();

    Book b = book;
    float unit = w / 525f;
    work.execute(() -> {
      if (revision != token)
        return;
      Book.PageIndex next;
      try {
        next = b.paginate(
          spread ? (w - 2) / 2 : w,
          h - (prefs.getBoolean("footer", true) ? Math.round(20 * unit) : 0),
          spread ? unit * .78f : unit,
          config,
          anchor);
      } catch (RuntimeException | OutOfMemoryError ex) {
        failed(token, ex);
        return;
      }

      runOnUiThread(() -> {
        if (book != b || isDestroyed() || revision != token)
          return;
        // 后台分页期间可能发生横竖屏切换，尺寸不匹配时用原阅读位置重新分页。
        if (paper.getWidth() != w || paper.getHeight() != h) {
          reflow(anchor, panel);
          return;
        }

        b.publish(next);
        loading = false;
        go(b.locate(anchor), anchor);
        mode = panel;

        if (next != null && next.approximate) {
          // 连续调整时不启动多轮全书计算，让绘图和按键事件优先。
          paper.postDelayed(() -> completePages(b, generation, 0), 450);
        }
      });
    });
  }

  // 每次只处理一个章节，让翻页和字号变更可插队，同一时刻只有工作线程接触 ZIP
  // 和排版缓存。
  void completePages(Book target, int generation, int start)
  {
    if (generation != layoutGeneration || book != target || isDestroyed())
      return;
    work.execute(() -> {
      if (generation != layoutGeneration)
        return;
      try {
        int i = start;
        while (i < target.breaks.length && target.breaks[i] != null)
          i++;
        if (i < target.breaks.length) {
          target.measureChapter(i);
          final int next = i + 1;
          runOnUiThread(() -> completePages(target, generation, next));
          return;
        }

        Book.PageIndex full = target.index();
        runOnUiThread(() -> {
          if (generation != layoutGeneration || book != target || isDestroyed())
            return;

          int panel = mode, anchor = readingAnchor;
          target.publish(full);
          renderer.clear();
          go(target.locate(anchor), anchor);
          mode = panel;
          if (mode == CONTENTS)
            paper.list(true);
          android.util.Log.i("Ink", "Pagination complete: " + target.count);
        });
      } catch (RuntimeException | OutOfMemoryError ex) {
        android.util.Log.w("Ink", "Page count remains approximate", ex);
      }
    });
  }

  // 分页尚未完成时，按原始锚点排版目标章节，不能拿预估页码反推字符位置。
  void jumpToEntry(Book.Entry entry, int panel)
  {
    if (entry.anchor >= 0 &&
        (book.pending(entry.page) || (spread && entry.page + 1 < book.count &&
                                      book.pending(entry.page + 1)))) {
      reflow(entry.anchor, panel);
      return;
    }
    go(entry.page, entry.anchor);
    mode = panel;
    paper.invalidate();
  }

  void go(int p) { go(p, -1); }

  void go(int p, int exactAnchor)
  {
    int targetPage = clamp(p, 0, book.count - 1);
    if (book.pending(targetPage) || (spread && targetPage + 1 < book.count &&
                                     book.pending(targetPage + 1))) {
      int anchor = book.anchor(targetPage);
      if (targetPage == page - 1 && book.pending(targetPage) &&
          page < book.count)
        anchor = book.anchor(page) - 1;
      reflow(Math.max(0, anchor));
      return;
    }

    if (p != page && book.pdf != null && (dx != 0 || dy != 0)) {
      dx = dy = 0;
      renderer.clear();
    }

    page = targetPage;
    readingAnchor = exactAnchor >= 0 ? exactAnchor : book.anchor(page);
    mode = READING;
    int token = ++revision;
    Book b = book;
    renderer.request(
      b,
      page,
      spread,
      zoom,
      dx,
      dy,
      pdfLayout,
      pdfContrast,
      ()
        -> revision == token,
      new PageRenderer.Result() {
        @Override public void ready(Bitmap left, Bitmap right)
        {
          paper.last = left;
          paper.second = right;
          if (b.pdf != null)
            pdfLayout.save(prefs, key, zoom);
          store.displayed(
            key, b, page, readingAnchor, bookmarks, awaitingFirstPage);
          if (reflowStarted > 0) {
            android.util.Log.i(
              "Ink",
              "Current chapter ready in " +
                (SystemClock.elapsedRealtime() - reflowStarted) + " ms");
            reflowStarted = 0;
          }
          if (awaitingFirstPage) {
            android.util.Log.i("Ink",
                               "First page ready in " +
                                 (SystemClock.elapsedRealtime() - openedAt) +
                                 " ms; pages=" + book.count);
            awaitingFirstPage = false;
          }
          paper.invalidate();
        }
        @Override public void failed(boolean rightPage, Throwable error)
        {
          if (rightPage) {
            // 右页失败时保留左页的阅读位置，退出双页以避免下次开书重复失败。
            android.util.Log.w(
              "Ink",
              "Unable to render right page; retrying single page",
              error);
            spread = false;
            prefs.edit().putBoolean(key + "#spread", false).apply();
            applyBookDirection();
            reflow(readingAnchor);
          } else
            Reader.this.failed(token, error);
        }
      });
  }

  boolean marked()
  {
    return bookmarks.containsPage(book.anchor(page), book.endAnchor(page));
  }

  void mark()
  {
    bookmarks.toggle(book.anchor(page), book.endAnchor(page), readingAnchor);
    prefs.edit()
      .putStringSet(key + "#marks", bookmarks.encode(book.positions))
      .apply();
    paper.invalidate();
  }

  // 父标题、子标题可能指向同一页。快速翻章时跳过同页项，避免反复跳回原页。
  void adjacentChapter(int step)
  {
    int start = current();
    int from = book.entries.get(start).page;
    if (page < from) {
      if (step > 0)
        jumpToEntry(book.entries.get(start), QUICK_JUMP);
      return;
    }
    for (int i = start + step; i >= 0 && i < book.entries.size(); i += step) {
      Book.Entry next = book.entries.get(i);
      if (next.page != from) {
        jumpToEntry(next, QUICK_JUMP);
        return;
      }
    }
    if (step < 0)
      jumpToEntry(book.entries.get(0), QUICK_JUMP);
  }

  int current()
  {
    int i = 0;
    for (int j = 0; j < book.entries.size(); j++)
      if (book.entries.get(j).page <= page)
        i = j;
    return i;
  }

  void toc(boolean bookmarks)
  {
    if (!bookmarks && book.pdf != null && !book.outlineRequested) {
      Book target = book;
      Uri uri = Uri.parse(key);
      target.outlineRequested = true;
      readingOutline = true;
      outlineTask = outlineWorker.submit(() -> {
        List<Book.Entry> parsed = new ArrayList<>();
        try {
          parsed.addAll(target.readOutline(
            getContentResolver(), uri, BookCache.directory(getCacheDir())));
        } catch (Exception | LinkageError | OutOfMemoryError ex) {
          android.util.Log.w("Ink", "Using page navigation", ex);
        }

        runOnUiThread(() -> {
          if (book != target || isDestroyed())
            return;
          readingOutline = false;
          if (!parsed.isEmpty()) {
            target.entries.clear();
            target.entries.addAll(parsed);
            folded.clear();
          }
          android.util.Log.i("Ink", "Outline entries: " + parsed.size());
          if (mode == CONTENTS && !marks)
            paper.list(true);
          paper.invalidate();
        });
      });
    }

    paper.tocLayout.restore();
    mode = CONTENTS;
    marks = bookmarks;
    tocPage = 0;
    paper.list(true);
    paper.invalidate();
  }

  @Override public boolean onKeyDown(int k, KeyEvent e)
  {
    if (!onShelf && book != null && !loading) {
      if ((k == 24 || k == 25) && !prefs.getBoolean("volume", true))
        return super.onKeyDown(k, e);
      int n = (k == 24 || k == 92 || k == 21)   ? -1
              : (k == 25 || k == 93 || k == 22) ? 1
                                                : 0;
      if (n != 0) {
        if (mode == CONTENTS) {
          if (paper.tocLayout.editing)
            return true;
          tocPage += n;
          paper.invalidate();
        } else
          turn(n);
        return true;
      }
    }
    return super.onKeyDown(k, e);
  }

  @Override public void onBackPressed() { back(); }

  @Override public void onDestroy()
  {
    layoutGeneration++;
    revision++;
    Book b = book;
    if (b != null)
      work.execute(b::close);
    destroyed = true;
    imports.shutdownNow();
    outlineWorker.shutdownNow();
    work.shutdown();
    super.onDestroy();
  }

  class Paper extends View
  {
    Bitmap last, second;
    int preview = -1;
    final Paint ink = new Paint();

    void tone()
    {
      int contrast =
        book != null && book.pdf != null ? 2 : Reader.this.contrast;
      float gain = new float[] { .65f, .82f, 1f, 1.35f, 1.8f }[contrast],
            offset = 128 * (1 - gain);
      ink.setColorFilter(contrast == 2
                           ? null
                           : new ColorMatrixColorFilter(new float[] {
                               gain, 0, 0,    0, offset, 0, gain, 0, 0, offset,
                               0,    0, gain, 0, offset, 0, 0,    0, 1, 0 }));
    }

    void spread()
    {
      spread = !spread;
      prefs.edit().putBoolean(key + "#spread", spread).apply();
      zoom = 1;
      dx = dy = 0;
      if (book.pdf != null) {
        mode = READING;
        applyBookDirection();
        reflow(page);
      } else
        reflow(readingAnchor, STYLE);
    }

    void contrast()
    {
      String[] names = { "柔和", "偏淡", "标准", "增强", "高对比" };
      new AlertDialog.Builder(Reader.this)
        .setTitle("对比度")
        .setSingleChoiceItems(names,
                              contrast,
                              (dialog, index) -> {
                                contrast = index;
                                prefs.edit().putInt("contrast", index).apply();
                                tone();
                                invalidate();
                                dialog.dismiss();
                              })
        .show();
    }

    void jump()
    {
      EditText n = new EditText(Reader.this);
      n.setInputType(InputType.TYPE_CLASS_NUMBER);
      n.setText("" + (page + 1));
      n.selectAll();

      new AlertDialog.Builder(Reader.this)
        .setTitle("跳页  1 – " + book.count)
        .setView(n)
        .setPositiveButton("跳转",
                           (dialog, v) -> {
                             try {
                               fast(Integer.parseInt(n.getText().toString()) -
                                    1);
                             } catch (NumberFormatException ignored) {
                             }
                           })
        .setNegativeButton("取消", null)
        .show();
    }

    void returnToJumpStart()
    {
      if (book.pending(book.locate(jumpStartAnchor)))
        reflow(jumpStartAnchor, QUICK_JUMP);
      else {
        go(book.locate(jumpStartAnchor), jumpStartAnchor);
        mode = QUICK_JUMP;
        invalidate();
      }
    }

    void fast(int target)
    {
      go(target);
      mode = QUICK_JUMP;
      invalidate();
    }

    Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    Canvas c;
    float u = 1, h = 700, startX, startY;
    int tocPageCount;
    TocLayout tocLayout;
    Map<Integer, Drawable> icons = new HashMap<>();

    Paper()
    {
      super(Reader.this);
      tone();
      setBackgroundColor(Color.WHITE);
    }

    void rect(float l, float t, float r, float b, int color)
    {
      pen.setColor(color);
      c.drawRect(l, t, r, b, pen);
    }

    void line(float x, float y, float xx, float yy)
    {
      pen.setColor(Color.BLACK);
      pen.setStrokeWidth(.8f);
      c.drawLine(x, y, xx, yy, pen);
    }

    void label(String s,
               float x,
               float y,
               float size,
               float width,
               boolean bold,
               Paint.Align align)
    {
      text.setTextSize(size);
      text.setFakeBoldText(bold);
      text.setTextAlign(align);
      c.drawText(
        TextUtils
          .ellipsize(s == null ? "" : s, text, width, TextUtils.TruncateAt.END)
          .toString(),
        x,
        y - (text.ascent() + text.descent()) / 2,
        text);
    }

    void mid(String s, float x, float y, float sz, float width)
    {
      label(s, x, y, sz, width, false, Paint.Align.CENTER);
    }

    void icon(int id, float x, float y, float height)
    {
      Drawable icon =
        icons.computeIfAbsent(id, key -> getDrawable(key).mutate());
      float width =
        height * icon.getIntrinsicWidth() / icon.getIntrinsicHeight();
      icon.setAlpha(spread && id == R.drawable.pdf_columns ? 65 : 255);
      icon.setBounds(Math.round(x - width / 2),
                     Math.round(y - height / 2),
                     Math.round(x + width / 2),
                     Math.round(y + height / 2));
      icon.draw(c);
    }

    // 菜单以 525 个逻辑单位为一屏宽。绘图时乘以 u，触摸时除以
    // u，正文位图直接使用像素。
    @Override protected void onSizeChanged(int w, int hh, int ow, int oh)
    {
      u = w / 525f;
      h = hh / u;
      tocLayout = new TocLayout(prefs, h);
      if (!onShelf && book != null && !loading && ow > 0)
        reflow(readingAnchor);
    }

    @Override protected void onDraw(Canvas canvas)
    {
      c = canvas;
      if (loading && last != null) {
        c.drawBitmap(last, 0, 0, null);
        if (mode == STYLE || mode == CUSTOM_LAYOUT) {
          c.scale(u, u);
          header();
          if (mode == STYLE)
            style();
          else
            settings();
          toolbar();
        }
        return;
      }

      if (book == null || loading) {
        c.scale(u, u);
        mid("墨页", 262, h / 2 - 62, 26, 450);
        if (!loading) {
          line(145, h / 2 - 20, 380, h / 2 - 20);
          line(145, h / 2 + 20, 380, h / 2 + 20);
        }
        mid(message, 262, h / 2, 15, 430);
        mid("EPUB  ·  TXT  ·  PDF", 262, h / 2 + 56, 11, 400);
        return;
      }

      if (last != null)
        c.drawBitmap(last, 0, 0, ink);
      if (spread) {
        if (second != null)
          c.drawBitmap(second, book.width + 2, 0, ink);
        if (prefs.getBoolean("divider", true))
          rect(book.width, 0, book.width + 2, book.height, 0xffaaaaaa);
      }

      c.scale(u, u);
      int now = current();
      Book.Entry entry = book.entries.get(now);
      int end = now + 1 < book.entries.size() ? book.entries.get(now + 1).page
                                              : book.count;
      if (prefs.getBoolean("footer", true)) {
        int bat = ((BatteryManager)getSystemService(BATTERY_SERVICE))
                    .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        mid(android.text.format.DateFormat.format("HH:mm",
                                                  System.currentTimeMillis()) +
              "  " + bat + "%",
            39,
            h - 9,
            10,
            76);
        if (page < entry.page)
          mid(book.title, 262, h - 9, 10, 336);
        else
          mid(entry.name + "  (" + (page - entry.page + 1) + "/" +
                Math.max(1, end - entry.page) + ")",
              262,
              h - 9,
              10,
              336);
        label((page + 1) +
                (spread && page + 1 < book.count ? "–" + (page + 2) : "") +
                " / " + book.totalLabel(),
              514,
              h - 9,
              10,
              88,
              false,
              Paint.Align.RIGHT);
      }

      if (marked())
        rect(490, 0, 505, 28, Color.BLACK);
      // 方向选择面板复用底栏，单独绘制以免原来的排版控件透出。
      if (mode == ORIENTATION) {
        header();
        directionPanel();
        if (wide())
          wideBar();
        else
          toolbar();
        return;
      }

      if (wide() && (mode == QUICK_JUMP || mode == STYLE)) {
        wideMenu(entry);
        return;
      }
      if (mode == QUICK_JUMP || mode == STYLE || mode == CUSTOM_LAYOUT)
        menu(entry);
      if (mode == CONTENTS)
        drawer();
      if (mode == CUSTOM_LAYOUT)
        settings();
      else if (mode == STYLE)
        style();
      if (mode == QUICK_JUMP || mode == STYLE || mode == CUSTOM_LAYOUT)
        toolbar();
    }

    boolean wide() { return h < 525 && book != null && book.pdf != null; }

    float headerHeight() { return wide() ? 26 : 36; }

    static final float WIDE_BAR = 32, WIDE_PANEL = 68, CELL = 35,
                       TONE_START = 44, LAYOUT_START = 305;
    static final float TRACK_LEFT = 112, TRACK_RIGHT = 491;
    final String[] tones = { "浅", "较浅", "原始", "较深", "深", "⋮" };

    void header()
    {
      float height = headerHeight(), center = height / 2, sz = wide() ? 10 : 13;
      rect(0, 0, 525, height, -1);
      line(0, height, 525, height);
      mid("〈", 17, center, sz + 2, 30);

      text.setTextSize(sz);
      String suffix = String.format(
        Locale.ROOT, "（已读 %.2f%%）", 100f * (page + 1) / book.count);
      String title = TextUtils
                       .ellipsize(book.title,
                                  text,
                                  375 - text.measureText(suffix),
                                  TextUtils.TruncateAt.END)
                       .toString();
      label(title + suffix, 32, center, sz, 383, false, Paint.Align.LEFT);
      mid("书架", 451, center, sz, 47);
      icon(R.drawable.ic_nr, 502, center, sz + 3);
    }

    void wideMenu(Book.Entry chapter)
    {
      header();
      float bottom = h - WIDE_BAR;
      if (mode == QUICK_JUMP) {
        int target = preview < 0 ? page : preview;
        if (preview >= 0)
          for (Book.Entry t : book.entries)
            if (t.page <= target)
              chapter = t;

        rect(0, h - 94, 525, h, -1);
        line(0, h - 94, 525, h - 94);
        float y = h - 78;
        mid((target + 1) + " / " + book.totalLabel(), 40, y, 10, 75);
        mid("≪", 91, y, 15, 32);
        mid("≫", 510, y, 15, 28);

        line(TRACK_LEFT, y, TRACK_RIGHT, y);
        float x = TRACK_LEFT + (TRACK_RIGHT - TRACK_LEFT) * target /
                                 Math.max(1, book.count - 1);
        rect(TRACK_LEFT, y - 1, x, y + 1, Color.BLACK);
        pen.setColor(Color.BLACK);
        c.drawCircle(x, y, 5, pen);
        pen.setColor(-1);
        c.drawCircle(x, y, 4, pen);

        y = h - 47;
        label(chapter.name, 13, y, 10, 207, false, Paint.Align.LEFT);
        mid("−10 页", 249, y, 10, 54);
        mid("+10 页", 313, y, 10, 54);
        mid("回到起点", 385, y, 10, 70);
        mid(marked() ? "删除书签" : "添加书签", 475, y, 10, 85);
      } else {
        rect(0, h - WIDE_PANEL, 525, h, -1);
        line(0, h - WIDE_PANEL, 525, h - WIDE_PANEL);
        float y = bottom - 18;
        for (int group = 0; group < 2; group++) {
          float left = group == 0 ? TONE_START : LAYOUT_START;
          mid(group == 0 ? "对比度" : "排版", left - 21, y, 9, 40);
          for (int j = 0; j < 6; j++) {
            float x = left + CELL * j;
            if (j == (group == 0 ? pdfContrast : pdfLayout.kind))
              rect(x, y - 11, x + CELL, y + 11, 0xffcccccc);
            line(x, y - 11, x, y + 11);
            if (group == 0)
              mid(tones[j], x + CELL / 2, y, 9.5f, CELL - 2);
            else
              icon(pdfIcons[j], x + CELL / 2, y, 16);
          }
          line(left, y - 11, left + 6 * CELL, y - 11);
          line(left, y + 11, left + 6 * CELL, y + 11);
          line(left + 6 * CELL, y - 11, left + 6 * CELL, y + 11);
        }
      }

      wideBar();
    }

    void wideBar()
    {
      float bottom = h - WIDE_BAR;
      rect(0, bottom, 525, h, Color.WHITE);
      line(0, bottom, 525, bottom);

      int[] ids = { R.drawable.ic_nx, R.drawable.ic_mp,    R.drawable.ic_nu,
                    R.drawable.ic_n4, R.drawable.pdf_spin, R.drawable.ic_nq };
      String[] names = { "目录",     "快速翻页",
                         "页面显示", spread ? "单页" : "双页",
                         "旋转",     "设置" };
      for (int i = 0; i < ids.length; i++) {
        float x = (i + .5f) * WIDE_BUTTON;
        if (i == (mode == QUICK_JUMP ? 1 : mode == ORIENTATION ? 4 : 2))
          rect(x - 18, bottom, x + 18, bottom + 2, Color.BLACK);
        icon(ids[i], x - (names[i].length() > 2 ? 21 : 13), bottom + 16, 14);
        mid(names[i], x + 9, bottom + 16, 9.5f, 53);
      }
    }

    static final float WIDE_BUTTON = 525f / 6;

    void wideTap(float x, float y)
    {
      if (y >= h - WIDE_BAR) {
        switch ((int)(x / WIDE_BUTTON)) {
          case 0:
            toc(false);
            break;
          case 1:
            if (mode == QUICK_JUMP)
              jump();
            else {
              jumpStartAnchor = readingAnchor;
              mode = QUICK_JUMP;
            }
            break;
          case 2:
            mode = mode == STYLE ? READING : STYLE;
            break;
          case 3:
            pdfCommand(0);
            break;
          case 4:
            pdfCommand(1);
            break;
          case 5:
            readingSettings();
            break;
        }
      } else if (mode == STYLE && y >= h - WIDE_PANEL) {
        if (x >= TONE_START && x < TONE_START + CELL * 6)
          pdfOption(true, (int)((x - TONE_START) / CELL));
        else if (x >= LAYOUT_START && x < LAYOUT_START + CELL * 6)
          pdfOption(false, (int)((x - LAYOUT_START) / CELL));
      } else if (mode == QUICK_JUMP && y >= h - 94) {
        if (y < h - 63) {
          if (x < 74)
            jump();
          else if (x < TRACK_LEFT || x > TRACK_RIGHT)
            adjacentChapter(x < TRACK_LEFT ? -1 : 1);
          else
            fast(progress(x));
        } else if (x < 220)
          toc(false);
        else if (x < 281)
          fast(page - 10);
        else if (x < 346)
          fast(page + 10);
        else if (x < 430)
          returnToJumpStart();
        else
          mark();
      } else
        mode = READING;
    }

    void menu(Book.Entry e)
    {
      header();
      if (mode != QUICK_JUMP)
        return;

      int target = preview < 0 ? page : preview;
      if (preview >= 0)
        for (Book.Entry t : book.entries)
          if (t.page <= target)
            e = t;
      rect(0, h - 164, 525, h, -1);
      mid(e.name, 262, h - 142, 14, 474);
      mid("≪", 29, h - 104, 20, 49);
      mid("≫", 496, h - 104, 20, 49);

      line(58, h - 104, 467, h - 104);
      float x = 58 + 409f * target / Math.max(1, book.count - 1);
      rect(58, h - 105, x, h - 103, Color.BLACK);
      pen.setColor(Color.BLACK);
      c.drawCircle(x, h - 104, 8, pen);
      pen.setColor(-1);
      c.drawCircle(x, h - 104, 6, pen);

      mid((target + 1) + " / " + book.totalLabel(), 62, h - 67, 12, 118);
      mid("−10 页", 161, h - 67, 12, 70);
      mid("+10 页", 237, h - 67, 12, 70);
      mid("回到起点", 338, h - 67, 12, 105);
      mid(marked() ? "删除书签" : "添加书签", 461, h - 67, 12, 100);
    }

    void toolbar()
    {
      rect(0, h - 44, 525, h, -1);
      line(0, h - 44, 525, h - 44);
      int[] icons = {
        R.drawable.ic_nx, R.drawable.ic_mp, R.drawable.ic_nu, R.drawable.ic_nq
      };
      String[] titles = { "目录", "快速翻页", "字体排版", "阅读设置" };
      if (book.pdf != null)
        titles[2] = "页面显示";
      for (int j = 0; j < 4; j++) {
        float x = 65.5f + j * 131;
        if ((j == 1 && mode == QUICK_JUMP) || (j == 2 && mode >= STYLE))
          rect(x - 26, h - 44, x + 26, h - 41, Color.BLACK);
        icon(icons[j], x - (j == 0 ? 19 : 30), h - 22, 20);
        mid(titles[j], x + 14, h - 22, 12, 87);
      }
    }

    // 小节被折叠时，当前页标记和目录定位都跟随可见的父章节。
    Book.Entry activeEntry()
    {
      int index = current();
      Book.Entry active = book.entries.get(index);
      if (folded.isEmpty())
        return active;

      int depth = active.depth;
      for (int i = index - 1; i >= 0 && depth > 0; i--) {
        Book.Entry parent = book.entries.get(i);
        if (parent.depth < depth) {
          if (folded.contains(parent))
            active = parent;
          depth = parent.depth;
        }
      }
      return active;
    }

    // 先算整屏能放几行，再均分余高，避免墨水屏翻目录时出现半行。
    void list(boolean focus)
    {
      visible.clear();
      int skip = 999;
      if (marks) {
        for (int a : bookmarks.all()) {
          int number = book.locate(a);
          Book.Entry e =
            new Book.Entry("书签 · 第 " + (number + 1) + " 页", number, 0);
          e.anchor = a;
          visible.add(e);
        }
      } else
        for (Book.Entry e : book.entries) {
          // 折叠后跳过所有后代，遇到同级或更高层级的条目时恢复显示。
          if (e.depth > skip)
            continue;
          visible.add(e);
          skip = folded.contains(e) ? e.depth : 999;
        }

      int rows = tocLayout.rows;
      tocPageCount = Math.max(1, (visible.size() + rows - 1) / rows);
      if (focus && !marks)
        tocPage = visible.indexOf(activeEntry()) / rows;
      tocPage = clamp(tocPage, 0, tocPageCount - 1);
    }

    boolean branch(Book.Entry e)
    {
      int i = book.entries.indexOf(e) + 1;
      return i > 0 && i < book.entries.size() &&
        book.entries.get(i).depth > e.depth;
    }

    float indent(Book.Entry e) { return 19 + Math.min(7, e.depth) * 21; }

    void drawer()
    {
      list(false);
      float top = tocLayout.top;
      float first = top + TocLayout.HEADER;
      float bottom = h - TocLayout.FOOTER;
      float width = TocLayout.WIDTH, middle = width / 2;

      // 先覆盖整个面板，再绘制连续的外框，避免露出正文或两个页签之间的缺口。
      rect(0, top, width, h, Color.WHITE);
      rect(0, top, width, top + .8f, Color.BLACK);
      line(width, top, width, h);
      line(middle, top, middle, first);
      line(0, first, width, first);
      float activeX = marks ? middle * 1.5f : middle * .5f;
      rect(activeX - 22, first - 2.5f, activeX + 22, first, Color.BLACK);
      mid(readingOutline ? "正在读取目录…" : "目录",
          middle * .5f,
          top + 20,
          marks ? 12 : 14,
          144);
      mid("书签", middle * 1.5f, top + 20, marks ? 14 : 12, 144);

      Book.Entry active = activeEntry();
      float limit = tocLayout.editing ? h - TocLayout.EDITOR : bottom;
      if (visible.isEmpty())
        mid("暂无书签", middle, (first + limit) / 2, 13, 300);
      for (int j = 0;
           j < tocLayout.rows && j + tocPage * tocLayout.rows < visible.size();
           j++) {
        float edge = first + (j + 1) * tocLayout.row;
        if (edge > limit + .01f)
          break;
        Book.Entry e = visible.get(j + tocPage * tocLayout.rows);
        float y = edge - tocLayout.row / 2, x = indent(e);
        if (branch(e))
          mid(folded.contains(e) ? "⊕" : "⊖", x, y, 15, 22);
        boolean selected = marks ? e.page == page : e == active;
        label(e.name, x + 12, y, 11, 255 - x, selected, Paint.Align.LEFT);
        label("" + (e.page + 1), 323, y, 11, 50, false, Paint.Align.RIGHT);
        if (selected)
          icon(R.drawable.ic_f1, 330, y, 10);
        if (j + 1 < tocLayout.rows)
          for (int k = 0; k < 334; k += 4)
            rect(k, edge, k + 2, edge + .6f, 0xff888888);
      }

      line(0, bottom, width, bottom);
      if (tocLayout.editing) {
        line(0, limit, width, limit);
        tocControl("面板高度",
                   limit + 19.5f,
                   tocLayout.percent,
                   tocLayout.minPercent,
                   100,
                   "%");
        tocControl("每页行数",
                   limit + 58.5f,
                   tocLayout.rows,
                   TocLayout.MIN_ROWS,
                   tocLayout.maxRows,
                   " 行");
        mid("取消", 55, h - 18, 12, 104);
        mid("恢复默认", 167, h - 18, 12, 104);
        label("完成", 280, h - 18, 12, 104, true, Paint.Align.CENTER);
      } else {
        mid("高度 · " + tocLayout.rows + " 行", 40, h - 18, 11, 78);
        icon(R.drawable.ic_er, 113, h - 18, 16);
        mid((tocPage + 1) + "/" + tocPageCount, 167, h - 18, 11, 57);
        icon(R.drawable.ic_eq, 222, h - 18, 16);
        if (marks) {
          mid("关闭", 293, h - 18, 11, 76);
        } else {
          mid("收起", 270, h - 18, 11, 40);
          line(292, h - 26, 292, h - 10);
          mid("展开", 313, h - 18, 11, 40);
        }
      }
    }

    void tocControl(String name,
                    float y,
                    int value,
                    int min,
                    int max,
                    String suffix)
    {
      mid(name, 37, y, 11, 68);
      mid("−", 87, y, 17, 32);
      mid("+", 311, y, 17, 32);
      mid(value + suffix, 267, y, 12, 51);

      line(111, y, 235, y);
      float x = 111 + 124f * (value - min) / Math.max(1, max - min);
      rect(111, y - 1, x, y + 1, Color.BLACK);
      pen.setColor(Color.BLACK);
      c.drawCircle(x, y, 6, pen);
      pen.setColor(Color.WHITE);
      c.drawCircle(x, y, 4, pen);
    }

    void startTocEdit()
    {
      int active = marks ? -1 : visible.indexOf(activeEntry());
      tocLayout.anchor = active >= 0 && active / tocLayout.rows == tocPage
                           ? active
                           : tocPage * tocLayout.rows;
      tocLayout.editing = true;
    }

    void editToc(float x, float y)
    {
      if (x >= TocLayout.WIDTH || y < h - TocLayout.EDITOR ||
          (y >= h - TocLayout.FOOTER && x < 112)) {
        tocLayout.restore();
      } else if (y >= h - TocLayout.FOOTER) {
        if (x < 224)
          tocLayout.resize(
            100, (int)((h - TocLayout.HEADER - TocLayout.FOOTER) / 34));
        else
          tocLayout.save();
      } else {
        boolean height = y < h - TocLayout.EDITOR + 39;
        int current = height ? tocLayout.percent : tocLayout.rows;
        int min = height ? tocLayout.minPercent : TocLayout.MIN_ROWS;
        int max = height ? 100 : tocLayout.maxRows;
        if (x < 68)
          return;
        int value = x < 105    ? current - 1
                    : x >= 290 ? current + 1
                    : x <= 241
                      ? Math.round(min + (x - 111) * (max - min) / 124f)
                      : current;
        tocLayout.resize(height ? value : tocLayout.percent,
                         height ? tocLayout.rows : value);
      }

      tocPage = tocLayout.anchor / tocLayout.rows;
      invalidate();
    }

    void options(float y, String label, String[] names, int selected)
    {
      mid(
        label.equals("字号") ? "字号 " + type.values[6] : label, 46, y, 12, 86);
      float width = 410f / names.length;
      for (int i = 0; i < names.length; i++) {
        float x = 90 + width * i;
        if (selected == i)
          rect(x, y - 15, x + width, y + 15, 0xffcccccc);
        line(x, y - 15, x, y + 15);
        line(x, y - 15, x + width, y - 15);
        line(x, y + 15, x + width, y + 15);
        mid(names[i],
            x + width / 2,
            y,
            label.equals("字号") && i > 0 && i < 6 ? 9 + 2 * i : 12,
            width - 4);
      }
      line(500, y - 15, 500, y + 15);
    }

    final int[] pdfIcons = { R.drawable.pdf_auto,  R.drawable.pdf_manual,
                             R.drawable.pdf_adapt, R.drawable.pdf_width,
                             R.drawable.pdf_spin2, R.drawable.pdf_columns };

    void pdfPanel()
    {
      rect(0, h - 187, 525, h, -1);
      line(0, h - 187, 525, h - 187);

      for (int rowIndex = 0; rowIndex < 2; rowIndex++) {
        float y = h - (rowIndex == 0 ? 155 : 103);
        label(rowIndex == 0 ? "对比度" : "排　版",
              70,
              y,
              12,
              67,
              false,
              Paint.Align.RIGHT);
        for (int j = 0; j < 6; j++) {
          float x = 76 + 68 * j;
          if (j == (rowIndex == 0 ? pdfContrast : pdfLayout.kind))
            rect(x, y - 15, x + 68, y + 15, 0xffcccccc);
          line(x, y - 15, x, y + 15);
          if (rowIndex == 0)
            mid(tones[j], x + 34, y, 13, 64);
          else
            icon(pdfIcons[j], x + 34, y, 21);
        }
        line(76, y - 15, 484, y - 15);
        line(76, y + 15, 484, y + 15);
        line(484, y - 15, 484, y + 15);
      }

      icon(R.drawable.ic_n4, 116, h - 64, 17);
      mid(spread ? "单页" : "双页", 146, h - 64, 12, 58);
      icon(R.drawable.pdf_spin, 378, h - 64, 19);
      mid("旋转", 407, h - 64, 12, 58);
    }

    void refreshPdf(int kind, int[] edges)
    {
      pdfLayout = new PdfLayout(kind, 0, edges);
      zoom = 1;
      dx = dy = 0;
      renderer.clear();
      go(page);
      mode = STYLE;
      invalidate();
    }

    void crop()
    {
      LinearLayout rows = new LinearLayout(Reader.this);
      rows.setOrientation(LinearLayout.VERTICAL);
      int[] next = pdfLayout.margins.clone();
      String[] labels = { "左", "上", "右", "下" };

      for (int i = 0; i < 4; i++) {
        final int j = i;
        LinearLayout row = new LinearLayout(Reader.this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(Reader.this);
        t.setText("    " + labels[j] + "   " + next[j] + "%");
        t.setMinEms(6);

        SeekBar seek = new SeekBar(Reader.this);
        seek.setMax(35);
        seek.setProgress(next[j]);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar s, int n, boolean user)
          {
            next[j] = n;
            t.setText("    " + labels[j] + "   " + n + "%");
          }

          @Override public void onStartTrackingTouch(SeekBar s) {}

          @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        row.addView(t);
        row.addView(
          seek,
          new LinearLayout.LayoutParams(
            0, Math.round(50 * getResources().getDisplayMetrics().density), 1));
        rows.addView(row);
      }

      new AlertDialog.Builder(Reader.this)
        .setTitle("手动裁边")
        .setView(rows)
        .setNegativeButton("取消", null)
        .setPositiveButton("应用", (dialog, k) -> refreshPdf(1, next))
        .show();
    }

    void pdfTap(float x, float y)
    {
      if (y < h - 187) {
        mode = READING;
        return;
      }
      if (y < h - 82) {
        if (x >= 76 && x <= 484)
          pdfOption(y < h - 129, clamp((int)((x - 76) / 68), 0, 5));
      } else
        pdfCommand(x < 262 ? 0 : 1);
    }

    void pdfOption(boolean toneRow, int i)
    {
      if (toneRow) {
        if (i == 5) {
          new AlertDialog.Builder(Reader.this)
            .setTitle("PDF 显示")
            .setItems(new String[] { "放大", "缩小", "恢复原始显示" },
                      (d, n) -> {
                        if (n == 2) {
                          pdfContrast = 2;
                          prefs.edit().putInt("pdfContrast", 2).apply();
                          tone();
                          refreshPdf(2, PdfLayout.normal().margins);
                        } else {
                          zoom = Math.max(
                            1, Math.min(3, zoom + (n == 0 ? .2f : -.2f)));
                          dx = dy = 0;
                          renderer.clear();
                          go(page);
                          mode = STYLE;
                        }
                      })
            .show();
        } else {
          if (pdfContrast != i) {
            pdfContrast = i;
            prefs.edit().putInt("pdfContrast", i).apply();
            renderer.clear();
            go(page);
            mode = STYLE;
          }
        }
      } else {
        if (i == 1) {
          crop();
          return;
        }
        if (i == PdfLayout.COLUMNS && spread)
          return;
        if (i == pdfLayout.kind && zoom == 1 && dx == 0 && dy == 0 &&
            pdfLayout.column == 0)
          return;
        refreshPdf(i, pdfLayout.margins);
      }
    }

    void pdfCommand(int action)
    {
      if (action == 0) {
        if (pdfLayout.kind == PdfLayout.COLUMNS)
          pdfLayout = PdfLayout.normal();
        spread();
      } else
        mode = mode == ORIENTATION ? STYLE : ORIENTATION;
    }

    float directionBottom() { return h - (wide() ? WIDE_BAR : 44); }

    void directionPanel()
    {
      float bottom = directionBottom(), cy = bottom - 26;
      rect(0, bottom - 52, 525, bottom, -1);
      line(0, bottom - 52, 525, bottom - 52);

      int[] icons = { R.drawable.dir_gr,
                      R.drawable.dir_go,
                      R.drawable.dir_gq,
                      R.drawable.dir_gp };
      String[] names = { "竖屏", "左横屏", "倒竖屏", "右横屏" };
      for (int i = 0; i < 4; i++) {
        float x = 62.5f + 100 * i;
        if (direction == i)
          rect(x, cy - 16, x + 100, cy + 16, 0xffcccccc);
        line(x, cy - 16, x, cy + 16);
        icon(icons[i], x + 24, cy, 19);
        mid(names[i], x + 63, cy, 11, 64);
      }
      line(62.5f, cy - 16, 462.5f, cy - 16);
      line(62.5f, cy + 16, 462.5f, cy + 16);
      line(462.5f, cy - 16, 462.5f, cy + 16);
    }

    void style()
    {
      if (book.pdf != null) {
        pdfPanel();
        return;
      }

      float top = h - 228;
      rect(0, top, 525, h, -1);
      line(0, top, 525, top);
      options(h - 202,
              "字体",
              new String[] { "宋体",
                             "黑体",
                             type.heavy ? "加粗 ✓" : "加粗",
                             type.justify ? "两端对齐" : "左对齐" },
              type.serif ? 0 : 1);
      options(h - 157,
              "字号",
              new String[] { "−", "Aa", "Aa", "Aa", "Aa", "Aa", "+" },
              Arrays.binarySearch(new int[] { -1, 10, 12, 14, 16, 18 },
                                  type.values[6]));

      int preset = 4;
      for (int i = 0; i < 4; i++)
        if (Arrays.equals(type.values, Typeset.PRESETS[i]))
          preset = i;
      options(h - 112,
              "排版",
              new String[] { "博阅", "紧凑", "舒适", "大字", "自定义" },
              preset);

      icon(R.drawable.ic_hu, 34, h - 68, 17);
      mid("对比度", 70, h - 68, 13, 87);
      icon(R.drawable.ic_n4, 171, h - 68, 17);
      mid(spread ? "单页" : "双页", 205, h - 68, 13, 87);
      icon(R.drawable.pdf_spin, 302, h - 68, 18);
      mid("旋转", 331, h - 68, 13, 70);
      mid(type.headings ? "分级标题" : "等大标题", 449, h - 68, 13, 118);
    }

    void settings()
    {
      float top = h - 298;
      rect(0, top, 525, h, -1);
      line(0, top, 525, top);

      for (int i = 0; i < 6; i++) {
        float y = top + 19 + 35 * i;
        mid(Typeset.LABEL[i], 49, y, 12, 88);
        mid("−", 102, y, 18, 29);
        mid("+", 473, y, 18, 30);
        line(128, y, 390, y);
        float x = 128 + 262f * (type.values[i] - Typeset.MIN[i]) /
                          (Typeset.MAX[i] - Typeset.MIN[i]);
        rect(128, y - 1, x, y + 1, Color.BLACK);
        pen.setColor(Color.BLACK);
        c.drawCircle(x, y, 7, pen);
        pen.setColor(-1);
        c.drawCircle(x, y, 5, pen);
        mid(type.value(i), 426, y, 11, 60);
      }

      line(0, h - 84, 525, h - 84);
      mid("恢复博阅预设", 90, h - 64, 12, 160);
      mid("返回排版", 262, h - 64, 12, 160);
      mid("完成", 437, h - 64, 12, 160);
    }

    void change()
    {
      type.save(prefs);
      int anchor = readingAnchor;
      int panel = mode;
      reflow(anchor, panel);
    }

    void adjust(float x, float y)
    {
      if (mode == CUSTOM_LAYOUT) {
        if (y < h - 298) {
          mode = READING;
          return;
        }
        if (y > h - 84) {
          if (x < 175) {
            type.values = Typeset.PRESETS[0].clone();
            change();
          } else
            mode = x < 350 ? STYLE : READING;
          return;
        }

        int i = clamp((int)((y - h + 298) / 35), 0, 5);
        if (x < 80)
          return;
        int n =
          x < 122   ? type.values[i] - 1
          : x > 450 ? type.values[i] + 1
          : x > 398
            ? type.values[i]
            : Math.round(Typeset.MIN[i] +
                         (x - 128) / 262 * (Typeset.MAX[i] - Typeset.MIN[i]));
        type.values[i] = clamp(n, Typeset.MIN[i], Typeset.MAX[i]);
        change();
        return;
      }

      if (y < h - 228) {
        mode = READING;
        return;
      }
      if (y >= h - 90) {
        if (x < 131)
          contrast();
        else if (x < 262)
          spread();
        else if (x < 394)
          mode = ORIENTATION;
        else {
          type.headings = !type.headings;
          change();
        }
        return;
      }

      if (x < 90 || x > 500)
        return;
      int r = clamp((int)((y - h + 225) / 45), 0, 2);
      int cols = book.pdf == null ? new int[] { 4, 7, 5 }[r] : 4,
          i = Math.min(cols - 1, (int)((x - 90) * cols / 410));
      if (r == 0) {
        if (i < 2)
          type.serif = i == 0;
        else if (i == 2)
          type.heavy = !type.heavy;
        else
          type.justify = !type.justify;
      } else if (r == 1) {
        type.values[6] = clamp(i == 0   ? type.values[6] - 1
                               : i == 6 ? type.values[6] + 1
                                        : 8 + 2 * i,
                               9,
                               32);
      } else if (r == 2) {
        if (i == 4) {
          mode = CUSTOM_LAYOUT;
          return;
        }
        type.values = Typeset.PRESETS[i].clone();
      }
      change();
    }

    void click(float x, float y)
    {
      if (loading)
        return;
      if (book == null) {
        pick();
        return;
      }

      if (mode == READING) {
        int action =
          ReadingSettings.action(prefs.getInt("turn", 4), x / 525, y / h);
        if (x > 465 && y < 65 && prefs.getBoolean("corner", true))
          mark();
        else if (action == 0) {
          jumpStartAnchor = readingAnchor;
          mode = book.pdf != null ? STYLE : QUICK_JUMP;
        } else
          turn(action == 1 ? -1 : 1);
      } else if (mode == CONTENTS) {
        if (tocLayout.editing) {
          editToc(x, y);
          return;
        }
        if (x >= TocLayout.WIDTH || y < tocLayout.top)
          mode = READING;
        else if (y < tocLayout.top + TocLayout.HEADER)
          toc(x > TocLayout.WIDTH / 2);
        else if (y >= h - TocLayout.FOOTER) {
          if (x < 81)
            startTocEdit();
          else if (x < 158)
            tocPage--;
          else if (x < 249)
            tocPage++;
          else if (!marks) {
            if (x < 292)
              TocLayout.collapseAll(book.entries, folded);
            else
              folded.clear();
            list(true);
          } else
            mode = READING;
        } else {
          int i = tocPage * tocLayout.rows +
                  (int)((y - tocLayout.top - TocLayout.HEADER) / tocLayout.row);
          if (i < visible.size()) {
            Book.Entry t = visible.get(i);
            if (x < indent(t) + 12 && branch(t)) {
              if (!folded.add(t))
                folded.remove(t);
            } else
              jumpToEntry(t, READING);
          }
        }
      } else if (y < headerHeight()) {
        if (x > 480)
          readingSettings();
        else if (x > 420 || x < 40)
          shelf();
        else
          mode = READING;
      } else if (mode == ORIENTATION && y < directionBottom()) {
        if (y < directionBottom() - 52)
          mode = READING;
        else if (x >= 62.5f && x < 462.5f)
          selectDirection((int)((x - 62.5f) / 100));
      } else if (wide()) {
        wideTap(x, y);
      } else if (y >= h - 44) {
        if (x < 131)
          toc(false);
        else if (x < 262) {
          if (mode == QUICK_JUMP)
            jump();
          else {
            jumpStartAnchor = readingAnchor;
            mode = QUICK_JUMP;
          }
        } else if (x < 394)
          mode = mode == STYLE ? READING : STYLE;
        else
          readingSettings();
      } else if (mode == QUICK_JUMP) {
        if (y > h - 86) {
          if (x < 120)
            jump();
          else if (x < 200)
            fast(page - 10);
          else if (x < 280)
            fast(page + 10);
          else if (x < 398)
            returnToJumpStart();
          else
            mark();
        } else if (y > h - 126) {
          if (x < 50 || x > 475)
            adjacentChapter(x < 50 ? -1 : 1);
          else
            fast(progress(x));
        } else
          mode = READING;
      } else if (book.pdf != null)
        pdfTap(x, y);
      else
        adjust(x, y);

      invalidate();
    }

    // 拖动时只预览章节和页码，松手后才提交跳转并渲染新页。
    int progress(float x)
    {
      float left = wide() ? TRACK_LEFT : 58, right = wide() ? TRACK_RIGHT : 467;
      return clamp(Math.round((x - left) / (right - left) * (book.count - 1)),
                   0,
                   book.count - 1);
    }

    @Override public boolean onTouchEvent(MotionEvent e)
    {
      float x = e.getX() / u, y = e.getY() / u;
      if (e.getAction() == MotionEvent.ACTION_DOWN) {
        startX = x;
        startY = y;
      }

      if (!loading && mode == QUICK_JUMP && startY > h - (wide() ? 94 : 126) &&
          startY < h - (wide() ? 63 : 86) &&
          startX >= (wide() ? TRACK_LEFT : 50) &&
          startX <= (wide() ? TRACK_RIGHT : 475)) {
        if (e.getAction() == MotionEvent.ACTION_CANCEL) {
          preview = -1;
          invalidate();
        } else if (e.getAction() == MotionEvent.ACTION_UP) {
          preview = -1;
          fast(progress(x));
        } else {
          int n = progress(x);
          if (preview != n) {
            preview = n;
            invalidate();
          }
        }
        return true;
      }

      if (e.getAction() == MotionEvent.ACTION_UP) {
        float vx = x - startX, vy = y - startY;
        if (loading)
          return true;
        if (!loading && book != null && mode == READING &&
            (zoom > 1 ||
             (book.pdf != null && pdfLayout.kind >= PdfLayout.WIDTH)) &&
            (Math.abs(vx) > 12 || Math.abs(vy) > 12)) {
          dx += vx * u;
          dy = book.pdf != null ? Math.min(0, dy + vy * u) : dy + vy * u;
          renderer.clear();
          go(page);
        } else if (mode == CONTENTS && !tocLayout.editing &&
                   Math.abs(vy) > 35) {
          tocPage += vy < 0 ? 1 : -1;
          invalidate();
        } else if (!loading && book != null && mode == READING &&
                   Math.abs(vx) > 45) {
          if (prefs.getBoolean("swipe", true))
            turn(vx < 0 ? 1 : -1);
        } else
          click(x, y);
      }
      return true;
    }
  }
}
