package com.adxlink;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Downloads and prepares the round before agreeing on the server start time. */
final class Auto {
    static final String ENTRY_REQUEST = "adxlink-auto-busy.txt";
    static final String GAME_READY = "adxlink-game-ready.txt";

    interface Stage {
        void onStage(String text);
    }

    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static final AtomicBoolean cancel = new AtomicBoolean(false);

    private Auto() {
    }

    static boolean busy() {
        return running.get();
    }

    static void cancel() {
        cancel.set(true);
    }

    static void runRound(final Context context, final String base, final String room,
                         final String token, final String folder, final String difficulty, final int index, final boolean dan,
                         final int mirror, final Stage stage, final Runnable onDone) {
        if (!running.compareAndSet(false, true)) return;
        cancel.set(false);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    doRun(context, base, room, token, folder, difficulty, index, dan, mirror, stage);
                } catch (Exception error) {
                    report(stage, "自动开局脚本出错：" + error.getClass().getSimpleName()
                            + (error.getMessage() == null ? "" : " " + error.getMessage()));
                } finally {
                    clear(context, "adxlink-launch.txt");
                    clear(context, "adxlink-start-at.txt");
                    clear(context, ENTRY_REQUEST);
                    running.set(false);
                    if (onDone != null) onDone.run();
                }
            }
        });
    }

    private static void doRun(Context context, String base, String room, String token,
                              String folder, String difficulty, int index, boolean dan, int mirror,
                              Stage stage) {
        String id = roundId(room, index);
        clear(context, "adxlink-step.txt");
        clear(context, "adxlink-start-at.txt");
        clear(context, "adxlink-start.txt");
        clear(context, "adxlink-round-score.txt");
        clear(context, GAME_READY);
        write(context, ENTRY_REQUEST, id);
        write(context, "adxlink-launch.txt", "round=" + id + "\nfolder=" + folder
                + "\ndifficulty=" + difficulty + "\ndan=" + dan + "\nmirror=" + mirror
                + "\nspeed=" + (dan ? context.getSharedPreferences("dan-options", 0).getInt("speed", 0) : 0)
                + "\nrequest=" + System.nanoTime() + "\n");

        report(stage, "正在准备 AstroDX 谱面…");
        long deadline = System.currentTimeMillis() + 75000;
        String lastStep = "";
        boolean selected = false;
        while (System.currentTimeMillis() < deadline && !cancel.get()) {
            String step = readStateFile(context, "adxlink-step.txt");
            if (!step.isEmpty() && !step.equals(lastStep)) {
                lastStep = step;
                report(stage, step);
            }
            if (step.startsWith("已选中") || step.startsWith("已开始")) {
                selected = true;
                break;
            }
            if (step.startsWith("失败")) {
                arm(base, room, token, false, step);
                return;
            }
            sleep(300);
        }
        if (cancel.get()) return;
        if (!selected) {
            report(stage, "自动选谱超时");
            arm(base, room, token, false, "自动选谱超时");
            return;
        }

        // ---- 3. 报告就位；所有人都就位服务端才给同一个 startAt ----
        final long clockOffset;
        try {
            clockOffset = measureClock(base);
        } catch (Exception error) {
            report(stage, "无法同步服务器时钟");
            arm(base, room, token, false, "无法同步服务器时钟");
            return;
        }
        if (cancel.get()) return;
        long startAt = arm(base, room, token, true, "");
        if (startAt < 0) {
            report(stage, "房间已关闭");
            return;
        }
        if (startAt == 0) {
            report(stage, "已就位，等其他人进曲库…");
            startAt = waitForStartAt(base, room, token);
            if (startAt < 0) {
                report(stage, "房间已关闭，取消这一首");
                return;
            }
        }
        if (startAt == 0) {
            report(stage, "等不到同时开始的时刻，先不开始");
            return;
        }
        if (cancel.get()) return;

        // ---- 4. 把统一时刻交给游戏进程，由原生层在那一刻按「开始」----
        long target = startAt - clockOffset;
        if (cancel.get()) return;
        write(context, "adxlink-start-at.txt", "targetBootMs=" + target + "\nround=" + id + "\n");
        long wait = target - SystemClock.elapsedRealtime();
        if (wait > 0) {
            report(stage, "就位，同步倒计时 " + String.format(java.util.Locale.US, "%.1f", wait / 1000.0) + " 秒…");
            sleep(wait);
        }
        long enterDeadline = target + 27000;
        while (!cancel.get() && SystemClock.elapsedRealtime() < enterDeadline) {
            if (id.equals(readStateFile(context, GAME_READY))) {
                String result = readStateFile(context, "adxlink-start.txt");
                report(stage, "已进入游戏，开始指令较目标时刻晚 " + between(result, "diff=", "\n") + " ms");
                return;
            }
            String step = readStateFile(context, "adxlink-step.txt");
            if (step.startsWith("失败")) {
                report(stage, step);
                return;
            }
            sleep(100);
        }
        if (!cancel.get()) report(stage, "等待进入游玩场景超时");
    }

    private static long measureClock(String base) throws Exception {
        long shortest = Long.MAX_VALUE;
        long offset = 0;
        for (int attempt = 0; attempt < 5 && !cancel.get(); attempt++) {
            try {
                long before = SystemClock.elapsedRealtime();
                long serverTime = Api.get(base + "/api/health").optLong("serverTime");
                long elapsed = SystemClock.elapsedRealtime() - before;
                if (serverTime > 0 && elapsed < shortest) {
                    shortest = elapsed;
                    offset = serverTime - before - elapsed / 2;
                }
            } catch (Exception error) {
                if (attempt == 4 && shortest == Long.MAX_VALUE) throw error;
            }
        }
        if (shortest == Long.MAX_VALUE && !cancel.get()) throw new java.io.IOException("无法同步服务器时钟");
        return offset;
    }

    /** 文件里 key=... 的值 */
    private static String between(String text, String head, String tail) {
        int start = text.indexOf(head);
        if (start < 0) return "?";
        start += head.length();
        int end = text.indexOf(tail, start);
        return end < 0 ? text.substring(start).trim() : text.substring(start, end).trim();
    }

    /** 上报「已就位」，返回服务端下发的 startAt（0=还在等其他人，-1=房间已关） */
    private static long arm(String base, String room, String token, boolean ok, String note) {
        try {
            JSONObject body = new JSONObject();
            body.put("code", room);
            body.put("token", token);
            body.put("ok", ok);
            body.put("note", note == null ? "" : note);
            JSONObject response = Api.post(base + "/api/room/armed", body);
            JSONObject state = response.optJSONObject("state");
            if (state == null) return 0;
            if (state.optBoolean("closed", false)) return -1;
            JSONObject round = state.optJSONObject("round");
            return round == null ? 0 : round.optLong("startAt", 0);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** 轮询到服务端定下同时开始的时刻；-1 表示房间已关（3/4 人房要等更久：别人也在重启游戏） */
    private static long waitForStartAt(String base, String room, String token) {
        for (int i = 0; i < 320 && !cancel.get(); i++) {
            try {
                JSONObject response = Api.get(base + "/api/room/state?code=" + room + "&token=" + token);
                JSONObject state = response.optJSONObject("state");
                if (state != null) {
                    if (state.optBoolean("closed", false)) return -1;
                    JSONObject round = state.optJSONObject("round");
                    if (round != null) {
                        long at = round.optLong("startAt", 0);
                        if (at > 0) return at;
                        if ("settled".equals(round.optString("status"))) return 0;
                    }
                }
            } catch (Exception ignored) {
                // 网络抖一下继续等
            }
            sleep(250);
        }
        return 0;
    }

    static String roundId(String room, int index) {
        return room + "." + index;
    }

    private static File root(Context context) {
        File external = context.getExternalFilesDir(null);
        return external != null ? external : context.getFilesDir();
    }

    static void write(Context context, String name, String text) {
        try {
            File target = new File(root(context), name);
            File temporary = new File(root(context), name + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(temporary)) {
                out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!temporary.renameTo(target)) throw new java.io.IOException("无法写入 " + name);
        } catch (Exception ignored) {
            // 通信/诊断文件，写不进去不影响别的
        }
    }

    private static void clear(Context context, String name) {
        //noinspection ResultOfMethodCallIgnored
        new File(root(context), name).delete();
    }

    static String readStateFile(Context context, String name) {
        File file = new File(root(context), name);
        if (!file.isFile() || file.length() > 4096) return "";
        try {
            byte[] data = new byte[(int) file.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            int read = in.read(data);
            in.close();
            return new String(data, 0, Math.max(read, 0), "UTF-8").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void report(Stage stage, String text) {
        android.util.Log.i("ADXLINK-AUTO", text);
        if (stage != null) stage.onStage(text);
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
