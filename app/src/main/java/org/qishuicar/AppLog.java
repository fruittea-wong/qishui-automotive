package org.qishuicar;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Bounded, rotating, sanitized logger for diagnosing head-unit and phone runs.
 * Keeps at most two files (car.log + car.log.1, 128 KiB each) in app-private storage.
 */
final class AppLog {
    static final String TAG = "QishuiCar";
    private static final long MAX_FILE_BYTES = 128L * 1024;
    private static final int MAX_LINE_CHARS = 320;
    private static final Object FILE_LOCK = new Object();
    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static final Pattern BEARER = Pattern.compile("(?i)Bearer\\s+[!-~]+");
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)\\b(cookie|sessionid|sessionid_ss|sid_tt|sid_guard|token|authorization|code|phone|play_auth|spade_a)\\s*[:=]\\s*[^\\s,;\"']+");
    private static final Pattern URL_QUERY = Pattern.compile("(https?://[^\\s?]+)\\?[^\\s]+");
    private static final Pattern CN_PHONE = Pattern.compile("(?<!\\d)(?:\\+86)?1[3-9]\\d{9}(?!\\d)");
    private static final ThreadPoolExecutor WRITER = new ThreadPoolExecutor(
            1, 1, 10, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(128),
            new ThreadPoolExecutor.DiscardOldestPolicy());

    static {
        WRITER.allowCoreThreadTimeOut(true);
    }

    private static volatile File logDir;

    private AppLog() {}

    static void init(Context context, String orientationMode) {
        Context app = context.getApplicationContext();
        logDir = new File(app.getFilesDir(), "logs");
        if (!STARTED.compareAndSet(false, true)) return;
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                Throwable root = throwable;
                while (root.getCause() != null) root = root.getCause();
                StackTraceElement[] trace = root.getStackTrace();
                String top = trace != null && trace.length > 0 ? trace[0].toString() : "unknown";
                String msg = "crash: thread=" + thread.getName() + " err="
                        + root.getClass().getSimpleName() + " at " + top;
                File dir = logDir;
                if (dir != null) appendLine(dir, System.currentTimeMillis(), 'E', sanitize(msg));
            } catch (Throwable ignored) {
                // Never mask original crash.
            }
            if (previous != null) previous.uncaughtException(thread, throwable);
        });
        String version = "unknown";
        try {
            PackageInfo info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            version = info.versionName;
        } catch (Exception ignored) {
            // Keep fallback version text.
        }
        String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "unknown";
        DisplayMetrics dm = app.getResources().getDisplayMetrics();
        Configuration cfg = app.getResources().getConfiguration();
        long heapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        i("boot", String.format(Locale.ROOT,
                "ver=%s sdk=%d abi=%s dev=%s/%s px=%dx%d dp=%dx%d density=%.2f heapMaxMB=%d orient=%s",
                version, Build.VERSION.SDK_INT, abi,
                Build.MANUFACTURER, Build.MODEL,
                dm.widthPixels, dm.heightPixels,
                cfg.screenWidthDp, cfg.screenHeightDp,
                dm.density, heapMb, orientationMode));
    }

    static void i(String area, String message) {
        record('I', area, message);
    }

    static void w(String area, String message) {
        record('W', area, message);
    }

    static void e(String area, String message) {
        record('E', area, message);
    }

    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String value = raw.replace('\r', ' ').replace('\n', ' ').trim();
        value = BEARER.matcher(value).replaceAll("Bearer <redacted>");
        value = SECRET_KV.matcher(value).replaceAll("$1=<redacted>");
        value = URL_QUERY.matcher(value).replaceAll("$1?<redacted>");
        value = CN_PHONE.matcher(value).replaceAll("<phone>");
        if (value.length() > MAX_LINE_CHARS) value = value.substring(0, MAX_LINE_CHARS) + "...";
        return value;
    }

    private static void record(char level, String area, String message) {
        String cleanArea = area == null ? "app" : area;
        String cleanMsg = sanitize(message);
        String text = cleanArea + ": " + cleanMsg;
        if (level == 'E') Log.e(TAG, text);
        else if (level == 'W') Log.w(TAG, text);
        else Log.i(TAG, text);
        final File dir = logDir;
        if (dir == null) return;
        final long now = System.currentTimeMillis();
        WRITER.execute(() -> appendLine(dir, now, level, text));
    }

    private static void appendLine(File dir, long now, char level, String text) {
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT);
        String line = fmt.format(new Date(now)) + " " + level + " " + text + "\n";
        byte[] data = line.getBytes(StandardCharsets.UTF_8);
        synchronized (FILE_LOCK) {
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File current = new File(dir, "car.log");
            if (current.isFile() && current.length() + data.length > MAX_FILE_BYTES) {
                File backup = new File(dir, "car.log.1");
                if (backup.exists()) backup.delete();
                current.renameTo(backup);
            }
            try (FileOutputStream out = new FileOutputStream(current, true)) {
                out.write(data);
            } catch (IOException ignored) {
                // Logging must never disrupt playback or UI.
            }
        }
    }

    private static File dirFor(Context context) {
        File dir = logDir;
        return dir != null ? dir : new File(context.getApplicationContext().getFilesDir(), "logs");
    }

    static long totalBytes(Context context) {
        File dir = dirFor(context);
        synchronized (FILE_LOCK) {
            long total = 0;
            File prev = new File(dir, "car.log.1");
            File curr = new File(dir, "car.log");
            if (prev.isFile()) total += prev.length();
            if (curr.isFile()) total += curr.length();
            return total;
        }
    }

    static String readTail(Context context, int maxBytes) {
        File dir = dirFor(context);
        synchronized (FILE_LOCK) {
            File curr = new File(dir, "car.log");
            File prev = new File(dir, "car.log.1");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                int remaining = maxBytes;
                byte[] currTail = tailBytes(curr, remaining);
                remaining -= currTail.length;
                if (remaining > 0 && prev.isFile()) {
                    out.write(tailBytes(prev, remaining));
                }
                out.write(currTail);
                if (out.size() == 0) return "暂无日志记录。";
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            } catch (IOException failed) {
                return "读取日志失败。";
            }
        }
    }

    private static byte[] tailBytes(File file, int maxBytes) throws IOException {
        if (!file.isFile() || maxBytes <= 0) return new byte[0];
        long len = file.length();
        long start = Math.max(0, len - maxBytes);
        int toRead = (int) (len - start);
        byte[] buf = new byte[toRead];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            raf.readFully(buf);
        }
        return buf;
    }

    static void exportTo(Context context, OutputStream out) throws IOException {
        File dir = dirFor(context);
        synchronized (FILE_LOCK) {
            byte[] buf = new byte[4096];
            for (String name : new String[]{"car.log.1", "car.log"}) {
                File file = new File(dir, name);
                if (!file.isFile()) continue;
                try (FileInputStream in = new FileInputStream(file)) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                }
            }
            out.flush();
        }
    }

    static void clear(Context context) {
        File dir = dirFor(context);
        synchronized (FILE_LOCK) {
            new File(dir, "car.log").delete();
            new File(dir, "car.log.1").delete();
        }
        i("log", "cleared");
    }
}
