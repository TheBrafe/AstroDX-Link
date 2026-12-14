package com.adxlink;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;

final class DxArt {
    static final String[] PARTNERS = {"UI_Chara_000101", "UI_Chara_000304", "UI_Chara_000392"};
    static final String[] PARTNER_LABELS = {"蓝环搭档", "红衣搭档", "绿环搭档"};
    private static final double[] THRESHOLDS = {100.5, 100, 99.5, 99, 98, 97, 94, 90, 80, 75, 70, 60, 50};
    private static final String[] GRADES = {"SSSp", "SSS", "SSp", "SS", "Sp", "S", "AAA", "AA", "A", "BBB", "BB", "B", "C", "D"};
    private static final LruCache<String, Bitmap> cache = new LruCache<>(32);

    static ImageView image(Context context, String name, String description, int width, int height) {
        ImageView view = new ImageView(context);
        view.setImageBitmap(bitmap(context, name));
        view.setContentDescription(description);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(context, width), UiKit.dp(context, height)));
        return view;
    }

    static Bitmap bitmap(Context context, String name) {
        Bitmap bitmap = cache.get(name);
        if (bitmap == null) {
            try (InputStream stream = context.getAssets().open("adxlink/dx/" + name + ".png")) {
                bitmap = BitmapFactory.decodeStream(stream);
                if (bitmap != null) cache.put(name, bitmap);
            } catch (IOException e) {
                android.util.Log.w("ADXLINK", "无法读取贴图 " + name, e);
            }
        }
        return bitmap;
    }

    static LinearLayout row(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    static int partner(Context c) {
        int id = c.getSharedPreferences("dx-appearance", Context.MODE_PRIVATE).getInt("partner", 0);
        return id >= 0 && id < PARTNERS.length ? id : 0;
    }

    static void selectPartner(Context c, Runnable refresh) {
        LinearLayout choices = row(c);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(c).setTitle("选择搭档")
                .setView(choices).setNegativeButton("返回", null).create();
        for (int i = 0; i < PARTNERS.length; i++) {
            final int choice = i;
            boolean selected = i == partner(c);
            LinearLayout tile = new LinearLayout(c);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.addView(image(c, PARTNERS[i], null, 76, 72));
            tile.setSelected(selected);
            tile.setContentDescription(PARTNER_LABELS[i]);
            tile.setBackground(UiKit.rounded(selected ? 0xFFD5EEFF : UiKit.CARD, UiKit.dp(c, 10)));
            tile.setFocusable(true);
            tile.setOnClickListener(v -> {
                c.getSharedPreferences("dx-appearance", Context.MODE_PRIVATE).edit().putInt("partner", choice).apply();
                dialog.dismiss();
                refresh.run();
            });
            choices.addView(tile, new LinearLayout.LayoutParams(0, -2, 1));
        }
        dialog.show();
    }

    static LinearLayout course(Context c, int current, int played, String[] revealed, Runnable refresh) {
        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        LinearLayout header = row(c);
        header.addView(image(c, "UI_DNM_Selector_Text_03", "随机段位认定", 98, 44));
        header.addView(new android.view.View(c), new LinearLayout.LayoutParams(0, 1, 1));
        int id = partner(c);
        LinearLayout picker = row(c);
        picker.addView(image(c, PARTNERS[id], null, 40, 40));
        picker.addView(UiKit.text(c, "选择搭档", 14, UiKit.ACCENT, true));
        picker.setContentDescription("选择搭档，当前" + PARTNER_LABELS[id]);
        picker.setFocusable(true);
        picker.setOnClickListener(v -> selectPartner(c, refresh));
        header.addView(picker);
        panel.addView(header);
        LinearLayout slots = row(c);
        slots.setGravity(Gravity.CENTER);
        slots.addView(image(c, "UI_DNM_Separator_Random_Left", null, 30, 36));
        for (int i = 1; i <= 4; i++) {
            LinearLayout slot = new LinearLayout(c);
            slot.setOrientation(LinearLayout.VERTICAL);
            slot.setGravity(Gravity.CENTER);
            slot.setBackground(UiKit.rounded(i == current ? 0xFFBCE8FF : 0xFFEAF3FA, UiKit.dp(c, 8)));
            String title = revealed == null ? "" : revealed[i - 1];
            if (title == null || title.isEmpty()) {
                slot.addView(image(c, "UI_MSS_MBase_RANDOM_Mini", null, 32, 40));
            } else {
                slot.addView(SongCard.cover(c, SongCard.find(c, "", title), title, 40));
                TextView caption = UiKit.text(c, title, 10, UiKit.TEXT, false);
                caption.setGravity(Gravity.CENTER);
                caption.setSingleLine(true);
                caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
                slot.addView(caption);
            }
            LinearLayout number = row(c);
            number.setGravity(Gravity.CENTER);
            number.addView(image(c, "UI_RSL_Text_TRACK", "Track", 33, 14));
            number.addView(UiKit.text(c, " " + i + (i <= played ? " ✓" : ""), 13, UiKit.TEXT, true));
            slot.addView(number);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.setMargins(2, 0, 2, 0);
            slots.addView(slot, lp);
        }
        slots.addView(image(c, "UI_DNM_Separator_Random_Right", null, 30, 36));
        panel.addView(slots);
        return panel;
    }

    static LinearLayout track(Context c, int index, int total, int partner) {
        LinearLayout row = row(c);
        row.setBackground(UiKit.rounded(0xEB193B63, UiKit.dp(c, 12)));
        int pad = UiKit.dp(c, 5);
        row.setPadding(pad, 0, pad, 0);
        row.addView(image(c, PARTNERS[partner], PARTNER_LABELS[partner], 32, 32));
        row.addView(image(c, "UI_RSL_Text_TRACK", "Track", 60, 22));
        row.addView(UiKit.text(c, " " + index + " / " + total, 15, 0xFFFFFFFF, true));
        return row;
    }

    static LinearLayout score(Context c, double achievement, int dx, String percent) {
        int i = 0;
        while (i < THRESHOLDS.length && achievement < THRESHOLDS[i]) i++;
        String grade = GRADES[i];
        LinearLayout row = row(c);
        row.addView(image(c, "UI_GAM_Rank_" + grade, grade.replace("p", "+"), 56, 26));
        row.addView(image(c, "UI_RSL_Text_Achievement", "达成率", 76, 20));
        row.addView(UiKit.text(c, " " + percent + "  ", 14, UiKit.TEXT, true));
        row.addView(image(c, "UI_RSL_Text_DXScore", "DX 分数", 48, 20));
        row.addView(UiKit.text(c, " " + dx, 14, UiKit.TEXT, true));
        return row;
    }
}
