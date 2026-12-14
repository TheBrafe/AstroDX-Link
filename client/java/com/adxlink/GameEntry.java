package com.adxlink;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/** Menu actions attached to the game window while the home screen is on top. */
final class GameEntry {
    private static LinearLayout actions;
    private static View friendsPanel;
    private static TextView account;
    private static LinearLayout friendsList;
    private static TextView upload;
    private static String lastPresence;
    private static boolean uploading;

    private GameEntry() {}

    static void show(Activity activity) {
        if (actions != null && actions.isAttachedToWindow() && friendsPanel != null
                && friendsPanel.isAttachedToWindow()) return;
        hide();

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(UiKit.rounded(0xF01C293B, UiKit.dp(activity, 12)));
        addAction(row, GameUi.homeLabel(activity), null, false);

        android.view.View divider = new android.view.View(activity);
        divider.setBackgroundColor(0x337F9CBB);
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                UiKit.dp(activity, 1), UiKit.dp(activity, 22));
        dividerParams.gravity = Gravity.CENTER_VERTICAL;
        row.addView(divider, dividerParams);

        addAction(row, "谱面下载", DownloadActivity.class);
        addAction(row, "随机段位", null, true);
        addAction(row, "在线更新", UpdateActivity.class);
        actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.VERTICAL);
        account = UiKit.text(activity, "正在查看账号…", 13, 0xFFE4ECF7, false);
        account.setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 5), UiKit.dp(activity, 10), UiKit.dp(activity, 5));
        account.setBackground(UiKit.rounded(0xF01C293B, UiKit.dp(activity, 8)));
        LinearLayout.LayoutParams status = new LinearLayout.LayoutParams(-2, -2);
        status.bottomMargin = UiKit.dp(activity, 6);
        actions.addView(account, status);
        actions.addView(row, new LinearLayout.LayoutParams(-2, -2));
        place(activity, actions, Gravity.BOTTOM | Gravity.START, -2, -2, 40);

        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(UiKit.rounded(0xF01C293B, UiKit.dp(activity, 10)));
        int inset = UiKit.dp(activity, 10);
        panel.setPadding(inset, inset, inset, inset);
        panel.addView(UiKit.text(activity, "好友", 14, 0xFFF1F5FE, true));
        ScrollView scroll = new ScrollView(activity);
        friendsList = new LinearLayout(activity);
        friendsList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(friendsList);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        place(activity, panel, Gravity.TOP | Gravity.END, UiKit.dp(activity, 168), UiKit.dp(activity, 118), 12);
        friendsPanel = panel;
        lastPresence = null;
        GameAccount.resetPresence();
    }

    static void hide() {
        detach(actions);
        detach(friendsPanel);
        detach(upload);
        actions = null;
        friendsPanel = null;
        account = null;
        friendsList = null;
        upload = null;
    }

    private static void detach(View view) {
        if (view != null && view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
    }

    private static void place(Activity activity, View view, int gravity, int width, int height, int verticalMargin) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, height, gravity);
        params.setMarginStart(UiKit.dp(activity, 24));
        params.setMarginEnd(UiKit.dp(activity, 20));
        if ((gravity & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.TOP) {
            params.topMargin = UiKit.dp(activity, verticalMargin);
        } else {
            params.bottomMargin = UiKit.dp(activity, verticalMargin);
        }
        activity.addContentView(view, params);
    }

    static void setPresence(String label, JSONArray friends, boolean online) {
        if (account == null || friendsList == null) return;
        String next = label + (friends == null ? "" : friends.toString());
        if (next.equals(lastPresence)) return;
        lastPresence = next;
        account.setText(label);
        account.setTextColor(online ? 0xFF9BE0B5 : 0xFFE4ECF7);
        friendsList.removeAllViews();
        if (friends == null || friends.length() == 0) {
            String empty = online ? "暂无好友" : "好友状态不可用";
            friendsList.addView(UiKit.text(friendsList.getContext(), empty, 12, 0xFFC2CDDF, false));
            return;
        }
        for (int index = 0; index < friends.length(); index++) {
            JSONObject friend = friends.optJSONObject(index);
            if (friend == null) continue;
            boolean available = friend.optBoolean("online");
            TextView status = UiKit.text(friendsList.getContext(), friend.optString("name")
                    + (available ? " · 在线" : " · 离线"), 12, available ? 0xFF9BE0B5 : 0xFFC2CDDF, false);
            status.setSingleLine(true);
            status.setEllipsize(android.text.TextUtils.TruncateAt.END);
            status.setMinHeight(UiKit.dp(friendsList.getContext(), 24));
            friendsList.addView(status);
        }
    }

    static void showUpload(final Activity activity) {
        if (upload != null) return;
        hide();
        upload = UiKit.text(activity, "上传本地成绩", 13, 0xFFF1F5FE, true);
        upload.setBackground(UiKit.rounded(0xF01C293B, UiKit.dp(activity, 10)));
        int inset = UiKit.dp(activity, 12);
        upload.setPadding(inset, 0, inset, 0);
        upload.setMinHeight(UiKit.dp(activity, 40));
        upload.setGravity(Gravity.CENTER);
        upload.setFocusable(true);
        upload.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if ("library".equals(LinkApp.scene())) GameAccount.requestUpload(activity);
            }
        });
        setUploading(uploading);
        place(activity, upload, Gravity.TOP | Gravity.END, -2, -2, 12);
    }

    static void setUploading(boolean active) {
        uploading = active;
        if (upload == null) return;
        upload.setEnabled(!active);
        upload.setText(active ? "正在上传…" : "上传本地成绩");
    }

    private static void addAction(LinearLayout row, String title, final Class<?> target) {
        addAction(row, title, target, false);
    }

    private static void addAction(LinearLayout row, String title, final Class<?> target, final boolean dan) {
        final Activity activity = (Activity) row.getContext();
        TextView button = UiKit.text(activity, title, 14, 0xFFF1F5FE, false);
        if (dan) {
            android.graphics.drawable.Drawable badge = DxArt.image(activity, "UI_MDS_ModeIcons_Dani", null, 32, 32).getDrawable();
            if (badge != null) {
                int size = UiKit.dp(activity, 32);
                badge.setBounds(0, 0, size, size);
                button.setCompoundDrawables(badge, null, null, null);
            }
        }
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(UiKit.dp(activity, 46));
        int padding = UiKit.dp(activity, 15);
        button.setPadding(padding, 0, padding, 0);
        GradientDrawable mask = UiKit.rounded(0xFFFFFFFF, UiKit.dp(activity, 12));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x335CA4F0), null, mask));
        button.setFocusable(true);
        button.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View view) {
                if (!"home".equals(LinkApp.scene())) return;
                if (target == null) LobbyHost.show(activity, dan);
                else activity.startActivity(new Intent(activity, target));
            }
        });
        row.addView(button, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }
}
