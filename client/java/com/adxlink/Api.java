package com.adxlink;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 极简 HTTP 客户端（不引入任何第三方库） */
final class Api {
    static HttpURLConnection open(String address) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setInstanceFollowRedirects(false);
        return connection;
    }

    interface Progress { void onProgress(int done, int total); }

    static String normalize(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static JSONObject post(String url, JSONObject body) throws Exception {
        return post(url, body, "");
    }

    static JSONObject post(String url, JSONObject body, String token) throws Exception {
        return new JSONObject(postRaw(url, body == null ? new JSONObject() : body, token));
    }

    static String postRaw(String url, JSONObject body) throws Exception {
        return postRaw(url, body, "");
    }

    private static String postRaw(String url, JSONObject body, String token) throws Exception {
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        if ((!token.isEmpty() || url.contains("/api/social/"))
                && !url.startsWith("https://")) throw new java.io.IOException("账号服务需要加密连接");
        HttpURLConnection conn = open(url);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (!token.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
        String text = read(conn);
        int code = conn.getResponseCode();
        if (code >= 400) throw new ApiException(code, text);
        return text;
    }

    static JSONObject get(String url) throws Exception {
        HttpURLConnection conn = open(url);
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        String text = read(conn);
        int code = conn.getResponseCode();
        if (code >= 400) throw new ApiException(code, text);
        return new JSONObject(text);
    }

    /** 大文件下载（谱面包） */
    static byte[] download(String url, Progress progress) throws Exception {
        HttpURLConnection conn = open(url);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(60000);
        int code = conn.getResponseCode();
        if (code >= 400) throw new ApiException(code, "下载失败 HTTP " + code);
        int total = conn.getContentLength();
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(total > 0 ? total : 1 << 16);
            byte[] buf = new byte[1 << 16];
            int read;
            int done = 0;
            while ((read = in.read(buf)) > 0) {
                out.write(buf, 0, read);
                done += read;
                if (progress != null) progress.onProgress(done, total);
            }
            return out.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    private static String read(HttpURLConnection conn) throws Exception {
        InputStream in;
        try {
            in = conn.getInputStream();
        } catch (Exception e) {
            in = conn.getErrorStream();
            if (in == null) throw e;
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int read;
            while ((read = stream.read(buf)) > 0) out.write(buf, 0, read);
            return out.toString("UTF-8");
        }
    }

    static final class ApiException extends Exception {
        final int code;
        final String body;

        ApiException(int code, String body) {
            super("HTTP " + code + (body == null || body.isEmpty() ? "" : ": " + trim(body)));
            this.code = code;
            this.body = body;
        }

        /** 服务端返回的 {"error": "..."} 里的可读信息 */
        String reason() {
            try {
                JSONObject json = new JSONObject(body == null ? "{}" : body);
                return json.optString("error", null);
            } catch (Exception ignored) {
                return null;
            }
        }

        private static String trim(String s) {
            return s.length() > 160 ? s.substring(0, 160) + "…" : s;
        }
    }
}

