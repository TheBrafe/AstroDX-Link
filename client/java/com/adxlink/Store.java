package com.adxlink;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * 配置持久化：写在 files/adxlink.json。
 * 不用 SharedPreferences —— 联机页面跑在独立进程（:link），共享 prefs 在多进程下不可靠。
 */
final class Store {

    private final File file;

    final String server = Defaults.DEFAULT_SERVER;
    String name = "";
    String room = "";
    String token = "";
    String accountToken = "";
    String accountHandle = "";
    String accountName = "";
    int seat = -1;
    /* 主界面上那个「联机」入口，默认开着 —— 这是进大厅的主要通道 */
    boolean overlay = true;
    /* 用 il2cpp 直接在曲库里选中这一首（不翻列表、不搜字）。默认开 */
    boolean nativeHook = true;
    /* 建房模式：人数（2/3/4）、每人选几首、选歌顺序、出场顺序 */
    int players = 2;
    int picks = 1;
    String pickMode = "turn";       // turn = 轮流各选一首；block = 一人连选
    boolean shufflePlay = false;
    JSONObject randomFilter;

    Store(Context context) {
        this.file = new File(context.getFilesDir(), "adxlink.json");
        load();
    }

    void load() {
        try {
            if (file.exists()) {
                byte[] data = new byte[(int) file.length()];
                try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                    raf.readFully(data);
                }
                JSONObject json = new JSONObject(new String(data, StandardCharsets.UTF_8));
                name = json.optString("name", "");
                boolean sameServer = server.equals(Api.normalize(json.optString("server", "")));
                room = sameServer ? json.optString("room", "") : "";
                token = sameServer ? json.optString("token", "") : "";
                seat = sameServer ? json.optInt("seat", -1) : -1;
                accountToken = sameServer ? json.optString("accountToken", "") : "";
                accountHandle = sameServer ? json.optString("accountHandle", "") : "";
                accountName = sameServer ? json.optString("accountName", "") : "";
                overlay = json.optBoolean("overlay", true);
                // 老版本默认是「关」，升级上来等于把入口藏了 —— 一次性的迁移，直接打开
                if (!json.has("v")) overlay = true;
                nativeHook = json.optBoolean("nativeHook", true);
                players = clamp(json.optInt("players", 2), 2, 4);
                picks = clamp(json.optInt("picks", 1), 1, 3);
                pickMode = "block".equals(json.optString("pickMode")) ? "block" : "turn";
                shufflePlay = json.optBoolean("shufflePlay", false);
                randomFilter = json.optJSONObject("randomFilter");
            }
        } catch (Exception ignored) {
            // 配置坏了就当没有
        }
    }

    void save() {
        try {
            JSONObject json = new JSONObject();
            json.put("server", server);
            json.put("name", name);
            json.put("room", room);
            json.put("token", token);
            json.put("accountToken", accountToken);
            json.put("accountHandle", accountHandle);
            json.put("accountName", accountName);
            json.put("seat", seat);
            json.put("overlay", overlay);
            json.put("v", 4);
            json.put("nativeHook", nativeHook);
            json.put("players", players);
            json.put("picks", picks);
            json.put("pickMode", pickMode);
            json.put("shufflePlay", shufflePlay);
            json.put("randomFilter", randomFilter);
            File tmp = new File(file.getParentFile(), "adxlink.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(json.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (file.exists() && !file.delete()) {
                // 忽略，下面的重命名会再试一次
            }
            if (!tmp.renameTo(file)) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(json.toString().getBytes(StandardCharsets.UTF_8));
                }
                tmp.delete();
            }
        } catch (Exception ignored) {
            // 保存失败不影响对局
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.min(Math.max(value, min), max);
    }

    void clearRoom() {
        room = "";
        token = "";
        seat = -1;
        save();
    }
}
