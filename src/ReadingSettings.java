package local.yunus.ink;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.*;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

public class ReadingSettings extends Activity
{
  // 示意图和触摸判定共用九宫格，按行从左到右编码：0 菜单，1 上一页，2 下一页。
  static final String[] MAPS = { "102102102",
                                 "111000222",
                                 "000102122",
                                 "111102222",
                                 "122102122" };
  static final String[] NAMES = { "左右", "上下", "下半屏", "四角", "单手" };

  static int action(int scheme, float x, float y)
  {
    int col = Math.max(0, Math.min(2, (int)(x * 3)));
    int row = Math.max(0, Math.min(2, (int)(y * 3)));
    return MAPS[scheme].charAt(row * 3 + col) - '0';
  }

  SharedPreferences prefs;

  int dp(int x)
  {
    return Math.round(x * getResources().getDisplayMetrics().density);
  }

  TextView text(String s, int size)
  {
    TextView v = new TextView(this);
    v.setText(s);
    v.setTextColor(Color.BLACK);
    v.setTextSize(size);
    v.setGravity(Gravity.CENTER_VERTICAL);
    return v;
  }

  LinearLayout body;

  void section(String name)
  {
    TextView v = text(name, 15);
    v.setBackgroundColor(0xffdedede);
    v.setPadding(dp(10), 0, 0, 0);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(31));
    lp.topMargin = dp(18);
    body.addView(v, lp);
  }

  void toggle(String title, String key, boolean def)
  {
    LinearLayout row = new LinearLayout(this);
    row.setGravity(Gravity.CENTER_VERTICAL);

    CheckBox check = new CheckBox(this);
    check.setButtonTintList(
      android.content.res.ColorStateList.valueOf(Color.BLACK));
    check.setChecked(prefs.getBoolean(key, def));
    check.setOnCheckedChangeListener(
      (v, state) -> prefs.edit().putBoolean(key, state).apply());

    row.addView(check);
    row.addView(text(title, 15), new LinearLayout.LayoutParams(0, -1, 1));
    row.setOnClickListener(v -> check.toggle());
    body.addView(row, -1, dp(48));

    View rule = new View(this);
    rule.setBackgroundColor(0xffbbbbbb);
    body.addView(rule, -1, 1);
  }

  @Override protected void onCreate(Bundle b)
  {
    super.onCreate(b);
    prefs = getSharedPreferences("ink", 0);
    build();
  }

  @Override public void onWindowFocusChanged(boolean f)
  {
    super.onWindowFocusChanged(f);
    if (f)
      getWindow().getDecorView().setSystemUiVisibility(5894);
  }

  void build()
  {
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.WHITE);

    TextView bar = text("  〈   阅读设置", 18);
    bar.setOnClickListener(v -> finish());
    root.addView(bar, -1, dp(50));
    View line = new View(this);
    line.setBackgroundColor(Color.BLACK);
    root.addView(line, -1, dp(1));

    ScrollView scroll = new ScrollView(this);
    root.addView(scroll, -1, -1);
    body = new LinearLayout(this);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(dp(18), 0, dp(18), dp(30));
    scroll.addView(body);

    section("翻页设置");
    body.addView(text("  选择适合你的翻页模式", 15), -1, dp(46));
    LinearLayout modes = new LinearLayout(this);
    for (int i = 0; i < 5; i++) {
      final int index = i;
      View diagram = new View(this) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        @Override protected void onDraw(Canvas c)
        {
          boolean active = prefs.getInt("turn", 4) == index;
          float l = dp(5), w = getWidth() - 2 * l, h = getHeight() - dp(34);
          c.translate(l, dp(3));
          p.setTextAlign(Paint.Align.CENTER);
          String map = MAPS[index];

          for (int n = 0; n < 9; n++) {
            float x = w * (n % 3) / 3, y = h * (n / 3) / 3;
            char a = map.charAt(n);
            p.setStyle(Paint.Style.FILL);
            p.setColor(a == '0' ? 0xffdddddd : Color.WHITE);
            c.drawRect(x, y, x + w / 3 + 1, y + h / 3 + 1, p);
            p.setColor(0xff888888);
            p.setStrokeWidth(1);
            if (n % 3 > 0 && a != map.charAt(n - 1))
              c.drawLine(x, y, x, y + h / 3, p);
            if (n >= 3 && a != map.charAt(n - 3))
              c.drawLine(x, y, x + w / 3, y, p);

            p.setColor(Color.BLACK);
            p.setTextSize(Math.min(dp(16), w * .22f));
            String[] symbols = { "345", "147", "1357", "147", "345" };
            if (symbols[index].contains(String.valueOf(n)))
              c.drawText(a == '0'   ? "≡"
                         : a == '1' ? "‹"
                                    : "›",
                         x + w / 6,
                         y + h / 6 + p.getTextSize() * .32f,
                         p);
          }

          p.setStyle(Paint.Style.STROKE);
          p.setStrokeWidth(active ? dp(2) : 1);
          c.drawRect(0, 0, w, h, p);
          p.setStyle(Paint.Style.FILL);
          p.setTextSize(Math.min(dp(13), w / 3));
          p.setFakeBoldText(active);
          c.drawText(NAMES[index], w / 2, h + dp(21), p);
          p.setFakeBoldText(false);
        }
      };
      diagram.setContentDescription(NAMES[i]);
      diagram.setOnClickListener(v -> {
        prefs.edit().putInt("turn", index).apply();
        for (int j = 0; j < 5; j++)
          modes.getChildAt(j).invalidate();
      });
      modes.addView(diagram, new LinearLayout.LayoutParams(0, -1, 1));
    }

    body.addView(modes, -1, dp(130));
    TextView hint = text("‹ 上一页      ≡ 菜单      › 下一页", 13);
    hint.setGravity(Gravity.CENTER);
    body.addView(hint, -1, dp(32));

    toggle("左右滑动翻页", "swipe", true);
    toggle("使用音量键翻页", "volume", true);
    toggle("反转翻页方向", "reverse", false);

    section("页面与操作设置");
    toggle("右上角轻触添加或取消书签", "corner", true);
    toggle("显示底部时间、电量和页码", "footer", true);
    toggle("双页显示中缝", "divider", true);

    TextView reset = text("恢复本页默认设置", 15);
    reset.setGravity(Gravity.CENTER);
    android.graphics.drawable.GradientDrawable bg =
      new android.graphics.drawable.GradientDrawable();
    bg.setStroke(1, Color.BLACK);
    reset.setBackground(bg);
    LinearLayout.LayoutParams lp =
      new LinearLayout.LayoutParams(dp(220), dp(42));
    lp.gravity = Gravity.CENTER_HORIZONTAL;
    lp.topMargin = dp(26);
    reset.setOnClickListener(v -> {
      SharedPreferences.Editor e = prefs.edit();
      for (String k : new String[] { "turn",
                                     "swipe",
                                     "volume",
                                     "reverse",
                                     "corner",
                                     "footer",
                                     "divider" })
        e.remove(k);
      e.apply();
      build();
    });
    body.addView(reset, lp);
    setContentView(root);
  }
}
