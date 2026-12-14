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

    static final int BG = 0xFFE9EEF9;
    static final int CARD = 0xF7FFFFFF;
    static final int TEXT = 0xFF25344E;
    static final int TEXT_DIM = 0xFF52617B;
    static final int ACCENT = 0xFF4055A5;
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
        Button button = new Button(context);
        button.setText(value);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(Color.WHITE);
        button.setBackground(rounded(color, dp(context, 10)));
        button.setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10));
        button.setMinHeight(dp(context, 46));
        return button;
    }

    static Button ghost(Context context, String value) {
        Button button = new Button(context);
        button.setText(value);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        button.setTextColor(TEXT);
        GradientDrawable shape = rounded(0xFFFFFFFF, dp(context, 10));
        shape.setStroke(dp(context, 1), LINE);
        button.setBackground(shape);
        button.setMinHeight(dp(context, 46));
        return button;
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
