package local.yunus.ink;

import android.content.SharedPreferences;
import android.graphics.*;
import android.graphics.pdf.PdfRenderer;

/** 每次渲染使用独立的视口快照，防止排队中的任务读到后续调整的裁边值。 */
final class PdfLayout
{
  static final int AUTO = 0, MANUAL = 1, FIT = 2, WIDTH = 3, HEIGHT = 4,
                   COLUMNS = 5;
  final int kind, column;
  final int[] margins;

  PdfLayout(int kind, int column, int[] margins)
  {
    this.kind = kind;
    this.column = column;
    this.margins = margins.clone();
  }

  static PdfLayout normal()
  {
    return new PdfLayout(FIT, 0, new int[] { 6, 6, 6, 6 });
  }

  // 使用字符串保存，避免旧版书架把 URI 开头的整型配置当成书籍。
  void save(SharedPreferences prefs, String key, float zoom)
  {
    prefs.edit()
      .putString(key + "#pdfView",
                 kind + "," + column + "," + margins[0] + "," + margins[1] +
                   "," + margins[2] + "," + margins[3])
      .putFloat(key + "#pdfZoom", zoom)
      .apply();
  }

  static PdfLayout restore(SharedPreferences prefs, String key, boolean spread)
  {
    String[] fields = prefs.getString(key + "#pdfView", "").split(",");
    if (fields.length != 6)
      return normal();
    try {
      int kind = Integer.parseInt(fields[0]), column =
                                                Integer.parseInt(fields[1]);
      if (kind < AUTO || kind > COLUMNS || column < 0 || column > 1 ||
          (kind == COLUMNS && spread))
        return normal();

      int[] margins = new int[4];
      for (int i = 0; i < 4; i++) {
        margins[i] = Integer.parseInt(fields[i + 2]);
        if (margins[i] < 0 || margins[i] > 35)
          return normal();
      }
      return new PdfLayout(kind, column, margins);
    } catch (NumberFormatException ex) {
      return normal();
    }
  }

  RectF detect(PdfRenderer.Page src)
  {
    // 用低分辨率预览估计内容边界，返回相对整页的比例，供不同分辨率的渲染复用。
    float factor = 420f / Math.max(src.getWidth(), src.getHeight());
    int w = Math.max(1, Math.round(src.getWidth() * factor)),
        h = Math.max(1, Math.round(src.getHeight() * factor));
    Bitmap preview = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    preview.eraseColor(Color.WHITE);
    src.render(preview, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
    int[] pixels = new int[w * h];
    preview.getPixels(pixels, 0, w, 0, 0, w, h);
    preview.recycle();

    int left = w, top = h, right = 0, bottom = 0;
    for (int y = 0; y < h; y++)
      for (int x = 0; x < w; x++) {
        int rgb = pixels[y * w + x];
        if (Color.red(rgb) + Color.green(rgb) + Color.blue(rgb) < 675) {
          left = Math.min(left, x);
          right = Math.max(right, x + 1);
          top = Math.min(top, y);
          bottom = Math.max(bottom, y + 1);
        }
      }

    if (right - left < w * .15 || bottom - top < h * .1)
      return new RectF(0, 0, 1, 1);
    return new RectF(Math.max(0, left - 5) / (float)w,
                     Math.max(0, top - 5) / (float)h,
                     Math.min(w, right + 5) / (float)w,
                     Math.min(h, bottom + 5) / (float)h);
  }

  void paint(PdfRenderer.Page src, Bitmap out, float zoom, float dx, float dy)
  {
    RectF box = new RectF(0, 0, 1, 1);
    if (kind == AUTO)
      box = detect(src);
    if (kind == MANUAL)
      box.set(margins[0] / 100f,
              margins[1] / 100f,
              1 - margins[2] / 100f,
              1 - margins[3] / 100f);
    // 两栏在中缝各多显示 2%，以免文字或图表刚好被切断。
    if (kind == COLUMNS)
      box.set(column == 0 ? 0 : .48f, 0, column == 0 ? .52f : 1, 1);

    float w = out.getWidth(), h = out.getHeight(), sw = src.getWidth(),
          sh = src.getHeight();
    Matrix m = new Matrix();
    RectF content =
      new RectF(box.left * sw, box.top * sh, box.right * sw, box.bottom * sh);
    float sx = w / content.width(), sy = h / content.height();
    float scale = (kind == WIDTH || kind == COLUMNS ? sx
                   : kind == HEIGHT                 ? sy
                                                    : Math.min(sx, sy)) *
                  zoom;

    // 正值表示内容超出屏幕，负值表示留白。横向居中，纵向超出时默认从顶部开始。
    float mx = (content.width() * scale - w) / 2,
          my = (content.height() * scale - h) / 2;
    float x = w / 2 + Book.clamp(dx, mx),
          y = h / 2 + Book.clamp(dy + Math.max(0, my), my);
    m.postScale(scale, scale);
    m.postTranslate(x - content.centerX() * scale,
                    y - content.centerY() * scale);

    Rect clip = new Rect((int)Math.max(0, -mx),
                         (int)Math.max(0, -my),
                         (int)Math.min(w, w + mx),
                         (int)Math.min(h, h + my));
    src.render(out, clip, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
  }
}
