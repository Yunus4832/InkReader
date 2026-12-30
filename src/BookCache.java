package local.yunus.ink;

import java.io.*;
import java.util.function.BooleanSupplier;

/** 私有副本只在当前进程内使用，启动时可安全回收上个进程留下的文件。 */
final class BookCache
{
  static final long MAX_BYTES = 1536L << 20;
  static final long RESERVE = 128L << 20;
  private static boolean initialized;

  static synchronized File directory(File cache) throws IOException
  {
    File dir = new File(cache, "reading");
    if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
      throw new IOException("无法创建书籍缓存目录");
    if (!initialized) {
      cleanup(dir);
      cleanup(cache);
      initialized = true;
    }
    return dir;
  }

  private static void cleanup(File dir)
  {
    File[] files = dir.listFiles();
    if (files == null)
      return;
    for (File file : files) {
      String name = file.getName();
      if (file.isFile() &&
          ((name.startsWith("ink-") && name.endsWith(".book")) ||
           (name.startsWith("outline-") && name.endsWith(".pdf"))))
        file.delete();
    }
  }

  static class Limit extends IOException
  {
    Limit() { super("文件超过缓存上限或可用空间不足"); }
  }

  static void copy(InputStream in,
                   File file,
                   long expected,
                   BooleanSupplier cancelled) throws IOException
  {
    if (in == null)
      throw new IOException("无法读取文档");
    long limit =
      Math.min(MAX_BYTES, file.getParentFile().getUsableSpace() - RESERVE);
    if (limit <= 0 || expected > limit)
      throw new Limit();
    try (OutputStream out = new FileOutputStream(file)) {
      byte[] data = new byte[128 * 1024];
      long total = 0;
      while (true) {
        check(cancelled);
        int n = in.read(data);
        if (n < 0)
          break;
        total += n;
        if (total > limit ||
            file.getParentFile().getUsableSpace() - RESERVE < n)
          throw new Limit();
        out.write(data, 0, n);
      }
    }
  }

  static void check(BooleanSupplier cancelled) throws InterruptedIOException
  {
    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new InterruptedIOException();
  }
}
