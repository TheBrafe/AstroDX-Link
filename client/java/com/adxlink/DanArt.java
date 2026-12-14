package com.adxlink;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;
import org.json.JSONObject;

/** Composites original transparent sprites in logical coordinates. */
final class DanArt extends View {
    private enum Surface { HEADER, TIER, LIFE }
    private final Surface surface;
    private final JSONObject config;
    private final int life, heal, great, good, miss;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF rect = new RectF();

    private DanArt(Context c, Surface surface, JSONObject config, int life, int heal, int great, int good, int miss) {
        super(c);
        this.surface = surface;
        this.config = config;
        this.life = life;
        this.heal = heal;
        this.great = great;
        this.good = good;
        this.miss = miss;
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);
    }

    static View header(Context c) {
        DanArt view = new DanArt(c, Surface.HEADER, null, 0, 0, 0, 0, 0);
        view.setContentDescription("段位认定");
        return view;
    }

    static View tier(Context c, JSONObject config) {
        DanArt view = new DanArt(c, Surface.TIER, config, config.optInt("life"), config.optInt("heal"), config.optInt("great"), config.optInt("good"), config.optInt("miss"));
        view.setContentDescription(config.optString("label") + "，生命 " + view.life);
        return view;
    }

    static View life(Context c, JSONObject dan) {
        DanArt view = new DanArt(c, Surface.LIFE, dan, dan.optInt("remaining"),
                dan.optInt("heal"), dan.optInt("great"), dan.optInt("good"), dan.optInt("miss"));
        view.setContentDescription(dan.optString("label") + "，剩余生命 " + view.life + "，每首恢复 " + view.heal);
        return view;
    }

    private void sprite(Canvas c, String name, float x, float y, float w, float h, boolean stretch) {
        Bitmap bmp = DxArt.bitmap(getContext(), "UI_DNM_" + name);
        if (bmp == null) return;
        if (!stretch) {
            float scale = Math.min(w / bmp.getWidth(), h / bmp.getHeight());
            float iw = bmp.getWidth() * scale, ih = bmp.getHeight() * scale;
            x += (w - iw) / 2; y += (h - ih) / 2;
            w = iw; h = ih;
        }
        rect.set(x, y, x + w, y + h);
        paint.setColor(-1);
        if ("Pattern_03".equals(name)) paint.setAlpha(46);
        if ("BGparts_03_02".equals(name)) paint.setAlpha(126);
        c.drawBitmap(bmp, null, rect, paint);
    }

    private void label(Canvas c, String s, float x, float baseline, float size, int color) {
        paint.setColor(color);
        paint.setTextSize(size);
        c.drawText(s, x, baseline, paint);
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = surface == Surface.TIER ? 240 : 500;
        int h = surface == Surface.TIER ? 212 : surface == Surface.LIFE ? 140 : 112;
        float scale = Math.min((float)getWidth()/w, (float)getHeight()/h);
        c.save();
        c.translate((getWidth()-w*scale)/2, (getHeight()-h*scale)/2);
        c.scale(scale, scale);
        if (surface == Surface.HEADER) {
            float span = getWidth()/scale;
            c.drawColor(0xffffedd0);
            for (float x=(w-span)/2; x<(w+span)/2; x+=80) sprite(c,"BG_Pattern_01",x,0,80,112,true);
            float cloud = (SystemClock.uptimeMillis()%20000L)/20000f * 260;
            for (float x=(w-span)/2-260+cloud; x<(w+span)/2; x+=260) sprite(c,"BGparts_03_02",x,57,100,34,false);
            sprite(c,"Image_Title",42,0,416,112,false);
            if (isShown()) postInvalidateDelayed(60);
        } else {
            sprite(c,"Selector_Base_03",0,0,w,h,true);
            int patternSize=surface == Surface.TIER ? 67 : 70;
            c.save();
            c.clipRect(14,12,w-14,h-15);
            for (int x=12;x<w;x+=patternSize) for (int y=10;y<h;y+=patternSize)
                sprite(c,"Pattern_03",x,y,patternSize,patternSize,true);
            c.restore();
            String title=config.optString("titleArt");
            if (surface == Surface.TIER) {
                if (title.isEmpty()) label(c,config.optString("label"),120,60,20,0xff16305d);
                else sprite(c,title,27,12,186,75,false);
                label(c,config.optString("min")+"–"+config.optString("max"),120,103,14,0xff124881);
                lifeBox(c,20,111,200,63);
                damage(c,13,181,214);
            } else {
                if (title.isEmpty()) label(c,config.optString("label"),110,72,20,0xff16305d);
                else sprite(c,title,12,19,206,99,false);
                lifeBox(c,221,9,263,86);
                damage(c,218,103,267);
            }
        }
        c.restore();
    }

    private void lifeBox(Canvas c,int x,int y,int w,int h) {
        c.save(); c.translate(x,y); c.scale(w/200f,h/68f);
        sprite(c,"Box_Recovery_03",0,0,200,68,true);
        label(c,"剩余生命值",100,12,11,-1);
        sprite(c,"Icon_Life_05",38,19,32,28,false);
        label(c,Integer.toString(life),112,46,34,0xffbaff75);
        label(c,"每首恢复  +" + heal,100,62,12,0xffd2ffb3);
        c.restore();
    }

    private void damage(Canvas c,int x,int y,int width) {
        c.save(); c.translate(x,y); c.scale(width/225f,width/225f);
        for (int i=0;i<3;i++) {
            sprite(c,"Box_Damage_0"+(i+1),i*75,0,74,19,true);
            label(c,"−"+(i==0 ? great : i==1 ? good : miss),i*75+58,14,12,-1);
        }
        c.restore();
    }
}
