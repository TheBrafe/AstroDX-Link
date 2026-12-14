package com.adxlink;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class B50Image {
    private static final int WIDTH = 1260;
    private static final int COLUMNS = 3;
    private static final int MARGIN = 44;
    private static final int GAP = 14;
    private static final int HEADER = 242;
    private static final int CARD_HEIGHT = 112;
    private static final int CARD_WIDTH = (WIDTH - MARGIN * 2 - GAP * (COLUMNS - 1)) / COLUMNS;
    private static final int TEXT = 0xFFF4F4FC;
    private static final int MUTED = 0xFFAFBDD5;
    private static final int MINT = 0xFF93E7CD;

    private B50Image() {}

    static File create(Context context, String player, JSONObject rating) throws IOException, InterruptedException {
        JSONArray charts = rating.optJSONArray("charts");
        int count = charts == null ? 0 : Math.min(50, charts.length());
        if (count == 0) throw new IOException("暂无可生成图片的 B50 战绩");

        Map<String, Bitmap> covers = loadCovers(charts, count);
        int rows = (count + COLUMNS - 1) / COLUMNS;
        int height = HEADER + rows * (CARD_HEIGHT + GAP) - GAP + MARGIN;
        Bitmap image = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(image);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setShader(new LinearGradient(0, 0, WIDTH, height, 0xFF192343, 0xFF0B1425, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, WIDTH, height, paint);
        paint.setShader(null);

        write(canvas, text, "ASTRODX / B50", MARGIN, 70, 23, MINT, true, 500);
        write(canvas, text, player, MARGIN, 135, 53, TEXT, true, 730);
        write(canvas, text, count + " / 50 张谱面", MARGIN, 180, 23, MUTED, false, 720);

        float ratingLeft = WIDTH - MARGIN - 328;
        box(canvas, paint, ratingLeft, 48, WIDTH - MARGIN, 178, 19, 0xFF283A59);
        write(canvas, text, "RATING", ratingLeft + 25, 86, 20, MINT, true, 270);
        write(canvas, text, String.format(Locale.ROOT, "%,d", rating.optInt("total")), ratingLeft + 25,
                145, 53, TEXT, true, 269);
        paint.setColor(0xFF3B4B69);
        canvas.drawRect(MARGIN, 210, WIDTH - MARGIN, 212, paint);

        for (int index = 0; index < count; index++) {
            JSONObject chart = charts.optJSONObject(index);
            if (chart == null) continue;
            int left = MARGIN + (index % COLUMNS) * (CARD_WIDTH + GAP);
            int top = HEADER + (index / COLUMNS) * (CARD_HEIGHT + GAP);
            drawChart(canvas, paint, text, chart, covers.get(chart.optString("chart_id")), index + 1, left, top);
        }

        File dir = new File(context.getCacheDir(), "b50-images");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建图片目录");
        File[] previous = dir.listFiles();
        if (previous != null) for (File file : previous) {
            if (file.getName().endsWith(".png") && System.currentTimeMillis() - file.lastModified() > 24 * 60 * 60 * 1000L) {
                file.delete();
            }
        }
        File file = File.createTempFile("AstroDX-B50-", ".png", dir);
        boolean saved = false;
        try (FileOutputStream output = new FileOutputStream(file)) {
            saved = image.compress(Bitmap.CompressFormat.PNG, 100, output);
            if (!saved) throw new IOException("无法生成 PNG 图片");
            return file;
        } finally {
            image.recycle();
            if (!saved) file.delete();
        }
    }

    private static Map<String, Bitmap> loadCovers(JSONArray charts, int count) throws InterruptedException {
        final Map<String, Bitmap> covers = new HashMap<>();
        LinkedHashSet<String> requests = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            JSONObject chart = charts.optJSONObject(i);
            if (chart == null) continue;
            String id = chart.optString("chart_id");
            if (id.matches("[a-z0-9]{12}")) requests.add(id);
        }
        final CountDownLatch latch = new CountDownLatch(requests.size());
        for (String id : requests) {
            CoverLoader.load(id, new CoverLoader.Callback() {
                @Override public void onCover(String chartId, Bitmap bitmap) {
                    if (bitmap != null) synchronized (covers) { covers.put(chartId, bitmap); }
                    latch.countDown();
                }
            });
        }
        latch.await(12, TimeUnit.SECONDS);
        synchronized (covers) { return new HashMap<>(covers); }
    }

    private static void drawChart(Canvas canvas, Paint paint, TextPaint text, JSONObject chart, Bitmap cover,
                                  int rank, int left, int top) {
        String difficulty = chart.optString("difficulty");
        int accent = difficultyColor(difficulty);
        box(canvas, paint, left, top, left + CARD_WIDTH, top + CARD_HEIGHT, 15, 0xFF1E2C46);
        box(canvas, paint, left + 8, top + 12, left + 12, top + CARD_HEIGHT - 12, 2, accent);
        RectF frame = new RectF(left + 21, top + 16, left + 101, top + 96);
        if (cover == null) {
            box(canvas, paint, frame.left, frame.top, frame.right, frame.bottom, 9, 0xFF344660);
            write(canvas, text, String.format(Locale.ROOT, "%02d", rank), left + 45, top + 64, 24, MUTED, true, 44);
        } else {
            int size = Math.min(cover.getWidth(), cover.getHeight());
            int x = (cover.getWidth() - size) / 2;
            int y = (cover.getHeight() - size) / 2;
            canvas.drawBitmap(cover, new Rect(x, y, x + size, y + size), frame, paint);
            box(canvas, paint, frame.left, frame.top, frame.left + 35, frame.top + 25, 3, 0xDD15213B);
            write(canvas, text, String.format(Locale.ROOT, "%02d", rank), frame.left + 6, frame.top + 18, 16, TEXT, true, 26);
        }
        int titleLeft = left + 113;
        write(canvas, text, chart.optString("title"), titleLeft, top + 36, 23, TEXT, true, CARD_WIDTH - 127);
        String level = String.format(Locale.ROOT, "%.1f", chart.optDouble("constant"));
        write(canvas, text, difficultyLabel(difficulty) + "  " + level, titleLeft, top + 63, 18, accent, true, CARD_WIDTH - 128);
        String score = String.format(Locale.ROOT, "%.4f%%", chart.optDouble("achievement"));
        write(canvas, text, score, titleLeft, top + 94, 21, TEXT, true, 126);
        String points = "+" + chart.optInt("rating");
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextSize(21);
        write(canvas, text, points, left + CARD_WIDTH - 16 - text.measureText(points), top + 94, 21, MINT, true, 80);
    }

    private static String difficultyLabel(String difficulty) {
        switch (difficulty) {
            case "basic": return "Basic";
            case "advanced": return "Advanced";
            case "expert": return "Expert";
            case "master": return "Master";
            case "remaster": return "Re:Master";
            default: return difficulty;
        }
    }

    private static int difficultyColor(String difficulty) {
        switch (difficulty) {
            case "basic": return 0xFF8DE4B3;
            case "advanced": return 0xFFFFD184;
            case "expert": return 0xFFFF9BA6;
            case "master": return 0xFFCBB0FF;
            case "remaster": return 0xFFEAD9FA;
            default: return Color.LTGRAY;
        }
    }

    private static void write(Canvas canvas, TextPaint text, String value, float x, float y, int size, int color,
                              boolean bold, float width) {
        text.setTextSize(size);
        text.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        text.setColor(color);
        canvas.drawText(TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString(), x, y, text);
    }

    private static void box(Canvas canvas, Paint paint, float left, float top, float right, float bottom,
                            int radius, int color) {
        paint.setColor(color);
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint);
    }
}
