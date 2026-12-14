package com.adxlink;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Connects the game Activity to the AstroDX Unity thread. */
public class LinkApp extends Application {

    private static final long TICK_MS = 250;
    private static final long STARTUP_TICK_MS = 100;
    private static final long COLD_START_GRACE_MS = 5500;

    /** home / other / ? / off */
    private static volatile String scene = "?";
    private static volatile boolean nativeReady;
    private static volatile boolean resumed;

    private static String outDir;

    private static android.app.Activity unityActivity;
    private static Object unityPlayer;
    private static Method invokeOnMainThread;
    private static boolean unityBindingWarning;
    private static boolean tickPending;
    private static Handler ticker;
    private static boolean returnedForResult;
    private static View entryPage;
    private static String enteringRound;
    private static String displayRound;
    private static int trackNumber;
    private static int trackCount;
    private static View trackHud;

    private static String displayChart, displayTitle, displayDifficulty;

    static void setRoundDisplay(String id, int number, int total, String chart, String title, String difficulty) {
        displayChart = chart;
        displayTitle = title;
        displayDifficulty = difficulty;
        clearTrackHud();
        displayRound = id;
        trackNumber = number;
        trackCount = total;
    }

    private static void clearTrackHud() {
        if (trackHud != null && trackHud.getParent() instanceof ViewGroup) {
            ((ViewGroup) trackHud.getParent()).removeView(trackHud);
        }
        trackHud = null;
    }
    private static final Runnable checkEntry = new Runnable() {
        @Override public void run() {
            if (entryPage == null) return;
            if (!autoBusy(new File(outDir))
                    || enteringRound.equals(Auto.readStateFile(appContext, Auto.GAME_READY))) {
                hideEntryPage();
            } else {
                ticker.postDelayed(this, 200);
            }
        }
    };
    private static Context appContext;

    static String scene() {
        return scene;
    }

    static boolean nativeReady() {
        return nativeReady;
    }

    /** 游戏界面是否在前台（悬浮卡片的显示条件之一） */
    static boolean gameResumed() {
        return resumed;
    }


