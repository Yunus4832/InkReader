package local.yunus.ink;

import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.text.*;
import android.text.style.*;
import java.io.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

class Typeset
{
  // 标签、范围、预设和偏好键共用同一组下标。调整顺序时要兼顾已保存的用户设置。
  static final String[] LABEL = { "段首缩进", "行间距", "段间距", "字间距",
                                  "左右距",   "上下距", "字号" };
  static final int[] MIN = { 0, 10, 0, 0, 2, 2, 9 },
                     MAX = { 4, 25, 18, 16, 65, 70, 32 };
  static final int[][] PRESETS = { { 2, 16, 8, 0, 20, 20, 10 },
                                   { 2, 14, 4, 0, 14, 14, 11 },
                                   { 2, 16, 9, 1, 24, 25, 14 },
                                   { 2, 17, 10, 1, 28, 28, 18 } };

  int[] values = PRESETS[0].clone();
  boolean serif, heavy, justify, headings;

  Typeset(Typeset current)
  {
    values = current.values.clone();
    serif = current.serif;
    heavy = current.heavy;
    justify = current.justify;
    headings = current.headings;
  }

  Typeset(SharedPreferences prefs)
  {
    for (int i = 0; i < values.length; i++)
      values[i] = prefs.getInt("type." + i, values[i]);
    serif = prefs.getBoolean("serif", true);
    heavy = prefs.getBoolean("heavy", false);
    justify = prefs.getBoolean("align", true);
    headings = prefs.getBoolean("headings", true);
  }

  void save(SharedPreferences prefs)
  {
    SharedPreferences.Editor e = prefs.edit();
    for (int i = 0; i < values.length; i++)
      e.putInt("type." + i, values[i]);
    e.putBoolean("serif", serif)
      .putBoolean("heavy", heavy)
      .putBoolean("align", justify)
      .putBoolean("headings", headings)
      .apply();
  }

  String value(int i)
  {
    if (i == 0)
      return values[i] + " 字";
    if (i == 1)
      return String.format(Locale.ROOT, "%.1f 倍", values[i] * .1);
    if (i == 3)
      return values[i] + "%";
    return "" + values[i];
  }

  static final Pattern PRE = Pattern.compile("(?is)<pre\\b([^>]*)>(.*?)</pre>");

  // 仅标记目录实际引用的 id/name。交给与正文相同的 HTML 转换器计算偏移，
  // 避免源码中的标签、实体和折叠空白改变跳转位置。
  private static final Pattern TARGET = Pattern.compile(
    "(?is)<([a-z][\\w:-]*)\\b[^>]*?\\s(?:xml:)?(?:id|name)\\s*=\\s*([\"'])(.*?)\\2[^>]*>");

  static Spanned parse(String html, Map<String, Integer> ids)
  {
    Matcher m = PRE.matcher(html);
    StringBuffer out = new StringBuffer();
    while (m.find()) {
      String s = m.group(2)
                   .replace("\r", "")
                   .replace("\n", "<br>")
                   .replace("\t", "    ");
      Matcher runs = Pattern.compile(" {2,}").matcher(s);
      StringBuffer keep = new StringBuffer();
      while (runs.find())
        runs.appendReplacement(keep, runs.group().replace(' ', '\u00a0'));
      runs.appendTail(keep);
      m.appendReplacement(out,
                          Matcher.quoteReplacement("<p" + m.group(1) + "><tt>" +
                                                   keep + "</tt></p>"));
    }
    m.appendTail(out);

    String source = out.toString();
    List<String> found = new ArrayList<>();
    if (!ids.isEmpty()) {
      Matcher target = TARGET.matcher(source);
      StringBuffer marked = new StringBuffer();
      while (target.find()) {
        String id = target.group(3);
        if (!ids.containsKey(id))
          continue;
        String marker = "<inkpos></inkpos>";
        String tag = target.group();
        target.appendReplacement(marked,
                                 Matcher.quoteReplacement(tag.endsWith("/>")
                                                            ? marker + tag
                                                            : tag + marker));
        found.add(id);
      }
      target.appendTail(marked);
      source = marked.toString();
    }

    int[] index = { 0 };
    Spanned sp =
      Html.fromHtml(source,
                    Html.FROM_HTML_MODE_COMPACT,
                    null,
                    (opening, tag, output, reader) -> {
                      if (opening && tag.equalsIgnoreCase("inkpos") &&
                          index[0] < found.size())
                        ids.put(found.get(index[0]++), output.length());
                    });
    int start = 0, end = sp.length();
    while (start < end && sp.charAt(start) <= ' ')
      start++;
    while (end > start && sp.charAt(end - 1) <= ' ')
      end--;
    for (String id : found) {
      int pos = Math.max(start, ids.get(id));
      while (pos < end && Character.isWhitespace(sp.charAt(pos)))
        pos++;
      ids.put(id, Math.max(0, Math.min(end, pos) - start));
    }
    return new SpannedString(sp.subSequence(start, end));
  }

