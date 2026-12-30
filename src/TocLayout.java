package local.yunus.ink;

import android.content.SharedPreferences;
import java.util.List;
import java.util.Set;

/** 目录和书签共用的尺寸。绘制、分页、点击判定使用相同的可用高度。 */
final class TocLayout
{
  // 目录按前序存放。把所有父节点都标为折叠，手动展开时就只会露出直接子节点。
  static void collapseAll(List<Book.Entry> entries, Set<Book.Entry> folded)
  {
    folded.clear();
    for (int i = 0; i + 1 < entries.size(); i++) {
      Book.Entry entry = entries.get(i);
      if (entries.get(i + 1).depth > entry.depth)
        folded.add(entry);
    }
  }

  static final float WIDTH = 335, HEADER = 42, FOOTER = 36, EDITOR = 114;
  static final int MIN_ROWS = 3;
  private static final int MIN_ROW_HEIGHT = 18;
  private final SharedPreferences prefs;
  private final String prefix;
  private final float height;
  final int minPercent;
  int percent, rows, maxRows;
  float top, row;
  boolean editing;
  int anchor;

  TocLayout(SharedPreferences prefs, float height)
  {
    this.prefs = prefs;
    this.height = height;
    prefix = height < 525 ? "toc.landscape." : "toc.portrait.";
    // 小屏横向时也要给页签、调节区和预览留出空间。
    minPercent = Math.min(
      100,
      Math.max(
        50, (int)Math.ceil(100 * (HEADER + EDITOR + MIN_ROW_HEIGHT) / height)));
    restore();
  }

  void restore()
  {
    editing = false;
    int oldHeight = Math.max(MIN_ROW_HEIGHT, prefs.getInt("row", 34));
    int defaultRows = (int)((height - HEADER - FOOTER) / oldHeight);
    resize(prefs.getInt(prefix + "height", 100),
           prefs.getInt(prefix + "rows", defaultRows));
  }

  void resize(int newPercent, int newRows)
  {
    percent = Math.max(minPercent, Math.min(100, newPercent));
    top = height * (100 - percent) / 100f;
    float space = height - top - HEADER - FOOTER;
    maxRows = Math.max(MIN_ROWS, (int)(space / MIN_ROW_HEIGHT));
    rows = Math.max(MIN_ROWS, Math.min(maxRows, newRows));
    row = space / rows;
  }

  void save()
  {
    prefs.edit()
      .putInt(prefix + "height", percent)
      .putInt(prefix + "rows", rows)
      .apply();
    editing = false;
  }
}
