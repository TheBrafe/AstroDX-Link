package com.adxlink;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class ChartDifficulty {
    private final JSONObject metadata;

    ChartDifficulty(Context context) {
        JSONObject loaded;
        try (InputStream input = context.getAssets().open("adxlink/chart-metadata.json")) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int length; (length = input.read(buffer)) != -1;) data.write(buffer, 0, length);
            loaded = new JSONObject(data.toString("UTF-8"));
        } catch (IOException | org.json.JSONException ignored) {
            loaded = new JSONObject();
        }
        metadata = loaded;
    }

    boolean isUtage(JSONObject chart) {
        JSONObject details = metadataFor(chart);
        return (details != null && details.optBoolean("utage"))
                || chart.optString("source").toLowerCase(Locale.ROOT).contains("utage");
    }

    JSONObject metadataFor(JSONObject chart) {
        return metadataFor(chart.optString("id"));
    }

    JSONObject metadataFor(String chartId) {
        return metadata.optJSONObject(chartId);
    }

    static String normalizeLevel(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC).trim();
    }

    List<JSONObject> matchingDifficulties(JSONObject chart, String exact) {
        List<JSONObject> matches = new ArrayList<>();
        JSONArray difficulties = chart.optJSONArray("difficulties");
        JSONObject metadata = metadataFor(chart);
        if (metadata != null && metadata.has("utageSlot")) {
            String label = normalizeLevel(metadata.optString("utageSlot", "宴谱"));
            if (exact.isEmpty() || exact.equals(label)) {
                JSONObject special = new JSONObject();
                try {
                    special.put("name", "remaster");
                    special.put("label", "宴谱");
                    if (!"宴谱".equals(label)) special.put("level", label);
                    matches.add(special);
                } catch (org.json.JSONException ignored) {
                    // The entries above are fixed string keys and values.
                }
            }
            return matches;
        }
        if (difficulties == null) return matches;
        for (int i = 0; i < difficulties.length(); i++) {
            JSONObject diff = difficulties.optJSONObject(i);
            if (diff == null) continue;
            String level = normalizeLevel(diff.optString("level", ""));
            if (exact.isEmpty() || levelMatches(exact, level, metadata, diff.optString("name"))) matches.add(diff);
        }
        return matches;
    }

    private static boolean levelMatches(String exact, String level, JSONObject metadata, String name) {
        if (exact.equals(level)) return true;
        if (!exact.matches("[0-9]+\\.[0-9]+")) return false;
        double number = Double.parseDouble(exact);
        if (metadata != null && number == metadata.optDouble(name)) return true;
        return level.matches("[0-9]+\\.[0-9]+") && number == Double.parseDouble(level);
    }

    static double highestLevel(JSONObject chart) {
        JSONArray difficulties = chart.optJSONArray("difficulties");
        double highest = -1;
        if (difficulties == null) return highest;
        for (int i = 0; i < difficulties.length(); i++) {
            JSONObject difficulty = difficulties.optJSONObject(i);
            if (difficulty == null) continue;
            String level = java.text.Normalizer.normalize(difficulty.optString("level"),
                    java.text.Normalizer.Form.NFKC).trim();
            boolean plus = level.endsWith("+");
            String numeric = plus ? level.substring(0, level.length() - 1).trim() : level;
            if (!numeric.matches("[0-9]+(?:\\.[0-9]+)?")) continue;
            double value = Double.parseDouble(numeric) + (plus ? 0.5 : 0);
            if (Double.isFinite(value)) highest = Math.max(highest, value);
        }
        return highest;
    }

}
