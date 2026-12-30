package local.yunus.ink;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 排版用连续字符位置，保存时拆成书脊序号和章内偏移。PDF 始终使用页索引。 */
final class BookPositions
{
  final List<Integer> bases = new ArrayList<>();
  private final List<Integer> oldBases = new ArrayList<>();
  int length;
  private int oldLength;

  void add(int characters, int legacyCharacters)
  {
    bases.add(length);
    oldBases.add(oldLength);
    // 每章之间保留一个分隔位置，避免上一章末尾和下一章开头重合。
    length += characters + 1;
    oldLength += legacyCharacters + 1;
  }

  private static int chapter(List<Integer> starts, int anchor)
  {
    int i = Collections.binarySearch(starts, anchor);
    return i >= 0 ? i : Math.max(0, -i - 2);
  }

  private int resolve(int index, int offset)
  {
    int i = Math.max(0, Math.min(index, bases.size() - 1));
    int next = i + 1 < bases.size() ? bases.get(i + 1) : length;
    return bases.get(i) +
      Math.max(0, Math.min(offset, next - bases.get(i) - 2));
  }

  String encode(int anchor)
  {
    if (bases.isEmpty())
      return Integer.toString(anchor);
    int i = chapter(bases, anchor);
    return i + ":" + (anchor - bases.get(i));
  }

  int decode(String raw)
  {
    int colon = raw.indexOf(':');
    if (colon >= 0 && !bases.isEmpty())
      return resolve(Integer.parseInt(raw.substring(0, colon)),
                     Integer.parseInt(raw.substring(colon + 1)));

    int anchor = Math.max(0, Integer.parseInt(raw));
    if (bases.isEmpty())
      return anchor;
    // 旧版整书偏移按 HTML 压缩空白后的长度累计，只在迁移时使用。
    int i = chapter(oldBases, anchor);
    return resolve(i, anchor - oldBases.get(i));
  }
}
