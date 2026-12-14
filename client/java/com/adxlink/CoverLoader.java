package com.adxlink;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 曲绘加载：内存 LRU + 本地磁盘缓存。
 * 1889 首的曲库不能一次全拉，滑到哪儿才拉哪儿。
 */
final class CoverLoader {

    private static final int MEM_MAX = 70;

    private static final LinkedHashMap<String, Bitmap> mem =
            new LinkedHashMap<String, Bitmap>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
                    return size() > MEM_MAX;
                }
            };

    private static final ExecutorService pool = Executors.newFixedThreadPool(3);
    private static File dir;
    private static String base = "";

    private CoverLoader() {
    }

    static void init(Context context, String serverBase) {
        File external = context.getExternalFilesDir(null);
        File root = external == null ? context.getFilesDir() : external;
        dir = new File(root, "covers");
        if (!dir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        base = serverBase == null ? "" : serverBase;
    }

    static void setBase(String serverBase) {
        base = serverBase == null ? "" : serverBase;
    }

    static Bitmap peek(String chartId) {
        synchronized (mem) {
            return mem.get(chartId);
        }
    }

    interface Callback {
        void onCover(String chartId, Bitmap bitmap);
    }

    /** 回调可能在后台线程，调用方自己切主线程 */
    static void load(final String chartId, final Callback callback) {
        if (chartId == null || chartId.isEmpty()) return;
        Bitmap cached = peek(chartId);
        if (cached != null) {
            callback.onCover(chartId, cached);
            return;
        }
        final String server = base;
        pool.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bitmap = null;
                try {
                    byte[] data = null;
                    File file = dir == null ? null : new File(dir, chartId + ".img");
                    if (file != null && file.isFile() && file.length() > 512) {
                        data = readFile(file);
                    } else if (!server.isEmpty()) {
                        data = Api.download(server + "/api/chart/" + chartId + "/cover", null);
                        if (file != null && data != null) {
                            try (FileOutputStream out = new FileOutputStream(file)) {
                                out.write(data);
                            }
                        }
                    }
                    if (data != null && data.length > 512) {
                        BitmapFactory.Options options = new BitmapFactory.Options();
                        // 列表缩略图不需要原图，降采样省内存
                        options.inSampleSize = 3;
                        bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                    }
                } catch (Exception ignored) {
                    bitmap = null;
                }
                if (bitmap != null) {
                    synchronized (mem) {
                        mem.put(chartId, bitmap);
                    }
                }
                callback.onCover(chartId, bitmap);
            }
        });
    }

    private static byte[] readFile(File file) {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 1 << 20));
            byte[] buf = new byte[1 << 14];
            int read;
            while ((read = in.read(buf)) > 0) out.write(buf, 0, read);
            return out.toByteArray();
        } catch (Exception error) {
            return null;
        }
    }
}
