package com.adxlink;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputFilter;
import android.widget.EditText;
import android.widget.LinearLayout;

final class GameUi {
    private GameUi() {}

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("adxlink-ui", Context.MODE_PRIVATE);
    }

    private static String label(Context context, String key, String fallback) {
        String value = settings(context).getString(key, "").trim();
        return value.isEmpty() ? fallback : value;
    }

    static String homeLabel(Context context) {
        return label(context, "homeEntry", "联机");
    }

    static String lobbyTitle(Context context) {
        return label(context, "lobbyTitle", "ADX 联机");
    }

    static String waitingTitle(Context context) {
        return label(context, "waitingTitle", "等待其他玩家完成");
    }

    static void edit(Context context, Runnable changed) {
        SharedPreferences preferences = settings(context);
        LinearLayout form = new LinearLayout(context);
        form.setOrientation(LinearLayout.VERTICAL);
        int inset = UiKit.dp(context, 20);
        form.setPadding(inset, UiKit.dp(context, 8), inset, 0);
        EditText entry = field(form, preferences, "homeEntry", "首页联机入口", 10);
        EditText lobby = field(form, preferences, "lobbyTitle", "联机大厅标题", 24);
        EditText waiting = field(form, preferences, "waitingTitle", "打歌结束后的等待标题", 24);
        EditText footer = field(form, preferences, "homeFooter", "原版首页的版本文字", 48);
        new AlertDialog.Builder(context).setTitle("界面设置")
                .setView(form).setNegativeButton("取消", null)
                .setPositiveButton("应用", (dialog, button) -> {
                    preferences.edit().putString("homeEntry", value(entry))
                            .putString("lobbyTitle", value(lobby))
                            .putString("waitingTitle", value(waiting))
                            .putString("homeFooter", value(footer)).apply();
                    Auto.write(context, "adxlink-home-footer.txt", value(footer));
                    changed.run();
                }).show();
    }

    private static EditText field(LinearLayout form, SharedPreferences preferences, String key, String title, int max) {
        Context context = form.getContext();
        form.addView(UiKit.label(context, title));
        EditText input = UiKit.input(context, "留空使用默认文字");
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        input.setText(preferences.getString(key, ""));
        form.addView(input);
        return input;
    }

    private static String value(EditText input) {
        return input.getText().toString().trim();
    }
}
