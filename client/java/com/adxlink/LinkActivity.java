package com.adxlink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ContextThemeWrapper;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 联机大厅。
 *
 * 设计原则：
 *  - 完全不碰游戏本体的判定 / 计分 / 渲染，只做三件事：
 *      1) 让所有人选到同一份谱面（服务端下发，写进 ADX 的 levels/）
 *      2) 打完把 ADX 自己写的 cache 交上去
 *      3) 服务端算成绩、出胜负
 */
final class LinkActivity extends ContextThemeWrapper {
    private static final int SAVE_B50 = 410;
    private boolean exportingB50;
    private File pendingB50;

    private static final long POLL_MS = 1200;

    private final Activity game;
    private ImageView lobbyIllustration;
    private android.graphics.drawable.Drawable originalIllustration;
    private final LobbyHost host;
    private FrameLayout page;
    private FrameLayout lobbyLayout;
    private ScrollView resultPane;
    private LinearLayout resultContent;
    private boolean visible;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    /* 下载谱面别跟轮询抢线程 */
    private final ExecutorService io = Executors.newFixedThreadPool(2);

    private Store store;
    private SocialPanel social;
    private Charts charts;

    private EditText nameInput;
    private EditText roomInput;
    private LinearLayout content;
    private LinearLayout profile;
    private TextView statusView;

    private JSONObject state;
    private int stateRev = -1;
    private TextView mirrorCountdown;
    private int expandedMirrorSong = -1;
    private JSONArray library;
    private boolean busy;
    private boolean resumed;

    /* 服务端时钟 - 本地时钟；用来让两边在同一毫秒拉起游戏 */
    private long clockOffset = 0;
    private long shortestClockRoundTrip = Long.MAX_VALUE;
    private String clockServer = "";
    private boolean roomRefreshPending;
    private String autoStage = "";
    private int autoLaunchedRound = -1;
    /** 这一首已经自动点过「下一首」了（按轮次去重） */
    private int autoNextRound = -1;
    private AlertDialog enteringDialog;
    private static final long ENTERING_HINT_MS = 650;
    private static final String[] LEVEL_FILTERS = {"全部难度", "最高难度 > 12", "最高难度 > 13", "最高难度 > 14"};
    private static final int[] MINIMUM_LEVELS = {-1, 12, 13, 14};
    private int minimumLevelChoice;
    private boolean showUtageCharts;
    private boolean roomOptionsOpen;
    private boolean danMenu;
    private int selectedTier;
    private JSONArray courseTemplates;
    private boolean animateTier;
    private android.graphics.drawable.Drawable lobbyBackdrop;
    private TextView headingTitle;
    private View sideFriends;
    private ChartDifficulty chartDifficulty;
    private boolean closedShown;
    private boolean autoSubmitTried;
    private byte[] preCache;
    private String installingChartId;
    private String installProgress = "";
    private String lastScoreLine = "";
    private String lastPhaseNote = "";
    private String lastNote = "";
    /** 房间号草稿：切换模式会重建界面，别把已经输好的房间号清掉 */
    private String roomCodeDraft = "";
    /** 一局最多几首（和服务端 MAX_ROUNDS 一致：4 人 × 每人 3 首 = 12） */
    private static final int MAX_ROUNDS = 12;

    /**
     * 大厅这一侧的时间线，写到 files/adxlink-lobby.log。
     * 「选完歌没进游戏」这类问题，直接 adb 拉这个文件就能看到卡在哪一步。
     */
    private void note(String text) {
        android.util.Log.i("ADXLINK-LOBBY", text);
        if (text.equals(lastNote)) return;      // 每拍都会问一次，别把同一句话刷满
        lastNote = text;
        try {
            java.io.File dir = getExternalFilesDir(null);
            if (dir == null) return;
            java.io.File file = new java.io.File(dir, "adxlink-lobby.log");
            if (file.length() > 8192) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
            java.text.SimpleDateFormat format = new java.text.SimpleDateFormat(
                    "HH:mm:ss.SSS", java.util.Locale.US);
            java.io.FileWriter writer = new java.io.FileWriter(file, true);
            writer.write(format.format(new java.util.Date()) + " " + text + "\n");
            writer.close();
        } catch (Throwable ignored) {
            // 纯诊断，写不进去不影响流程
        }
    }

    // ---------------------------------------------------------------- lifecycle

    LinkActivity(Activity game, LobbyHost host, boolean dan, Bundle savedInstanceState) {
        super(game, android.R.style.Theme_Material_Light_NoActionBar);
        this.game = game;
        this.host = host;
        danMenu = savedInstanceState != null ? savedInstanceState.getBoolean("danMenu") : dan;
        if (savedInstanceState != null) {
            selectedTier = savedInstanceState.getInt("selectedTier", 0);
            String filename = savedInstanceState.getString("pendingB50");
            if (filename != null && filename.matches("AstroDX-B50-[0-9]+\\.png")) {
                pendingB50 = new File(new File(getCacheDir(), "b50-images"), filename);
            }
        }
        store = new Store(this);
        charts = new Charts(this);
        chartDifficulty = new ChartDifficulty(this);
        CoverLoader.init(this, store.server);
        buildShell();
        render();
    }

    void show(Boolean dan) {
        if (dan != null && state == null) {
            store.load();
            danMenu = dan;
            nameInput.setText(store.name);
        }
        visible = true;
        page.setVisibility(View.VISIBLE);
        page.requestFocus();
        render();
        resume();
    }

    boolean isVisible() {
        return visible;
    }

    boolean hasRound() {
        return !store.room.isEmpty() && !store.token.isEmpty();
    }

    void hide() {
        visible = false;
        page.setVisibility(View.GONE);
        pause();
    }

    void resume() {
        if (!visible || !host.isResumed() || resumed) return;
        resumed = true;
        CoverLoader.setBase(store.server);
        if (!store.room.isEmpty() && !store.token.isEmpty()) {
            refreshState(false);
            updateMirrorCountdown();
            ui.removeCallbacks(pollTick);
            ui.post(pollTick);
        }
        if (state != null) render();
        autoSubmitIfNeeded();
        social.resume();
        // 大厅被拉到前台时这一首可能已经结算了（上报是在后台做的），直接把「下一首」接上
        if (state != null && "settled".equals(state.optString("phase"))) scheduleAutoNext(state);
    }

    void pause() {
        resumed = false;
        social.pause();
        dismissEnteringGame();
        expandedMirrorSong = -1;
    }

    boolean isFinishing() { return game.isFinishing(); }

