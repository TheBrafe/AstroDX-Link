package com.adxlink;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class SocialPanel {
    private interface Reply { void accept(JSONObject response); }

    private final LinkActivity activity;
    private final Store store;
    private final LinearLayout panel;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private JSONObject snapshot = new JSONObject();
    private String snapshotText = "";
    private boolean refreshing;
    private boolean destroyed;

    SocialPanel(LinkActivity activity, Store store) {
        this.activity = activity;
        this.store = store;
        panel = UiKit.card(activity);
        render();
    }

    View view() { return panel; }

    void resume() {
        ui.removeCallbacks(poll);
        poll.run();
    }

    void pause() { ui.removeCallbacks(poll); }

    void destroy() {
        destroyed = true;
        pause();
        network.shutdownNow();
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            refresh();
            ui.postDelayed(this, 10000);
        }
    };

    private static JSONObject fields(Object... entries) {
        JSONObject body = new JSONObject();
        try {
            for (int i = 0; i < entries.length; i += 2) body.put((String) entries[i], entries[i + 1]);
        } catch (org.json.JSONException error) {
            throw new IllegalArgumentException(error);
        }
        return body;
    }

    private void send(final String path, final JSONObject body, final Reply reply, final boolean quiet) {
        if (destroyed) return;
        final String token = store.accountToken;
        network.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject result = Api.post(store.server + "/api/social/" + path, body, token);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (destroyed || !token.equals(store.accountToken)) return;
                            if (quiet) refreshing = false;
                            reply.accept(result);
                        }
                    });
                } catch (final Exception error) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (destroyed || !token.equals(store.accountToken)) return;
                            if (quiet) refreshing = false;
                            Api.ApiException api = error instanceof Api.ApiException ? (Api.ApiException) error : null;
                            if (api != null && api.code == 401 && !token.isEmpty() && store.room.isEmpty()) clearAccount();
                            if (!quiet) notice(api != null && api.reason() != null ? api.reason() : "连接失败，请重试");
                        }
                    });
                }
            }
        });
    }

    private void notice(String text) {
        if (!activity.isFinishing() && !destroyed) {
            android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void refresh() {
        if (store.accountToken.isEmpty() || refreshing || destroyed) return;
        refreshing = true;
        send("status", new JSONObject(), new Reply() {
            @Override public void accept(JSONObject result) {
                String current = result.toString();
                if (current.equals(snapshotText)) return;
                snapshot = result;
                snapshotText = current;
                render();
            }
        }, true);
    }

    private void render() {
        panel.removeAllViews();
        panel.addView(UiKit.text(activity, "好友", 18, UiKit.TEXT, true));
        UiKit.gap(activity, panel, 8);
        if (store.accountToken.isEmpty()) {
            button("登录", new Runnable() { @Override public void run() { credentials(false); } });
            button("注册", new Runnable() { @Override public void run() { credentials(true); } });
            return;
        }
        JSONObject user = snapshot.optJSONObject("user");
        int rating = user == null ? 0 : user.optInt("rating");
        panel.addView(UiKit.text(activity, store.accountName + " · Rating " + rating, 15, UiKit.TEXT, true));
        panel.addView(UiKit.label(activity, "@" + store.accountHandle));
        button("我的战绩", new Runnable() {
            @Override public void run() { showHistory(store.accountHandle, store.accountName, "", 0, false); }
        });
        JSONArray invites = snapshot.optJSONArray("invites");
        if (invites != null) for (int i = 0; i < invites.length(); i++) {
            final JSONObject item = invites.optJSONObject(i);
            if (item != null) button(item.optString("name") + " 邀请你", new Runnable() {
                @Override public void run() { respondToInvite(item); }
            });
        }
        JSONArray requests = snapshot.optJSONArray("requests");
        if (requests != null) for (int i = 0; i < requests.length(); i++) {
            final JSONObject item = requests.optJSONObject(i);
            if (item != null) button(item.optString("name") + " 的好友申请", new Runnable() {
                @Override public void run() { respondToFriend(item); }
            });
        }
        JSONArray friends = snapshot.optJSONArray("friends");
        if (friends != null) for (int i = 0; i < friends.length(); i++) {
            final JSONObject item = friends.optJSONObject(i);
            if (item == null) continue;
            final String name = item.optString("name");
            boolean online = item.optBoolean("online");
            android.widget.TextView line = UiKit.text(activity,
                    name + " · " + (online ? "在线" : "离线") + " · Rating " + item.optInt("rating"),
                    14, online ? UiKit.TEXT : UiKit.TEXT_DIM, false);
            line.setMinHeight(UiKit.dp(activity, 40));
            line.setGravity(android.view.Gravity.CENTER_VERTICAL);
            line.setFocusable(true);
            line.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { showHistory(item.optString("handle"), name, "", 0, false); }
            });
            panel.addView(line);
        }
        UiKit.divider(activity, panel);
        button("添加好友", new Runnable() {
            @Override public void run() {
                final EditText input = UiKit.input(activity, "好友账号");
                new AlertDialog.Builder(activity).setTitle("添加好友").setView(dialogBody(input))
                        .setNegativeButton("取消", null).setPositiveButton("发送", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, int which) { requestFriend(input.getText().toString()); }
                        }).show();
            }
        });
        button("退出登录", new Runnable() {
            @Override public void run() {
                if (!store.room.isEmpty()) { notice("离开房间后可以退出登录"); return; }
                send("logout", new JSONObject(), new Reply() {
                    @Override public void accept(JSONObject result) { clearAccount(); }
                }, false);
            }
        });
    }

    private void clearAccount() {
        store.accountToken = "";
        store.accountHandle = "";
        store.accountName = "";
        store.save();
        refreshing = false;
        snapshot = new JSONObject();
        snapshotText = "";
        render();
        activity.accountUpdated();
    }

    private void button(String title, final Runnable action) {
        Button button = UiKit.ghost(activity, title);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = UiKit.dp(activity, 5);
        panel.addView(button, params);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { action.run(); }
        });
    }

    private LinearLayout dialogBody(View... children) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(activity, 18);
        box.setPadding(pad, pad, pad, pad);
        for (View child : children) box.addView(child);
        return box;
    }

    private void credentials(final boolean register) {
        if (!store.room.isEmpty()) { notice("离开房间后可以登录"); return; }
        final EditText handle = UiKit.input(activity, "账号");
        final EditText password = UiKit.input(activity, "密码（至少 8 位）");
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText name = UiKit.input(activity, "昵称");
        LinearLayout box = dialogBody(handle, password);
        if (register) box.addView(name);
        final AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(register ? "注册" : "登录")
                .setView(box).setNegativeButton("取消", null).setPositiveButton(register ? "注册" : "登录", null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                view.setEnabled(false);
                ui.postDelayed(new Runnable() { @Override public void run() { view.setEnabled(true); } }, 1700);
                send(register ? "register" : "login", fields("handle", handle.getText().toString(),
                        "password", password.getText().toString(), "name", name.getText().toString()), new Reply() {
                    @Override public void accept(JSONObject result) {
                        store.accountToken = result.optString("token");
                        store.accountHandle = result.optString("handle");
                        store.accountName = result.optString("name");
                        store.save();
                        dialog.dismiss();
                        snapshot = fields("user", result);
                        render();
                        activity.accountUpdated();
                        refresh();
                    }
                }, false);
            }
        });
    }

    void requestFriend(String raw) {
        String target = raw.trim().toLowerCase(Locale.ROOT);
        send("friend/request", fields("target", target), new Reply() {
            @Override public void accept(JSONObject result) { notice("已发送好友申请"); refresh(); }
        }, false);
    }

    private void respondToFriend(final JSONObject item) {
        new AlertDialog.Builder(activity).setTitle(item.optString("name") + " 请求加你为好友")
                .setNegativeButton("拒绝", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { replyToFriend(item, false); }
                }).setPositiveButton("同意", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { replyToFriend(item, true); }
                }).show();
    }

    private void replyToFriend(JSONObject item, boolean accept) {
        send("friend/reply", fields("target", item.optString("handle"), "accept", accept), new Reply() {
            @Override public void accept(JSONObject result) { refresh(); }
        }, false);
    }

    void inviteFriend() {
        JSONArray friends = snapshot.optJSONArray("friends");
        final List<JSONObject> online = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (friends != null) for (int i = 0; i < friends.length(); i++) {
            JSONObject item = friends.optJSONObject(i);
            if (item != null && item.optBoolean("online")) { online.add(item); names.add(item.optString("name")); }
        }
        if (online.isEmpty()) { notice("暂无在线好友"); return; }
        new AlertDialog.Builder(activity).setTitle("邀请好友").setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface dialog, int which) {
                send("invite", fields("code", store.room, "roomToken", store.token, "target", online.get(which).optString("handle")), new Reply() {
                    @Override public void accept(JSONObject result) { notice("邀请已发送"); }
                }, false);
            }
        }).setNegativeButton("取消", null).show();
    }

    private void respondToInvite(final JSONObject item) {
        new AlertDialog.Builder(activity).setTitle(item.optString("name") + " 邀请你加入房间")
                .setNegativeButton("忽略", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { replyToInvite(item, false); }
                }).setPositiveButton("加入", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { replyToInvite(item, true); }
                }).show();
    }

    private void replyToInvite(JSONObject item, final boolean accept) {
        if (accept && !store.room.isEmpty()) { notice("请先离开当前房间"); return; }
        send("invite/reply", fields("code", item.optString("code"), "accept", accept), new Reply() {
            @Override public void accept(JSONObject result) {
                if (accept) activity.acceptInvitedRoom(result);
                refresh();
            }
        }, false);
    }

    private void showHistory(final String handle, final String name, final String keyword, final int offset, final boolean best) {
        send("history", fields("target", handle, "keyword", keyword, "offset", offset), new Reply() {
            @Override public void accept(JSONObject result) {
                JSONObject rating = result.optJSONObject("rating");
                if (rating == null) return;
                final EditText search = UiKit.input(activity, "搜索曲名");
                search.setText(keyword);
                LinearLayout rows = new LinearLayout(activity);
                rows.setOrientation(LinearLayout.VERTICAL);
                JSONArray items = best ? rating.optJSONArray("charts") : result.optJSONArray("history");
                if (items == null || items.length() == 0) rows.addView(UiKit.label(activity, "暂无战绩"));
                if (items != null) for (int i = 0; i < items.length(); i++) {
                    JSONObject row = items.optJSONObject(i);
                    if (row == null) continue;
                    rows.addView(UiKit.text(activity, row.optString("title"), 15, UiKit.TEXT, true));
                    String details = row.optString("difficulty") + " · "
                            + String.format(Locale.ROOT, "%.4f%%", row.optDouble("achievement"))
                            + " · DX " + row.optInt("dx_score");
                    if (best) details += " · Rating " + row.optInt("rating");
                    else {
                        java.text.DateFormat date = android.text.format.DateFormat.getDateFormat(activity);
                        int place = row.optInt("place");
                        details += (place > 0 ? " · 第 " + place + " 名" : " · 本地成绩")
                                + " · " + date.format(new java.util.Date(row.optLong("played_at")));
                    }
                    rows.addView(UiKit.label(activity, details));
                    UiKit.gap(activity, rows, 8);
                }
                ScrollView scroll = new ScrollView(activity);
                scroll.addView(rows);
                scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, UiKit.dp(activity, 135)));
                LinearLayout content = best ? dialogBody(scroll) : dialogBody(search, scroll);
                AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle(name + " · Rating " + rating.optInt("total"))
                        .setView(content).setNegativeButton("关闭", null);
                if (best) {
                    builder.setNeutralButton("历史战绩", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) { showHistory(handle, name, "", 0, false); }
                    });
                    if (items != null && items.length() > 0) {
                        builder.setPositiveButton("生成图片", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, int which) { activity.exportB50(name, rating); }
                        });
                    }
                }
                else {
                    builder.setNeutralButton("B50", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) { showHistory(handle, name, "", 0, true); }
                    });
                    builder.setPositiveButton("搜索", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) {
                            showHistory(handle, name, search.getText().toString(), 0, false);
                        }
                    });
                    int next = result.optInt("next", -1);
                    if (next >= 0) {
                        Button more = UiKit.ghost(activity, "更早战绩");
                        rows.addView(more);
                        final AlertDialog dialog = builder.create();
                        more.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View view) { dialog.dismiss(); showHistory(handle, name, keyword, next, false); }
                        });
                        dialog.show();
                        return;
                    }
                }
                builder.show();
            }
        }, false);
    }
}
