package com.adxlink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public final class UpdateActivity extends Activity {
    private static final int INSTALL_APK = 500;
    private static final int INSTALL_SOURCE_SETTINGS = 501;
    private static final String APK_TYPE = "application/vnd.android.package-archive";
    private static final long MAX_SIZE = 512L * 1024 * 1024;
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private TextView status;
    private Button update;
    private ProgressBar progress;
    private PackageInfo installed;
    private Release release;
    private File pending;
    private boolean resumed;
    private boolean installOnResume;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            String name = state.getString("verifiedUpdate", "");
            if (name.matches("adxlink-update-[0-9]+\\.apk")) {
                File apk = new File(getCacheDir(), name);
                if (apk.isFile()) pending = apk;
            }
        }
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        int inset = UiKit.dp(this, 24);
        screen.setPadding(inset, inset, inset, inset);
        screen.setBackgroundColor(UiKit.BG);
        Button back = UiKit.ghost(this, "返回");
        back.setOnClickListener(v -> finish());
        screen.addView(back, new LinearLayout.LayoutParams(-2, -2));
        screen.addView(UiKit.text(this, "在线更新", 24, UiKit.TEXT, true));
        status = UiKit.label(this, "");
        screen.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(android.view.View.GONE);
        screen.addView(progress);
        update = UiKit.button(this, "检查更新", UiKit.ACCENT);
        update.setOnClickListener(v -> {
            if (pending != null) installWhenResumed();
            else if (release == null) check();
            else download(release);
        });
        screen.addView(update, new LinearLayout.LayoutParams(-2, -2));
        setContentView(screen);
        try {
            installed = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_SIGNATURES);
            if (pending == null) check();
            else installationPending("更新包已校验，可以继续安装。");
        } catch (PackageManager.NameNotFoundException error) {
            status.setText("无法读取当前版本");
            update.setEnabled(false);
        }
    }

    private void check() {
        if (installed == null) return;
        release = null;
        update.setEnabled(false);
        status.setText("当前 " + installed.versionName + " · 正在检查更新…");
        work.execute(() -> {
            try {
                Release latest = new Release(Api.get(Defaults.DEFAULT_SERVER + "/updates/latest.json"));
                showIfOpen(() -> {
                    update.setEnabled(true);
                    if (latest.code <= installed.versionCode) {
                        status.setText("当前 " + installed.versionName + " · 已是最新版本");
                        update.setText("重新检查");
                        return;
                    }
                    release = latest;
                    status.setText("当前 " + installed.versionName + "\n新版本 " + latest.version
                            + (latest.notes.isEmpty() ? "" : "\n" + latest.notes));
                    update.setText("立即更新");
                });
            } catch (Exception error) {
                showIfOpen(() -> {
                    status.setText("检查更新失败，请重试");
                    update.setEnabled(true);
                    update.setText("重新检查");
                });
            }
        });
    }

    private void download(Release selected) {
        update.setEnabled(false);
        progress.setProgress(0);
        progress.setVisibility(android.view.View.VISIBLE);
        status.setText("正在下载 " + selected.version);
        work.execute(() -> {
            File apk = null;
            try {
                apk = File.createTempFile("adxlink-update-", ".apk", getCacheDir());
                fetchApk(selected, apk);
                PackageInfo archive = getPackageManager().getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
                if (archive == null || !getPackageName().equals(archive.packageName) || archive.versionCode != selected.code
                        || archive.signatures == null || archive.signatures.length == 0
                        || !Arrays.equals(installed.signatures, archive.signatures)) {
                    throw new IOException("APK 签名或版本不一致");
                }
                File verified = apk;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        verified.delete();
                        return;
                    }
                    progress.setVisibility(android.view.View.GONE);
                    pending = verified;
                    status.setText("更新包已校验，正在打开系统安装确认…");
                    installWhenResumed();
                });
            } catch (Exception error) {
                if (apk != null) apk.delete();
                showIfOpen(() -> {
                    progress.setVisibility(android.view.View.GONE);
                    status.setText("更新包下载或校验失败，请重试");
                    update.setEnabled(true);
                });
            }
        });
    }

    private boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
    }

    private void installWhenResumed() {
        installOnResume = !resumed;
        if (resumed) installUpdate();
    }

    private void installUpdate() {
        if (pending == null || !pending.isFile()) {
            pending = null;
            status.setText("更新包已被清理，请重新下载。");
            update.setText(release == null ? "检查更新" : "立即更新");
            update.setEnabled(true);
            return;
        }
        if (!canInstall()) {
            installationPending("首次更新需要允许 ADX 安装更新包。");
            new AlertDialog.Builder(this)
                    .setTitle("允许安装更新")
                    .setMessage("在系统设置中开启「允许来自此来源」，返回后会弹出安装确认。")
                    .setNegativeButton("稍后", null)
                    .setPositiveButton("去开启", (dialog, button) -> openInstallSettings())
                    .show();
            return;
        }

        Uri uri = updateUri(pending);
        Intent install = new Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, APK_TYPE)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        install.setClipData(ClipData.newRawUri("AstroDX update", uri));
        update.setEnabled(false);
        try {
            ResolveInfo target = getPackageManager().resolveActivity(install, PackageManager.MATCH_DEFAULT_ONLY);
            if (target == null) throw new android.content.ActivityNotFoundException();
            String installer = target.activityInfo.packageName;
            install.setPackage(installer);
            // The installer stages the APK in a second activity.
            grantUriPermission(installer, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(install, INSTALL_APK);
        } catch (android.content.ActivityNotFoundException | SecurityException error) {
            revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            installationPending("系统安装器暂时无法打开。");
        }
    }

    private Uri updateUri(File apk) {
        return new Uri.Builder().scheme("content")
                .authority("com.keiwando.nativefileso." + getPackageName() + ".fileprovider")
                .appendPath("cache_files").appendPath(apk.getName()).build();
    }

    private void openInstallSettings() {
        Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", getPackageName(), null));
        try {
            startActivityForResult(settings, INSTALL_SOURCE_SETTINGS);
        } catch (android.content.ActivityNotFoundException | SecurityException error) {
            installationPending("请在系统设置中允许 AstroDX 联机版安装未知应用。");
        }
    }

    private void installationPending(String message) {
        status.setText(message);
        update.setText("继续安装");
        update.setEnabled(true);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (installOnResume) installWhenResumed();
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    private void fetchApk(Release selected, File apk) throws Exception {
        HttpURLConnection connection = Api.open(Defaults.DEFAULT_SERVER + "/updates/releases/" + selected.filename());
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(30000);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try {
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() != selected.size) {
                throw new IOException("下载文件长度不一致");
            }
            try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                byte[] buffer = new byte[65536];
                int read;
                long done = 0;
                int lastPercent = -1;
                while ((read = in.read(buffer)) != -1) {
                    done += read;
                    if (Thread.currentThread().isInterrupted() || done > selected.size) throw new IOException("下载中断");
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    final int percent = (int) (100 * done / selected.size);
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        showIfOpen(() -> progress.setProgress(percent));
                    }
                }
                if (done != selected.size) throw new IOException("下载不完整");
            }
        } finally {
            connection.disconnect();
        }
        StringBuilder actual = new StringBuilder();
        for (byte b : digest.digest()) actual.append(String.format(Locale.ROOT, "%02x", b & 255));
        if (!selected.hash.equals(actual.toString())) throw new IOException("SHA-256 不一致");
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == INSTALL_SOURCE_SETTINGS) {
            if (canInstall()) installWhenResumed();
            else installationPending("已下载更新包。开启安装授权后可继续。");
        } else if (request == INSTALL_APK) {
            if (pending != null) revokeUriPermission(updateUri(pending), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (result == RESULT_OK) {
                if (pending != null) pending.delete();
                pending = null;
                finish();
            } else {
                installationPending("安装未完成，可继续安装已下载的更新包。");
            }
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (pending != null) state.putString("verifiedUpdate", pending.getName());
        super.onSaveInstanceState(state);
    }

    private void showIfOpen(Runnable action) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) action.run();
        });
    }

    @Override protected void onDestroy() {
        work.shutdownNow();
        if (isFinishing() && pending != null) {
            revokeUriPermission(updateUri(pending), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            pending.delete();
        }
        super.onDestroy();
    }

    private static class Release {
        final int code;
        final String version;
        final String notes;
        final long size;
        final String hash;

        Release(JSONObject json) throws Exception {
            code = json.getInt("versionCode");
            version = json.getString("version");
            size = json.getLong("size");
            hash = json.getString("sha256");
            notes = json.optString("notes");
            if (code < 11 || version.isEmpty() || size <= 0 || size > MAX_SIZE || !hash.matches("[0-9a-f]{64}")) {
                throw new IOException("更新信息无效");
            }
        }

        String filename() { return "AstroDX-Link-" + code + ".apk"; }
    }
}
