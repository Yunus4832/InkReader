package local.yunus.ink;

import android.net.Uri;
import android.util.Xml;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import org.xmlpull.v1.XmlPullParser;

/** 目录定义层级和跳转位置，书脊只定义正文阅读顺序。 */
final class EpubToc
{
  private static final String OPS = "http://www.idpf.org/2007/ops";
  private static final class Node
  {
    String title = "", path, fragment;
    int anchor = -1;
    final List<Node> children = new ArrayList<>();
  }

  private final List<Node> roots = new ArrayList<>();
  private final Map<String, List<Node>> targets = new HashMap<>();

  static String resolve(String base, String href)
  {
    Uri uri = Uri.parse(href);
    if (uri.getScheme() != null || uri.getAuthority() != null)
      return null;
    String path = uri.getPath();
    if (path == null || path.isEmpty())
      return base;
    if (!path.startsWith("/"))
      path = base.substring(0, base.lastIndexOf('/') + 1) + path;
    // 只在压缩包内部解析相对路径，不访问本机文件或外部链接。
    Deque<String> parts = new ArrayDeque<>();
    for (String part : path.split("/")) {
      if (part.isEmpty() || part.equals("."))
        continue;
      if (part.equals("..")) {
        if (parts.isEmpty())
          return null;
        parts.removeLast();
      } else
        parts.addLast(part);
    }
    return String.join("/", parts);
  }

  static boolean token(String value, String expected)
  {
    return value != null &&
      Arrays.asList(value.trim().split("\\s+")).contains(expected);
  }

  static EpubToc read(ZipFile zip, String opf, String href, boolean nav)
  {
    EpubToc result = new EpubToc();
    if (href == null)
      return result;
    String path = resolve(opf, href);
    ZipEntry entry = path == null ? null : zip.getEntry(path);
    if (entry == null || entry.getSize() > 4 * 1024 * 1024)
      return result;
    try (InputStream in = zip.getInputStream(entry)) {
      XmlPullParser x = Xml.newPullParser();
      x.setInput(in, null);
      result.parse(x, path, nav);
    } catch (Exception ex) {
      android.util.Log.w("Ink", "EPUB navigation unavailable", ex);
      return new EpubToc();
    }
    return result;
  }

  private void parse(XmlPullParser x, String path, boolean nav) throws Exception
  {
    Deque<Node> stack = new ArrayDeque<>();
    int container = -1, label = -1;
    StringBuilder text = new StringBuilder();
    String item = nav ? "li" : "navPoint";
    while (x.next() != XmlPullParser.END_DOCUMENT) {
      int event = x.getEventType();
      String tag = x.getName();
      if (container < 0) {
        if (event != XmlPullParser.START_TAG)
          continue;
        boolean match =
          nav ? "nav".equals(tag) &&
                  (token(x.getAttributeValue(OPS, "type"), "toc") ||
                   token(x.getAttributeValue(null, "role"), "doc-toc"))
              : "navMap".equals(tag);
        if (match)
          container = x.getDepth();
        continue;
      }
      if (event == XmlPullParser.START_TAG) {
        if (item.equals(tag)) {
          if (stack.size() >= 64)
            throw new IOException("目录嵌套过深");
          Node node = new Node();
          (stack.isEmpty() ? roots : stack.peek().children).add(node);
          stack.push(node);
        } else if (!stack.isEmpty()) {
          Node node = stack.peek();
          if (nav ? "a".equals(tag) : "content".equals(tag)) {
            String link = x.getAttributeValue(null, nav ? "href" : "src");
            if (link != null && node.path == null) {
              node.path = resolve(path, link);
              node.fragment = Uri.parse(link).getFragment();
              if (node.path != null)
                targets.computeIfAbsent(node.path, k -> new ArrayList<>())
                  .add(node);
            }
          }
          if (label < 0 && node.title.isEmpty() &&
              (nav ? ("a".equals(tag) || "span".equals(tag))
                   : "navLabel".equals(tag))) {
            label = x.getDepth();
            text.setLength(0);
          }
          if (label >= 0 && "img".equals(tag) &&
              x.getAttributeValue(null, "alt") != null)
            text.append(x.getAttributeValue(null, "alt"));
        }
      } else if (event == XmlPullParser.TEXT && label >= 0)
        text.append(x.getText());
      else if (event == XmlPullParser.END_TAG) {
        if (x.getDepth() == container)
          break;
        if (x.getDepth() == label) {
          stack.peek().title = text.toString().trim().replaceAll("\\s+", " ");
          label = -1;
        }
        if (item.equals(tag))
          stack.pop();
      }
    }
  }

  void collect(String path, Map<String, Integer> ids)
  {
    List<Node> nodes = targets.get(path);
    if (nodes != null)
      for (Node n : nodes)
        if (n.fragment != null && !n.fragment.isEmpty())
          ids.put(n.fragment, 0);
  }

  void bind(String path, int base, int length, Map<String, Integer> ids)
  {
    List<Node> nodes = targets.get(path);
    if (nodes != null)
      for (Node n : nodes)
        if (n.anchor < 0)
          n.anchor = base + Math.min(Math.max(0, length - 1),
                                     ids.getOrDefault(n.fragment, 0));
  }

  private void append(Node n, int depth, List<Book.Entry> out)
  {
    int at = out.size();
    boolean named = !n.title.isEmpty();
    for (Node child : n.children)
      append(child, named ? depth + 1 : depth, out);
    // EPUB 3 的分组标题可能只有 span，没有链接，使用第一个可定位子项。
    if (n.anchor < 0 && out.size() > at)
      n.anchor = out.get(at).anchor;
    if (named && n.anchor >= 0) {
      Book.Entry entry = new Book.Entry(n.title, 0, depth);
      entry.anchor = n.anchor;
      out.add(at, entry);
    }
  }

  boolean apply(List<Book.Entry> entries)
  {
    List<Book.Entry> resolved = new ArrayList<>();
    for (Node root : roots)
      append(root, 0, resolved);
    if (resolved.isEmpty())
      return false;
    entries.clear();
    entries.addAll(resolved);
    android.util.Log.i("Ink", "EPUB navigation entries: " + entries.size());
    return true;
  }
}
