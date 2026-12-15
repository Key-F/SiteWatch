package ru.sitewatch.app;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small, resource-density aware view helpers shared by the three screens. */
abstract class Screen extends Activity {
    static final int PAPER = 0xfff4f7f7, WHITE = Color.WHITE, INK = 0xff102f32, MUTED = 0xff536c70;
    static final int DEEP = 0xff103e40, GREEN = 0xff006e64, MINT = 0xffb2f6de, TINT = 0xffdaf4eb;
    static final int BORDER = 0xffdce7e6, BAD = 0xffac3935, ROSE = 0xffffe8e4, CLEAR = Color.TRANSPARENT;
    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    LinearLayout group(boolean horizontal) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        box.setGravity(horizontal ? Gravity.CENTER_VERTICAL : Gravity.START);
        return box;
    }
    void pad(View v, int width, int height) {
        v.setPadding(dp(width), dp(height), dp(width), dp(height));
    }
    <T extends View> T put(LinearLayout parent, T view, int width, int height, int left, int top, float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(width > 0 ? dp(width) : width,
                height > 0 ? dp(height) : height, weight);
        p.setMargins(dp(left), dp(top), 0, 0);
        parent.addView(view, p);
        return view;
    }
    <T extends View> T line(LinearLayout parent, T view, int top) {
        return put(parent, view, MATCH, WRAP, 0, top, 0);
    }
    <T extends View> T flex(LinearLayout parent, T view, int left) {
        return put(parent, view, 0, WRAP, left, 0, 1);
    }
    GradientDrawable shape(int color, int radius) {
        GradientDrawable s = new GradientDrawable();
        s.setCornerRadius(dp(radius)); s.setColor(color);
        return s;
    }
    void tap(View v, int radius, Runnable action) {
        v.setFocusable(true);
        v.setForeground(new RippleDrawable(ColorStateList.valueOf(0x22006e64), null, shape(WHITE, radius)));
        v.setOnClickListener(clicked -> action.run());
    }
    LinearLayout panel(LinearLayout parent, int top) {
        LinearLayout item = line(parent, group(false), top);
        GradientDrawable bg = shape(WHITE, 18);
        bg.setStroke(dp(1), BORDER);
        item.setBackground(bg);
        pad(item, 16, 16);
        return item;
    }
    TextView label(String value, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(value); v.setTextSize(size); v.setTextColor(color);
        v.setIncludeFontPadding(false);
        v.setLineSpacing(dp(2), 1f);
        v.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return v;
    }
    TextView text(LinearLayout parent, String value, int size, int color, boolean bold, int top) {
        return line(parent, label(value, size, color, bold), top);
    }
    ImageView symbol(int icon, int color) {
        ImageView v = new ImageView(this);
        v.setImageResource(icon);
        v.setColorFilter(color);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return v;
    }
    ImageView iconButton(LinearLayout parent, int icon, String name, int color, Runnable action) {
        ImageView v = put(parent, symbol(icon, color), 48, 48, 0, 0, 0);
        pad(v, 12, 12);
        v.setContentDescription(name);
        tap(v, 24, action);
        return v;
    }
    LinearLayout button(String title, int icon, int bg, int fg, Runnable action) {
        LinearLayout btn = group(true);
        btn.setMinimumHeight(dp(50));
        pad(btn, 12, 10);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(shape(bg, 14));
        if (icon != 0) put(btn, symbol(icon, fg), 20, 20, 0, 0, 0);
        TextView name = put(btn, label(title, 16, fg, true), WRAP, WRAP, icon == 0 ? 0 : 9, 0, 0);
        name.setGravity(Gravity.CENTER);
        btn.setContentDescription(title);
        tap(btn, 14, action);
        return btn;
    }
    void divider(LinearLayout parent, int top) {
        View divider = put(parent, new View(this), MATCH, 1, 0, top, 0);
        divider.setBackgroundColor(BORDER);
    }
}
