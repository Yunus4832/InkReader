package local.yunus.ink;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 文档读取和书架登记分离，避免解析失败后留下不可用的新书。 */
final class BookStore
{
  private final ContentResolver resolver;
  private final SharedPreferences prefs;
  private final File cache;

  BookStore(Context context, SharedPreferences prefs)
  {
    resolver = context.getContentResolver();
    cache = context.getCacheDir();
    this.prefs = prefs;
  }

  Book read(Uri uri, BooleanSupplier cancelled) throws Exception
  {
    String name = "文档";
    long size = -1;
    try (Cursor c = resolver.query(
           uri,
           new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE },
           null,
           null,
           null)) {
      if (c != null && c.moveToFirst()) {
        int title = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
        int length = c.getColumnIndex(OpenableColumns.SIZE);
        if (title >= 0 && !c.isNull(title))
          name = c.getString(title);
        if (length >= 0 && !c.isNull(length))
          size = c.getLong(length);
      }
    }
    Book book = Book.open(
      resolver, uri, name, BookCache.directory(cache), size, cancelled);
    // 外部应用的 ACTION_VIEW 可能只提供本次访问授权。
    try {
      for (UriPermission permission : resolver.getPersistedUriPermissions())
        if (permission.isReadPermission() && uri.equals(permission.getUri())) {
          book.persistent = true;
          break;
        }
    } catch (SecurityException ignored) {
    }
    return book;
  }

  void takePermission(Uri uri)
  {
    resolver.takePersistableUriPermission(
      uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
  }

  // 旧版导入中断时可能只保存了读取授权。只对升级前的授权执行一次恢复。
  Set<Uri> missingGrants()
  {
    Set<Uri> result = new LinkedHashSet<>();
    if (prefs.getBoolean("grantsChecked", false))
      return result;
    for (UriPermission permission : resolver.getPersistedUriPermissions()) {
      String k = permission.getUri().toString();
      if (permission.isReadPermission() && !prefs.contains(k) &&
          !prefs.getBoolean(k + "#removed", false))
        result.add(permission.getUri());
    }
    return result;
  }

  boolean register(Uri uri,
                   boolean recovery,
                   long date,
                   BooleanSupplier cancelled)
  {
    String k = uri.toString();
    try {
      if (!recovery)
        takePermission(uri);
      try (Book b = read(uri, cancelled)) {
        if (!b.filename.matches("(?i).+[.](pdf|txt|epub)") ||
            cancelled.getAsBoolean())
          return false;
        SharedPreferences.Editor edit = prefs.edit();
        if (!prefs.contains(k))
          edit.putInt(k, 0)
            .putString(k + "#progress", "未读")
            .putLong(k + "#date", date);
        edit.putString(k + "#name", b.filename).remove(k + "#removed").apply();
        return true;
      }
    } catch (Exception | OutOfMemoryError e) {
      android.util.Log.w("Ink", "Import skipped", e);
      return false;
    }
  }

  int restore(String key, Book b, Bookmarks marks)
  {
    marks.load(b.positions,
               prefs.getStringSet(key + "#marks", Collections.emptySet()));
    String raw = prefs.getString(key + "#position",
                                 Integer.toString(prefs.getInt(key, 0)));
    try {
      int anchor = b.positions.decode(raw);
      return b.pdf == null ? anchor : Math.min(anchor, b.count - 1);
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }

  // 页码只是展示数据。进度和书签使用同一套稳定位置编码，首次成功渲染后再迁移。
  void displayed(String key,
                 Book b,
                 int page,
                 int anchor,
                 Bookmarks marks,
                 boolean first)
  {
    if (!b.persistent && !prefs.contains(key))
      return;
    SharedPreferences.Editor edit = prefs.edit();
    if (first) {
      edit.putString(key + "#name", b.filename)
        .putLong(key + "#date", System.currentTimeMillis())
        .remove(key + "#removed")
        .putStringSet(key + "#marks", marks.encode(b.positions));
    }
    edit.putInt(key, anchor)
      .putString(key + "#position", b.positions.encode(anchor))
      .putString(key + "#progress",
                 "第 " + (page + 1) + " / " + b.totalLabel() + " 页    " +
                   Math.round((page + 1) * 100f / b.count) + "%")
      .apply();
  }
}
