package local.yunus.ink;

import android.content.ContentResolver;
import android.graphics.*;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.text.*;
import android.util.Xml;
import com.tom_roush.pdfbox.cos.*;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream;
import com.tom_roush.pdfbox.io.ScratchFile;
import com.tom_roush.pdfbox.pdfparser.PDFParser;
import com.tom_roush.pdfbox.pdmodel.*;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.*;
import java.io.*;
import java.nio.charset.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.*;
import java.util.zip.*;
import org.xmlpull.v1.XmlPullParser;

/**
 * PDF 沿用文件页码；EPUB 和 TXT 按章节排版，字体或可用尺寸改变时重建分页索引。
 */
class Book implements Closeable
{
  static class Entry
  {
    String name;
    int page, depth;
    // EPUB 目录项指向正文位置，可能有多个目录项落在同一份 XHTML 中。
    int anchor = -1;

    Entry(String n, int p, int d)
    {
      name = n;
      page = p;
      depth = d;
    }
  }

  final ArrayList<Entry> entries = new ArrayList<>();
  File source;
  ZipFile archive;
  boolean outlineRequested;

  final Map<String, Point> dimensions = new HashMap<>();
  int vertical;
  final ArrayList<String> folders = new ArrayList<>();
  final BookPositions positions = new BookPositions();
  final List<Integer> bases = positions.bases;
  private BooleanSupplier cancelled;
  String filename;
  boolean persistent;
  final ArrayList<CharSequence> chapters = new ArrayList<>();

  final android.util.LruCache<Integer, StaticLayout> layouts =
    new android.util.LruCache<>(3);
  Typeset typeset;
  float layoutUnit;

  PdfRenderer pdf;
  int count, width, height, margin;
  String title;

  private Book(String label)
  {
    title = label.replaceFirst("(?i)\\.(pdf|epub|txt)$", "");
  }