  static class Picture extends Drawable
  {
    ZipFile archive;
    String path;

    Picture(ZipFile file, String path, int w, int h)
    {
      archive = file;
      this.path = path;
      setBounds(0, 0, w, h);
    }

    @Override public void draw(Canvas canvas)
    {
      try {
        ZipFile zip = archive;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        ZipEntry entry = zip.getEntry(path);
        if (entry == null)
          return;
        try (InputStream in = zip.getInputStream(entry)) {
          BitmapFactory.decodeStream(in, null, opts);
        }

        opts.inJustDecodeBounds = false;
        opts.inSampleSize = 1;
        while (Math.max(opts.outWidth, opts.outHeight) / opts.inSampleSize >
               2600)
          opts.inSampleSize *= 2;
        try (InputStream in = zip.getInputStream(entry)) {
          Bitmap b = BitmapFactory.decodeStream(in, null, opts);
          if (b != null)
            canvas.drawBitmap(
              b, null, getBounds(), new Paint(Paint.FILTER_BITMAP_FLAG));
        }
      } catch (IOException ignored) {
      }
    }

    @Override public void setAlpha(int a) {}

    @Override public void setColorFilter(ColorFilter f) {}

    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
  }

  private static boolean padding(char c)
  {
    return c != '\n' && (Character.isSpaceChar(c) || c == '\t');
  }

