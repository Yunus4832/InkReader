package local.yunus.ink;
import java.util.*;

class CollapseTest
{
  static void check(String levels, String expected)
  {
    List<Book.Entry> items = new ArrayList<>();
    for (int i = 0; i < levels.length(); i++)
      items.add(new Book.Entry(
        i % 2 == 0 ? "第1章" : "任意标题", i, levels.charAt(i) - '0'));
    Set<Book.Entry> closed = new HashSet<>();
    TocLayout.collapseAll(items, closed);
    String result = "";
    int skip = 999;
    for (Book.Entry e : items)
      if (e.depth <= skip) {
        result += e.page;
        skip = closed.contains(e) ? e.depth : 999;
      }
    if (!result.equals(expected))
      throw new AssertionError(result + " != " + expected);
    System.out.println(levels + " -> " + result);
  }
  public static void main(String[] args)
  {
    check("", "");
    check("0", "0");
    check("000", "012");
    check("0112212", "0");
    check("01230123", "04");
    check("01234", "0");
    check("0123012", "04");
    check("0111", "0");
  }
}
