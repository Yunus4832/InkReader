package local.yunus.ink;

import java.util.*;

/** 保留精确的字符位置。重排后多个书签可能落在同一页，不要在加载时合并。 */
final class Bookmarks
{
  private final NavigableSet<Integer> anchors = new TreeSet<>();

  void load(BookPositions positions, Set<String> values)
  {
    anchors.clear();
    for (String value : values) {
      try {
        anchors.add(positions.decode(value));
      } catch (NumberFormatException ignored) { /* 单条损坏不应阻止开书。 */
      }
    }
  }

  Set<String> encode(BookPositions positions)
  {
    Set<String> result = new HashSet<>();
    for (int a : anchors)
      result.add(positions.encode(a));
    return result;
  }

  Iterable<Integer> all()
  {
    return Collections.unmodifiableNavigableSet(anchors);
  }

  private Integer find(int start, int end)
  {
    Integer a = anchors.ceiling(start);
    return a != null && a < end ? a : null;
  }

  boolean containsPage(int start, int end) { return find(start, end) != null; }

  void toggle(int start, int end, int selected)
  {
    Integer found = find(start, end);
    if (found == null)
      anchors.add(start);
    else if (selected >= start && selected < end && anchors.contains(selected))
      anchors.remove(selected);
    else
      anchors.remove(found);
  }
}