  // 分页时只读图片尺寸并预留位置，绘制该页时再解码位图，避免整本书的插图常驻内存。
  void images(SpannableString s,
              Book b,
              int chapter,
              int width,
              int height,
              int size)
  {
    for (ImageSpan span : s.getSpans(0, s.length(), ImageSpan.class)) {
      int a = s.getSpanStart(span), end = s.getSpanEnd(span);
      s.removeSpan(span);
      if (span.getSource() == null)
        continue;

      try {
        String name = new File("/" + b.folders.get(chapter) +
                               android.net.Uri.decode(span.getSource()))
                        .getCanonicalPath()
                        .substring(1);
        Point dim = b.dimensions.get(name);
        if (dim == null) {
          {
            ZipFile z = b.archive;
            ZipEntry ent = z.getEntry(name);
            if (ent == null)
              continue;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = z.getInputStream(ent)) {
              BitmapFactory.decodeStream(in, null, o);
            }
            if (o.outWidth <= 0 || o.outHeight <= 0)
              continue;
            dim = new Point(o.outWidth, o.outHeight);
            b.dimensions.put(name, dim);
          }
        }

        int left = a, right = end;
        while (left > 0 && padding(s.charAt(left - 1)))
          left--;
        while (right < s.length() && padding(s.charAt(right)))
          right++;
        boolean block = (left == 0 || s.charAt(left - 1) == '\n') &&
                        (right == s.length() || s.charAt(right) == '\n');

        // 技术书常用小位图表示一行代码。按与正文一致的比例显示，不能逐张拉到整页宽。
        float scale = Math.min((float)width / dim.x,
                               (block ? height * .80f : size * 1.18f) / dim.y);
        boolean snippet = block && dim.y <= 64 && dim.x >= dim.y * 2;
        if (block)
          scale = Math.min(scale, Math.max(1f, size / 21f));
        if (snippet && dim.y <= 28)
          scale = Math.min(scale, size * 1.12f / dim.y);

        Drawable d = new Picture(b.archive,
                                 name,
                                 Math.max(1, Math.round(dim.x * scale)),
                                 Math.max(1, Math.round(dim.y * scale)));
        s.setSpan(new ImageSpan(d),
                  block ? left : a,
                  block ? right : end,
                  Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (block)
          s.setSpan(
            new AlignmentSpan.Standard(snippet ? Layout.Alignment.ALIGN_NORMAL
                                               : Layout.Alignment.ALIGN_CENTER),
            a,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      } catch (IOException ignored) {
      }
    }
  }

  StaticLayout layout(Book b, int i, float unit, int width, int height)
  {
    TextPaint p =
      new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    int size = Math.round(values[6] * unit);
    p.setTextSize(size);
    p.setLetterSpacing(values[3] * .01f);
    p.setTypeface(serif ? Typeface.SERIF : Typeface.DEFAULT);
    p.setFakeBoldText(heavy);

    CharSequence raw = b.chapters.get(i);
    SpannableString s = new SpannableString(raw);
    images(s, b, i, width, height, size);
    for (URLSpan x : s.getSpans(0, s.length(), URLSpan.class))
      s.removeSpan(x);

    String plain = raw.toString();
    for (int a = 0; a < s.length();) {
      int end = plain.indexOf('\n', a);
      if (end < 0)
        end = s.length();
      if (end > a) {
        boolean heading =
          s.getSpans(a, end, RelativeSizeSpan.class).length > 0 &&
          end - a < 100;
        boolean code = s.getSpans(a, end, TypefaceSpan.class).length > 0;
        boolean image = s.getSpans(a, end, ImageSpan.class).length > 0;

        if (heading) {
          for (RelativeSizeSpan x : s.getSpans(a, end, RelativeSizeSpan.class))
            s.removeSpan(x);
          for (StyleSpan x : s.getSpans(a, end, StyleSpan.class))
            s.removeSpan(x);
          if (headings) {
            s.setSpan(new RelativeSizeSpan(1.2f),
                      a,
                      end,
                      Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            s.setSpan(new TypefaceSpan("sans-serif"),
                      a,
                      end,
                      Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
          }
        } else if (code)
          s.setSpan(new RelativeSizeSpan(.88f),
                    a,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        else if (!image && !Character.isWhitespace(s.charAt(a)) &&
                 s.charAt(a) != '\u00a0' && (a > 0 || end - a > 45))
          s.setSpan(new LeadingMarginSpan.Standard(size * values[0], 0),
                    a,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        int extra = Math.round(unit * (code ? 0 : values[2]));
        if (!image) {
          final int target =
            Math.round(size * values[1] * .1f * (heading ? 1.2f : 1f));
          final int last = end;
          final int before =
            heading && a == 0 && headings ? Math.round(22 * unit) : 0;
          // 行高回调按行执行，章前留白只加在开头，段距只加在该段的最后一行。
          LineHeightSpan heightSpan = (txt, lo, hi, v, y, fm) ->
          {
            int space = Math.max(0, target - (fm.descent - fm.ascent));
            fm.ascent -= space / 2 + (lo == 0 ? before : 0);
            fm.descent += space - space / 2 + (hi >= last ? extra : 0);
            fm.top = fm.ascent;
            fm.bottom = fm.descent;
          };
          s.setSpan(heightSpan, a, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
      }
      a = end + 1;
    }

    // Android 15 起可按字符分配行内余量，减少中英混排时英文单词间的大片空隙。
    int align = justify ? (android.os.Build.VERSION.SDK_INT >= 35
                             ? 2
                             : Layout.JUSTIFICATION_MODE_INTER_WORD)
                        : Layout.JUSTIFICATION_MODE_NONE;
    return StaticLayout.Builder.obtain(s, 0, s.length(), p, width)
      .setJustificationMode(align)
      .setIncludePad(false)
      .build();
  }
}
