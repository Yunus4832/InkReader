package local.yunus.ink;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public class RegressionTest
{
  static void check(boolean valid, String name)
  {
    if (!valid)
      throw new AssertionError(name);
  }

  static void positions()
  {
    BookPositions p = new BookPositions();
    p.add(900, 200);
    p.add(500, 500);
    check(p.decode("201") == 901, "旧版第二章迁移");
    check(p.decode("200") == 200, "旧版截断值保留最早可能位置");
    for (int n : new int[] { 0, 120, 200, 600, 899, 901, 1400 })
      check(p.decode(p.encode(n)) == n, "新位置往返 " + n);
    check(!p.encode(600).equals(p.encode(899)), "代码块尾部不冲突");
    BookPositions pdf = new BookPositions();
    check(pdf.decode(pdf.encode(582)) == 582, "PDF 页索引");
    Book.PageIndex index = new Book.PageIndex(2);
    for (int i : new int[] { 0, 80, 160, 240, 901 })
      index.add(0, i, 0);
    check(index.locate(200) == 2 && index.locate(240) == 3, "分页边界");
    Bookmarks marks = new Bookmarks();
    marks.load(p, new HashSet<>(Arrays.asList("200", "201", "bad")));
    check(marks.containsPage(160, 240) && !marks.containsPage(80, 160),
          "重排后页内书签");
    marks.toggle(160, 240, 160);
    check(!marks.containsPage(160, 240), "移除旧书签而非新增");
    marks.toggle(160, 240, 160);
    marks.toggle(240, 300, 240);
    marks.toggle(150, 310, 240);
    check(marks.containsPage(150, 230) && !marks.containsPage(230, 310),
          "同页多个书签只删选中项");
    Bookmarks restored = new Bookmarks();
    restored.load(p, marks.encode(p));
    check(restored.containsPage(901, 1401) && restored.containsPage(160, 240),
          "书签保存和恢复");
  }

  static void cache() throws Exception
  {
    File root = Files.createTempDirectory("ink-test-").toFile();
    File old = File.createTempFile("ink-", ".book", root),
         keep = File.createTempFile("other-", ".book", root);
    File dir = BookCache.directory(root);
    check(!old.exists() && keep.exists(), "只清理墨页临时副本");
    File f = File.createTempFile("ink-", ".book", dir);
    BookCache.directory(root);
    check(f.exists(), "同一进程不能清理正在使用的文件");
    try {
      BookCache.copy(new ByteArrayInputStream(new byte[0]),
                     f,
                     BookCache.MAX_BYTES + 1,
                     () -> false);
      throw new AssertionError("超限未拒绝");
    } catch (BookCache.Limit expected) {
    }
    try {
      BookCache.copy(
        new ByteArrayInputStream(new byte[1024]), f, -1, () -> true);
      throw new AssertionError("取消未生效");
    } catch (InterruptedIOException expected) {
    }
    BookCache.copy(
      new ByteArrayInputStream(new byte[1024]), f, -1, () -> false);
    check(f.length() == 1024, "未知长度正常复制");
    f.delete();
    keep.delete();
    dir.delete();
    root.delete();
  }

  public static void main(String[] args) throws Exception
  {
    positions();
    cache();
    check(PageRenderer.visible(1, 0, true), "右侧页面失败必须报告");
    check(!PageRenderer.visible(1, 0, false) &&
            !PageRenderer.visible(2, 0, true),
          "预读与可见页分离");
    System.out.println("位置迁移、书签、缓存和双页判定测试通过");
  }
}
