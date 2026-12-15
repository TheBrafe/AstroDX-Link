package com.adxlink;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 纯代码构建界面（不依赖任何 res 资源，避免改动 APK 资源表） */
final class UiKit {

    static final int BG = 0xFFECF5FF;
    static final int CARD = 0xF7FFFFFF;
    static final int TEXT = 0xFF25344E;
    static final int TEXT_DIM = 0xFF52617B;
    static final int ACCENT = 0xFF2459C8;
    static final int OK = 0xFF12813F;
    static final int WARN = 0xFFB45309;
    static final int BAD = 0xFFB42318;
    static final int LINE = 0xFFD7E0F1;

    private UiKit() {}

    static int dp(Context context, float value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics());
    }

    static TextView text(Context context, String value, float sizeSp, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        if (bold) view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        view.setLineSpacing(dp(context, 3), 1f);
        return view;
    }

    static TextView label(Context context, String value) {
        TextView view = text(context, value, 13, TEXT_DIM, false);
        view.setPadding(0, dp(context, 2), 0, dp(context, 2));
        return view;
    }

    static EditText input(Context context, String hint) {
        EditText input = new EditText(context);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setTextSize(15);
        input.setTextColor(TEXT);
        input.setHintTextColor(TEXT_DIM);
        int horizontal = dp(context, 14);
        int vertical = dp(context, 8);
        input.setPadding(horizontal, vertical, horizontal, vertical);
        input.setMinHeight(dp(context, 44));
        GradientDrawable shape = rounded(0xFFF5F7FD, dp(context, 12));
        shape.setStroke(dp(context, 1), LINE);
        input.setBackground(shape);
        return input;
    }

    static Button button(Context context, String value, int color) {
        return action(context, value, color, false);
    }

    static Button ghost(Context context, String value) {
        return action(context, value, ACCENT, true);
    }

    private static int mix(int a, int b, float ratio) {
        return Color.rgb(Math.round(Color.red(a)*(1-ratio)+Color.red(b)*ratio),
                Math.round(Color.green(a)*(1-ratio)+Color.green(b)*ratio),
                Math.round(Color.blue(a)*(1-ratio)+Color.blue(b)*ratio));
    }

    static android.graphics.drawable.Drawable surface(Context c, int color, boolean light, int radius) {
        int r = dp(c, radius);
        int edge = light ? 0xffb7d2f0 : mix(color, 0xff102657, .29f);
        GradientDrawable face = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                light ? new int[]{Color.WHITE, 0xffeef6ff}
                : new int[]{mix(color, Color.WHITE, .14f), color, mix(color, 0xff101946, .12f)});
        face.setCornerRadius(r);
        face.setStroke(Math.max(1,dp(c,1)), light ? 0xffc5dcf4 : mix(color,Color.WHITE,.24f));
        android.graphics.drawable.LayerDrawable layers = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{rounded(edge,r), face});
        layers.setLayerInset(1,0,0,0,dp(c,2));
        android.graphics.drawable.StateListDrawable states = new android.graphics.drawable.StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled},rounded(0xffdfe7f1,r));
        states.addState(new int[]{android.R.attr.state_pressed},rounded(light ? 0xffcce5ff : edge,r));
        GradientDrawable focus = rounded(light ? 0xffeaf5ff : color,r);
        focus.setStroke(dp(c,2), light ? ACCENT : 0xffffd663);
        states.addState(new int[]{android.R.attr.state_focused},focus);
        states.addState(new int[0],layers);
        return states;
    }

    private static Button action(Context c, String label, int color, boolean light) {
        Button b = new Button(c);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, light ? 14 : 15);
        b.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
        b.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{-android.R.attr.state_enabled},{}},
                new int[]{0xff63758b, light ? 0xff244476 : Color.WHITE}));
        b.setBackgroundTintList(null);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setBackground(surface(c,color,light,16));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(c,48));
        b.setPadding(dp(c,9),dp(c,8),dp(c,9),dp(c,10));
        return b;
    }

    static GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        return drawable;
    }

    /** 白底圆角卡片 */
    static LinearLayout card(Context context) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable shape = rounded(CARD, dp(context, 18));
        shape.setStroke(dp(context, 1), LINE);
        card.setBackground(shape);
        int pad = dp(context, 16);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(context, 10);
        card.setLayoutParams(params);
        return card;
    }

    static void gap(Context context, LinearLayout parent, int heightDp) {
        View view = new View(context);
        view.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, heightDp)));
        parent.addView(view);
    }

    static void divider(Context context, LinearLayout parent) {
        View view = new View(context);
        view.setBackgroundColor(LINE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1));
        params.topMargin = dp(context, 8);
        params.bottomMargin = dp(context, 8);
        view.setLayoutParams(params);
        parent.addView(view);
    }
}
