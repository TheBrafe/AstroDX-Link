package com.adxlink;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 带曲绘的选歌列表 */
final class ChartAdapter extends BaseAdapter {

    private final Context context;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<JSONObject> charts = new ArrayList<>();
    private final List<String> labels = new ArrayList<>();
    private final int coverSize;
    private boolean showLabel;

    ChartAdapter(Context context) {
        this.context = context;
        this.coverSize = UiKit.dp(context, 52);
    }

    void setShowLabel(boolean show) {
        this.showLabel = show;
    }

    void setData(List<JSONObject> newCharts, List<String> newLabels) {
        charts.clear();
        labels.clear();
        charts.addAll(newCharts);
        labels.addAll(newLabels);
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return charts.size();
    }

    @Override
    public Object getItem(int position) {
        return charts.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Holder holder;
        LinearLayout row;
        if (convertView instanceof LinearLayout) {
            row = (LinearLayout) convertView;
            holder = (Holder) row.getTag();
        } else {
            row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int pad = UiKit.dp(context, 8);
            row.setPadding(pad, pad, pad, pad);

            ImageView cover = new ImageView(context);
            cover.setLayoutParams(new LinearLayout.LayoutParams(coverSize, coverSize));
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundColor(0xFF20242C);

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textParams.leftMargin = UiKit.dp(context, 10);
            texts.setLayoutParams(textParams);

            TextView title = new TextView(context);
            title.setTextSize(15f);
            title.setTextColor(UiKit.TEXT);
            title.setMaxLines(1);

            TextView sub = new TextView(context);
            sub.setTextSize(12f);
            sub.setTextColor(UiKit.TEXT_DIM);
            sub.setMaxLines(1);

            texts.addView(title);
            texts.addView(sub);
            row.addView(cover);
            row.addView(texts);

            holder = new Holder(cover, title, sub);
            row.setTag(holder);
        }

        JSONObject chart = charts.get(position);
        String label = labels.get(position);
        String artist = chart.optString("artist");
        String source = chart.optString("source");

        holder.title.setText(chart.optString("title"));
        String subText = artist;
        if (showLabel) {
            subText = label;
        } else if (subText.isEmpty()) {
            subText = source.isEmpty() ? label : source;
        } else if (!source.isEmpty()) {
            subText = artist + " · " + source;
        }
        holder.sub.setText(subText);

        final String chartId = chart.optString("id");
        holder.cover.setTag(chartId);
        Bitmap cached = CoverLoader.peek(chartId);
        if (cached != null) {
            holder.cover.setImageBitmap(cached);
        } else {
            holder.cover.setImageDrawable(null);
            final Holder target = holder;
            CoverLoader.load(chartId, new CoverLoader.Callback() {
                @Override
                public void onCover(final String id, final Bitmap bitmap) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            // 列表会复用视图，按 tag 核对一下是不是同一首
                            if (bitmap != null && id.equals(target.cover.getTag())) {
                                target.cover.setImageBitmap(bitmap);
                            }
                        }
                    });
                }
            });
        }
        return row;
    }

    private static final class Holder {
        final ImageView cover;
        final TextView title;
        final TextView sub;

        Holder(ImageView cover, TextView title, TextView sub) {
            this.cover = cover;
            this.title = title;
            this.sub = sub;
        }
    }
}
