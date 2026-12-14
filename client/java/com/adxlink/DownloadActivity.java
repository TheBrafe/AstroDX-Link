package com.adxlink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 谱面下载（单机用）—— 独立界面，不挂在联机大厅里。
 *
 * 和联机无关：下载的谱面直接写进 ADX 的 levels/<曲名>/，之后纯单机也能打。
 */
public class DownloadActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2);

    private Store store;
    private Charts charts;
    private ChartDifficulty difficulty;

    private EditText search;
    private EditText exact;
    private Button levelFilter;
    private Button categoryFilter;
    private boolean utage;
    private int threshold;
    private static final String[] LIMITS = {"全部难度", "最高难度 > 12", "最高难度 > 13", "最高难度 > 14"};
    private static final int[] LEVELS = {-1, 12, 13, 14};
    private TextView status;
    private ListView listView;
    private ChartAdapter adapter;
    private Button back;

    private final List<JSONObject> all = new ArrayList<>();
    private final List<String> labels = new ArrayList<>();
    private final List<String> normalized = new ArrayList<>();

    private JSONArray library;
    private boolean downloading;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new Store(this);
        charts = new Charts(this);
        difficulty = new ChartDifficulty(this);
        CoverLoader.init(this, store.server);
        buildUi();
        loadLibrary();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.BG);
        int pad = UiKit.dp(this, 16);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = UiKit.text(this, "谱面下载", 22, UiKit.TEXT, true);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(header);
        UiKit.gap(this, root, 8);
        search = UiKit.input(this, "搜索曲名 / 艺术家");
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        LinearLayout controls = new LinearLayout(this);
        controls.addView(search, new LinearLayout.LayoutParams(0, -2, 2f));
        exact = UiKit.input(this, "难度（如 13.7）");
        exact.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addFilter(controls, exact, 1f);
        root.addView(controls);
        UiKit.gap(this, root, 4);
        LinearLayout filters = new LinearLayout(this);
        categoryFilter = UiKit.ghost(this, "常规谱面");
        filters.addView(categoryFilter, new LinearLayout.LayoutParams(0, -2, 1f));
        levelFilter = UiKit.ghost(this, LIMITS[0]);
        addFilter(filters, levelFilter, 1f);
        root.addView(filters);
        categoryFilter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                utage = !utage;
                categoryFilter.setText(utage ? "宴谱" : "常规谱面");
                if (utage) exact.setText("");
                filter(true);
            }
        });
        levelFilter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                new AlertDialog.Builder(DownloadActivity.this).setTitle("最高难度")
                        .setSingleChoiceItems(LIMITS, threshold, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, int index) {
                                threshold = index;
                                levelFilter.setText(LIMITS[index]);
                                dialog.dismiss();
                                filter(true);
                            }
                        }).setNegativeButton("取消", null).show();
            }
        });

        status = UiKit.text(this, "正在读取曲库…", 13, UiKit.TEXT_DIM, false);
        status.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 6));
        root.addView(status);

        listView = new ListView(this);
        listView.setDividerHeight(0);
        adapter = new ChartAdapter(this);
        adapter.setShowLabel(true);
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        back = UiKit.button(this, "返回游戏", UiKit.ACCENT);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backParams.topMargin = UiKit.dp(this, 10);
        root.addView(back, backParams);

        setContentView(root);

        TextWatcher watcher = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                filter(true);
            }
        };
        search.addTextChangedListener(watcher);
        exact.addTextChangedListener(watcher);

        listView.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                Object item = adapter.getItem(position);
                if (!(item instanceof JSONObject)) return;
                JSONObject chart = (JSONObject) item;
                String title = chart.optString("title");
                if (charts.isOfflineInstalled(title)) askDelete(chart);
                else startDownload(chart);
            }
        });
    }

    private void addFilter(LinearLayout row, View view, float weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, weight);
        params.leftMargin = UiKit.dp(this, 8);
        row.addView(view, params);
    }

    private void loadLibrary() {
        if (store.server.isEmpty()) {
            status.setText("还没设置服务器地址，先去联机大厅填一次");
            return;
        }
        status.setText("正在读取曲库…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONArray chartsJson = Api.get(store.server + "/api/charts").optJSONArray("charts");
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            library = chartsJson;
                            rebuild();
                        }
                    });
                } catch (final Exception error) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            status.setText("读取曲库失败：" + error.getClass().getSimpleName()
                                    + (error.getMessage() == null ? "" : " " + error.getMessage()));
                            status.setTextColor(UiKit.BAD);
                        }
                    });
                }
            }
        });
    }

    /** 把服务端曲库转成列表项；已下载的标 ✓ */
    private void rebuild() {
        all.clear();
        labels.clear();
        normalized.clear();
        if (library != null) {
            for (int i = 0; i < library.length(); i++) {
                JSONObject chart = library.optJSONObject(i);
                if (chart == null) continue;
                String title = chart.optString("title");
                boolean installed = charts.isOfflineInstalled(title);
                all.add(chart);
                String artist = chart.optString("artist");
                if (artist.isEmpty()) artist = chart.optString("source");
                labels.add((installed ? "✓ 已下载" : "点击下载")
                        + (artist.isEmpty() ? "" : " · " + artist));
                normalized.add(normalizeForSearch(title + " " + chart.optString("artist")));
            }
        }
        status.setTextColor(UiKit.TEXT_DIM);
        filter(false);
    }

    private int downloadedCount() {
        int count = 0;
        for (JSONObject chart : all) {
            if (charts.isOfflineInstalled(chart.optString("title"))) count++;
        }
        return count;
    }

    private void filter(boolean resetScroll) {
        final String needle = normalizeForSearch(search.getText().toString());
        final String level = ChartDifficulty.normalizeLevel(exact.getText().toString());
        boolean useThreshold = !utage && level.isEmpty();
        levelFilter.setEnabled(useThreshold);
        List<JSONObject> shown = new ArrayList<>();
        List<String> shownLabels = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            JSONObject chart = all.get(i);
            if (difficulty.isUtage(chart) != utage || !normalized.get(i).contains(needle)) continue;
            if (useThreshold && threshold != 0 && ChartDifficulty.highestLevel(chart) <= LEVELS[threshold]) continue;
            if (!level.isEmpty() && difficulty.matchingDifficulties(chart, level).isEmpty()) continue;
            shown.add(chart);
            shownLabels.add(labels.get(i));
        }
        adapter.setData(shown, shownLabels);
        if (resetScroll) listView.setSelection(0);
        if (library != null && !downloading) {
            status.setText(shown.isEmpty() ? "没有符合条件的曲目" : shown.size() + " 首 · 已下载 " + downloadedCount() + " 首");
        }
    }

    private void startDownload(final JSONObject chart) {
        if (downloading) return;
        downloading = true;
        final String chartId = chart.optString("id");
        final String title = chart.optString("title");
        status.setTextColor(UiKit.TEXT_DIM);
        status.setText("正在下载《" + title + "》…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] data = Api.download(store.server + "/api/chart/" + chartId + "/package",
                            new Api.Progress() {
                                @Override
                                public void onProgress(final int done, final int total) {
                                    if (total <= 0) return;
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            status.setText("正在下载《" + title + "》… "
                                                    + Math.round(done * 100f / total) + "%");
                                        }
                                    });
                                }
                            });
                    final int files = charts.installOffline(title, data);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            downloading = false;
                            status.setTextColor(UiKit.OK);
                            status.setText("已下载《" + title + "》（" + files + " 个文件）—— "
                                    + "回游戏进曲库，点右上角刷新就能看到");
                            rebuild();
                        }
                    });
                } catch (final Exception error) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            downloading = false;
                            status.setTextColor(UiKit.BAD);
                            status.setText("下载失败：" + error.getClass().getSimpleName()
                                    + (error.getMessage() == null ? "" : " " + error.getMessage()));
                        }
                    });
                }
            }
        });
    }

    private void askDelete(final JSONObject chart) {
        final String title = chart.optString("title");
        new AlertDialog.Builder(this)
                .setTitle("删除谱面")
                .setMessage("把《" + title + "》从本机曲库里删掉？")
                .setNegativeButton("保留", null)
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        charts.deleteOffline(title);
                        status.setTextColor(UiKit.TEXT_DIM);
                        status.setText("已删除《" + title + "》");
                        rebuild();
                    }
                })
                .show();
    }

    private static String normalizeForSearch(String value) {
        if (value == null) return "";
        return value.toLowerCase().replace(" ", "").replace("　", "").trim();
    }
}