    static File filesRoot(Context context) {
        File external = context.getExternalFilesDir(null);
        return external != null ? external : context.getFilesDir();
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        if (isSideProcess()) return;
        try {
            outDir = filesRoot(base).getAbsolutePath();
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        appContext = this;
        if (outDir == null) return;
        final File root = new File(outDir);
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (version.startsWith("2.0.0.beta.6.patch.5-")) LocalScores.backUpIncompatibleCache(root);
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
        }

        // 逃生开关：真出问题时在 files/ 下放 adxlink-native-off，游戏就完全不带原生层
        if (new File(root, "adxlink-native-off").isFile()) {
            scene = "off";
            android.util.Log.i("ADXLINK", "原生层被 adxlink-native-off 关闭");
            return;
        }
        if (!isArmDevice()) {
            android.util.Log.i("ADXLINK", "非 arm 设备，跳过原生层：" + android.os.Build.SUPPORTED_ABIS[0]);
            return;
        }

        ticker = new Handler(Looper.getMainLooper());
        // A task can reach UnityMain before the managed runtime is safe to call.
        final long earliestNativeTick = android.os.SystemClock.uptimeMillis() + COLD_START_GRACE_MS;
        Runnable gameTick = new Runnable() {
            @Override public void run() {
                if (!resumed || unityActivity == null || "off".equals(scene)) return;
                if (!nativeReady) {
                    try {
                        System.loadLibrary("adxlink");
                        nativeInit(outDir);
                        nativeReady = true;
                        android.util.Log.i("ADXLINK", "原生层已加载");
                    } catch (LinkageError | RuntimeException error) {
                        android.util.Log.w("ADXLINK", "原生库加载失败", error);
                        scene = "off";
                        hideEntryPage();
                        return;
                    }
                }
                if (unityPlayer == null) bindUnityPlayer(unityActivity);
                queueGameTick();
                ticker.postDelayed(this, nextTickDelay(root));
            }
        };

        // 只有游戏界面在前台时才碰 il2cpp：Unity 一旦退到后台还被调运行时接口，容易出怪问题
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(android.app.Activity activity) {
                if (activity.getClass().getName().contains("UnityPlayerActivity") && !"off".equals(scene)) {
                    resumed = true;
                    scene = "?";
                    unityActivity = activity;
                    showEntryPage(activity);
                    ticker.removeCallbacks(gameTick);
                    ticker.postAtTime(gameTick, Math.max(android.os.SystemClock.uptimeMillis(), earliestNativeTick));
                }
            }

            @Override
            public void onActivityPaused(android.app.Activity activity) {
                if (activity == unityActivity) {
                    resumed = false;
                    ticker.removeCallbacks(gameTick);
                    unityActivity = null;
                    clearTrackHud();
                    unityPlayer = null;
                    hideEntryPage();
                    GameEntry.hide();
                }
            }

            @Override
            public void onActivityCreated(android.app.Activity activity, android.os.Bundle state) {
            }

            @Override
            public void onActivityStarted(android.app.Activity activity) {
            }

            @Override
            public void onActivityStopped(android.app.Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(android.app.Activity activity, android.os.Bundle state) {
            }

            @Override
            public void onActivityDestroyed(android.app.Activity activity) {
            }
        });

    }

    private static void bindUnityPlayer(android.app.Activity activity) {
        try {
            ClassLoader loader = activity.getClassLoader();
            Class<?> activityType = loader.loadClass("com.unity3d.player.UnityPlayerActivity");
            Field player = activityType.getDeclaredField("mUnityPlayer");
            player.setAccessible(true);
            Class<?> playerType = loader.loadClass("com.unity3d.player.UnityPlayer");
            invokeOnMainThread = playerType.getDeclaredMethod("invokeOnMainThread", Runnable.class);
            invokeOnMainThread.setAccessible(true);
            unityPlayer = player.get(activity);
        } catch (ReflectiveOperationException | RuntimeException error) {
            if (!unityBindingWarning) {
                unityBindingWarning = true;
                android.util.Log.e("ADXLINK", "无法连接 Unity 游戏线程", error);
            }
        }
    }

    private static void queueGameTick() {
        if (tickPending || unityPlayer == null || invokeOnMainThread == null) return;
        final android.app.Activity activity = unityActivity;
        tickPending = true;
        try {
            invokeOnMainThread.invoke(unityPlayer, new Runnable() {
                @Override
                public void run() {
                    String next = null;
                    try {
                        if (resumed) next = nativeTick();
                    } catch (RuntimeException error) {
                        android.util.Log.e("ADXLINK", "游戏线程任务出错", error);
                    } finally {
                        final String detectedScene = next;
                        ticker.post(new Runnable() {
                            @Override
                            public void run() {
                                tickPending = false;
                                if (!resumed || unityActivity != activity) return;
                                if (detectedScene != null && !detectedScene.equals(scene)) {
                                    scene = detectedScene;
                                    onSceneChanged(detectedScene);
                                }
                                if (entryPage != null && "playing".equals(detectedScene)
                                        && enteringRound.equals(Auto.readStateFile(activity, Auto.GAME_READY))) {
                                    hideEntryPage();
                                }
                                updateEntry();
                            }
                        });
                    }
                }
            });
        } catch (ReflectiveOperationException | RuntimeException error) {
            tickPending = false;
            unityPlayer = null;
            android.util.Log.e("ADXLINK", "无法提交 Unity 游戏任务", error);
        }
    }

    private static void showEntryPage(Activity activity) {
        if (entryPage != null || "off".equals(scene) || !autoBusy(new File(outDir))) return;
        String round = Auto.readStateFile(activity, Auto.ENTRY_REQUEST);
        if (round.isEmpty() || round.equals(Auto.readStateFile(activity, Auto.GAME_READY))) return;
        showEntryPage(activity, round);
    }

    static void showEntryPage(Activity activity, String round) {
        if (entryPage != null) return;
        FrameLayout page = new FrameLayout(activity);
        page.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF10172A, 0xFF253854}));
        page.setClickable(true);
        LinearLayout center = new LinearLayout(activity);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        if (round.equals(displayRound)) {
            View song = SongCard.entry(activity, displayChart, displayTitle, displayDifficulty, trackNumber);
            center.addView(song, new LinearLayout.LayoutParams(-2, -2));
            song.setAlpha(0f);
            song.animate().alpha(1f).setDuration(240).start();
        } else {
            center.addView(new ProgressBar(activity));
        }
        page.addView(center, new FrameLayout.LayoutParams(-1, -1));
        GameEntry.hide();
        activity.addContentView(page, new ViewGroup.LayoutParams(-1, -1));
        entryPage = page;
        enteringRound = round;
        ticker.postDelayed(checkEntry, 200);
    }

    static void finishFailedEntry(String round) {
        if (round.equals(displayRound)) displayRound = null;
        if (round.equals(enteringRound)) hideEntryPage();
    }

    private static void hideEntryPage() {
        if (entryPage == null) return;
        ticker.removeCallbacks(checkEntry);
        if (entryPage.getParent() instanceof ViewGroup) {
            ((ViewGroup) entryPage.getParent()).removeView(entryPage);
        }
        entryPage = null;
        enteringRound = null;
    }

    private static void onSceneChanged(String to) {
        if ("round_results".equals(to) || "results".equals(to) || (trackHud != null && !"playing".equals(to))) {
            clearTrackHud();
            displayRound = null;
        }
        if ("playing".equals(to)) returnedForResult = false;
        if (!"round_results".equals(to) || returnedForResult) return;
        LobbyHost host = LobbyHost.find(unityActivity);
        if (host != null) returnedForResult = host.showResult();
    }

    /** 大厅那边是不是正在跑自动开局（「下一首」刚触发） */
    private static boolean autoBusy(File root) {
        try {
            File file = new File(root, Auto.ENTRY_REQUEST);
            if (!file.isFile()) return false;
            return System.currentTimeMillis() - file.lastModified() < 180000;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long nextTickDelay(File root) {
        if ("?".equals(scene) || scene.endsWith("_wait")) return STARTUP_TICK_MS;
        try {
            File file = new File(root, "adxlink-start-at.txt");
            if (file.isFile() && file.length() < 256) {
                java.io.BufferedReader reader = new BufferedReader(new FileReader(file));
                String line = reader.readLine();
                reader.close();
                if (line != null && line.startsWith("targetBootMs=")) {
                    long target = Long.parseLong(line.substring(13).trim());
                    long left = target - android.os.SystemClock.elapsedRealtime();
                    if (left > -1500 && left < 1200) return 8;
                    if (left >= 1200 && left < 20000) return 50;
                }
            }
        } catch (Throwable ignored) {
            // 读不到就按正常节奏走
        }
        // 打歌时联机层没有任何事要做，把拍子放慢，别跟游戏抢主线程
        if ("playing".equals(scene)) return 650;
        if ("results".equals(scene) || "round_results".equals(scene)) return 150;
        if (entryPage != null && new File(root, "adxlink-start.txt").isFile()) return 50;
        return TICK_MS;
    }

    /**
     * 游戏内那张卡片什么时候露出来：
     *   只在 ADX 自己停着的时候 —— 打歌、进曲库、开大厅都收起来。
     */
    static void refreshGameEntry() {
        if (unityActivity != null) updateEntry();
    }

    private static void updateEntry() {
        if (entryPage != null) return;
        LobbyHost host = LobbyHost.find(unityActivity);
        if (unityActivity != null && displayRound != null && "playing".equals(scene) && (host == null || !host.isLobbyVisible())) {
            if (trackHud == null && displayRound.equals(Auto.readStateFile(unityActivity, Auto.GAME_READY))) {
                trackHud = DxArt.track(unityActivity, trackNumber, trackCount, DxArt.partner(unityActivity));
                FrameLayout.LayoutParams hud = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
                hud.topMargin = UiKit.dp(unityActivity, 6);
                hud.rightMargin = UiKit.dp(unityActivity, 10);
                unityActivity.addContentView(trackHud, hud);
            }
        } else {
            clearTrackHud();
        }
        if (host != null && host.isLobbyVisible()) {
            GameEntry.hide();
        } else if ("home".equals(scene)) {
            GameEntry.show(unityActivity);
            GameAccount.refresh(unityActivity);
        } else if (unityActivity != null && "library".equals(scene) && !autoBusy(new File(outDir))) {
            GameEntry.showUpload(unityActivity);
        } else {
            GameEntry.hide();
        }
    }

    /** x86 模拟器（雷电/蓝叠等）跑的是 ARM 翻译层，注入 ARM 原生库没有意义还可能崩 */
    private boolean isArmDevice() {
        try {
            // 看「这个 APK 实际以哪个 ABI 运行」，而不是设备的 CPU：
            // 雷电这类 x86 模拟器会用 ARM 翻译层跑 arm64 包，primaryCpuAbi 仍是 arm64-v8a
            String abi = primaryAbi();
            if (abi == null || abi.isEmpty()) {
                abi = android.os.Build.SUPPORTED_ABIS != null && android.os.Build.SUPPORTED_ABIS.length > 0
                        ? android.os.Build.SUPPORTED_ABIS[0] : android.os.Build.CPU_ABI;
            }
            return abi != null && abi.startsWith("arm");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** primaryCpuAbi 是 @hide 字段，只能反射拿 */
    private String primaryAbi() {
        try {
            android.content.pm.ApplicationInfo info = getApplicationInfo();
            java.lang.reflect.Field field = android.content.pm.ApplicationInfo.class.getField("primaryCpuAbi");
            Object value = field.get(info);
            return value == null ? null : value.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 大厅跑在 :link 进程，同一个 Application 也会被创建，要跳过 */
    private boolean isSideProcess() {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new FileReader("/proc/self/cmdline"));
            String line = reader.readLine();
            return line != null && line.contains(":");
        } catch (Exception ignored) {
            return false;
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                    // 忽略
                }
            }
        }
    }

    static native void nativeInit(String outDir);

    static native String nativeTick();

}
