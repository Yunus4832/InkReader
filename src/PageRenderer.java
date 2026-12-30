package local.yunus.ink;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

/** 两张可见页都就绪后再提交。预读失败不能让已打开的书退出。 */
final class PageRenderer
{
  interface Result
  {
    void ready(Bitmap left, Bitmap right);
    void failed(boolean rightPage, Throwable error);
  }
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final ExecutorService work;
  private final LruCache<Integer, Bitmap> cache =
    new LruCache<Integer, Bitmap>(64 * 1024) {
      @Override protected int sizeOf(Integer key, Bitmap b)
      {
        return Math.max(1, b.getAllocationByteCount() / 1024);
      }
    };

  PageRenderer(ExecutorService work) { this.work = work; }
  void clear() { cache.evictAll(); }

  static boolean visible(int index, int page, boolean spread)
  {
    return index == page || (spread && index == page + 1);
  }

  void request(Book book,
               int page,
               boolean spread,
               float zoom,
               float x,
               float y,
               PdfLayout viewport,
               int level,
               BooleanSupplier current,
               Result result)
  {
    Book.PageIndex index = book.pages;
    int count = book.count;
    boolean pair = spread && page + 1 < count;
    Bitmap[] frames = { cache.get(page), pair ? cache.get(page + 1) : null };
    if (frames[0] != null && (!pair || frames[1] != null))
      result.ready(frames[0], frames[1]);
    int[] order = spread ? new int[] { page,     page + 1, page + 2,
                                       page + 3, page - 2, page - 1 }
                         : new int[] { page, page + 1, page - 1 };
    for (int i : order) {
      if (i < 0 || i >= count || book.pending(i) || cache.get(i) != null)
        continue;
      boolean required = visible(i, page, spread);
      work.execute(() -> {
        if (!current.getAsBoolean())
          return;
        try {
          Bitmap image = book.render(index, i, zoom, x, y, viewport);
          if (book.pdf != null)
            PdfInk.apply(image, level);
          ui.post(() -> {
            if (!current.getAsBoolean())
              return;
            cache.put(i, image);
            if (!required)
              return;
            frames[i - page] = image;
            if (frames[0] != null && (!pair || frames[1] != null))
              result.ready(frames[0], frames[1]);
          });
        } catch (Exception | OutOfMemoryError e) {
          if (required)
            ui.post(() -> {
              if (current.getAsBoolean())
                result.failed(i != page, e);
            });
          else
            Log.w("Ink", "Preview skipped", e);
        }
      });
    }
  }
}