  static Book open(ContentResolver resolver,
                   Uri uri,
                   String name,
                   File cacheDir,
                   long expected,
                   BooleanSupplier cancelled) throws Exception
  {
    BookCache.check(cancelled);
    Book b = new Book(name);
    b.filename = name;
    b.cancelled = cancelled;
    boolean ready = false;
    try {
      // 系统文档提供器通常能提供可定位的描述符，避免先复制数百 MB 的 PDF。
      if (name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
        ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "r");
        if (fd != null) {
          try {
            if (fd.getStatSize() > 0) {
              b.pdf = new PdfRenderer(fd);
              fd = null; // PdfRenderer 接管描述符
            }
          } catch (IllegalArgumentException | IOException ignored) {
            // 流式文档提供器可能不支持随机访问，回退到私有副本。
          } finally {
            if (fd != null)
              fd.close();
          }
        }
      }

      if (b.pdf == null) {
        // 每次打开用新的 inode，旧阅读任务仍在使用的 ZIP 映射不能被截断。
        File file = File.createTempFile("ink-", ".book", cacheDir);
        b.source = file;
        try (InputStream in = resolver.openInputStream(uri)) {
          BookCache.copy(in, file, expected, cancelled);
        }
        b.parse(file);
      }

      if (b.pdf != null) {
        b.count = b.pdf.getPageCount();
        if (b.count < 1)
          throw new IOException("PDF 没有页面");
        for (int i = 0; i < b.count; i += 10)
          b.entries.add(new Entry("第 " + (i + 1) + " 页", i, 0));
      } else if (b.chapters.isEmpty())
        throw new IOException("没有找到可阅读的文字");
      BookCache.check(cancelled);
      b.cancelled = () -> false;
      ready = true;
      return b;
    } finally {
      if (!ready)
        b.close();
    }
  }

  @Override public void close()
  {
    if (pdf != null) {
      pdf.close();
      pdf = null;
    }

    if (archive != null)
      try {
        archive.close();
      } catch (IOException ignored) {
      }
    if (source != null)
      source.delete();
    layouts.evictAll();
  }

  // 文字和图片都复用这本书的同一个 ZIP，避免为每张插图重新扫描中央目录。
  private void parse(File file) throws Exception
  {
    try (InputStream in = new FileInputStream(file)) {
      int sig = in.read();
      String extension = filename.toLowerCase(Locale.ROOT);
      if (extension.endsWith(".pdf") ||
          (sig == '%' && !extension.endsWith(".txt") &&
           !extension.endsWith(".epub"))) {
        ParcelFileDescriptor fd =
          ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        try {
          pdf = new PdfRenderer(fd);
        } finally {
          if (pdf == null)
            fd.close();
        }
      } else if (sig == 'P' && in.read() == 'K') {
        archive = new ZipFile(file);
        epub(archive);
      } else {
        if (extension.endsWith(".epub"))
          throw new IOException("无效的 EPUB 压缩包");
        byte[] bytes = read(new FileInputStream(file));
        String s = new String(bytes, StandardCharsets.UTF_8);
        if (s.contains("\ufffd"))
          s = new String(bytes, "GB18030");
        s = s.replace("\r", "").replace("\ufeff", "");

        Matcher m =
          Pattern
            .compile(
              "(?m)^[ 　]*(第[零〇一二三四五六七八九十百千万两0-9]+[章节回卷部篇]|序章|尾声|前言|Chapter +[0-9]+).{0,55}$")
            .matcher(s);
        int pos = 0;
        while (m.find()) {
          add(s.substring(pos, m.start()));
          pos = m.start();
        }
        add(s.substring(pos));
      }
    }
  }

  // 这个解析器只用来生成目录，页面仍由系统 PdfRenderer 从原件渲染。
  // 在追踪 PDF
  // 的间接引用前跳过正文、图像和字体资源，避免把扫描件的图像流读入堆。
  private static final class OutlineParser extends PDFParser
  {
    OutlineParser(RandomAccessBufferedFileInputStream input,
                  ScratchFile scratch) throws IOException
    {
      super(input, scratch);
    }

    @Override
    protected COSBase parseObjectDynamically(long number,
                                             int generation,
                                             boolean requireOffset)
      throws IOException
    {
      if (Thread.currentThread().isInterrupted())
        throw new InterruptedIOException();

      COSBase object =
        super.parseObjectDynamically(number, generation, requireOffset);
      if (object instanceof COSDictionary) {
        COSDictionary d = (COSDictionary)object;
        COSBase type = d.getItem(COSName.TYPE);
        if (COSName.PAGE.equals(type) || COSName.PAGES.equals(type)) {
          d.removeItem(COSName.CONTENTS);
          d.removeItem(COSName.RESOURCES);
          d.removeItem(COSName.ANNOTS);
          d.removeItem(COSName.THUMB);
        }
      }
      return object;
    }
  }

  List<Entry> readOutline(ContentResolver resolver, Uri uri, File cacheDir)
    throws IOException
  {
    List<Entry> result = new ArrayList<>();
    MemoryUsageSetting settings =
      MemoryUsageSetting.setupMixed(8L << 20, 1536L << 20).setTempDir(cacheDir);
    File temp = File.createTempFile("outline-", ".pdf", cacheDir);
    try {
      try (InputStream in = resolver.openInputStream(uri)) {
        BookCache.copy(in, temp, -1, () -> false);
      }

      try (RandomAccessBufferedFileInputStream input =
             new RandomAccessBufferedFileInputStream(temp);
           ScratchFile scratch = new ScratchFile(settings)) {
        OutlineParser parser = new OutlineParser(input, scratch);
        parser.parse();
        try (PDDocument doc = parser.getPDDocument()) {
          PDDocumentOutline outline =
            doc.getDocumentCatalog().getDocumentOutline();
          if (outline != null)
            walk(outline, doc, 0, result);
        }
      }
    } finally {
      temp.delete();
    }
    return result;
  }

  private void walk(PDOutlineNode node,
                    PDDocument doc,
                    int depth,
                    List<Entry> entries) throws IOException
  {
    if (depth > 20)
      return;
    int limit = 0;
    for (PDOutlineItem it : node.children()) {
      if (Thread.currentThread().isInterrupted())
        throw new InterruptedIOException();
      if (++limit > 3000 || entries.size() > 6000)
        return;

      PDPage target = it.findDestinationPage(doc);
      int page = target == null ? -1 : doc.getPages().indexOf(target);
      int at = entries.size();
      if (page >= 0)
        entries.add(new Entry(it.getTitle(), page, depth));
      walk(it, doc, depth + 1, entries);

      // 有些 PDF 只有子目录带跳转目标，父目录沿用第一个有效子项的页码。
      if (page < 0 && entries.size() > at)
        entries.add(at, new Entry(it.getTitle(), entries.get(at).page, depth));
    }
  }

  // 整本书累计读取的解压字节数，防止多个小条目合起来占用过多内存。
  int total;

  byte[] read(InputStream in) throws IOException
  {
    try (InputStream src = in;
         ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] buf = new byte[16384];
      int n;
      while ((n = src.read(buf)) != -1) {
        BookCache.check(cancelled);
        if ((total += n) > 24_000_000)
          throw new IOException("文本超过原型容量");
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    }
  }

  void add(String s)
  {
    s = s.trim();
    if (s.isEmpty())
      return;
    String name = s.split("\n", 2)[0].trim();
    entries.add(
      new Entry(name.substring(0, Math.min(55, name.length())), 0, 0));
    chapters.add(s);
    positions.add(s.length(), s.length());
  }

  void epub(ZipFile z) throws Exception
  {
    String path = "META-INF/container.xml";
    Map<String, String> items = new HashMap<>();
    ArrayList<String> spine = new ArrayList<>();
    String tocId = null, ncxHref = null, navHref = null;

    for (int pass = 0; pass < 2; pass++) {
      XmlPullParser x = Xml.newPullParser();
      x.setInput(
        new ByteArrayInputStream(read(z.getInputStream(z.getEntry(path)))),
        null);
      while (x.next() != XmlPullParser.END_DOCUMENT) {
        if (x.getEventType() != XmlPullParser.START_TAG)
          continue;
        switch (x.getName()) {
          case "rootfile":
            path = x.getAttributeValue(null, "full-path");
            break;
          case "spine":
            tocId = x.getAttributeValue(null, "toc");
            break;
          case "item":
            String href = x.getAttributeValue(null, "href");
            items.put(x.getAttributeValue(null, "id"), href);
            if (EpubToc.token(x.getAttributeValue(null, "properties"), "nav"))
              navHref = href;
            if ("application/x-dtbncx+xml".equals(
                  x.getAttributeValue(null, "media-type")))
              ncxHref = href;
            break;
          case "itemref":
            spine.add(x.getAttributeValue(null, "idref"));
            break;
        }
      }
    }

    EpubToc nav = EpubToc.read(z, path, navHref, true);
    EpubToc ncx =
      EpubToc.read(z, path, items.getOrDefault(tocId, ncxHref), false);

    for (String key : spine) {
      BookCache.check(cancelled);
      String link = items.get(key);
      if (link == null)
        continue;
      String resolved = EpubToc.resolve(path, link);
      if (resolved == null)
        continue;
      ZipEntry ent = z.getEntry(resolved);
      if (ent == null)
        continue;

      String html =
        new String(read(z.getInputStream(ent)), StandardCharsets.UTF_8)
          .replaceAll("(?is)<(head|script|style)\\b[^>]*>.*?</\\1>", "");
      Map<String, Integer> ids = new HashMap<>();
      nav.collect(resolved, ids);
      ncx.collect(resolved, ids);
      Spanned content = Typeset.parse(html, ids);
      if (content.length() == 0)
        continue;

      // 代码块的空白处理变过，仍按 0.3 版的文本长度累计章首位置，兼容已有书签。
      int length = html.toLowerCase(Locale.ROOT).contains("<pre")
                     ? Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
                         .toString()
                         .trim()
                         .length()
                     : content.length();

      String title =
        content.toString().split("\n", 2)[0].trim().replace("\ufffc", "");
      if (title.isEmpty())
        title = "插图 " + (entries.size() + 1);
      entries.add(
        new Entry(title.substring(0, Math.min(55, title.length())), 0, 0));
      nav.bind(resolved, positions.length, content.length(), ids);
      ncx.bind(resolved, positions.length, content.length(), ids);
      folders.add(resolved.substring(0, resolved.lastIndexOf('/') + 1));
      chapters.add(content);
      positions.add(content.length(), length);
    }

    // 优先采用 EPUB 3 导航，其次是 NCX。两者均不可用时保留原来的正文首行目录。
    if (!nav.apply(entries))
      ncx.apply(entries);
  }

  // 页码表只在主线程一次性替换。渲染任务保留提交时的快照，避免后台校正页码时错页。
  static final class PageIndex
  {
    final ArrayList<Integer> starts = new ArrayList<>(),
                             parts = new ArrayList<>(),
                             offsets = new ArrayList<>();
    final int[] first;
    boolean approximate;

    PageIndex(int chapters) { first = new int[chapters]; }

    void add(int chapter, int anchor, int top)
    {
      starts.add(anchor);
      parts.add(chapter);
      offsets.add(top);
      if (top < 0)
        approximate = true;
    }

    int locate(int anchor)
    {
      int i = Collections.binarySearch(starts, anchor);
      return i >= 0 ? i : Math.max(0, -i - 2);
    }
  }

  static final class Breaks
  {
    final ArrayList<Integer> anchors = new ArrayList<>(), tops =
                                                            new ArrayList<>();
  }

  // 同一本书只保留最近三组分页断点，不持有旧版式的图片或 StaticLayout。
  final android.util.LruCache<String, Breaks[]> recent =
    new android.util.LruCache<>(3);
  Breaks[] breaks;
  PageIndex pages;

  PageIndex paginate(int w, int h, float unit, Typeset type, int anchor)
  {
    width = w;
    height = h;
    margin = Math.round(type.values[4] * unit);
    vertical = Math.round(type.values[5] * unit);
    if (pdf != null)
      return null;

    layouts.evictAll();
    typeset = type;
    layoutUnit = unit;

    String signature = w + "/" + h + "/" + unit + Arrays.toString(type.values) +
                       type.serif + type.justify + type.heavy + type.headings;
    breaks = recent.get(signature);
    if (breaks == null) {
      breaks = new Breaks[chapters.size()];
      recent.put(signature, breaks);
    }

    int focus = Collections.binarySearch(bases, anchor);
    if (focus < 0)
      focus = Math.max(0, -focus - 2);
    measureChapter(focus);
    // 双页时可能需要显示下一章的第一页。
    if (focus + 1 < chapters.size() && w < unit * 450)
      measureChapter(focus + 1);
    return index();
  }

  void measureChapter(int i)
  {
    if (breaks[i] != null)
      return;

    StaticLayout layout = typeset.layout(
      this, i, layoutUnit, width - 2 * margin, height - 2 * vertical);
    layouts.put(i, layout);

    Breaks result = new Breaks();
    for (int line = 0; line < layout.getLineCount();) {
      int top = layout.getLineTop(line);
      int offset = bases.get(i) + layout.getLineStart(line);

      result.anchors.add(offset);
      result.tops.add(top);

      // 图片单独占满一页时也必须向前推进。
      line++;
      while (line < layout.getLineCount() &&
             layout.getLineBottom(line) - top <= height - 2 * vertical)
        line++;
    }
    breaks[i] = result;
  }

  PageIndex index()
  {
    PageIndex result = new PageIndex(chapters.size());
    for (int i = 0; i < chapters.size(); i++) {
      result.first[i] = result.starts.size();
      Breaks measured = breaks[i];
      if (measured != null) {
        for (int j = 0; j < measured.tops.size(); j++)
          result.add(i, measured.anchors.get(j), measured.tops.get(j));
      } else {
        // 未排版章节沿用原位置估算，全书首次打开时按文字容量估算。
        int base = bases.get(i),
            length =
              (i + 1 < bases.size() ? bases.get(i + 1) : positions.length) -
              base;
        int capacity = Math.max(
          1,
          (int)((width - 2 * margin) * (double)(height - 2 * vertical) /
                (layoutUnit * layoutUnit * typeset.values[6] *
                 typeset.values[6] * typeset.values[1] * .1)));
        int n = pages == null
                  ? Math.max(1, (length + capacity - 1) / capacity)
                  : (i + 1 < pages.first.length ? pages.first[i + 1]
                                                : pages.starts.size()) -
                      pages.first[i];
        for (int j = 0; j < n; j++)
          result.add(i, base + (int)((long)j * length / n), -1);
      }
    }
    return result;
  }

  void publish(PageIndex next)
  {
    if (next == null)
      return;
    pages = next;
    count = pages.starts.size();
    for (int i = 0; i < entries.size(); i++) {
      Entry e = entries.get(i);
      e.page = e.anchor < 0 ? pages.first[i] : pages.locate(e.anchor);
    }
  }

  boolean pending(int p) { return pages != null && pages.offsets.get(p) < 0; }

  String totalLabel()
  {
    return (pages != null && pages.approximate ? "约" : "") + count;
  }

  int anchor(int page) { return pdf == null ? pages.starts.get(page) : page; }

  int endAnchor(int page)
  {
    if (page + 1 < count)
      return anchor(page + 1);
    return pdf == null ? positions.length : count;
  }

  int locate(int anchor)
  {
    return pdf != null ? Math.min(anchor, count - 1) : pages.locate(anchor);
  }

  Bitmap render(PageIndex snapshot,
                int page,
                float zoom,
                float dx,
                float dy,
                PdfLayout pdfLayout)
  {
    Bitmap b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    b.eraseColor(Color.WHITE);
    if (pdf != null) {
      try (PdfRenderer.Page src = pdf.openPage(page)) {
        pdfLayout.paint(src, b, zoom, dx, dy);
      }
    } else {
      Canvas c = new Canvas(b);
      int i = snapshot.parts.get(page), y = snapshot.offsets.get(page);
      int end =
        (page + 1 < snapshot.parts.size() && snapshot.parts.get(page + 1) == i)
          ? snapshot.offsets.get(page + 1) - y
          : height - 2 * vertical;

      // 同一章节的各页共享排版结果，只绘制当前页对应的纵向区间。
      c.clipRect(margin, vertical, width - margin, vertical + end);
      c.translate(margin, vertical - y);

      StaticLayout layout = layouts.get(i);
      if (layout == null) {
        layout = typeset.layout(
          this, i, layoutUnit, width - 2 * margin, height - 2 * vertical);
        layouts.put(i, layout);
      }
      layout.draw(c);
    }
    return b;
  }

  static float clamp(float v, float max)
  {
    return max <= 0 ? 0 : Math.min(max, Math.max(-max, v));
  }
}
