package local.yunus.ink;

import android.content.*;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;
import java.util.*;

final class Shelf extends LinearLayout
{
  final Reader owner;
  final SharedPreferences prefs;
  final LinearLayout list;
  final TextView summary;
  int bookCount;
  Runnable cancelPending;

  boolean cancelRemoval()
  {
    if (cancelPending == null)
      return false;
    cancelPending.run();
    cancelPending = null;
    return true;
  }

  TextView action(String title, boolean outlined)
  {
    TextView button = label(title, 14, outlined);
    button.setGravity(Gravity.CENTER);
    if (outlined) {
      android.graphics.drawable.GradientDrawable border =
        new android.graphics.drawable.GradientDrawable();
      border.setStroke(dp(1), Color.BLACK);
      button.setBackground(border);
    }
    return button;
  }

  int dp(int v)
  {
    return Math.round(v * getResources().getDisplayMetrics().density);
  }

  TextView label(String s, int size, boolean bold)
  {
    TextView t = new TextView(owner);
    t.setText(s);
    t.setTextSize(size);
    t.setTextColor(Color.BLACK);
    t.setGravity(Gravity.CENTER_VERTICAL);
    t.setSingleLine();
    t.setEllipsize(android.text.TextUtils.TruncateAt.END);
    if (bold)
      t.setTypeface(Typeface.DEFAULT_BOLD);
    return t;
  }

  void separator(int color)
  {
    View v = new View(owner);
    v.setBackgroundColor(color);
    list.addView(v, -1, 1);
  }

  Shelf(Reader r, String importStatus)
  {
    super(r);
    owner = r;
    prefs = r.prefs;
    setOrientation(VERTICAL);
    setBackgroundColor(Color.WHITE);
    setPadding(dp(20), dp(15), dp(20), 0);

    LinearLayout header = new LinearLayout(r);
    header.addView(label("我的书架", 22, true), new LayoutParams(0, -1, 1));
    TextView add = label("＋  添加书籍", 15, false);
    add.setOnClickListener(v -> {
      cancelRemoval();
      owner.pick();
    });
    header.addView(add, -2, -1);
    addView(header, -1, dp(58));
    View rule = new View(owner);
    rule.setBackgroundColor(Color.BLACK);
    addView(rule, -1, dp(1));

    ScrollView scroll = new ScrollView(owner);
    scroll.setOverScrollMode(OVER_SCROLL_NEVER);
    list = new LinearLayout(owner);
    list.setOrientation(VERTICAL);
    scroll.addView(list);
    addView(scroll, -1, 0);
    ((LayoutParams)scroll.getLayoutParams()).weight = 1;

    ArrayList<String> keys = new ArrayList<>();
    Map<String, ?> all = prefs.getAll();
    // 阅读位置和方向都用整数保存，只有文档本身的键才对应书架条目。
    for (String k : all.keySet())
      if (k.startsWith("content://") && !k.endsWith("#direction") &&
          !k.endsWith("#spreadDirection") && all.get(k) instanceof Integer &&
          !prefs.getBoolean(k + "#removed", false))
        keys.add(k);
    keys.sort((a, b)
                -> Long.compare(prefs.getLong(b + "#date", 0),
                                prefs.getLong(a + "#date", 0)));

    bookCount = keys.size();
    summary = label("最近阅读    ·    " + bookCount + " 本", 13, false);
    list.addView(summary, -1, dp(44));
    if (!importStatus.isEmpty())
      list.addView(label(importStatus, 13, false), -1, dp(32));
    for (String k : keys)
      row(k);

    if (keys.isEmpty()) {
      TextView empty = label("点击添加本地 PDF、EPUB 或 TXT", 15, false);
      empty.setGravity(Gravity.CENTER);
      empty.setOnClickListener(v -> owner.pick());
      list.addView(empty, -1, dp(190));
    }
  }

  void row(String k)
  {
    String name = prefs.getString(k + "#name", null);
    if (name == null)
      try (Cursor c = owner.getContentResolver().query(
             Uri.parse(k),
             new String[] { OpenableColumns.DISPLAY_NAME },
             null,
             null,
             null)) {
        if (c != null && c.moveToFirst())
          name = c.getString(0);
      } catch (Exception ignored) {
      }
    if (name == null)
      name = "无法访问的文档";

    String title = name.replaceFirst("(?i)\\.(epub|txt|pdf)$", "");
    String ext =
      name.contains(".")
        ? name.substring(name.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT)
        : "文档";

    LinearLayout row = new LinearLayout(owner);
    row.setGravity(Gravity.CENTER_VERTICAL);
    TextView cover = label(ext, 12, true);
    cover.setGravity(Gravity.CENTER);
    android.graphics.drawable.GradientDrawable bg =
      new android.graphics.drawable.GradientDrawable();
    bg.setColor(0xfff3f3f3);
    bg.setStroke(2, Color.BLACK);
    cover.setBackground(bg);
    row.addView(cover, dp(49), dp(65));

    LinearLayout details = new LinearLayout(owner);
    details.setOrientation(VERTICAL);
    details.setPadding(dp(16), 0, dp(12), 0);
    details.addView(label(title, 17, true), -1, dp(31));
    int marks = prefs.getStringSet(k + "#marks", Collections.emptySet()).size();
    String progress = prefs.getString(k + "#progress", "已读");
    TextView status = label(
      progress + (marks > 0 ? "    ·    " + marks + " 个书签" : ""), 13, false);
    details.addView(status, -1, dp(26));
    row.addView(details, new LayoutParams(0, -2, 1));

    TextView more = label("⋮", 22, false);
    more.setGravity(Gravity.CENTER);
    more.setContentDescription("管理《" + title + "》");
    row.addView(more, dp(48), -1);
    row.setOnClickListener(v -> {
      if (!cancelRemoval())
        owner.open(Uri.parse(k));
    });
    list.addView(row, -1, dp(94));
    separator(0xffaaaaaa);

    // 复用原行高度，不推动下方书目。取消放在原按钮位置，避免连点误移除。
    more.setOnClickListener(v -> {
      cancelRemoval();
      CharSequence original = status.getText();
      status.setText("保留原文件、进度和书签");
      more.setVisibility(GONE);

      TextView remove = action("移出书架", true);
      TextView cancel = action("取消", false);
      row.addView(remove, dp(86), dp(44));
      row.addView(cancel, dp(56), dp(48));

      cancelPending = () ->
      {
        row.removeView(remove);
        row.removeView(cancel);
        more.setVisibility(VISIBLE);
        status.setText(original);
      };

      cancel.setOnClickListener(view -> cancelRemoval());
      remove.setOnClickListener(view -> {
        prefs.edit().putBoolean(k + "#removed", true).apply();
        cancelPending = null;
        if (--bookCount == 0) {
          owner.shelf();
          return;
        }

        // 连同下方分隔线一起移除，保留当前滚动位置。
        list.removeViews(list.indexOfChild(row), 2);
        summary.setText("最近阅读    ·    " + bookCount + " 本");
      });
    });
  }
}
