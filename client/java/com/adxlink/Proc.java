package com.adxlink;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;


/** Brings the existing AstroDX activity to the foreground for a round. */
final class Proc {
    private Proc() {}

    /** 拉起 Unity 主 Activity */
    static void launchGame(Context context) throws Exception {
        String pkg = context.getPackageName();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.setClassName(pkg, "com.unity3d.player.UnityPlayerActivity");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            context.startActivity(intent);
            return;
        } catch (Exception first) {
            // 兜底：用 Launcher Intent
            Intent fallback = context.getPackageManager().getLaunchIntentForPackage(pkg);
            if (fallback == null) throw first;
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
        }
    }

    /**
     * 把游戏那个任务挪到最前面。
     *
     * 从游戏里的「联机」卡片进大厅时，游戏的任务还在后台；如果不主动挪上来，
     * 游戏虽然起来了却停在后台（Unity 一暂停就不再跑 nativeTick），
     * 表现就是「两边都选完歌，什么也没发生」。
     */
    static boolean bringGameToFront(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            java.util.List<ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null) return false;
            for (ActivityManager.AppTask task : tasks) {
                ActivityManager.RecentTaskInfo info;
                try {
                    info = task.getTaskInfo();
                } catch (Exception ignored) {
                    continue;
                }
                if (info == null || info.baseIntent == null) continue;
                android.content.ComponentName component = info.baseIntent.getComponent();
                if (component == null) continue;
                if (!component.getClassName().contains("UnityPlayerActivity")) continue;
                task.moveToFront();
                return true;
            }
        } catch (Throwable ignored) {
            // 挪不上来也没关系：startActivity 本身通常已经把游戏带到前台了
        }
        return false;
    }

    static String appLabel(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(context.getPackageName(), 0);
            return String.valueOf(pm.getApplicationLabel(info));
        } catch (Exception e) {
            return "AstroDX";
        }
    }
}
