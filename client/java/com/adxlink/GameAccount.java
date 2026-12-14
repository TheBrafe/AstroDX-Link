package com.adxlink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class GameAccount {
    private static final long REFRESH_MS = 10_000;
    private static final int BATCH_SIZE = 500;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService NETWORK = Executors.newSingleThreadExecutor();
    private static long nextRefresh;
    private static boolean refreshing;
    private static boolean uploading;

    private GameAccount() {}

    static void refresh(final Activity activity) {
        if (refreshing || SystemClock.elapsedRealtime() < nextRefresh) return;
        nextRefresh = SystemClock.elapsedRealtime() + REFRESH_MS;
        final Store store = new Store(activity);
        if (store.accountToken.isEmpty()) {
            GameEntry.setPresence("账号未登录", null, false);
            return;
        }
        refreshing = true;
        NETWORK.execute(new Runnable() {
            @Override public void run() {
                JSONObject response = null;
                String status = store.accountName + " · 离线";
                try {
                    response = Api.post(store.server + "/api/social/status", new JSONObject(), store.accountToken);
                    status = store.accountName + " · 在线";
                } catch (Exception error) {
                    if (error instanceof Api.ApiException && ((Api.ApiException) error).code == 401) {
                        status = "账号登录已过期";
                    }
                }
                final JSONObject result = response;
                final String label = status;
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        refreshing = false;
                        if (!"home".equals(LinkApp.scene()) || !LinkApp.gameResumed()) return;
                        if (!store.accountToken.equals(new Store(activity).accountToken)) {
                            nextRefresh = 0;
                            return;
                        }
                        GameEntry.setPresence(label, result == null ? null : result.optJSONArray("friends"), result != null);
                    }
                });
            }
        });
    }

    static void resetPresence() {
        nextRefresh = 0;
    }

    static void requestUpload(final Activity activity) {
        if (uploading) return;
        final Store store = new Store(activity);
        if (store.accountToken.isEmpty()) {
            new AlertDialog.Builder(activity).setMessage("请在联机大厅登录后上传成绩。")
                    .setPositiveButton("知道了", null).show();
            return;
        }
        new AlertDialog.Builder(activity).setTitle("上传本地成绩")
                .setMessage("将这台设备的最佳成绩同步到账户，重新计算 B50。")
                .setNegativeButton("取消", null)
                .setPositiveButton("上传", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { upload(activity, store); }
                }).show();
    }

    private static void upload(final Activity activity, final Store store) {
        if (uploading) return;
        uploading = true;
        GameEntry.setUploading(true);
        NETWORK.execute(new Runnable() {
            @Override public void run() {
                String message;
                int matched = 0;
                int skipped = 0;
                int rating = 0;
                try {
                    JSONArray records = LocalScores.read(new Charts(activity.getApplicationContext()));
                    for (int offset = 0; offset < records.length(); offset += BATCH_SIZE) {
                        JSONArray batch = new JSONArray();
                        int end = Math.min(offset + BATCH_SIZE, records.length());
                        for (int index = offset; index < end; index++) batch.put(records.get(index));
                        JSONObject response = Api.post(store.server + "/api/social/import-scores",
                                new JSONObject().put("records", batch), store.accountToken);
                        matched += response.getInt("matched");
                        skipped += response.getInt("skipped");
                        rating = response.getInt("rating");
                    }
                    message = records.length() == 0 ? "本机还没有可上传的成绩。"
                            : "已匹配 " + matched + " 条成绩\n未匹配 " + skipped + " 条\nB50 Rating " + rating;
                } catch (Exception error) {
                    if (error instanceof Api.ApiException && ((Api.ApiException) error).code == 401) {
                        message = "账号登录已过期，请在联机大厅重新登录。";
                    } else if (matched > 0) {
                        message = "已同步部分成绩，请重试以完成上传。";
                    } else {
                        message = "暂时无法上传成绩，请重试。";
                    }
                    android.util.Log.w("ADXLINK", "Local score upload failed", error);
                }
                final String result = message;
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        uploading = false;
                        GameEntry.setUploading(false);
                        if (!activity.isFinishing() && !activity.isDestroyed() && LinkApp.gameResumed()
                                && "library".equals(LinkApp.scene())) {
                            new AlertDialog.Builder(activity).setTitle("本地成绩").setMessage(result)
                                    .setPositiveButton("确定", null).show();
                        }
                    }
                });
            }
        });
    }
}
