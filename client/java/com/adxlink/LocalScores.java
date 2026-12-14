package com.adxlink;


import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;


/** Reads the game's existing best scores and exports only values used for matching or rating. */
final class LocalScores {
    private static final int CACHE_LIMIT = 32 * 1024 * 1024;
    private static final String[] DIFFICULTIES = {"basic", "advanced", "expert", "master", "remaster"};

    private LocalScores() {}

    static void backUpIncompatibleCache(File directory) {
        File cache = new File(directory, "cache");
        File backup = new File(directory, "cache.before-link6");
        if (!cache.isFile() || backup.exists() || cache.length() > CACHE_LIMIT) return;
        try (InputStream input = new FileInputStream(cache)) {
            byte[] bytes = readBytes(input, CACHE_LIMIT);
            String text = normalize(new String(bytes, StandardCharsets.UTF_8));
            if (!text.isEmpty() && text.matches("[A-Za-z0-9+/=\\s]+")) return;
            if (decode(bytes).optJSONObject("level_metadata") != null && cache.renameTo(backup)) {
                android.util.Log.i("ADXLINK", "已备份旧版曲库缓存，游戏将重新索引谱面");
            }
        } catch (Exception error) {
            android.util.Log.w("ADXLINK", "读取旧版曲库缓存失败", error);
        }
    }

    static JSONArray read(Charts charts) throws Exception {
        File cache = charts.cacheFile();
        JSONArray records = new JSONArray();
        if (cache.isFile()) appendRecords(charts, cache, records);
        File backup = new File(charts.filesDir(), "cache.before-link6");
        if (backup.isFile()) appendRecords(charts, backup, records);
        return records;
    }

    private static void appendRecords(Charts charts, File cache, JSONArray records) throws Exception {
        if (cache.length() > CACHE_LIMIT) throw new IOException("成绩缓存过大");
        byte[] bytes;
        try (InputStream input = new FileInputStream(cache)) {
            bytes = readBytes(input, CACHE_LIMIT);
        }
        JSONObject root = decode(bytes);
        JSONObject levels = root.optJSONObject("level_metadata");
        if (levels == null) throw new IOException("无法读取这版 AstroDX 的成绩缓存");

        for (Iterator<String> folders = levels.keys(); folders.hasNext();) {
            String folder = folders.next();
            JSONObject level = levels.optJSONObject(folder);
            JSONArray difficulties = level == null ? null : level.optJSONArray("difficulties");
            if (difficulties == null) continue;
            int base = 2;
            for (int i = 0; i < difficulties.length(); i++) {
                JSONObject difficulty = difficulties.optJSONObject(i);
                if (difficulty != null && difficulty.optInt("id") == 1) base = 1;
            }
            String contentHash = null;
            for (int i = 0; i < difficulties.length(); i++) {
                JSONObject difficulty = difficulties.optJSONObject(i);
                JSONObject stats = difficulty == null ? null : difficulty.optJSONObject("stats");
                if (stats == null) continue;
                double achievement = percent(stats.optDouble("achievementRate", stats.optDouble("achievement", 0)));
                int index = difficulty.optInt("id", -1) - base;
                if (achievement <= 0 || index < 0 || index >= DIFFICULTIES.length) continue;
                if (contentHash == null) contentHash = chartHash(charts.levelsDir(), folder);
                JSONObject record = new JSONObject();
                record.put("title", level.optString("title"));
                record.put("artist", level.optString("artist"));
                record.put("level", difficulty.optString("value"));
                record.put("difficulty", DIFFICULTIES[index]);
                record.put("achievement", achievement);
                record.put("dxScore", Math.max(0, stats.optInt("dxScore")));
                if (!contentHash.isEmpty()) record.put("contentHash", contentHash);
                records.put(record);
            }
        }
    }

    private static double percent(double achievement) {
        if (!Double.isFinite(achievement) || achievement <= 0) return 0;
        if (achievement > 1000) achievement /= 10000;
        else if (achievement <= 1.01) achievement *= 100;
        return Math.round(Math.min(101, achievement) * 10000) / 10000.0;
    }

    private static String chartHash(File levels, String folder) {
        if (folder.isEmpty() || folder.contains("/") || folder.contains("\\") || folder.equals(".") || folder.equals("..")) return "";
        try {
            File path = new File(new File(levels, folder), "maidata.txt");
            if (!path.isFile() || path.length() > 2 * 1024 * 1024) return "";
            try (InputStream input = new FileInputStream(path)) {
                String text = new String(readBytes(input, 2 * 1024 * 1024), StandardCharsets.UTF_8);
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalize(text).getBytes(StandardCharsets.UTF_8));
                char[] hex = "0123456789abcdef".toCharArray();
                StringBuilder hash = new StringBuilder(digest.length * 2);
                for (byte value : digest) hash.append(hex[(value & 255) >>> 4]).append(hex[value & 15]);
                return hash.toString();
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JSONObject decode(byte[] bytes) throws Exception {
        String text = normalize(new String(bytes, StandardCharsets.UTF_8));
        if (text.startsWith("{")) return new JSONObject(text);
        if (bytes.length >= 2 && (bytes[0] & 255) == 31 && (bytes[1] & 255) == 139) {
            try (InputStream input = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                return new JSONObject(normalize(new String(readBytes(input, CACHE_LIMIT), StandardCharsets.UTF_8)));
            }
        }
        for (boolean raw : new boolean[] {true, false}) {
            Inflater inflater = new Inflater(raw);
            try (InputStream input = new InflaterInputStream(new ByteArrayInputStream(bytes), inflater)) {
                return new JSONObject(normalize(new String(readBytes(input, CACHE_LIMIT), StandardCharsets.UTF_8)));
            } catch (IOException | org.json.JSONException ignored) {
                // Try the other zlib framing.
            } finally {
                inflater.end();
            }
        }
        throw new IOException("无法读取这版 AstroDX 的成绩缓存");
    }

    private static String normalize(String text) {
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        return text.replace("\r\n", "\n").replace('\r', '\n').trim();
    }

    private static byte[] readBytes(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int length; (length = input.read(buffer)) != -1;) {
            if (output.size() + length > limit) throw new IOException("成绩缓存过大");
            output.write(buffer, 0, length);
        }
        return output.toByteArray();
    }
}
