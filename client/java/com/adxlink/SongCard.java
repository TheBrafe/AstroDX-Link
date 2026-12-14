package com.adxlink;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.util.LruCache;
import android.view.Gravity;
import android.widget.ImageView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;

final class SongCard {
    private static JSONObject catalog;
    private static final HashMap<String, JSONObject> titles = new HashMap<>();
    private static final LruCache<String, Bitmap> covers = new LruCache<>(16);

    static JSONObject find(Context c, String id, String title) {
        if (catalog == null) {
            catalog = new JSONObject();
            try (InputStream input = c.getAssets().open("adxlink/songcards/index.json")) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = input.read(buf)) != -1;) bytes.write(buf, 0, n);
                catalog = new JSONObject(bytes.toString("UTF-8"));
                for (Iterator<String> it = catalog.keys(); it.hasNext();) {
                    JSONObject row = catalog.getJSONObject(it.next());
                    titles.put(row.getString("title"), row);
                }
            } catch (Exception error) {
                android.util.Log.w("ADXLINK", "曲绘索引读取失败", error);
            }
        }
        JSONObject row = catalog.optJSONObject(id);
        return row != null ? row : titles.get(title);
    }

    static ImageView cover(Context c, JSONObject song, String title, int size) {
        ImageView view = new ImageView(c);
        int px = UiKit.dp(c, size);
        view.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setContentDescription(title);
        if (song == null) return view;
        String art = song.optString("art");
        Bitmap bitmap = covers.get(art);
        if (bitmap == null) {
            try (InputStream input = c.getAssets().open("adxlink/songcards/" + art + ".webp")) {
                bitmap = BitmapFactory.decodeStream(input);
                if (bitmap != null) covers.put(art, bitmap);
            } catch (java.io.IOException ignored) {}
        }
        view.setImageBitmap(bitmap);
        return view;
    }

    static LinearLayout entry(Context c, String id, String title, String difficulty, int track) {
        int heightDp = c.getResources().getConfiguration().screenHeightDp;
        int side = Math.max(75, Math.min(240, heightDp - 138));
        return entry(c, id, title, difficulty, track, side);
    }

    static LinearLayout entry(Context c, String id, String title, String difficulty, int track, int side) {
        JSONObject song = find(c, id, title);
        int accent;
        switch (difficulty) {
            case "basic": accent = 0xFF25864F; break;
            case "advanced": accent = 0xFFAE6808; break;
            case "expert": accent = 0xFFA73355; break;
            case "remaster": accent = 0xFFAD68CF; break;
            default: accent = 0xFF743BB5;
        }
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        GradientDrawable frame = UiKit.rounded(0xFFF4EDFC, UiKit.dp(c, 10));
        frame.setStroke(UiKit.dp(c, 2), accent);
        card.setBackground(frame);
        int pad = UiKit.dp(c, 7);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout top = DxArt.row(c);
        top.addView(DxArt.image(c, "UI_RSL_Text_TRACK", "Track", 62, 20));
        top.addView(UiKit.text(c, "  " + track, 17, UiKit.TEXT, true));
        card.addView(top, new LinearLayout.LayoutParams(-2, -2));
        ImageView image = cover(c, song, title, side);
        if (song == null) {
            File dir = new Charts(c).chartDir(id);
            for (String name : new String[]{"bg.jpg","bg.png","cover.jpg","jacket.png"}) {
                File f = new File(dir,name);
                if (f.isFile()) { image.setImageBitmap(BitmapFactory.decodeFile(f.getPath())); break; }
            }
        }
        card.addView(image);
        JSONObject levels = song == null ? null : song.optJSONObject("levels");
        String level = levels == null ? "" : levels.optString(difficulty, "");
        String diff = "remaster".equals(difficulty) ? "Re:MASTER" : difficulty.toUpperCase(Locale.ROOT);
        line(c, card, diff + (level.isEmpty() || level.equals("null") ? "" : "   Lv " + level), accent, 15, side);
        line(c, card, title, 0xFF154979, 15, side);
        if (song != null) line(c, card, song.optString("artist"), 0xFF173656, 12, side);
        return card;
    }

    static View prepare(Context c, JSONObject choice, int track, int width) {
        String id = choice.optString("chartId");
        String title = choice.optString("title");
        String diff = choice.optString("difficulty", "master");
        JSONObject song = find(c, id, title);
        if (song == null || !"master".equals(diff)) return entry(c, id, title, diff, track, width-14);
        int px = UiKit.dp(c, width);
        float scale = px / 284f;
        FrameLayout card = new FrameLayout(c);
        card.setLayoutParams(new LinearLayout.LayoutParams(px, Math.round(464*scale)));
        for (String asset : new String[]{"UI_MSS_MBase_MST","UI_MSS_MBase_MST_Tab_01"}) {
            ImageView image = new ImageView(c);
            image.setScaleType(ImageView.ScaleType.FIT_XY);
            image.setImageBitmap(DxArt.bitmap(c,asset));
            place(card,image,scale,0,0,284,asset.endsWith("01") ? 68 : 464);
        }
        place(card,cover(c,song,title,width),scale,44,77,205,205);
        JSONObject levels = song.optJSONObject("levels");
        String level = levels == null ? "" : levels.optString(diff,"");
        cardLine(c,card,scale,"TRACK " + track,23,17,132,42,24,-1);
        cardLine(c,card,scale,"MASTER" + (level.isEmpty() ? "" : "    Lv " + level),25,281,233,32,21,-1);
        cardLine(c,card,scale,title,25,313,233,34,21,-1);
        cardLine(c,card,scale,song.optString("artist"),25,346,233,28,17,-1);
        cardLine(c,card,scale,"随机段位   ·   第 " + track + " 首",25,386,233,49,19,0xff195084);
        return card;
    }

    private static void place(FrameLayout card, View view, float scale, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.round(w*scale),Math.round(h*scale));
        lp.leftMargin = Math.round(x*scale);
        lp.topMargin = Math.round(y*scale);
        card.addView(view,lp);
    }

    private static void cardLine(Context c, FrameLayout card, float scale, String value,
                                 int x,int y,int w,int h,int size,int color) {
        TextView line = UiKit.text(c,value,14,color,true);
        line.setGravity(Gravity.CENTER);
        line.setSingleLine();
        line.setIncludeFontPadding(false);
        line.setAutoSizeTextTypeUniformWithConfiguration(Math.max(1,Math.round(10*scale)),
                Math.max(2,Math.round(size*scale)),1,android.util.TypedValue.COMPLEX_UNIT_PX);
        line.setEllipsize(android.text.TextUtils.TruncateAt.END);
        place(card,line,scale,x,y,w,h);
    }

    private static void line(Context c, LinearLayout card, String value, int color, int size, int width) {
        TextView text = UiKit.text(c, value, size, 0xFFFFFFFF, true);
        text.setGravity(Gravity.CENTER);
        text.setMaxLines(2);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.setBackgroundColor(color);
        card.addView(text, new LinearLayout.LayoutParams(UiKit.dp(c, width), -2));
    }
}
