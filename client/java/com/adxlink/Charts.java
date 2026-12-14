package com.adxlink;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 谱面落地：把服务端下发的谱面包解到 ADX 自己的 levels/ 目录。
 * 因为本 Activity 与 ADX 同包同 UID，可以直接写它的外部 files 目录。
 */
final class Charts {

    /**
     * 实测 ADX 2.2 只扫 levels/<曲目>/maidata.txt 这一层，**不认分类子目录**：
     * 放进 levels/[ADXLINK] 联机/<id>/ 的话游戏里根本看不到（2026-11 实测）。
     * 所以联机谱面直接平铺成 levels/[ADXLINK]<id>/，服务端下发的 folder 字段也是这个名字。
     */
    private static final boolean USE_CATEGORY = false;
    private static final String CATEGORY_NAME = "[ADXLINK] 联机";

    private final File filesDir;
    private final File levelsDir;

    Charts(Context context) {
        File external = context.getExternalFilesDir(null);
        if (external == null) external = context.getFilesDir();
        this.filesDir = external;
        this.levelsDir = new File(external, "levels");
    }

    File filesDir() {
        return filesDir;
    }

    File levelsDir() {
        return levelsDir;
    }

    /** ADX 的成绩缓存文件（打完歌由游戏自己写） */
    File cacheFile() {
        return new File(filesDir, "cache");
    }

    long cacheStamp() {
        File f = cacheFile();
        return f.exists() ? f.lastModified() : 0L;
    }

    byte[] readCache() {
        File f = cacheFile();
        if (!f.exists()) return null;
        if (f.length() > 6L * 1024 * 1024) return null;
        try {
            byte[] data = new byte[(int) f.length()];
            try (InputStream in = new java.io.FileInputStream(f)) {
                int off = 0;
                while (off < data.length) {
                    int read = in.read(data, off, data.length - off);
                    if (read <= 0) break;
                    off += read;
                }
                return data;
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** 联机谱面的分类目录（两边用同一个名字，缓存里的路径也能对上） */
    File categoryDir() {
        return USE_CATEGORY ? new File(levelsDir, CATEGORY_NAME) : levelsDir;
    }

    /** 谱面目录名：服务端固定成 "[ADXLINK]<id>"，两边一致 */
    String folderFor(String chartId) {
        return USE_CATEGORY ? chartId : "[ADXLINK]" + chartId;
    }

    File chartDir(String chartId) {
        return new File(categoryDir(), folderFor(chartId));
    }

    /** 只留本局这一首（只动我们自己建的 [ADXLINK]* 目录，玩家自己的谱面一概不碰） */
    void pruneOthers(String keepChartId) {
        File[] children = levelsDir.listFiles();
        if (children == null) return;
        String keep = folderFor(keepChartId);
        for (File child : children) {
            String name = child.getName();
            if (!child.isDirectory() || !name.startsWith("[ADXLINK]")) continue;
            if (name.equals(keep)) continue;
            deleteRecursive(child);
        }
    }

    boolean isInstalled(String chartId) {
        File dir = chartDir(chartId);
        if (!dir.isDirectory()) return false;
        File maidata = new File(dir, "maidata.txt");
        return maidata.exists() && maidata.length() > 0;
    }

    /** @return 解出来的文件数（0 表示包是坏的） */
    int install(String chartId, byte[] zipBytes) throws Exception {
        File dir = chartDir(chartId);
        int count = unpack(dir, zipBytes);
        if (!isInstalled(chartId)) throw new Exception("包里没有 maidata.txt");
        pruneOthers(chartId);
        return count;
    }

    // ------------------------------------------------------------ 单机下载

    /** 单机游玩用的谱面：直接放 levels/<曲名>/，和联机分类互不干扰 */
    File offlineDir(String title) {
        return new File(levelsDir, safeFolder(title));
    }

    boolean isOfflineInstalled(String title) {
        if (title == null || title.isEmpty()) return false;
        File dir = offlineDir(title);
        File maidata = new File(dir, "maidata.txt");
        return maidata.isFile() && maidata.length() > 0;
    }

    void deleteOffline(String title) {
        deleteRecursive(offlineDir(title));
    }

    int installOffline(String title, byte[] zipBytes) throws Exception {
        File dir = offlineDir(title);
        int count = unpack(dir, zipBytes);
        if (!new File(dir, "maidata.txt").isFile()) throw new Exception("包里没有 maidata.txt");
        return count;
    }

    static String safeFolder(String title) {
        String name = title == null ? "chart" : title.trim();
        if (name.isEmpty()) name = "chart";
        name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_");
        if (name.length() > 60) name = name.substring(0, 60);
        return name;
    }

    /** 解压到指定目录（先清空），返回文件数 */
    private int unpack(File dir, byte[] zipBytes) throws Exception {
        deleteRecursive(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) throw new Exception("无法创建目录 " + dir);

        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String entryName = entry.getName().replace('\\', '/');
                if (entryName.contains("..")) continue;
                File target = new File(dir, entryName);
                if (!target.getCanonicalPath().startsWith(dir.getCanonicalPath())) continue;
                if (entry.isDirectory()) {
                    target.mkdirs();
                    continue;
                }
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) continue;
                try (FileOutputStream out = new FileOutputStream(target)) {
                    byte[] buf = new byte[1 << 16];
                    int read;
                    while ((read = zip.read(buf)) > 0) out.write(buf, 0, read);
                }
                count++;
            }
        }
        if (count == 0) throw new Exception("谱面包是空的");
        return count;
    }

    void remove(String chartId) {
        deleteRecursive(chartDir(chartId));
    }

    static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursive(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