    private boolean isDestroyed() { return destroyed || game.isDestroyed(); }
    private boolean destroyed;

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            // 这里**不能**因为「不在前台」就 return：
            // 进游戏后大厅会被压到后面，可服务端靠这个请求续心跳，
            // 一停就 25 秒后判掉线、把整个房间关掉（打歌打到一半房间没了）。
            if (isFinishing() || isDestroyed()) return;
            if (store.room.isEmpty() || store.token.isEmpty()) return;   // 没房间就不空转
            refreshState(false);
            if (resumed) maybeAutoLaunch();
            ui.postDelayed(this, POLL_MS);
        }
    };

    // ---------------------------------------------------------------- shell

    private void buildShell() {
        page = new FrameLayout(this);
        page.setClickable(true);
        page.setFocusableInTouchMode(true);
        page.setOnKeyListener((view, code, event) -> {
            if (code != android.view.KeyEvent.KEYCODE_BACK) return false;
            if (event.getAction() == android.view.KeyEvent.ACTION_UP) onBackPressed();
            return true;
        });
        FrameLayout backdrop = new FrameLayout(this);
        lobbyLayout = backdrop;
        backdrop.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] {0xFFF5F2FF, 0xFFE4F5FA, 0xFFCBE5F3}));
        lobbyBackdrop = backdrop.getBackground();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        // targetSdk 35+ 强制边到边，手动吃掉系统栏高度，避免标题被状态栏压住
        scroll.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets bars = insets.getInsets(
                            android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                } else if (android.os.Build.VERSION.SDK_INT >= 20) {
                    v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
                }
                return insets;
            }
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 16);
        root.setPadding(pad, UiKit.dp(this, 14), pad, pad * 2);
        boolean sideArt = getResources().getConfiguration().screenWidthDp >= 560;
        int maxWidth = UiKit.dp(this, sideArt ? 540 : 480);
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int reservedWidth = sideArt ? UiKit.dp(this, 225) : 0;
        int panelWidth = Math.min(screenWidth - reservedWidth, maxWidth);
        ImageView illustration = new ImageView(this);
        illustration.setScaleType(ImageView.ScaleType.FIT_CENTER);
        illustration.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        try (InputStream image = getAssets().open("adxlink/lobby-art.png")) {
            illustration.setImageBitmap(BitmapFactory.decodeStream(image));
        } catch (java.io.IOException ignored) {
            // The lobby remains usable if the illustration cannot be loaded.
        }
        int artWidth = sideArt ? Math.min(screenWidth - panelWidth, UiKit.dp(this, 315)) : screenWidth;
        int verticalInset = UiKit.dp(this, 16);
        FrameLayout.LayoutParams artParams = new FrameLayout.LayoutParams(artWidth,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END | Gravity.CENTER_VERTICAL);
        artParams.topMargin = verticalInset;
        artParams.bottomMargin = verticalInset;
        illustration.setAlpha(sideArt ? 0.46f : 0.15f);
        lobbyIllustration = illustration;
        originalIllustration = illustration.getDrawable();
        backdrop.addView(illustration, artParams);
        FrameLayout holder = new FrameLayout(this);
        FrameLayout.LayoutParams holderParams = new FrameLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | (sideArt ? Gravity.START : Gravity.CENTER_HORIZONTAL));
        if (sideArt) holderParams.leftMargin = Math.max(0, (screenWidth - panelWidth - artWidth) / 2);
        originalPanel = new FrameLayout.LayoutParams(holderParams);
        holder.addView(root, holderParams);
        scroll.addView(holder, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        headingTitle = UiKit.text(this, GameUi.lobbyTitle(this), 25, UiKit.TEXT, true);
        heading.addView(headingTitle, new LinearLayout.LayoutParams(0, -2, 1));
        Button exit = UiKit.ghost(this, "退出大厅");
        exit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { exitLobby(); }
        });
        heading.addView(exit);
        Button appearance = UiKit.ghost(this, "界面设置");
        appearance.setOnClickListener(view -> GameUi.edit(this, this::render));
        heading.addView(appearance);
        root.addView(heading);
        UiKit.gap(this, root, 10);
        profile = new LinearLayout(this);
        profile.setOrientation(LinearLayout.VERTICAL);
        nameInput = UiKit.input(this, "玩家昵称");
        nameInput.setText(store.name);
        nameInput.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(16)});
        nameInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        profile.addView(nameInput);
        social = new SocialPanel(this, store);
        if (!sideArt) profile.addView(social.view());
        root.addView(profile);

        statusView = UiKit.text(this, "", 13, UiKit.TEXT_DIM, false);
        statusView.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 10), UiKit.dp(this, 4), 0);
        statusView.setVisibility(View.GONE);
        root.addView(statusView);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        backdrop.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (sideArt) {
            ScrollView side = new ScrollView(this);
            side.setFillViewport(false);
            side.setVerticalScrollBarEnabled(false);
            side.addView(social.view());
            FrameLayout.LayoutParams right = new FrameLayout.LayoutParams(
                    Math.min(screenWidth - panelWidth, UiKit.dp(this, 285)), -1, Gravity.END | Gravity.TOP);
            side.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 54), UiKit.dp(this, 16), UiKit.dp(this, 22));
            backdrop.addView(side, right);
            sideFriends = side;
        }
        root.setFocusableInTouchMode(true);
        page.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
        resultPane = new ScrollView(this);
        resultPane.setBackgroundColor(UiKit.BG);
        resultPane.setElevation(UiKit.dp(this, 6));
        resultContent = new LinearLayout(this);
        resultContent.setOrientation(LinearLayout.VERTICAL);
        int inset = UiKit.dp(this, 12);
        resultContent.setPadding(inset, inset, inset, inset);
        resultPane.addView(resultContent);
        int resultWidth = Math.min(UiKit.dp(this, 330), screenWidth * 43 / 100);
        page.addView(resultPane, new FrameLayout.LayoutParams(resultWidth, -1, Gravity.END));
        resultPane.setVisibility(View.GONE);
        page.setVisibility(View.GONE);
        game.addContentView(page, new FrameLayout.LayoutParams(-1, -1));
    }

    private void setStatus(String text, int color) {
        if (statusView == null) return;
        statusView.setText(text == null ? "" : text);
        statusView.setTextColor(color);
        statusView.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // ---------------------------------------------------------------- networking

    private String base() {
        return Api.normalize(store.server);
    }

    private boolean hasServer() {
        if (base().isEmpty()) {
            setStatus("暂时无法连接联机服务器", UiKit.BAD);
            return false;
        }
        return true;
    }

    private void refreshState(final boolean showErrors) {
        final String server = base();
        if (roomRefreshPending || server.isEmpty() || store.room.isEmpty()) return;
        if (!server.equals(clockServer)) {
            clockServer = server;
            clockOffset = 0;
            shortestClockRoundTrip = Long.MAX_VALUE;
        }
        final String token = store.token;
        final String url = server + "/api/room/state?code=" + store.room + "&token=" + token + "&mirror=1";
        roomRefreshPending = true;
        net.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final long requestTime = System.currentTimeMillis();
                    final long requestTick = android.os.SystemClock.elapsedRealtime();
                    final JSONObject response = Api.get(url);
                    final long roundTrip = android.os.SystemClock.elapsedRealtime() - requestTick;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!server.equals(base()) || !token.equals(store.token)) return;
                            updateRoomClock(response, requestTime, roundTrip);
                            applyState(response);
                        }
                    });
                } catch (final Exception error) {
                    final String reason = reasonOf(error);
                    if ("room_not_found".equals(reason) || "bad_token".equals(reason)) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!token.equals(store.token)) return;
                                store.clearRoom();
                                state = null;
                                stateRev = -1;
                                setStatus("房间已失效，请重新建房或加入", UiKit.WARN);
                                render();
                            }
                        });
                    } else if (showErrors) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                setStatus("连不上服务器：" + shortMessage(error), UiKit.BAD);
                            }
                        });
                    }
                } finally {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            roomRefreshPending = false;
                        }
                    });
                }
            }
        });
    }

    private void updateRoomClock(JSONObject response, long requestTime, long roundTrip) {
        JSONObject current = response.optJSONObject("state");
        if (current == null) return;
        long serverTime = current.optLong("serverTime", 0);
        if (serverTime <= 0 || roundTrip > shortestClockRoundTrip) return;
        shortestClockRoundTrip = roundTrip;
        clockOffset = serverTime - (requestTime + roundTrip / 2);
    }

    /** 所有房间动作都走这里：POST 后直接用返回的 state 刷新界面 */
    private void action(final String path, final JSONObject body, final String busyText, final Callback callback) {
        if (!hasServer()) return;
        final String url = base() + path;
        final String account = path.equals("/api/room/create") || path.equals("/api/room/join") || path.equals("/api/room/dan-invite")
                ? store.accountToken : "";
        busy = true;
        if (busyText != null) setStatus(busyText, UiKit.TEXT_DIM);
        net.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject response = Api.post(url, body, account);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            applyState(response);
                            if (callback != null) callback.onSuccess(response);
                        }
                    });
                } catch (final Exception error) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            String reason = reasonOf(error);
                            if (callback != null && callback.onError(reason, error)) return;
                            setStatus("操作失败：" + (reason != null ? reason : shortMessage(error)), UiKit.BAD);
                            render();
                        }
                    });
                }
            }
        });
    }

    private void applyState(JSONObject response) {
        JSONObject next = response.optJSONObject("state");
        if (next != null) {
            int rev = next.optInt("rev", 0);
            boolean changed = rev != stateRev;
            state = next;
            if (next.optJSONObject("dan") != null) danMenu = true;
            stateRev = rev;
            if (next.optBoolean("closed", false)) {
                handleRoomClosed(next.optString("closeReason", "房间已关闭"));
                return;
            }
            JSONObject you = next.optJSONObject("you");
            int seat = you == null ? store.seat : you.optInt("seat", store.seat);
            String code = next.optString("code", store.room);
            if (seat != store.seat || !code.equals(store.room)) {
                store.seat = seat;
                store.room = code;
                store.save();
            }
            if (changed) {
                if (!next.optString("phase").equals(lastPhaseNote)) {
                    lastPhaseNote = next.optString("phase");
                    note("阶段 → " + lastPhaseNote
                            + (next.optJSONObject("round") == null ? ""
                            : "（第 " + (next.optJSONObject("round").optInt("index", 0) + 1) + " 首）"));
                }
                render();
                autoInstallIfNeeded();
                maybeAutoLaunch();
            } else {
                updateMirrorCountdown();
            }
            if (resumed && changed && "settled".equals(next.optString("phase"))) {
                scheduleAutoNext(next);
            }
            // 打完回来成绩可能晚几秒才落盘，每拍都看一眼（内部自己判断该不该报）
            autoSubmitIfNeeded();
        }
    }

    /** 服务端判定房间没法继续（掉线/准备失败/超时）：提示原因并退出房间 */
    private void handleRoomClosed(final String reason) {
        if (closedShown) return;
        closedShown = true;
        dismissEnteringGame();
        Auto.cancel();
        store.clearRoom();
        state = null;
        stateRev = -1;
        ui.removeCallbacks(pollTick);
        render();
        setStatus("房间已关闭：" + reason, UiKit.WARN);
        if (!resumed) return;
        try {
            new AlertDialog.Builder(this)
                    .setTitle("房间已关闭")
                    .setMessage(reason + "\n\n已退出房间，可以重新建房或加入。")
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Exception ignored) {
            // 页面不在前台就算了
        }
    }

    /**
     * 这一首的谱面装好了就自动进游戏，不用玩家再点一次。
     * 每一轮只触发一次（autoLaunchedRound），避免轮询把游戏反复拉起。
     */
    private void maybeAutoLaunch() {
        if (!resumed || state == null) return;
        // 进入准备阶段就各自去拉起游戏、进曲库；两边都就位后服务端才定同时开始的时刻
        if (!"preparing".equals(state.optString("phase"))) return;
        JSONObject round = state.optJSONObject("round");
        if (round == null) return;
        if (round.optBoolean("youSubmitted", false)) return;
        int index = round.optInt("index", -1);
        if (index < 0 || index == autoLaunchedRound) return;
        String chartId = round.optString("chartId", "");
        if (chartId.isEmpty()) { note("这一轮没有谱面 id"); return; }
        if (!charts.isInstalled(chartId)) {
            note("等谱面装好再进游戏：" + chartId);
            return;
        }
        if (Auto.busy()) { note("上一轮自动流程还在跑，先等它结束"); return; }
        launchGame(chartId);
    }

    /**
     * 自动进下一首：这一首结算完、自己的成绩也报上去了，停一下把结果展示出来，
     * 然后替玩家点「下一首」。两边都点过服务端才会开下一首。
     */
    private void scheduleAutoNext(JSONObject stateNow) {
        if (stateNow.optJSONObject("dan") != null || stateNow.optBoolean("solo")) return;
        JSONObject round = stateNow.optJSONObject("round");
        if (round == null) return;
        int index = round.optInt("index", -1);
        if (index < 0 || index == autoNextRound) return;
        if (!round.optBoolean("youSubmitted", false)) return;   // 自己的成绩还没报，先别走
        autoNextRound = index;
        note("第 " + (index + 1) + " 首已结算，准备自动进下一首");
        ui.postDelayed(autoNextTick, 2800);
    }

    private int autoNextTries;

    private final Runnable autoNextTick = new Runnable() {
        @Override
        public void run() {
            if (state == null || !"settled".equals(state.optString("phase"))) return;
            // 玩家还在结算页看成绩时大厅是后台的 —— 等他按「下一步」跳回来再走，
            // 最多等 20 秒；真不回来也得继续，否则整局卡在结算。
            if (!resumed && autoNextTries++ < 10) {
                ui.postDelayed(this, 2000);
                return;
            }
            autoNextTries = 0;
            lastScoreLine = "";
            note("自动点「下一首」");
            setStatus("正在进入下一首…", UiKit.TEXT_DIM);
            action("/api/room/next", body(), null, null);
        }
    };

    /** 自动开局各阶段的文字，直接显示在状态行里 */
    private final Auto.Stage autoListener = new Auto.Stage() {
        @Override
        public void onStage(String text) {
            autoStage = text;
            note("自动：" + text);
            ui.post(new Runnable() {
                @Override
                public void run() {
                    setStatus(autoStage, UiKit.TEXT_DIM);
                }
            });
        }
    };

    /** 轮到这一首（preparing）且本地没有这份谱面时，自动下载安装 —— 没谱面就没法选中 */
    private void autoInstallIfNeeded() {
        if (state == null) return;
        String phase = state.optString("phase");
        if (!"preparing".equals(phase) && !"playing".equals(phase)) return;
        JSONObject round = state.optJSONObject("round");
        if (round == null) return;
        String chartId = round.optString("chartId", "");
        if (chartId.isEmpty()) return;
        if (charts.isInstalled(chartId)) return;
        if (chartId.equals(installingChartId)) return;
        installChart(chartId);
    }

    // ---------------------------------------------------------------- render

    private void render() {
        if (content == null) return;
        mirrorCountdown = null;
        if (state == null || !"mirrors".equals(state.optString("phase"))) expandedMirrorSong = -1;
        lobbyLayout.setVisibility(View.VISIBLE);
        resultPane.setVisibility(View.GONE);
        content.removeAllViews();
        JSONObject dan = state == null ? null : state.optJSONObject("dan");
        boolean showDan = dan != null || (state == null && danMenu);
        boolean prepareDan = showDan;
        if (centeredDan != prepareDan) {
            centeredDan = prepareDan;
            View panel = (View) content.getParent();
            int width = Math.min(getResources().getDisplayMetrics().widthPixels, UiKit.dp(this, 880));
            if (prepareDan) {
                GradientDrawable stage = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{0xffedcb98,0xfffff2de,0xfffdf7e8,0xffecd4b6});
                lobbyLayout.setBackground(stage);
            } else lobbyLayout.setBackground(lobbyBackdrop);
            panel.setLayoutParams(prepareDan ? new FrameLayout.LayoutParams(width, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL)
                    : new FrameLayout.LayoutParams(originalPanel));
        }
        if (showDan || getSharedPreferences("dx-appearance", MODE_PRIVATE).contains("partner")) {
            lobbyIllustration.setImageBitmap(DxArt.bitmap(this, DxArt.PARTNERS[DxArt.partner(this)]));
        } else {
            lobbyIllustration.setImageDrawable(originalIllustration);
        }
        headingTitle.setText(showDan ? "随机段位" : GameUi.lobbyTitle(this));
        if (sideFriends != null) sideFriends.setVisibility(showDan ? View.GONE : View.VISIBLE);
        profile.setVisibility(state == null && !showDan ? View.VISIBLE : View.GONE);
        nameInput.setVisibility(store.accountToken.isEmpty() ? View.VISIBLE : View.GONE);

        if (state == null) {
            if (danMenu) {
                renderDanMenu();
                return;
            }
            content.addView(roomEntryCard());
            Button partner = UiKit.ghost(this, "搭档 · " + DxArt.PARTNER_LABELS[DxArt.partner(this)]);
            partner.setOnClickListener(v -> DxArt.selectPartner(this, this::render));
            content.addView(partner);
            if (roomOptionsOpen) content.addView(roomModeCard());
            return;
        }

        String phase = state.optString("phase", "lobby");
        JSONObject round = state.optJSONObject("round");
        if ("mirrors".equals(phase)) {
            int mirrorRound = state.optInt("mirrorRoundIndex", -1);
            if (dan != null) renderDanMirror(dan, mirrorRound);
            else content.addView(mirrorCard());
            return;
        }
        if (dan != null) {
            if ("lobby".equals(phase) && state.optInt("maxSeats") > 1) {
                content.addView(roomCard());
                content.addView(lobbyCard());
            } else renderDanRun(dan, phase, round);
            return;
        }
        boolean waiting = "playing".equals(phase) && round != null
                && (round.optBoolean("youSubmitted") || localResultReady(round));
        if (waiting || "settled".equals(phase)) {
            showResultsInGame(waiting ? waitingCard(round) : settledCard());
            return;
        }
        content.addView(roomCard());
        if ("lobby".equals(phase)) content.addView(lobbyCard());
        else if ("picking".equals(phase)) content.addView(pickingCard());
        else if ("preparing".equals(phase) || "playing".equals(phase)) content.addView(playingCard());
        else content.addView(doneCard());

        LinearLayout history = historyCard();
        if (history != null) content.addView(history);

    }

    private void showResultsInGame(View results) {
        lobbyLayout.setVisibility(View.GONE);
        resultPane.setVisibility(View.VISIBLE);
        resultContent.removeAllViews();
        resultContent.addView(results);
        Button exit = UiKit.ghost(this, "退出大厅");
        exit.setOnClickListener(view -> exitLobby());
        resultContent.addView(exit);
    }

    private void renderDanMenu() {
        LinearLayout board = danBoard();
        LinearLayout tab = DxArt.row(this);
        tab.setGravity(Gravity.CENTER);
        tab.setBackgroundColor(0xff22b6fb);
        tab.addView(DxArt.image(this, "UI_DNM_Selector_Text_03", "随机段位认定", 144, 52));
        board.addView(tab, new LinearLayout.LayoutParams(-1,-2));
        TextView hint = UiKit.text(this, "随机四曲   ·   生命归零仍可打完四首", 13, 0xffffffff, true);
        hint.setGravity(Gravity.CENTER);
        hint.setBackgroundColor(0xff252735);
        board.addView(hint, new LinearLayout.LayoutParams(-1,UiKit.dp(this,26)));

        LinearLayout deck = DxArt.row(this);
        deck.setGravity(Gravity.CENTER);
        if (courseTemplates == null) {
            try (java.util.Scanner reader = new java.util.Scanner(getAssets().open("adxlink/dan-courses.json"),"UTF-8")) {
                courseTemplates = new JSONArray(reader.useDelimiter("\\A").next());
            } catch (Exception error) { throw new IllegalStateException("段位配置读取失败",error); }
        }
        int count = courseTemplates.length();
        selectedTier = Math.min(selectedTier,count-1);
        JSONObject current = courseTemplates.optJSONObject(selectedTier);
        for (int i=0;i<count;i++) {
            final int upper = i;
            if (count > 3 && i != selectedTier) continue;
            boolean selected = i == selectedTier;
            View tile = DanArt.tier(this, courseTemplates.optJSONObject(i));
            tile.setSelected(selected);
            if (selected && animateTier) {
                tile.setScaleX(.86f);
                tile.setScaleY(.86f);
                tile.animate().scaleX(1).scaleY(1).setDuration(190).start();
            }
            tile.setFocusable(true);
            tile.setOnClickListener(v -> chooseTier(upper));
            deck.addView(tile,new LinearLayout.LayoutParams(0,UiKit.dp(this, selected ? 244 : 169),selected ? 1.32f : 1f));
        }
        animateTier = false;
        board.addView(deck, new LinearLayout.LayoutParams(-1,-2));
        LinearLayout controls = DxArt.row(this);
        Button prev = UiKit.button(this, "◀", 0xff048abe);
        prev.setContentDescription("上一个段位");
        prev.setOnClickListener(v -> chooseTier((selectedTier+count-1)%count));
        controls.addView(prev);
        String tier = current.optString("label");
        Button start = UiKit.button(this, "开始 " + tier, 0xffce5900);
        danActionArt(start, "UI_CMN_Btn_OK", false);
        start.setOnClickListener(v -> startDan(current.optString("id")));
        controls.addView(start, new LinearLayout.LayoutParams(0,-2,1));
        Button next = UiKit.button(this, "▶", 0xff048abe);
        next.setContentDescription("下一个段位");
        next.setOnClickListener(v -> chooseTier((selectedTier+1)%count));
        controls.addView(next);
        board.addView(controls, new LinearLayout.LayoutParams(-1,-2));
        board.addView(DxArt.course(this, 0, 0, null, this::render));
    }

    private LinearLayout danBoard() {
        LinearLayout board = UiKit.card(this);
        board.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = UiKit.dp(this, 8);
        board.setPadding(pad,pad,pad,pad);
        GradientDrawable paper = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xffecc489,0xffffedbc,0xfffffbea,0xffefd3a9});
        paper.setCornerRadius(UiKit.dp(this, 14));
        paper.setStroke(UiKit.dp(this, 2), 0xffaa773e);
        board.setBackground(paper);
        board.addView(DanArt.header(this), new LinearLayout.LayoutParams(-1,UiKit.dp(this,108)));
        content.addView(board);
        return board;
    }

    private void chooseTier(int upper) {
        if (busy || selectedTier == upper) return;
        selectedTier = upper;
        animateTier = true;
        render();
    }

    private void startDan(String id) {
            if (busy || !store.room.isEmpty()) return;
            JSONObject request = new JSONObject();
            try {
                request.put("dan", id);
                request.put("supportsMirror", true);
                request.put("name", store.name.isEmpty() ? "玩家" : store.name);
            } catch (org.json.JSONException error) {
                return;
            }
            action("/api/room/create", request, "正在创建挑战…", new Callback() {
                @Override public void onSuccess(JSONObject response) {
                    store.token = response.optString("token");
                    store.save();
                    closedShown = false;
                    autoLaunchedRound = -1;

                    autoSubmitTried = false;
                    setStatus("", UiKit.TEXT_DIM);
                    JSONObject ready = body();
                    try { ready.put("ready", true); } catch (org.json.JSONException ignored) {}
                    action("/api/room/ready", ready, "正在抽取曲目…", new Callback() {
                        @Override public void onSuccess(JSONObject result) { setStatus("", UiKit.TEXT_DIM); }
                    });
                    ui.removeCallbacks(pollTick);
                    ui.post(pollTick);
                }
            });
    }

    private void renderDanRun(JSONObject dan, String phase, JSONObject round) {
        LinearLayout card = UiKit.card(this);
        content.addView(card);
        boolean complete = "done".equals(phase);
        if (!complete && !"settled".equals(phase)) addDanProgress(card, dan, false);
        if (complete) {
            danResults(card, dan, true);
            Button back = UiKit.button(this, "返回段位选择", UiKit.ACCENT);
            back.setOnClickListener(v -> leaveAndShowMenu());
            card.addView(back);
        } else if ("settled".equals(phase) && round != null) {
            danResults(card, dan, false);
            JSONObject result = round.optJSONObject("result");
            JSONObject health = result == null ? null : result.optJSONObject("dan");
            if (health != null) {
                card.addView(UiKit.label(this, "Great " + health.optInt("great") + " · Good " + health.optInt("good")
                        + " · Miss " + health.optInt("miss")));
                card.addView(UiKit.label(this, "扣血 " + health.optInt("lost") + " · 恢复 " + health.optInt("healed")));
            }
            boolean finalSong = dan.optInt("played") >= state.optInt("totalRounds", 4);
            boolean revealNext = !finalSong;
            String nextLabel = finalSong ? "查看结果" : revealNext ? "揭晓下一首" : "开始下一首";
            Button next = UiKit.button(this, nextLabel, UiKit.ACCENT);
            next.setOnClickListener(v -> {
                if (!busy) action("/api/room/next", body(), revealNext ? "正在揭晓曲目…" : "正在继续…", new Callback() {
                    @Override public void onSuccess(JSONObject result) { setStatus("", UiKit.TEXT_DIM); }
                });
            });
            card.addView(next);
        } else if (round != null) {
            card.addView(UiKit.label(this, "第 " + (round.optInt("index") + 1) + " 首 · " + round.optString("title")));
            card.addView(UiKit.label(this, installProgress.isEmpty() ? autoStage : installProgress));
        } else {
            Button retry = UiKit.button(this, "抽取四首", UiKit.ACCENT);
            retry.setOnClickListener(v -> {
                if (busy) return;
                JSONObject ready = body();
                try { ready.put("ready", true); } catch (org.json.JSONException ignored) {}
                action("/api/room/ready", ready, null, null);
            });
            card.addView(retry);
        }
    }

    private void danResults(LinearLayout card, JSONObject dan, boolean summary) {
        card.addView(UiKit.text(this,summary ? "随机段位认定 · 总评" : "本曲成绩",24,0xff243879,true));
        JSONArray history = state.optJSONArray("history");
        if (history == null) return;
        long totalRate = 0;
        long totalDx = 0;
        int scored = 0;
        int mine = state.optJSONObject("you").optInt("seat");
        for (int i=summary ? 0 : Math.max(0,history.length()-1); i<history.length(); i++) {
            JSONObject song = history.optJSONObject(i);
            String title = song.optString("title");
            String diff = song.optString("difficulty");
            JSONObject info = SongCard.find(this,song.optString("chartId"),title);
            JSONObject levels = info == null ? null : info.optJSONObject("levels");
            String level = levels == null ? "" : levels.optString(diff);
            LinearLayout row = DxArt.row(this);
            row.setPadding(6,6,6,6);
            row.setBackground(UiKit.rounded(0xffeee6ff,UiKit.dp(this,8)));
            row.addView(SongCard.cover(this,info,title,60));
            LinearLayout values = new LinearLayout(this);
            values.setOrientation(LinearLayout.VERTICAL);
            row.addView(values,new LinearLayout.LayoutParams(0,-2,1));
            values.addView(UiKit.text(this,"TRACK " + (i+1) + "   " + title,16,0xff20295f,true));
            values.addView(UiKit.label(this,diff.toUpperCase(java.util.Locale.ROOT) + (level.isEmpty() ? "" : "   Lv "+level)));
            JSONArray entries = song.optJSONArray("entries");
            JSONObject score = null;
            if (entries != null) for (int j=0;j<entries.length();j++) {
                JSONObject player = entries.optJSONObject(j);
                if (player != null && player.optInt("seat")==mine) { score=player; break; }
            }
            if (score != null) {
                long units = Math.round(score.optDouble("achievement")*10000);
                int dx = score.optInt("dxScore");
                totalRate += units;
                totalDx += dx;
                scored++;
                values.addView(UiKit.text(this,String.format(java.util.Locale.ROOT,"达成率  %.4f%%",units/10000.0),22,0xff945000,true));
                values.addView(UiKit.text(this,"DX 分数   "+dx,15,0xff183e80,true));
            } else values.addView(UiKit.label(this,"成绩暂缺"));
            card.addView(row);
            UiKit.gap(this,card,4);
        }
        if (summary) {
            card.addView(UiKit.text(this,dan.optString("label")+"   "+(dan.optBoolean("failed") ? "不合格" : "合格")
                    +"   ♥ "+dan.optInt("remaining"),20,UiKit.TEXT,true));
            if (scored == state.optInt("totalRounds",4)) card.addView(UiKit.text(this,String.format(java.util.Locale.ROOT,
                    "合计成绩   %.4f%%     DX 总分   %d",totalRate/10000.0,totalDx),20,0xff915400,true));
        }
    }

    private void addDanProgress(LinearLayout card, JSONObject dan, boolean complete) {
        addCourseSlots(card, dan, complete);
        addDanStatus(card, dan, complete);
    }

    private void addCourseSlots(LinearLayout card, JSONObject dan, boolean complete) {
        JSONObject round = state.optJSONObject("round");
        int index = round == null ? state.optInt("mirrorRoundIndex", -1) : round.optInt("index", -1);
        String[] revealed = new String[4];
        for (String key : new String[]{"history", "playlist"}) {
            JSONArray songs = state.optJSONArray(key);
            if (songs == null) continue;
            for (int k = 0; k < songs.length(); k++) {
                JSONObject song = songs.optJSONObject(k);
                int slot = song == null ? -1 : song.optInt("index", -1);
                if (slot >= 0 && slot < revealed.length) revealed[slot] = song.optString("title");
            }
        }
        card.addView(DxArt.course(this, complete ? 0 : index + 1, dan.optInt("played"), revealed, this::render));
    }

    private void addDanStatus(LinearLayout card, JSONObject dan, boolean complete) {
        boolean failed = dan.optBoolean("failed");
        card.addView(UiKit.text(this, dan.optString("label") + " · " + dan.optInt("played")
                + " / " + state.optInt("totalRounds", 4) + " 首", 18, UiKit.TEXT, true));
        card.addView(UiKit.text(this, "血量 " + dan.optInt("remaining") + " / " + dan.optInt("life")
                + (failed ? " · 挑战失败" : complete ? " · 通关" : ""),
                16, failed ? UiKit.BAD : UiKit.OK, true));
    }

    private FrameLayout.LayoutParams originalPanel;
    private boolean centeredDan;
    private int danPreview;
    private String danPreviewRoom = "";

    private void renderDanMirror(JSONObject dan, int roundIndex) {
        JSONArray songs = state.optJSONArray("playlist");
        if (songs == null || songs.length() == 0) return;
        if (!danPreviewRoom.equals(store.room)) {
            danPreviewRoom = store.room;
            danPreview = 0;
        }
        int position = roundIndex >= 0 ? 0 : Math.min(danPreview, songs.length() - 1);
        JSONObject song = songs.optJSONObject(position);
        if (song == null) return;
        int index = song.optInt("index", position);
        LinearLayout board = danBoard();
        board.addView(DanArt.life(this, dan), new LinearLayout.LayoutParams(-1, UiKit.dp(this, 129)));
        TextView prompt = UiKit.text(this, "确认选项后，按「乐曲开始」进入本首", 13, 0xffffffff, true);
        prompt.setGravity(Gravity.CENTER);
        prompt.setBackgroundColor(0xff57369e);
        board.addView(prompt, new LinearLayout.LayoutParams(-1, UiKit.dp(this, 26)));
        int gap = UiKit.dp(this, 4);
        UiKit.gap(this, board, 8);
        LinearLayout panels = DxArt.row(this);
        Button invite = UiKit.button(this, "邀请好友\n一起挑战段位", 0xff357a28);
        boolean team = state.optInt("maxSeats") > 1;
        if (team) invite.setText("好友同场");
        invite.setEnabled(!team && (roundIndex <= 0));
        invite.setOnClickListener(v -> {
            if (store.accountToken.isEmpty()) { setStatus("请先登录，再邀请好友一起挑战段位", UiKit.WARN); return; }
            if (!busy) action("/api/room/dan-invite", body(), "正在开放好友席位…", new Callback() {
                @Override public void onSuccess(JSONObject response) { social.inviteFriend(); }
            });
        });
        styleDanOption(invite, true);
        invite.setTextSize(14);
        invite.setPadding(gap, gap, gap, gap);
        panels.addView(invite, new LinearLayout.LayoutParams(0, UiKit.dp(this, 112), 1));
        float density = getResources().getDisplayMetrics().density;
        int width = (int)(content.getWidth() / density);
        int side = Math.max(76, Math.min(223, (width - 52) / 3));
        panels.addView(SongCard.prepare(this, song, index + 1, side));
        int speed = getSharedPreferences("dan-options", MODE_PRIVATE).getInt("speed", 0);
        Button options = UiKit.button(this, "详细设置\n" + speedLabel(speed) + "\n" + MIRRORS[songMirror(song)], 0xff79539a);
        styleDanOption(options, false);
        options.setTextSize(14);
        options.setPadding(gap, gap, gap, gap);
        boolean confirmed = state.optJSONObject("you").optBoolean("mirrorsConfirmed");
        options.setEnabled(!confirmed);
        options.setOnClickListener(v -> danOptions(song, index));
        panels.addView(options, new LinearLayout.LayoutParams(0, UiKit.dp(this, 112), 1));
        board.addView(panels, new LinearLayout.LayoutParams(-1, -2));
        if (songs.length() > 1) {
            LinearLayout tracks = DxArt.row(this);
            for (int i = 0; i < songs.length(); i++) {
                final int slot = i;
                Button track = UiKit.ghost(this, "" + (i + 1));
                track.setEnabled(slot != position);
                track.setOnClickListener(v -> { danPreview = slot; render(); });
                tracks.addView(track, new LinearLayout.LayoutParams(0, -2, 1));
            }
            board.addView(tracks);
        }
        addMirrorCountdown(board);
        Button start = UiKit.button(this, confirmed ? "等待好友确认" : "乐曲开始", 0xffae540d);
        danActionArt(start, "UI_CMN_Btn_TrackStart", false);
        start.setEnabled(!confirmed);
        start.setOnClickListener(v -> saveMirror(roundIndex, -1));
        board.addView(start, new LinearLayout.LayoutParams(-1, -2));
        addCourseSlots(board, dan, false);
    }

    private void danActionArt(Button button, String name, boolean above) {
        android.graphics.Bitmap bitmap = DxArt.bitmap(this,name);
        if (bitmap == null) return;
        android.graphics.drawable.BitmapDrawable icon = new android.graphics.drawable.BitmapDrawable(getResources(),bitmap);
        int height = UiKit.dp(this,above ? 35 : 32);
        icon.setBounds(0,0,height*bitmap.getWidth()/bitmap.getHeight(),height);
        if (above) button.setCompoundDrawables(null,icon,null,null);
        else button.setCompoundDrawables(null,null,icon,null);
    }

    private void styleDanOption(Button view, boolean invite) {
        GradientDrawable tile = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                invite ? new int[]{0xff7eda16,0xff41850a,0xff216111} : new int[]{0xffa777d6,0xff7241a1,0xff562a7f});
        tile.setStroke(UiKit.dp(this, 2), invite ? 0xff307800 : 0xff61278c);
        tile.setCornerRadius(UiKit.dp(this, 7));
        view.setBackground(tile);
        danActionArt(view, invite ? "UI_CMN_Btn_CallFriends" : "UI_CMN_Btn_Option", true);
        view.setTextColor(0xffffffff);
        view.setShadowLayer(2, 0, 1, 0xff22334a);
    }

    private String speedLabel(int speed) {
        return speed == 0 ? "跟随游戏" : String.format(java.util.Locale.ROOT, "%.1f", speed / 10f);
    }

    private void danOptions(JSONObject song, int index) {
        String room = store.room;
        int stage = state.optInt("mirrorRoundIndex", -1);
        LinearLayout form = UiKit.card(this);
        int speed = getSharedPreferences("dan-options", MODE_PRIVATE).getInt("speed", 0);
        TextView label = UiKit.label(this, "拍击流速 · " + speedLabel(speed));
        form.addView(label);
        android.widget.SeekBar slider = new android.widget.SeekBar(this);
        slider.setMax(91);
        slider.setProgress(speed == 0 ? 0 : speed - 9);
        form.addView(slider);
        slider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar bar, int n, boolean user) {
                label.setText("拍击流速 · " + speedLabel(n == 0 ? 0 : n + 9));
            }
            public void onStartTrackingTouch(android.widget.SeekBar bar) {}
            public void onStopTrackingTouch(android.widget.SeekBar bar) {}
        });
        android.widget.RadioGroup modes = new android.widget.RadioGroup(this);
        for (int i = 0; i < MIRRORS.length; i++) {
            android.widget.RadioButton option = new android.widget.RadioButton(this);
            option.setId(View.generateViewId());
            option.setText(MIRRORS[i]);
            modes.addView(option);
            if (i == songMirror(song)) modes.check(option.getId());
        }
        form.addView(modes);
        new AlertDialog.Builder(this).setTitle("Track " + (index + 1) + " · 详细设置").setView(form)
            .setNegativeButton("取消", null).setPositiveButton("应用", (d, which) -> {
                if (busy || state == null || !room.equals(store.room) || !"mirrors".equals(state.optString("phase"))
                        || state.optInt("mirrorRoundIndex", -1) != stage || state.optJSONObject("you").optBoolean("mirrorsConfirmed")) return;
                int n = slider.getProgress();
                getSharedPreferences("dan-options", MODE_PRIVATE).edit().putInt("speed", n == 0 ? 0 : n + 9).apply();
                int mode = modes.indexOfChild(modes.findViewById(modes.getCheckedRadioButtonId()));
                if (mode != songMirror(song)) saveMirror(index, mode);
                render();
            }).show();
    }

    private void leaveAndShowMenu() {
        JSONObject request = body();
        String url = base() + "/api/room/leave";
        clearCurrentRoom();
        setStatus("", UiKit.TEXT_DIM);
        render();
        net.execute(() -> {
            try { Api.post(url, request); } catch (Exception ignored) {}
        });
    }

    private LinearLayout roomModeCard() {
        LinearLayout card = UiKit.card(this);
        card.addView(UiKit.text(this, "建房设置", 16, UiKit.TEXT, true));

        // 人数
        UiKit.gap(this, card, 6);
        card.addView(UiKit.text(this, "人数", 13, UiKit.TEXT_DIM, true));
        LinearLayout playersRow = new LinearLayout(this);
        playersRow.setOrientation(LinearLayout.HORIZONTAL);
        playersRow.addView(modeChip("2 人", store.players == 2, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyMode(2, store.picks);
            }
        }));
        playersRow.addView(modeChip("3 人", store.players == 3, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyMode(3, store.picks);
            }
        }));
        playersRow.addView(modeChip("4 人", store.players == 4, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyMode(4, store.picks);
            }
        }));
        card.addView(playersRow);

        card.addView(UiKit.text(this, "选歌方式", 13, UiKit.TEXT_DIM, true));
        LinearLayout modes = new LinearLayout(this);
        modes.addView(modeChip("玩家选歌", store.randomFilter == null, v -> {
            store.randomFilter = null;
            store.save();
            render();
        }));
        modes.addView(modeChip("随机抽歌", store.randomFilter != null, v -> editRandomFilter()));
        card.addView(modes);
        if (store.randomFilter != null) {
            card.addView(UiKit.label(this, randomSummary(store.randomFilter, store.players)));
            return card;
        }

        // 每人几首
        card.addView(UiKit.text(this, "每人选几首", 13, UiKit.TEXT_DIM, true));
        LinearLayout picksRow = new LinearLayout(this);
        picksRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 1; i <= 3; i++) {
            final int picks = i;
            picksRow.addView(modeChip(picks + " 首", store.picks == picks, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyMode(store.players, picks);
                }
            }));
        }
        card.addView(picksRow);

        // 选歌顺序 / 出场顺序
        card.addView(UiKit.text(this, "选歌顺序", 13, UiKit.TEXT_DIM, true));
        LinearLayout orderRow = new LinearLayout(this);
        orderRow.setOrientation(LinearLayout.HORIZONTAL);
        orderRow.addView(modeChip("轮流各选一首", !"block".equals(store.pickMode), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                store.pickMode = "turn";
                store.save();
                render();
            }
        }));
        orderRow.addView(modeChip("一人连选完", "block".equals(store.pickMode), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                store.pickMode = "block";
                store.save();
                render();
            }
        }));
        card.addView(orderRow);

        card.addView(UiKit.text(this, "出场顺序", 13, UiKit.TEXT_DIM, true));
        LinearLayout playRow = new LinearLayout(this);
        playRow.setOrientation(LinearLayout.HORIZONTAL);
        playRow.addView(modeChip("按选歌顺序", !store.shufflePlay, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                store.shufflePlay = false;
                store.save();
                render();
            }
        }));
        playRow.addView(modeChip("选完随机打乱", store.shufflePlay, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                store.shufflePlay = true;
                store.save();
                render();
            }
        }));
        card.addView(playRow);

        return card;
    }

    private LinearLayout roomEntryCard() {
        LinearLayout card = UiKit.card(this);
        card.addView(UiKit.text(this, "联机房间", 16, UiKit.TEXT, true));
        UiKit.gap(this, card, 8);

        roomInput = UiKit.input(this, "房间号");
        roomInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        roomInput.setText(roomCodeDraft);
        card.addView(roomInput);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        UiKit.gap(this, card, 6);

        Button join = UiKit.button(this, "加入房间", UiKit.ACCENT);
        LinearLayout.LayoutParams joinParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        joinParams.rightMargin = UiKit.dp(this, 8);
        join.setLayoutParams(joinParams);
        join.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String code = roomInput.getText().toString().trim().toUpperCase();
                if (code.isEmpty()) {
                    setStatus("请输入房间号", UiKit.WARN);
                    return;
                }
                joinRoomCode(code);
            }
        });

        Button create = UiKit.ghost(this, store.randomFilter == null ? "建房" : "建随机房");
        create.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        create.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!savePlayerName()) return;
                JSONObject body = new JSONObject();
                try {
                    body.put("name", store.name);
                    body.put("supportsMirror", true);
                    body.put("maxSeats", store.players);
                    body.put("picksPerPlayer", store.picks);
                    body.put("pickMode", store.pickMode);
                    body.put("shufflePlay", store.shufflePlay);
                    body.put("randomFilter", store.randomFilter);
                } catch (Exception ignored) {
                }
                action("/api/room/create", body, "正在建房…", new Callback() {
                    @Override
                    public void onSuccess(JSONObject response) {
                        store.token = response.optString("token", "");
                        store.room = response.optJSONObject("state").optString("code", "");
                        store.save();
                        closedShown = false;
                        autoLaunchedRound = -1;

                        setStatus("房间已创建，把房间号发给朋友："
                                + store.room, UiKit.OK);
                        ui.removeCallbacks(pollTick);
                        ui.post(pollTick);
                    }
                });
            }
        });

        row.addView(join);
        row.addView(create);
        card.addView(row);

        LinearLayout secondary = new LinearLayout(this);
        Button browse = UiKit.ghost(this, "房间列表");
        browse.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showRoomList();
            }
        });
        UiKit.gap(this, card, 6);
        secondary.addView(browse, new LinearLayout.LayoutParams(0, -2, 1));
        Button options = UiKit.ghost(this, roomOptionsOpen ? "收起设置" : "建房设置");
        options.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                roomCodeDraft = roomInput.getText().toString();
                roomOptionsOpen = !roomOptionsOpen;
                render();
            }
        });
        LinearLayout.LayoutParams optionsParams = new LinearLayout.LayoutParams(0, -2, 1);
        optionsParams.leftMargin = UiKit.dp(this, 8);
        secondary.addView(options, optionsParams);
        card.addView(secondary);

        UiKit.gap(this, card, 6);
        Button solo = UiKit.ghost(this, "单人测试");
        solo.setOnClickListener(view -> startSoloTest());
        card.addView(solo, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private void startSoloTest() {
        if (busy || hasRound()) return;
        JSONObject request = new JSONObject();
        try {
            request.put("name", store.name.isEmpty() ? "玩家" : store.name);
            request.put("solo", true);
            request.put("supportsMirror", true);
        } catch (org.json.JSONException error) {
            return;
        }
        action("/api/room/create", request, "正在创建测试对局…", new Callback() {
            @Override public void onSuccess(JSONObject response) {
                JSONObject created = response.optJSONObject("state");
                if (created == null || !created.optBoolean("solo")) {
                    setStatus("服务器暂未支持单人测试", UiKit.BAD);
                    return;
                }
                store.token = response.optString("token");
                store.save();
                closedShown = false;
                autoLaunchedRound = -1;
                autoSubmitTried = false;
                setStatus("", UiKit.TEXT_DIM);
                ui.removeCallbacks(pollTick);
                ui.post(pollTick);
            }
        });
    }

    /** 模式选择用的小按钮：选中的填色，没选中的是描边 */
    private Button modeChip(String text, boolean active, View.OnClickListener listener) {
        Button button = active ? UiKit.button(this, text, UiKit.ACCENT) : UiKit.ghost(this, text);
        button.setTextSize(13);
        button.setMinHeight(UiKit.dp(this, 40));
        button.setPadding(UiKit.dp(this, 6), UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 8));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.rightMargin = UiKit.dp(this, 6);
        button.setLayoutParams(params);
        button.setOnClickListener(listener);
        return button;
    }

    /** 改人数 / 每人几首：总曲目封顶 8 首，超了就把「每人几首」往下压 */
    private void applyMode(int players, int picks) {
        if (roomInput != null) roomCodeDraft = roomInput.getText().toString();
        int wanted = picks;
        while (picks > 1 && players * picks > MAX_ROUNDS) picks--;
        store.players = Math.min(Math.max(players, 2), 4);
        store.picks = picks;
        store.save();
        if (picks != wanted) {
            setStatus("一局最多 " + MAX_ROUNDS + " 首，" + store.players + " 人房每人最多 " + picks + " 首", UiKit.WARN);
        } else {
            setStatus(modeSummary(), UiKit.TEXT_DIM);
        }
        render();
    }

    private String modeSummary() {
        if (store.randomFilter != null) return randomSummary(store.randomFilter, store.players);
        int total = store.players * store.picks;
        String who = store.players == 2 ? "1v1 双人" : (store.players == 3 ? "三人拼歌" : "四人混战");
        return who + " · 每人 " + store.picks + " 首 = 共 " + total + " 首 · "
                + ("block".equals(store.pickMode) ? "一人连选" : "轮流选") + " · "
                + (store.shufflePlay ? "出场随机" : "按选歌顺序");
    }

    private static final String[] RANDOM_DIFFICULTIES = {"", "basic", "advanced", "expert", "master", "remaster"};

    private void editRandomFilter() {
        JSONObject previous = store.randomFilter;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = UiKit.dp(this, 20);
        form.setPadding(padding, padding / 2, padding, 0);
        android.widget.Spinner difficulty = new android.widget.Spinner(this);
        android.widget.ArrayAdapter<String> types = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"全部难度", "Basic", "Advanced", "Expert", "Master", "Re:Master"});
        difficulty.setAdapter(types);
        if (previous != null) {
            for (int i = 0; i < RANDOM_DIFFICULTIES.length; i++) {
                if (RANDOM_DIFFICULTIES[i].equals(previous.optString("difficulty"))) difficulty.setSelection(i);
            }
        }
        form.addView(difficulty);
        EditText minimum = UiKit.input(this, "最低定数，选填");
        EditText maximum = UiKit.input(this, "最高定数，选填");
        minimum.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        maximum.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        if (previous != null) {
            if (!previous.isNull("min")) minimum.setText(previous.optString("min"));
            if (!previous.isNull("max")) maximum.setText(previous.optString("max"));
        }
        form.addView(minimum);
        form.addView(maximum);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("随机抽歌").setView(form)
                .setNegativeButton("取消", null).setPositiveButton("确定", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                Double min = readConstant(minimum);
                Double max = readConstant(maximum);
                if (min != null && max != null && min > max) {
                    maximum.setError("最高定数不能低于最低定数");
                    return;
                }
                JSONObject filter = new JSONObject();
                filter.put("difficulty", RANDOM_DIFFICULTIES[difficulty.getSelectedItemPosition()]);
                filter.put("min", min);
                filter.put("max", max);
                store.randomFilter = filter;
                store.save();
                dialog.dismiss();
                render();
            } catch (NumberFormatException invalid) {
                // The invalid field already displays its error.
            } catch (org.json.JSONException error) {
                setStatus("保存随机条件失败", UiKit.BAD);
            }
        });
    }

    private Double readConstant(EditText input) {
        String text = input.getText().toString().trim().replace(',', '.');
        if (text.isEmpty()) return null;
        if (text.matches("[0-9]{1,2}(\\.[0-9])?")) {
            double value = Double.parseDouble(text);
            if (value >= 1 && value <= 15) return value;
        }
        input.setError("请输入 1.0 到 15.0，最多一位小数");
        throw new NumberFormatException();
    }

    private String randomSummary(JSONObject filter, int total) {
        String difficulty = filter.optString("difficulty");
        String min = filter.isNull("min") ? "" : filter.optString("min");
        String max = filter.isNull("max") ? "" : filter.optString("max");
        String range = min.isEmpty() ? (max.isEmpty() ? "" : " ≤ " + max)
                : (max.isEmpty() ? " ≥ " + min : " " + (min.equals(max) ? min : min + "–" + max));
        return "随机 " + total + " 首 · " + (difficulty.isEmpty() ? "全部难度" : difficultyLabel(difficulty)) + range;
    }

    private LinearLayout roomCard() {
        LinearLayout card = UiKit.card(this);
        JSONObject you = state.optJSONObject("you");

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (state.optBoolean("solo")) {
            titleBox.addView(UiKit.text(this, "单人测试", 24, UiKit.ACCENT, true));
        } else {
            titleBox.addView(UiKit.text(this, "房间号", 12, UiKit.TEXT_DIM, false));
            titleBox.addView(UiKit.text(this, state.optString("code"), 24, UiKit.ACCENT, true));
        }
        head.addView(titleBox);

        // 阶段徽标
        String phase = state.optString("phase", "lobby");
        String badge;
        int badgeColor;
        if ("lobby".equals(phase)) { badge = "等待准备"; badgeColor = 0xFF2A6B3F; }
        else if ("picking".equals(phase)) { badge = "选谱中"; badgeColor = 0xFF2F5A8F; }
        else if ("mirrors".equals(phase)) { badge = "设置镜像"; badgeColor = 0xFF2F5A8F; }
        else if ("playing".equals(phase)) { badge = "对局中"; badgeColor = 0xFF8A4B18; }
        else if ("settled".equals(phase)) { badge = "本首结算"; badgeColor = 0xFF4A3D7A; }
        else { badge = "已结束"; badgeColor = 0xFF3A3F4A; }
        TextView badgeView = UiKit.text(this, badge, 12, 0xFFFFFFFF, true);
        int padH = UiKit.dp(this, 10);
        int padV = UiKit.dp(this, 4);
        badgeView.setPadding(padH, padV, padH, padV);
        android.graphics.drawable.GradientDrawable badgeBg = new android.graphics.drawable.GradientDrawable();
        badgeBg.setColor(badgeColor);
        badgeBg.setCornerRadius(UiKit.dp(this, 12));
        badgeView.setBackground(badgeBg);
        head.addView(badgeView);

        Button leave = UiKit.ghost(this, "离开");
        LinearLayout.LayoutParams leaveParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        leaveParams.leftMargin = UiKit.dp(this, 8);
        leave.setLayoutParams(leaveParams);
        leave.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmLeave();
            }
        });
        head.addView(leave);
        card.addView(head);

        UiKit.divider(this, card);

        JSONArray seats = state.optJSONArray("seats");
        if (seats != null) {
            for (int i = 0; i < seats.length(); i++) {
                JSONObject seat = seats.optJSONObject(i);
                if (seat == null) continue;
                boolean isMe = you != null && seat.optInt("seat") == you.optInt("seat", -1);
                boolean online = seat.optBoolean("online", false);
                boolean ready = seat.optBoolean("ready", false);

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding(0, UiKit.dp(this, 5), 0, UiKit.dp(this, 5));

                TextView dot = UiKit.text(this, "●", 12, online ? UiKit.OK : 0xFF666A73, false);
                row.addView(dot);

                String role = seat.optInt("seat", -1) == state.optInt("hostSeat", 0) ? "房主" : "玩家";
                String name = seat.optString("name", "?") + (isMe ? "（你）" : "");
                TextView who = UiKit.text(this, "  " + role + " " + name, 15,
                        online ? UiKit.TEXT : UiKit.TEXT_DIM, isMe);
                row.addView(who, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                String stateText;
                if (!online) stateText = "离线";
                else if ("lobby".equals(phase)) stateText = ready ? "已准备" : "未准备";
                else stateText = phaseLabel(phase);
                TextView stateView = UiKit.text(this, stateText, 13,
                        ready || !"lobby".equals(phase) ? UiKit.OK : UiKit.TEXT_DIM, false);
                row.addView(stateView);
                String account = seat.optString("account", "");
                if (!isMe && "lobby".equals(phase) && !store.accountToken.isEmpty() && !account.isEmpty()) {
                    Button add = UiKit.ghost(this, "加好友");
                    add.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View view) { social.requestFriend(account); }
                    });
                    LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(-2, -2);
                    addParams.leftMargin = UiKit.dp(this, 8);
                    row.addView(add, addParams);
                }

                card.addView(row);
            }
        } else if (you != null) {
            card.addView(UiKit.text(this, "房主 " + you.optString("name", "?") + "（你）", 15, UiKit.TEXT, true));
        }
        JSONArray seatsNow = state.optJSONArray("seats");
        int here = seatsNow == null ? 1 : seatsNow.length();
        int maxSeats = state.optInt("maxSeats", 2);
        if ("lobby".equals(phase) && here < maxSeats && !store.accountToken.isEmpty()) {
            Button invite = UiKit.ghost(this, "邀请好友");
            invite.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { social.inviteFriend(); }
            });
            card.addView(invite);
        }
        card.addView(UiKit.text(this, "人数 " + here + "/" + maxSeats + " · " + modeText(), 13, UiKit.TEXT_DIM, false));
        return card;
    }

    /** 当前房间设定的简述（人数 / 每人几首 / 总曲目 / 顺序） */
    private String modeText() {
        int players = state == null ? 2 : state.optInt("maxSeats", 2);
        int picks = state == null ? 1 : state.optInt("picksPerPlayer", 1);
        int total = state == null ? players * picks : state.optInt("totalRounds", players * picks);
        JSONObject filter = state == null ? null : state.optJSONObject("randomFilter");
        if (filter != null) return randomSummary(filter, total);
        StringBuilder text = new StringBuilder();
        text.append("每人 ").append(picks).append(" 首 · 共 ").append(total).append(" 首");
        text.append("block".equals(state == null ? "" : state.optString("pickMode")) ? " · 一人连选" : " · 轮流选");
        if (state != null && state.optBoolean("shufflePlay")) text.append(" · 出场随机");
        return text.toString();
    }

    private LinearLayout lobbyCard() {
        LinearLayout card = UiKit.card(this);
        card.addView(UiKit.text(this, "准备", 16, UiKit.TEXT, true));

        final boolean ready = state.optJSONObject("you") != null && state.optJSONObject("you").optBoolean("ready", false);
        Button toggle = UiKit.button(this, ready ? "取消准备" : "我准备好了", ready ? UiKit.TEXT_DIM : UiKit.OK);
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                JSONObject body = body();
                try {
                    body.put("ready", !ready);
                } catch (Exception ignored) {
                }
                action("/api/room/ready", body, null, null);
            }
        });
        UiKit.gap(this, card, 8);
        card.addView(toggle);

        int playerCount = state.optJSONArray("seats") == null ? 0 : state.optJSONArray("seats").length();
        int maxSeats = state.optInt("maxSeats", 2);
        int missing = Math.max(0, maxSeats - playerCount);
        if (missing > 0) {
            card.addView(UiKit.label(this, "还要等 " + missing + " 人（" + playerCount + "/" + maxSeats
                    + "），把房间号 " + state.optString("code") + " 发给他们"));
            JSONObject you = state.optJSONObject("you");
            boolean isHost = you != null && you.optBoolean("isHost", false);
            if (isHost && (playerCount >= 2 || state.optJSONObject("dan") != null)) {
                Button now = UiKit.ghost(this, playerCount == 1 ? "继续单人挑战" : "就我们 " + playerCount + " 人开打");
                now.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        action("/api/room/shrink", body(), "正在调整人数…", new Callback() {
                            @Override
                            public void onSuccess(JSONObject response) {
                                JSONObject st = response.optJSONObject("state");
                                setStatus("已改成 " + (st == null ? 2 : st.optInt("maxSeats", 2)) + " 人局",
                                        UiKit.OK);
                            }
                        });
                    }
                });
                UiKit.gap(this, card, 6);
                card.addView(now);
            }
        } else if (state.optJSONObject("randomFilter") != null) {
            card.addView(UiKit.label(this, "全员准备后随机抽取 " + playerCount + " 首"));
        } else {
            card.addView(UiKit.label(this, "人齐了 · 所有人点「我准备好了」就开始选谱（每人 "
                    + state.optInt("picksPerPlayer", 1) + " 首）"));
        }
        return card;
    }

    private LinearLayout pickingCard() {
        LinearLayout card = UiKit.card(this);
        int picker = state.optInt("picker", -1);
        JSONObject you = state.optJSONObject("you");
        boolean myTurn = you != null && picker == you.optInt("seat", -1);

        JSONArray picked = state.optJSONArray("playlist");
        int done = picked == null ? 0 : picked.length();
        int total = state.optInt("totalRounds", 2);
        card.addView(UiKit.text(this, "选谱", 16, UiKit.TEXT, true));
        card.addView(UiKit.label(this, "已选 " + done + " / " + total + " 首"));
        if (myTurn) {
            Button choose = UiKit.button(this, "从曲库选择", UiKit.ACCENT);
            choose.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openLibrary();
                }
            });
            UiKit.gap(this, card, 8);
            card.addView(choose);
        } else {
            card.addView(UiKit.label(this, "等待 " + seatName(picker) + " 选谱…"));
        }

        JSONArray playlist = state.optJSONArray("playlist");
        if (playlist != null && playlist.length() > 0) {
            UiKit.divider(this, card);
            card.addView(UiKit.label(this, "已选曲目"));
            for (int i = 0; i < playlist.length(); i++) {
                JSONObject item = playlist.optJSONObject(i);
                if (item == null) continue;
                card.addView(UiKit.text(this, (i + 1) + ". " + item.optString("title")
                        + " · " + difficultyLabel(item.optString("difficulty"))
                        + "（" + seatName(item.optInt("by", -1)) + " 选）", 14, UiKit.TEXT, false));
            }
        }
        return card;
    }

    private static final String[] MIRRORS = {"原谱", "左右反", "上下反", "左右＋上下反"};

    private LinearLayout mirrorCard() {
        LinearLayout card = UiKit.card(this);
        card.addView(UiKit.text(this, "本场镜像", 17, UiKit.TEXT, true));
        addMirrorCountdown(card);
        JSONObject you = state.optJSONObject("you");
        boolean confirmed = you != null && you.optBoolean("mirrorsConfirmed");
        JSONArray songs = state.optJSONArray("playlist");
        if (songs != null) for (int i = 0; i < songs.length(); i++) {
            JSONObject song = songs.optJSONObject(i);
            if (song == null) continue;
            int index = song.optInt("index", i);
            int current = songMirror(song);
            Button option = UiKit.ghost(this, (i + 1) + ". " + song.optString("title") + " · " + MIRRORS[current]);
            option.setEnabled(!confirmed);
            option.setOnClickListener(v -> {
                expandedMirrorSong = expandedMirrorSong == index ? -1 : index;
                render();
            });
            card.addView(option, new LinearLayout.LayoutParams(-1, -2));
            if (!confirmed && expandedMirrorSong == index) card.addView(mirrorOptions(index, current));
        }
        Button confirm = UiKit.button(this, confirmed ? "已确认，等待其他玩家" : "确认镜像并准备",
                UiKit.ACCENT);
        confirm.setEnabled(!confirmed);
        confirm.setOnClickListener(v -> saveMirror(-1, -1));
        card.addView(confirm, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private int songMirror(JSONObject song) {
        return Math.max(0, Math.min(MIRRORS.length - 1, song.optInt("mirror")));
    }

    private void addMirrorCountdown(LinearLayout card) {
        mirrorCountdown = UiKit.label(this, "");
        card.addView(mirrorCountdown);
        updateMirrorCountdown();
    }

    private LinearLayout mirrorOptions(int index, int current) {
        LinearLayout options = new LinearLayout(this);
        for (int mode = 0; mode < MIRRORS.length; mode++) {
            final int selected = mode;
            Button option = mode == current ? UiKit.button(this, MIRRORS[mode], UiKit.ACCENT)
                    : UiKit.ghost(this, MIRRORS[mode]);
            option.setSelected(mode == current);
            option.setOnClickListener(v -> {
                expandedMirrorSong = -1;
                saveMirror(index, selected);
            });
            options.addView(option, new LinearLayout.LayoutParams(0, -2, 1));
        }
        return options;
    }

    private void updateMirrorCountdown() {
        if (mirrorCountdown == null || state == null) return;
        long remaining = state.optLong("mirrorEndsAt") - (System.currentTimeMillis() + clockOffset);
        long seconds = Math.max(0, (remaining + 999) / 1000);
        if (state.has("mirrorRoundIndex")) {
            mirrorCountdown.setText("选择镜像 · 剩余 " + seconds + " 秒");
            return;
        }
        JSONArray seats = state.optJSONArray("seats");
        int confirmed = 0;
        int count = seats == null ? 0 : seats.length();
        for (int i = 0; i < count; i++) {
            JSONObject player = seats.optJSONObject(i);
            if (player != null && player.optBoolean("mirrorsConfirmed")) confirmed++;
        }
        mirrorCountdown.setText("剩余 " + seconds + " 秒 · "
                + confirmed + "/" + count + " 已确认 · 仅影响自己的谱面");
    }

    private void saveMirror(int index, int mode) {
        if (busy || state == null || !"mirrors".equals(state.optString("phase"))) return;
        JSONObject request = body();
        try {
            if (index >= 0) request.put("index", index);
            if (mode < 0) request.put("confirm", true);
            else request.put("mirror", mode);
        } catch (org.json.JSONException error) {
            return;
        }
        action("/api/room/mirror", request, null, null);
    }

    private LinearLayout playingCard() {
        LinearLayout card = UiKit.card(this);
        JSONObject round = state.optJSONObject("round");
        if (round == null) {
            card.addView(UiKit.label(this, "正在准备下一首…"));
            return card;
        }
        int index = round.optInt("index", 0);
        int total = state.optJSONArray("playlist") == null ? 0 : state.optJSONArray("playlist").length();
        card.addView(DxArt.track(this, index + 1, total, DxArt.partner(this)));
        card.addView(UiKit.text(this, round.optString("title"), 20, UiKit.TEXT, true));
        card.addView(UiKit.label(this, difficultyLabel(round.optString("difficulty"))
                + (state.optJSONObject("randomFilter") != null ? " · 随机抽取"
                : " · 由 " + seatName(round.optInt("pickedBy", -1)) + " 选")));

        String chartId = round.optString("chartId");
        boolean installed = charts.isInstalled(chartId);
        boolean submitted = round.optBoolean("youSubmitted", false);

        UiKit.divider(this, card);
        if (!installed) {
            if (chartId.equals(installingChartId)) {
                card.addView(UiKit.label(this, "正在下发谱面… " + installProgress));
            } else {
                card.addView(UiKit.label(this, "谱面还没装到本地"));
                Button install = UiKit.button(this, "下发并安装谱面", UiKit.ACCENT);
                install.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        installChart(chartId);
                    }
                });
                UiKit.gap(this, card, 6);
                card.addView(install);
            }
        } else {
            card.addView(UiKit.label(this, "谱面已就绪"));
            long startAt = round.optLong("startAt", 0);
            if (startAt > 0) {
                long left = startAt - clockOffset - System.currentTimeMillis();
                String when = left > 0
                        ? "还有 " + Math.max(1, Math.round(left / 1000.0)) + " 秒"
                        : "已到开局时间";
                card.addView(UiKit.label(this, when));
            }
            if (!autoStage.isEmpty()) {
                card.addView(UiKit.label(this, "自动开局：" + autoStage));
            }
            Button play = UiKit.button(this, "重新进歌", UiKit.OK);
            play.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    launchGame(chartId);
                }
            });
            UiKit.gap(this, card, 6);
            card.addView(play);
            Button reinstall = UiKit.ghost(this, "重新下发谱面");
            reinstall.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    charts.remove(chartId);
                    installChart(chartId);
                }
            });
            card.addView(reinstall);
        }

        UiKit.divider(this, card);
        card.addView(UiKit.label(this, "成绩"));
        card.addView(UiKit.text(this, submitted ? "你：已上报" : "你：等待上报", 14,
                submitted ? UiKit.OK : UiKit.WARN, false));
        JSONArray subs = round.optJSONArray("submissions");
        if (subs != null) {
            for (int i = 0; i < subs.length(); i++) {
                JSONObject sub = subs.optJSONObject(i);
                if (sub == null) continue;
                card.addView(UiKit.text(this, seatName(sub.optInt("seat")) + "："
                        + formatPercent(sub.optDouble("achievement", 0))
                        + (sub.optBoolean("stale") ? "（未刷新记录）" : "")
                        + (sub.optBoolean("manual") ? "（手动填写）" : ""), 14, UiKit.TEXT, false));
            }
        }

        if (!lastScoreLine.isEmpty()) card.addView(UiKit.label(this, lastScoreLine));

        if (!submitted) {
            UiKit.gap(this, card, 6);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button reread = UiKit.ghost(this, "重新读取成绩");
            reread.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            reread.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    autoSubmitTried = false;
                    submitScore(round, false);
                }
            });
            Button manual = UiKit.ghost(this, "手动填写");
            manual.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            manual.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    askManualScore(round);
                }
            });
            LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) reread.getLayoutParams();
            params.rightMargin = UiKit.dp(this, 8);
            row.addView(reread);
            row.addView(manual);
            card.addView(row);
        }
        return card;
    }

    private LinearLayout settledCard() {
        LinearLayout card = UiKit.card(this);
        JSONObject round = state.optJSONObject("round");
        JSONObject result = round == null ? null : round.optJSONObject("result");
        if (state.optBoolean("solo")) {
            card.addView(UiKit.text(this, "测试完成", 18, UiKit.TEXT, true));
            JSONArray entries = result == null ? null : result.optJSONArray("entries");
            JSONObject score = entries == null ? null : entries.optJSONObject(0);
            if (score != null) {
                card.addView(UiKit.label(this, round.optString("title")));
                card.addView(resultScore(score));
            }
            Button done = UiKit.button(this, "返回联机大厅", UiKit.ACCENT);
            done.setOnClickListener(view -> leaveAndShowMenu());
            card.addView(done);
            return card;
        }

        card.addView(UiKit.text(this, "本首结算", 16, UiKit.TEXT, true));
        if (round != null) card.addView(UiKit.text(this, round.optString("title")
                + " · " + difficultyLabel(round.optString("difficulty")), 13, UiKit.TEXT_DIM, false));

        JSONObject you = state.optJSONObject("you");
        int mySeat = you == null ? -1 : you.optInt("seat", -1);

        if (result != null) {
            JSONArray entries = result.optJSONArray("entries");
            if (entries != null) {
                UiKit.divider(this, card);
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject entry = entries.optJSONObject(i);
                    if (entry == null) continue;
                    boolean me = entry.optInt("seat") == mySeat;
                    String flag = isWinner(result, entry.optInt("seat")) ? "  ★" : "";
                    card.addView(UiKit.text(this, (i + 1) + ". " + (me ? "你" : seatName(entry.optInt("seat")))
                            + (entry.optBoolean("stale") ? "（未刷新记录）" : "")
                            + flag, 16, me ? UiKit.ACCENT : UiKit.TEXT, me));
                    card.addView(resultScore(entry));
                }
                UiKit.divider(this, card);
                boolean draw = result.optBoolean("draw");
                boolean iWon = isWinner(result, mySeat);
                String verdict;
                if (iWon) verdict = draw ? "这一首你并列第一" : "这一首你赢了";
                else if (draw) verdict = "这一首有人并列第一，你排第 " + myRank(entries, mySeat);
                else verdict = "这一首你排第 " + myRank(entries, mySeat) + "（落后 " + gapText(entries, mySeat) + "）";
                card.addView(UiKit.text(this, verdict, 15, iWon ? UiKit.OK : UiKit.BAD, true));
            }
        }

        JSONArray standings = state.optJSONArray("standings");
        if (standings != null && standings.length() > 0) {
            UiKit.gap(this, card, 6);
            card.addView(UiKit.label(this, "累计"));
            for (int i = 0; i < standings.length(); i++) {
                JSONObject row = standings.optJSONObject(i);
                if (row == null) continue;
                boolean me = row.optInt("seat") == mySeat;
                card.addView(UiKit.text(this, row.optInt("rank", i + 1) + ". " + (me ? "你" : row.optString("name"))
                        + "  " + formatPercent(row.optDouble("achSum", 0))
                        + " · " + row.optInt("charts", 0) + " 首"
                        + (row.optInt("wins", 0) > 0 ? " · " + row.optInt("wins", 0) + " 胜" : ""),
                        14, me ? UiKit.ACCENT : UiKit.TEXT, me));
            }
        }

        UiKit.gap(this, card, 8);
        Button next = UiKit.button(this, "下一首", UiKit.ACCENT);
        next.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                lastScoreLine = "";
                action("/api/room/next", body(), "正在进入下一首…", null);
            }
        });
        card.addView(next);
        card.addView(UiKit.label(this, "所有人都点「下一首」才会继续"));
        return card;
    }

    /** 打完一首记一首：这里列出本场已经结算过的每一首 */
    private LinearLayout historyCard() {
        if (state == null) return null;
        JSONArray history = state.optJSONArray("history");
        if (history == null || history.length() == 0) return null;

        LinearLayout card = UiKit.card(this);
        card.addView(UiKit.text(this, "本场记录（" + history.length() + " 首）", 15, UiKit.TEXT, true));
        for (int i = 0; i < history.length(); i++) {
            JSONObject item = history.optJSONObject(i);
            if (item == null) continue;
            StringBuilder line = new StringBuilder("第 " + (item.optInt("index", i) + 1) + " 首 " + item.optString("title"));
            JSONArray entries = item.optJSONArray("entries");
            if (entries != null) {
                for (int j = 0; j < entries.length(); j++) {
                    JSONObject entry = entries.optJSONObject(j);
                    if (entry == null) continue;
                    line.append("  ").append(entry.optString("name"))
                            .append(" ").append(formatPercent(entry.optDouble("achievement", 0)));
                }
            }
            if (item.optBoolean("draw", false)) {
                line.append("  平");
            } else {
                line.append("  → ");
                JSONArray winners = item.optJSONArray("winners");
                if (winners != null && winners.length() > 0) {
                    for (int w = 0; w < winners.length(); w++) {
                        if (w > 0) line.append("、");
                        line.append(seatName(winners.optInt(w, -1)));
                    }
                } else {
                    line.append(seatName(item.optInt("winner", -1)));
                }
                line.append(" 胜");
            }
            card.addView(UiKit.text(this, line.toString(), 13, UiKit.TEXT_DIM, false));
        }
        return card;
    }

    private LinearLayout doneCard() {
        LinearLayout card = UiKit.card(this);
        card.addView(UiKit.text(this, "全部结束", 18, UiKit.TEXT, true));

        JSONArray standings = state.optJSONArray("standings");
        JSONObject you = state.optJSONObject("you");
        int mySeat = you == null ? -1 : you.optInt("seat", -1);
        if (standings != null) {
            for (int i = 0; i < standings.length(); i++) {
                JSONObject row = standings.optJSONObject(i);
                if (row == null) continue;
                boolean me = row.optInt("seat") == mySeat;
                card.addView(UiKit.text(this, row.optInt("rank", i + 1) + ". " + (me ? "你" : row.optString("name"))
                        + "  " + formatPercent(row.optDouble("achSum", 0))
                        + " · " + row.optInt("charts", 0) + " 首"
                        + (row.optInt("wins", 0) > 0 ? " · " + row.optInt("wins", 0) + " 胜" : ""),
                        15, me ? UiKit.ACCENT : UiKit.TEXT, me));
            }
        }
        UiKit.gap(this, card, 8);
        Button leave = UiKit.button(this, "回到大厅", UiKit.ACCENT);
        leave.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmLeave();
            }
        });
        card.addView(leave);
        return card;
    }

    // ---------------------------------------------------------------- actions

    private JSONObject body() {
        JSONObject body = new JSONObject();
        try {
            body.put("code", store.room);
            body.put("token", store.token);
        } catch (Exception ignored) {
        }
        return body;
    }

    private boolean savePlayerName() {
        if (!store.accountToken.isEmpty()) return true;
        String name = nameInput.getText().toString().trim();
        if (name.isEmpty()) {
            nameInput.setError("请输入玩家昵称");
            nameInput.requestFocus();
            return false;
        }
        store.name = name;
        store.save();
        return true;
    }

    private void exitLobby() {
        if (store.room.isEmpty()) {
            returnHome();
            return;
        }
        new AlertDialog.Builder(this).setMessage("离开房间并返回游戏首页？")
                .setNegativeButton("取消", null)
                .setPositiveButton("退出", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface dialog, int which) {
                        JSONObject request = body();
                        String url = base() + "/api/room/leave";
                        clearCurrentRoom();
                        new Thread(new Runnable() {
                            @Override public void run() {
                                try { Api.post(url, request); } catch (Exception ignored) { }
                            }
                        }, "adxlink-leave").start();
                        returnHome();
                    }
                }).show();
    }

    private void clearCurrentRoom() {
        Auto.cancel();
        dismissEnteringGame();
        ui.removeCallbacks(pollTick);
        ui.removeCallbacks(autoNextTick);
        store.clearRoom();
        state = null;
        stateRev = -1;
        lastScoreLine = "";
    }

    private void returnHome() {
        Auto.write(this, "adxlink-return-home.txt", "home\n");
        hide();
        LinkApp.refreshGameEntry();
    }

    void onBackPressed() {
        exitLobby();
    }

    private void confirmLeave() {
        new AlertDialog.Builder(this)
                .setMessage("离开房间？")
                .setNegativeButton("取消", null)
                .setPositiveButton("离开", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        JSONObject body = body();
                        final String url = base() + "/api/room/leave";
                        clearCurrentRoom();
                        render();
                        setStatus("已离开房间", UiKit.TEXT_DIM);
                        net.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Api.post(url, body);
                                } catch (Exception ignored) {
                                }
                            }
                        });
                    }
                })
                .show();
    }

    private boolean localResultReady(JSONObject round) {
        File score = new File(charts.filesDir(), "adxlink-round-score.txt");
        try (BufferedReader reader = new BufferedReader(new FileReader(score))) {
            return ("round=" + Auto.roundId(store.room, round.optInt("index", -1))).equals(reader.readLine());
        } catch (java.io.IOException ignored) {
            return false;
        }
    }

    private LinearLayout waitingCard(JSONObject round) {
        LinearLayout card = UiKit.card(this);
        card.addView(UiKit.text(this, round.optString("title"), 21, UiKit.TEXT, true));
        JSONArray reported = round.optJSONArray("submitted");
        JSONArray players = state.optJSONArray("seats");
        int completed = reported == null ? 0 : reported.length();
        int total = players == null ? 0 : players.length();
        card.addView(UiKit.label(this, (round.optBoolean("youSubmitted") ? GameUi.waitingTitle(this) : "正在提交成绩")
                + " · " + completed + " / " + total));
        if (!lastScoreLine.isEmpty()) card.addView(UiKit.label(this, lastScoreLine));
        if (players != null) for (int i = 0; i < players.length(); i++) {
            JSONObject player = players.optJSONObject(i);
            if (player == null) continue;
            boolean finished = false;
            if (reported != null) for (int j = 0; j < reported.length(); j++) {
                if (reported.optInt(j, -1) == player.optInt("seat")) finished = true;
            }
            card.addView(UiKit.label(this, player.optString("name") + (finished ? " · 已完成" : " · 进行中")));
        }
        return card;
    }

    private void openLibrary() {
        if (!hasServer()) return;
        if (library == null) {
            setStatus("正在拉取曲库…", UiKit.TEXT_DIM);
            net.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        final JSONObject response = Api.get(base() + "/api/charts");
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                library = response.optJSONArray("charts");
                                setStatus("曲库 " + (library == null ? 0 : library.length()) + " 首", UiKit.OK);
                                showLibraryDialog();
                            }
                        });
                    } catch (final Exception error) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                setStatus("拉取曲库失败：" + shortMessage(error), UiKit.BAD);
                            }
                        });
                    }
                }
            });
            return;
        }
        showLibraryDialog();
    }

    /** 曲库有近 2000 首，必须能搜：输入框 + 列表过滤 */
    private void showLibraryDialog() {
        showLibraryDialog(false);
    }

    /**
     * 选歌界面（带曲绘）
     * offline=true 是「单机下载」：下完直接放 levels/<曲名>，不打联机标记。
     */
    private void showLibraryDialog(final boolean offline) {
        if (library == null || library.length() == 0) {
            setStatus("服务端的曲库里还没有可用谱面", UiKit.WARN);
            return;
        }

        final List<JSONObject> all = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        for (int i = 0; i < library.length(); i++) {
            JSONObject chart = library.optJSONObject(i);
            if (chart == null) continue;
            all.add(chart);
            String label = labelOf(chart);
            if (offline && charts.isOfflineInstalled(chart.optString("title"))) label = "✓ " + label;
            labels.add(label);
        }
        if (all.isEmpty()) {
            setStatus("曲库是空的", UiKit.WARN);
            return;
        }
        final String[] normalized = new String[labels.size()];
        final double[] highestLevels = new double[labels.size()];
        final boolean[] utageCharts = new boolean[labels.size()];
        for (int i = 0; i < labels.size(); i++) {
            normalized[i] = normalizeForSearch(labels.get(i));
            highestLevels[i] = ChartDifficulty.highestLevel(all.get(i));
            utageCharts[i] = chartDifficulty.isUtage(all.get(i));
        }

        EditText search = UiKit.input(this, "搜索曲名 / 艺术家");
        EditText exact = UiKit.input(this, "定数（如 13.7）");
        exact.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        android.widget.ListView listView = new android.widget.ListView(this);
        final ChartAdapter adapter = new ChartAdapter(this);
        listView.setAdapter(adapter);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 12);
        container.setPadding(pad, pad, pad, 0);
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.addView(search, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams exactParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        exactParams.leftMargin = UiKit.dp(this, 8);
        controls.addView(exact, exactParams);
        Button filter = UiKit.ghost(this, LEVEL_FILTERS[minimumLevelChoice]);
        LinearLayout.LayoutParams filterParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        filterParams.leftMargin = UiKit.dp(this, 8);
        controls.addView(filter, filterParams);
        LinearLayout tabs = new LinearLayout(this);
        Button regular = UiKit.ghost(this, "常规谱面");
        Button utage = UiKit.ghost(this, "宴谱");
        tabs.addView(regular, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams utageParams = new LinearLayout.LayoutParams(0, -2, 1);
        utageParams.leftMargin = UiKit.dp(this, 8);
        tabs.addView(utage, utageParams);
        container.addView(tabs);
        UiKit.gap(this, container, 6);
        container.addView(controls);
        TextView count = UiKit.label(this, "");
        container.addView(count);
        FrameLayout results = new FrameLayout(this);
        results.addView(listView, new FrameLayout.LayoutParams(-1, -1));
        TextView empty = UiKit.label(this, "没有符合条件的曲目");
        results.addView(empty, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        listView.setEmptyView(empty);
        int height = Math.min(400, Math.max(90, getResources().getConfiguration().screenHeightDp - 235));
        container.addView(results, new LinearLayout.LayoutParams(-1, UiKit.dp(this, height)));

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(offline ? "谱面下载（单机游玩用）" : "选择曲目")
                .setView(container)
                .setNegativeButton("取消", null)
                .create();

        Runnable refresh = new Runnable() {
            @Override
            public void run() {
                int minimum = MINIMUM_LEVELS[minimumLevelChoice];
                String exactLevel = ChartDifficulty.normalizeLevel(exact.getText().toString());
                int total = applyChartFilter(search.getText().toString(), exactLevel, all, labels,
                        normalized, highestLevels, utageCharts,
                        !showUtageCharts && exactLevel.isEmpty() ? minimum : -1, adapter);
                count.setText(adapter.getCount() + " / " + total + " 首");
                regular.setTextColor(showUtageCharts ? UiKit.TEXT : UiKit.ACCENT);
                utage.setTextColor(showUtageCharts ? UiKit.ACCENT : UiKit.TEXT);
                regular.setSelected(!showUtageCharts);
                utage.setSelected(showUtageCharts);
                filter.setEnabled(!showUtageCharts && exactLevel.isEmpty());
                listView.setSelection(0);
            }
        };
        refresh.run();
        regular.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                showUtageCharts = false;
                refresh.run();
            }
        });
        utage.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                showUtageCharts = true;
                if (exact.length() == 0) refresh.run();
                else exact.setText("");
            }
        });
        filter.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                new AlertDialog.Builder(LinkActivity.this)
                        .setTitle("按曲目最高难度筛选")
                        .setSingleChoiceItems(LEVEL_FILTERS, minimumLevelChoice, new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface choices, int which) {
                                minimumLevelChoice = which;
                                filter.setText(LEVEL_FILTERS[which]);
                                refresh.run();
                                choices.dismiss();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        android.text.TextWatcher watcher = new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                refresh.run();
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
                dialog.dismiss();
                if (offline) downloadOffline(chart);
                else askDifficulty(chart, ChartDifficulty.normalizeLevel(exact.getText().toString()));
            }
        });

        dialog.show();
    }

    /**
     * 过滤 + 排序：前缀命中 > 词中命中 > 模糊（子序列命中）。
     * 匹配前会把大小写、全半角、空格和标点都抹平，所以 "lancedx" 也能搜到 "LANCE [DX]"。
     */
    private int applyChartFilter(String keyword, String exact, List<JSONObject> all, List<String> labels,
                                 String[] normalized, double[] highestLevels, boolean[] utageCharts,
                                 int minimum, ChartAdapter adapter) {
        String query = normalizeForSearch(keyword);
        final int[] scores = new int[labels.size()];
        List<Integer> matched = new ArrayList<>();
        int categorySize = 0;

        for (int i = 0; i < normalized.length; i++) {
            if (utageCharts[i] != showUtageCharts) continue;
            categorySize++;
            if (minimum >= 0 && highestLevels[i] <= minimum) continue;
            if (!exact.isEmpty() && chartDifficulty.matchingDifficulties(all.get(i), exact).isEmpty()) continue;
            int score = searchScore(normalized[i], query);
            if (score < 0) continue;
            scores[i] = score;
            matched.add(i);
        }

        if (!query.isEmpty()) {
            java.util.Collections.sort(matched, new java.util.Comparator<Integer>() {
                @Override
                public int compare(Integer left, Integer right) {
                    int diff = scores[right] - scores[left];
                    return diff != 0 ? diff : left - right;
                }
            });
        }

        List<JSONObject> visibleCharts = new ArrayList<>(matched.size());
        List<String> visibleLabels = new ArrayList<>(matched.size());
        for (Integer index : matched) {
            visibleCharts.add(all.get(index));
            visibleLabels.add(labels.get(index));
        }
        adapter.setData(visibleCharts, visibleLabels);
        return categorySize;
    }

    private static String normalizeForSearch(String value) {
        if (value == null) return "";
        String text = value.toLowerCase(java.util.Locale.ROOT);
        try {
            text = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC);
        } catch (Exception ignored) {
            // 老系统没有 Normalizer 就算了
        }
        StringBuilder builder = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isLetterOrDigit(c)) builder.append(c);
        }
        return builder.toString();
    }

    /** 不匹配返回 -1；分数越高越靠前 */
    private static int searchScore(String normalized, String query) {
        if (query.isEmpty()) return 1;
        int index = normalized.indexOf(query);
        if (index == 0) return 1000;
        if (index > 0) return 800 - Math.min(index, 300);

        // 模糊：按顺序逐字命中即可
        int cursor = 0;
        int gaps = 0;
        for (int i = 0; i < normalized.length() && cursor < query.length(); i++) {
            if (normalized.charAt(i) == query.charAt(cursor)) cursor++;
            else if (cursor > 0) gaps++;
        }
        if (cursor == query.length()) return Math.max(1, 300 - Math.min(gaps, 280));
        return -1;
    }

    private String labelOf(JSONObject chart) {
        String title = chart.optString("title");
        String artist = chart.optString("artist");
        String source = chart.optString("source");
        StringBuilder builder = new StringBuilder(title);
        if (!artist.isEmpty()) builder.append(" · ").append(artist);
        if (!source.isEmpty()) builder.append("  [").append(source).append("]");
        String text = builder.toString();
        return text.length() > 70 ? text.substring(0, 70) + "…" : text;
    }

    /** 单机下载：下完直接写进 levels/<曲名>，游戏重启后就能玩 */
    private void downloadOffline(final JSONObject chart) {
        if (!hasServer()) return;
        final String chartId = chart.optString("id");
        final String title = chart.optString("title");
        setStatus("正在下载《" + title + "》…", UiKit.TEXT_DIM);
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] data = Api.download(base() + "/api/chart/" + chartId + "/package", null);
                    final int files = charts.installOffline(title, data);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setStatus("已下载《" + title + "》（" + files + " 个文件）—— 重启游戏后出现在曲库里", UiKit.OK);
                        }
                    });
                } catch (final Exception error) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setStatus("下载失败：" + shortMessage(error), UiKit.BAD);
                        }
                    });
                }
            }
        });
    }

    // ------------------------------------------------------------ 房间列表

    private void showRoomList() {
        if (!hasServer()) return;
        final AlertDialog loading = new AlertDialog.Builder(this)
                .setTitle("正在读取房间…")
                .setNegativeButton("取消", null)
                .create();
        loading.show();
        net.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONArray rooms = Api.get(base() + "/api/rooms").optJSONArray("rooms");
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            loading.dismiss();
                            showRoomListDialog(rooms == null ? new JSONArray() : rooms);
                        }
                    });
                } catch (final Exception error) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            loading.dismiss();
                            setStatus("读取房间失败：" + shortMessage(error), UiKit.BAD);
                        }
                    });
                }
            }
        });
    }

    private void showRoomListDialog(JSONArray rooms) {
        if (rooms.length() == 0) {
            setStatus("现在还没有房间，先「建房」吧", UiKit.TEXT_DIM);
            return;
        }
        int joins = 0;
        for (int i = 0; i < rooms.length(); i++) {
            JSONObject room = rooms.optJSONObject(i);
            if (room != null && room.optBoolean("joinable", false)) joins++;
        }

        final List<String> labels = new ArrayList<>();
        final List<String> codes = new ArrayList<>();
        for (int i = 0; i < rooms.length(); i++) {
            JSONObject room = rooms.optJSONObject(i);
            if (room == null) continue;
            String phase = phaseLabel(room.optString("phase"));
            JSONArray players = room.optJSONArray("players");
            StringBuilder names = new StringBuilder();
            if (players != null) {
                for (int j = 0; j < players.length(); j++) {
                    if (j > 0) names.append(" vs ");
                    names.append(players.optString(j));
                }
            }
            boolean joinable = room.optBoolean("joinable", false);
            labels.add(room.optString("code") + "　" + (names.length() == 0 ? "空房" : names.toString())
                    + "　· " + room.optString("mode") + "　· " + phase + (joinable ? "　可加入" : "　对局中"));
            codes.add(room.optString("code"));
        }

        new AlertDialog.Builder(this)
                .setTitle("房间列表（" + labels.size() + " 个，可加入 " + joins + " 个）")
                .setItems(labels.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        joinRoomCode(codes.get(which));
                    }
                })
                .setNegativeButton("关闭", null)
                .setNeutralButton("刷新", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        showRoomList();
                    }
                })
                .show();
    }

    private String phaseLabel(String phase) {
        if ("lobby".equals(phase)) return "等人";
        if ("picking".equals(phase)) return "选谱";
        if ("mirrors".equals(phase)) return "设置镜像";
        if ("playing".equals(phase)) return "对局中";
        if ("settled".equals(phase)) return "结算";
        return "结束";
    }

    private void joinRoomCode(final String code) {
        if (!savePlayerName()) return;
        JSONObject body = new JSONObject();
        try {
            body.put("code", code);
            body.put("name", store.name);
            body.put("supportsMirror", true);
        } catch (Exception ignored) {
        }
        action("/api/room/join", body, "正在加入 " + code + " …", new Callback() {
            @Override
            public void onSuccess(JSONObject response) {
                store.token = response.optString("token", "");
                store.room = response.optJSONObject("state").optString("code", "");
                store.save();
                closedShown = false;
                autoLaunchedRound = -1;

                setStatus("已加入房间 " + store.room, UiKit.OK);
                ui.removeCallbacks(pollTick);
                ui.post(pollTick);
            }
        });
    }

    void accountUpdated() {
        render();
    }

    void acceptInvitedRoom(JSONObject response) {
        JSONObject room = response.optJSONObject("state");
        if (room == null || response.optString("token").isEmpty()) return;
        store.room = room.optString("code");
        store.token = response.optString("token");
        store.save();
        closedShown = false;
        autoLaunchedRound = -1;

        stateRev = -1;
        applyState(response);
        setStatus("已加入房间 " + store.room, UiKit.OK);
        ui.removeCallbacks(pollTick);
        ui.post(pollTick);
    }

    private void askDifficulty(JSONObject chart, String exact) {
        final List<String> labels = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        JSONObject metadata = chartDifficulty.metadataFor(chart);
        for (JSONObject diff : chartDifficulty.matchingDifficulties(chart, exact)) {
            String name = diff.optString("name");
            String label = diff.optString("label", name);
            String level = diff.isNull("level") ? "" : diff.optString("level");
            double constant = metadata == null ? Double.NaN : metadata.optDouble(name);
            if (exact.matches("[0-9]+\\.[0-9]+") && Double.isFinite(constant)) {
                level = String.format(java.util.Locale.ROOT, "%.1f", constant);
            }
            names.add(name);
            labels.add(level.isEmpty() ? label : label + "  " + level);
        }
        if (names.isEmpty()) {
            names.add("master");
            labels.add("Master");
        }
        final JSONObject picked = chart;
        new AlertDialog.Builder(this)
                .setTitle("这次打哪个难度？")
                .setItems(labels.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        pickChart(picked.optString("id"), names.get(which));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickChart(final String chartId, final String difficulty) {
        JSONObject body = body();
        try {
            body.put("chartId", chartId);
            body.put("difficulty", difficulty);
        } catch (Exception ignored) {
        }
        action("/api/room/pick", body, "正在选谱…", new Callback() {
            @Override
            public void onSuccess(JSONObject response) {
                setStatus("已选谱", UiKit.OK);
            }
        });
    }

    private void installChart(final String chartId) {
        if (installingChartId != null) return;
        installingChartId = chartId;
        installProgress = "";
        render();
        final String url = base() + "/api/chart/" + chartId + "/package";
        net.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] data = Api.download(url, new Api.Progress() {
                        @Override
                        public void onProgress(final int done, final int total) {
                            if (total > 0 && (done % (256 * 1024) < 65536)) {
                                final int percent = (int) (done * 100L / total);
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        installProgress = percent + "%";
                                        render();
                                    }
                                });
                            }
                        }
                    });
                    final int files = charts.install(chartId, data);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            installingChartId = null;
                            installProgress = "";
                            setStatus("谱面已安装（" + files + " 个文件），正在进入游戏…", UiKit.OK);
                            render();
                            maybeAutoLaunch();
                        }
                    });
                } catch (final Exception error) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            installingChartId = null;
                            installProgress = "";
                            setStatus("谱面安装失败：" + shortMessage(error), UiKit.BAD);
                            render();
                        }
                    });
                }
            }
        });
    }

    private void launchGame(String chartId) {
        if (enteringDialog != null || !resumed || state == null) return;
        if (Auto.busy()) {
            setStatus("自动开局正在进行，稍等", UiKit.WARN);
            return;
        }
        JSONObject round = state.optJSONObject("round");
        if (round == null || !chartId.equals(round.optString("chartId"))) return;
        final int index = round.optInt("index", -1);
        final String room = store.room;
        final boolean preparing = "preparing".equals(state.optString("phase"));
        LinearLayout message = new LinearLayout(this);
        message.setGravity(Gravity.CENTER_VERTICAL);
        int padding = UiKit.dp(this, 24);
        message.setPadding(padding, UiKit.dp(this, 16), padding, padding);
        ProgressBar progress = new ProgressBar(this);
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(UiKit.ACCENT));
        int size = UiKit.dp(this, 28);
        message.addView(progress, new LinearLayout.LayoutParams(size, size));
        TextView song = UiKit.text(this, round.optString("title"), 15, UiKit.TEXT_DIM, false);
        LinearLayout.LayoutParams songParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        songParams.leftMargin = UiKit.dp(this, 14);
        message.addView(song, songParams);
        final AlertDialog transition = new AlertDialog.Builder(this)
                .setTitle("正在进入游戏…")
                .setView(message)
                .setCancelable(false)
                .show();
        enteringDialog = transition;
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (enteringDialog != transition) return;
                JSONObject current = state == null ? null : state.optJSONObject("round");
                if (!resumed || !room.equals(store.room) || current == null || current.optInt("index", -1) != index
                        || (preparing && !"preparing".equals(state.optString("phase")))) {
                    dismissEnteringGame();
                    return;
                }
                autoLaunchedRound = index;
                startRound(chartId, current);
            }
        }, ENTERING_HINT_MS);
    }

    private void dismissEnteringGame() {
        if (enteringDialog == null) return;
        enteringDialog.dismiss();
        enteringDialog = null;
    }

    private void startRound(String chartId, JSONObject round) {
        preCache = charts.readCache();
        autoSubmitTried = false;
        lastScoreLine = "";
        autoStage = "准备同时开局…";
        note("开始进游戏：第 " + (autoLaunchedRound + 1) + " 首《" + round.optString("title") + "》");
        String difficulty = round.optString("difficulty");
        JSONObject metadata = chartDifficulty.metadataFor(chartId);
        if ("remaster".equals(difficulty) && metadata != null && metadata.has("utageSlot")) difficulty = "utage";
        String roundId = Auto.roundId(store.room, autoLaunchedRound);
        LinkApp.setRoundDisplay(roundId, autoLaunchedRound + 1, state.optInt("totalRounds", 1), chartId, round.optString("title"), round.optString("difficulty"));
        LinkApp.showEntryPage(game, roundId);
        hide();
        Auto.runRound(this, base(), store.room, store.token,
                charts.folderFor(chartId), difficulty, autoLaunchedRound, state.optJSONObject("dan") != null,
                round.optInt("mirror", -1), autoListener,
                new Runnable() {
                    @Override
                    public void run() {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                dismissEnteringGame();
                                if (isDestroyed()) return;
                                if (!roundId.equals(Auto.readStateFile(game, Auto.GAME_READY))) {
                                    LinkApp.finishFailedEntry(roundId);
                                    show(null);
                                }
                            }
                        });
                    }
                });
    }

    /**
     * 把原生层导出的结构/日志传到服务端，省得手动 adb pull。
     * @param only 只传指定文件名（null = 三个都传）
     */
    private void uploadDiagnostics(final String only) {
        if (!hasServer() || store.room.isEmpty()) return;
        final String[] files = { "adxlink-structs.txt", "adxlink-instance.txt", "adxlink-native.log" };
        final String room = store.room;
        io.execute(new Runnable() {
            @Override
            public void run() {
                int uploaded = 0;
                for (String name : files) {
                    if (only != null && !only.equals(name)) continue;
                    try {
                        java.io.File external = getExternalFilesDir(null);
                        java.io.File root = external != null ? external : getFilesDir();
                        java.io.File file = new java.io.File(root, name);
                        if (!file.isFile() || file.length() == 0 || file.length() > 3 * 1024 * 1024) continue;
                        byte[] data = new byte[(int) file.length()];
                        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                            int off = 0;
                            while (off < data.length) {
                                int read = in.read(data, off, data.length - off);
                                if (read <= 0) break;
                                off += read;
                            }
                        }
                        JSONObject body = new JSONObject();
                        body.put("room", room);
                        body.put("name", name);
                        body.put("text", new String(data, java.nio.charset.StandardCharsets.UTF_8));
                        Api.post(base() + "/api/room/log", body);
                        uploaded++;
                    } catch (Exception ignored) {
                        // 单个文件失败不影响别的
                    }
                }
                final int count = uploaded;
                if (count > 0) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setStatus("已上传 " + count + " 个诊断文件到服务端", UiKit.OK);
                        }
                    });
                }
            }
        });
    }

    private String deviceAbi() {
        try {
            String[] abis = android.os.Build.SUPPORTED_ABIS;
            return abis != null && abis.length > 0 ? abis[0] : String.valueOf(android.os.Build.CPU_ABI);
        } catch (Throwable ignored) {
            return "?";
        }
    }

    /** 看 APK 实际运行的 ABI（雷电这类 x86 模拟器用 ARM 翻译层跑 arm64 包） */
    private boolean isArmDevice() {
        try {
            String abi = primaryAbi();
            if (abi == null || abi.isEmpty()) abi = deviceAbi();
            return abi != null && abi.startsWith("arm");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** primaryCpuAbi 是 @hide 字段，反射拿 */
    private String primaryAbi() {
        try {
            java.lang.reflect.Field field = android.content.pm.ApplicationInfo.class.getField("primaryCpuAbi");
            Object value = field.get(getApplicationInfo());
            return value == null ? null : value.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void autoSubmitIfNeeded() {
        if (state == null || autoSubmitTried) return;
        JSONObject round = state.optJSONObject("round");
        if (round == null || !"playing".equals(round.optString("status"))
                || round.optBoolean("youSubmitted")) return;

        File score = new File(charts.filesDir(), "adxlink-round-score.txt");
        String id = Auto.roundId(store.room, round.optInt("index", -1));
        JSONObject body = body();
        try (BufferedReader reader = new BufferedReader(new FileReader(score))) {
            if (!("round=" + id).equals(reader.readLine())) return;
            String achievement = reader.readLine();
            String dxScore = reader.readLine();
            if (achievement == null || !achievement.startsWith("achievement=")
                    || dxScore == null || !dxScore.startsWith("dxScore=")) return;
            body.put("roundIndex", round.optInt("index", -1));
            body.put("startAt", round.optLong("startAt", 0));
            body.put("achievement", Double.parseDouble(achievement.substring(12)));
            body.put("dxScore", Integer.parseInt(dxScore.substring(8)));
            if (state.optJSONObject("dan") != null) {
                String[] labels = {"great", "good", "miss"};
                for (String label : labels) {
                    String value = reader.readLine();
                    if (value == null || !value.startsWith(label + "=")) return;
                    int count = Integer.parseInt(value.substring(label.length() + 1));
                    if (count < 0) {
                        autoSubmitTried = true;
                        setStatus("本首判定统计读取失败，无法结算段位。可退出后重试。", UiKit.BAD);
                        return;
                    }
                    body.put(label, count);
                }
            }
        } catch (Exception error) {
            return;
        }

        autoSubmitTried = true;
        action("/api/room/round-result", body, null, new Callback() {
            @Override
            public void onSuccess(JSONObject response) {
                JSONObject accepted = response.optJSONObject("score");
                if (accepted != null) {
                    lastScoreLine = "本次：" + formatPercent(accepted.optDouble("achievement"))
                            + " · DX " + accepted.optInt("dxScore");
                }
                render();
            }

            @Override
            public boolean onError(String reason, Exception error) {
                autoSubmitTried = false;
                return false;
            }
        });
    }

    private void submitScore(final JSONObject round, final boolean auto) {
        byte[] cache = charts.readCache();
        if (cache == null) {
            if (auto) {
                setStatus("没读到 ADX 的成绩缓存（files/cache），可以手动填写成绩", UiKit.WARN);
            } else {
                setStatus("没读到 ADX 的成绩缓存", UiKit.BAD);
            }
            return;
        }
        final String cacheB64 = Base64.encodeToString(cache, Base64.NO_WRAP);
        final String preB64 = preCache == null ? null : Base64.encodeToString(preCache, Base64.NO_WRAP);

        JSONObject body = body();
        try {
            body.put("cache", cacheB64);
            if (preB64 != null) body.put("preCache", preB64);
            body.put("title", round.optString("title"));
            body.put("difficulty", round.optString("difficulty"));
        } catch (Exception ignored) {
        }

        setStatus("正在读取并上报成绩…", UiKit.TEXT_DIM);
        action("/api/room/score", body, null, new Callback() {
            @Override
            public void onSuccess(JSONObject response) {
                // 报过了就把「这一首打完了」的标记清掉，免得下一首开局又被它触发一次
                //noinspection ResultOfMethodCallIgnored
                new File(charts.filesDir(), "adxlink-round-end.txt").delete();
                JSONObject score = response.optJSONObject("score");
                if (score != null) {
                    String achievement = formatPercent(score.optDouble("achievement", 0));
                    String difficulty = difficultyLabel(score.optString("difficulty"));
                    lastScoreLine = "本次：" + achievement + " · " + difficulty
                            + (score.optBoolean("stale") ? "（低于历史最佳，显示的是历史记录）" : "");
                    setStatus("已上报 " + achievement, UiKit.OK);
                } else {
                    setStatus("已上报", UiKit.OK);
                }
                render();
            }

            @Override
            public boolean onError(String reason, Exception error) {
                if ("record_not_found".equals(reason)) {
                    setStatus("缓存里没找到这首歌的成绩：确认打完了，或者手动填写", UiKit.WARN);
                    if (!auto) askManualScore(round);
                    else askManualScore(round);
                    return true;
                }
                return false;
            }
        });
    }

    private void askManualScore(final JSONObject round) {
        final EditText input = new EditText(this);
        input.setHint("达成率，例如 98.7654");
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        new AlertDialog.Builder(this)
                .setTitle("手动填写成绩")
                .setMessage(round.optString("title") + " · " + difficultyLabel(round.optString("difficulty")))
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("上报", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        String text = input.getText().toString().trim();
                        if (text.isEmpty()) return;
                        JSONObject body = body();
                        try {
                            body.put("achievement", Double.parseDouble(text));
                            body.put("title", round.optString("title"));
                            body.put("difficulty", round.optString("difficulty"));
                            body.put("manual", true);
                        } catch (Exception ignored) {
                            return;
                        }
                        action("/api/room/score", body, "正在上报…", new Callback() {
                            @Override
                            public void onSuccess(JSONObject response) {
                                setStatus("已手动上报", UiKit.OK);
                                render();
                            }
                        });
                    }
                })
                .show();
    }

    // ---------------------------------------------------------------- helpers

    private abstract static class Callback {
        abstract void onSuccess(JSONObject response);

        boolean onError(String reason, Exception error) {
            return false;
        }
    }

    private String seatName(int seat) {
        JSONArray seats = state == null ? null : state.optJSONArray("seats");
        if (seats != null) {
            for (int i = 0; i < seats.length(); i++) {
                JSONObject row = seats.optJSONObject(i);
                if (row != null && row.optInt("seat") == seat) {
                    String name = row.optString("name");
                    JSONObject you = state.optJSONObject("you");
                    if (you != null && you.optInt("seat", -1) == seat) return "你";
                    return name;
                }
            }
        }
        return seat >= 0 ? "玩家" + (seat + 1) : "其他人";
    }

    private String difficultyLabel(String name) {
        if (name == null) return "";
        switch (name) {
            case "basic": return "Basic";
            case "advanced": return "Advanced";
            case "expert": return "Expert";
            case "master": return "Master";
            case "remaster": return "Re:Master";
            default: return name;
        }
    }

    private String formatPercent(double value) {
        if (!(value > 0)) return "—";
        return String.format(java.util.Locale.US, "%.4f%%", value);
    }

    private LinearLayout resultScore(JSONObject entry) {
        double rate = entry.optDouble("achievement", 0);
        return DxArt.score(this, rate, entry.optInt("dxScore"), String.format(java.util.Locale.US, "%.4f%%", rate));
    }

    /** 3/4 人房可能有并列第一，所以赢家是一个数组 */
    private boolean isWinner(JSONObject result, int seat) {
        JSONArray winners = result.optJSONArray("winners");
        if (winners != null) {
            for (int i = 0; i < winners.length(); i++) {
                if (winners.optInt(i, -1) == seat) return true;
            }
            return false;
        }
        return result.optInt("winner", -1) == seat;
    }

    /** 这一首排第几（成绩并列就并列名次） */
    private int myRank(JSONArray entries, int mySeat) {
        double mine = 0;
        int mineDx = 0;
        int better = 0;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            if (entry.optInt("seat") == mySeat) {
                mine = entry.optDouble("achievement", 0);
                mineDx = entry.optInt("dxScore", 0);
            }
        }
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            if (entry.optDouble("achievement", 0) > mine
                    || (entry.optDouble("achievement", 0) == mine && entry.optInt("dxScore", 0) > mineDx)) {
                better++;
            }
        }
        return better + 1;
    }

    private String gapText(JSONArray entries, int mySeat) {
        double mine = 0;
        double best = 0;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            if (entry.optInt("seat") == mySeat) mine = entry.optDouble("achievement", 0);
            best = Math.max(best, entry.optDouble("achievement", 0));
        }
        return String.format(java.util.Locale.US, "%.4f%%", Math.max(0, best - mine));
    }

    private String reasonOf(Exception error) {
        if (error instanceof Api.ApiException) return ((Api.ApiException) error).reason();
        return null;
    }

    private String shortMessage(Exception error) {
        String message = error.getMessage();
        if (message == null) message = error.getClass().getSimpleName();
        if (error instanceof java.net.SocketTimeoutException) return "服务器响应超时";
        if (error instanceof java.io.EOFException
                || message.startsWith("unexpected end of stream")) return "服务器连接中途断开";
        return message.length() > 120 ? message.substring(0, 120) + "…" : message;
    }

    void destroy() {
        destroyed = true;
        pause();
        dismissEnteringGame();
        if (social != null) social.destroy();
        ui.removeCallbacksAndMessages(null);
        net.shutdownNow();
        io.shutdownNow();
        if (page.getParent() instanceof ViewGroup) ((ViewGroup) page.getParent()).removeView(page);
    }

    void exportB50(final String name, final JSONObject rating) {
        if (exportingB50) return;
        exportingB50 = true;
        setStatus("正在生成 B50 图片…", UiKit.TEXT_DIM);
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    final File file = B50Image.create(LinkActivity.this, name, rating);
                    android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
                    options.inSampleSize = 2;
                    final android.graphics.Bitmap preview = BitmapFactory.decodeFile(file.getPath(), options);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exportingB50 = false;
                            if (isFinishing() || isDestroyed() || !visible) return;
                            setStatus("", UiKit.TEXT_DIM);
                            showB50Preview(file, preview);
                        }
                    });
                } catch (Exception error) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exportingB50 = false;
                            if (!isDestroyed()) setStatus("生成 B50 图片失败，请重试", UiKit.BAD);
                        }
                    });
                }
            }
        });
    }

    private void showB50Preview(final File file, android.graphics.Bitmap preview) {
        ImageView picture = new ImageView(this);
        picture.setAdjustViewBounds(true);
        picture.setImageBitmap(preview);
        picture.setContentDescription("B50 成绩图片");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(picture, new ViewGroup.LayoutParams(-1, -2));
        new AlertDialog.Builder(this).setTitle("B50 图片").setView(scroll)
                .setNegativeButton("关闭", null)
                .setNeutralButton("保存 PNG", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface dialog, int which) { saveB50(file); }
                })
                .setPositiveButton("分享", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface dialog, int which) { shareB50(file); }
                }).show();
    }

    private void saveB50(File file) {
        Intent save = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        save.addCategory(Intent.CATEGORY_OPENABLE);
        save.setType("image/png");
        save.putExtra(Intent.EXTRA_TITLE, "AstroDX-B50.png");
        try {
            pendingB50 = file;
            host.startActivityForResult(save, SAVE_B50);
        } catch (android.content.ActivityNotFoundException error) {
            pendingB50 = null;
            setStatus("无法打开系统文件选择器", UiKit.BAD);
        }
    }

    private void shareB50(File file) {
        android.net.Uri uri = new android.net.Uri.Builder().scheme("content")
                .authority("com.keiwando.nativefileso." + getPackageName() + ".fileprovider")
                .appendPath("cache_files").appendPath("b50-images").appendPath(file.getName()).build();
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("image/png");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.setClipData(android.content.ClipData.newRawUri("AstroDX B50", uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, "分享 B50 图片"));
    }

    void saveInstanceState(Bundle state) {
        state.putBoolean("danMenu", danMenu);
        state.putInt("selectedTier", selectedTier);
        state.putBoolean("visible", visible);
        if (pendingB50 != null) state.putString("pendingB50", pendingB50.getName());
    }

    void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != SAVE_B50) return;
        final File file = pendingB50;
        pendingB50 = null;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null || file == null) return;
        final android.net.Uri destination = data.getData();
        io.execute(new Runnable() {
            @Override public void run() {
                boolean saved = false;
                try (InputStream input = new java.io.FileInputStream(file);
                     java.io.OutputStream output = getContentResolver().openOutputStream(destination, "wt")) {
                    if (output == null) throw new java.io.IOException("无法打开保存位置");
                    byte[] buffer = new byte[8192];
                    for (int length; (length = input.read(buffer)) != -1;) output.write(buffer, 0, length);
                    output.flush();
                    saved = true;
                } catch (Exception ignored) {
                    saved = false;
                }
                final boolean result = saved;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (!isDestroyed()) setStatus(result ? "B50 图片已保存" : "保存失败，请重试", result ? UiKit.OK : UiKit.BAD);
                    }
                });
            }
        });
    }
}
