package local.yunus.ink;

import android.graphics.Bitmap;

/** 根据灰度和邻域差异估计笔画，跳过近白背景和明显的彩色像素。 */
final class PdfInk
{
  static void apply(Bitmap page, int level)
  {
    if (level == 2)
      return;
    int w = page.getWidth(), h = page.getHeight();
    int[] line = new int[w], above = new int[w], below = new int[w],
          out = new int[w];

    // 以白色为基准缩放墨色深度。每档只算一次灰度映射，像素循环中直接查表。
    int[] lut = new int[256];
    float strength = new float[] { .53f, .77f, 1f, 1.38f, 1.85f }[level];
    for (int i = 0; i < 256; i++)
      lut[i] = Math.max(0, Math.round(255 - (255 - i) * strength));

    page.getPixels(line, 0, w, 0, 0, w, 1);
    System.arraycopy(line, 0, above, 0, w);
    for (int y = 0; y < h; y++) {
      page.getPixels(below, 0, w, 0, Math.min(h - 1, y + 1), w, 1);
      for (int x = 0; x < w; x++) {
        int pixel = line[x];
        out[x] = pixel;
        int g = (pixel >>> 8) & 255;
        if (g >= 238 || Math.abs(((pixel >>> 16) & 255) - g) > 10 ||
            Math.abs((pixel & 255) - g) > 10)
          continue;

        int a = Math.max(0, x - 1), b = Math.min(w - 1, x + 1);
        int hi = Math.max(Math.max(line[a] & 255, line[b] & 255),
                          Math.max(above[x] & 255, below[x] & 255));
        int lo = Math.min(Math.min(line[a] & 255, line[b] & 255),
                          Math.min(above[x] & 255, below[x] & 255));
        if (hi - lo < 12 && Math.abs(hi - g) < 12 && Math.abs(lo - g) < 12 &&
            g > 60)
          continue;
        int v = lut[g];
        out[x] = 0xff000000 | (v * 0x010101);
      }
      page.setPixels(out, 0, w, 0, y, w, 1);

      // 保留未处理的上一行作为参照，避免上方已增强的笔画影响下一行的判断。
      int[] tmp = above;
      above = line;
      line = below;
      below = tmp;
    }
  }
}
