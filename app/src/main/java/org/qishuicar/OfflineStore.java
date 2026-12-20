package org.qishuicar;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

final class OfflineStore {
    static final int DEFAULT_LIMIT_MB = 500;
    static final int MIN_LIMIT_MB = 100;
    static final int MAX_LIMIT_MB = 4096;
    private static final long MAX_TRACK = 64L * 1024 * 1024;
    private static final int MAX_ENTRIES = 500;
    private static final String PREF_LIMIT_MB = "cache_limit_mb";
    private static final String PREF_AUTO_CACHE = "auto_cache_enabled";
    private static final Object LOCK = new Object();

    interface IdGuard {
        String activeId();
    }

    private final Context context;
    private final File directory;

    OfflineStore(Context context) {
        this.context = context.getApplicationContext();
        directory = new File(this.context.getFilesDir(), "offline");
    }

    static int getLimitMb(Context context) {
        SharedPreferences prefs = Catalog.config(context);
        int mb = prefs.getInt(PREF_LIMIT_MB, DEFAULT_LIMIT_MB);
        return Math.max(MIN_LIMIT_MB, Math.min(MAX_LIMIT_MB, mb));
    }

    static void setLimitMb(Context context, int mb) {
        int clamped = Math.max(MIN_LIMIT_MB, Math.min(MAX_LIMIT_MB, mb));
        Catalog.config(context).edit().putInt(PREF_LIMIT_MB, clamped).apply();
    }

    static long limitBytes(Context context) {
        return getLimitMb(context) * 1024L * 1024L;
    }

    static boolean autoCacheEnabled(Context context) {
        return Catalog.config(context).getBoolean(PREF_AUTO_CACHE, true);
    }

    static void setAutoCacheEnabled(Context context, boolean enabled) {
        Catalog.config(context).edit().putBoolean(PREF_AUTO_CACHE, enabled).apply();
    }

    private File entryById(String id) { return new File(directory, key(id)); }
    private File entry(Track track) { return entryById(track.id); }
    File file(Track track) { return new File(entry(track), "audio"); }

    File fileById(String id) {
        if (id == null || id.isEmpty()) return null;
        File f = new File(entryById(id), "audio");
        return f.isFile() ? f : null;
    }

    boolean has(String id) {
        return fileById(id) != null;
    }

    long sizeOf(Track track) {
        if (track == null || track.id.isEmpty()) return 0;
        File f = file(track);
        return f.isFile() ? f.length() : 0;
    }

    void touch(String id) {
        if (id == null || id.isEmpty()) return;
        synchronized (LOCK) {
            File dir = entryById(id);
            if (dir.isDirectory()) dir.setLastModified(System.currentTimeMillis());
        }
    }

    List<Track> tracks() {
        synchronized (LOCK) { return readEntries(); }
    }

    long bytes() {
        synchronized (LOCK) {
            long bytes = 0;
            for (Track track : readEntries()) bytes += file(track).length();
            return bytes;
        }
    }

    int add(Track track, String protectedId, IdGuard guard) throws Exception {
        if (track == null || track.offline) return 0;
        final long limit = limitBytes(context);
        final long budget = Math.min(limit, MAX_TRACK);
        final File work;
        synchronized (LOCK) {
            if (file(track).isFile()) {
                touch(track.id);
                return 0;
            }
            if (!directory.isDirectory() && !directory.mkdirs()) throw new Catalog.ApiException("无法创建缓存目录");
            removeStaleWork();
            work = new File(directory, "." + UUID.randomUUID());
            if (!work.mkdir()) throw new Catalog.ApiException("无法创建缓存文件");
        }
        try {
            File audio = new File(work, "audio");
            try (FileOutputStream out = new FileOutputStream(audio)) {
                new Catalog(context).copyForOffline(track, out, budget);
                out.getFD().sync();
            }
            long fileSize = audio.length();
            try (FileOutputStream out = new FileOutputStream(new File(work, "track.json"))) {
                out.write(track.offline().save().toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            synchronized (LOCK) {
                if (file(track).isFile()) return 0;
                long currentLimit = limitBytes(context);
                if (fileSize > currentLimit) {
                    throw new Catalog.ApiException("单曲体积超过当前缓存上限");
                }
                int evicted = evictToFitLocked(fileSize, 1, currentLimit, protectedId, guard, track.id);
                if (bytesLocked() + fileSize > currentLimit || readEntries().size() >= MAX_ENTRIES) {
                    throw new Catalog.ApiException("缓存空间不足，请调大上限或手动清理");
                }
                if (Thread.currentThread().isInterrupted() || !work.renameTo(entry(track))) {
                    throw new Catalog.ApiException("无法保存离线歌曲");
                }
                entry(track).setLastModified(System.currentTimeMillis());
                AppLog.i("offline", "cached bytes=" + fileSize + " evicted=" + evicted);
                return evicted;
            }
        } finally {
            erase(work);
        }
    }

    int trimToLimit(String protectedId, IdGuard guard) {
        synchronized (LOCK) {
            long limit = limitBytes(context);
            int evicted = evictToFitLocked(0, 0, limit, protectedId, guard, "");
            if (evicted > 0) AppLog.i("offline", "trimmed evicted=" + evicted + " limitMB=" + getLimitMb(context));
            return evicted;
        }
    }

    private int evictToFitLocked(long neededBytes, int neededSlots, long limit,
                                 String protectedId, IdGuard guard, String keepId) {
        File[] entries = listEntryDirs();
        if (entries.length == 0) return 0;
        // Sort ascending by lastModified (oldest / least recently played first).
        Arrays.sort(entries, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        long used = 0;
        int count = 0;
        for (File dir : entries) {
            File a = new File(dir, "audio");
            if (a.isFile()) {
                used += a.length();
                count++;
            }
        }
        String protectedKey = isNonEmpty(protectedId) ? key(protectedId) : "";
        String keepKey = isNonEmpty(keepId) ? key(keepId) : "";
        int evicted = 0;
        for (File dir : entries) {
            if (used + neededBytes <= limit && count + neededSlots <= MAX_ENTRIES) break;
            String name = dir.getName();
            String liveId = guard == null ? "" : guard.activeId();
            String liveKey = isNonEmpty(liveId) ? key(liveId) : "";
            if (name.equals(protectedKey) || name.equals(liveKey) || name.equals(keepKey)) continue;
            long sz = new File(dir, "audio").length();
            if (new File(dir, "audio").delete()) {
                new File(dir, "track.json").delete();
                dir.delete();
                used = Math.max(0, used - sz);
                count = Math.max(0, count - 1);
                evicted++;
            }
        }
        return evicted;
    }

    private static boolean isNonEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    int remove(String targetId, String protectedId, IdGuard guard) {
        synchronized (LOCK) {
            int count = 0;
            for (Track track : readEntries()) {
                String live = guard == null ? "" : guard.activeId();
                if (track.id.equals(protectedId) || track.id.equals(live)
                        || (targetId != null && !track.id.equals(targetId))) continue;
                File dir = entry(track);
                if (new File(dir, "audio").delete()) {
                    new File(dir, "track.json").delete();
                    dir.delete();
                    count++;
                }
            }
            return count;
        }
    }

    long temporaryBytes() {
        synchronized (LOCK) {
            long bytes = 0;
            for (File stage : staleWork()) {
                bytes += new File(stage, "audio").length() + new File(stage, "track.json").length();
            }
            return bytes;
        }
    }

    void clearTemporary() {
        synchronized (LOCK) {
            for (File stage : staleWork()) erase(stage);
        }
    }

    private File[] staleWork() {
        long cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L;
        File[] staged = directory.listFiles((parent, name) ->
                name.matches("\\.[0-9a-f-]{36}") && new File(parent, name).lastModified() < cutoff);
        return staged == null ? new File[0] : staged;
    }

    private void removeStaleWork() {
        for (File stage : staleWork()) erase(stage);
    }

    private File[] listEntryDirs() {
        File[] entries = directory.listFiles((parent, name) -> name.matches("[a-f0-9]{64}"));
        return entries == null ? new File[0] : entries;
    }

    private long bytesLocked() {
        long total = 0;
        for (File dir : listEntryDirs()) {
            File a = new File(dir, "audio");
            if (a.isFile()) total += a.length();
        }
        return total;
    }

    private List<Track> readEntries() {
        List<Track> rows = new ArrayList<>();
        File[] entries = listEntryDirs();
        Arrays.sort(entries, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File dir : entries) {
            File metadata = new File(dir, "track.json");
            long length = metadata.length();
            if (length <= 0 || length > 8192 || !new File(dir, "audio").isFile()) continue;
            try (FileInputStream in = new FileInputStream(metadata);
                 ByteArrayOutputStream out = new ByteArrayOutputStream((int) length)) {
                byte[] bytes = new byte[(int) length];
                int read;
                while (out.size() < length && (read = in.read(bytes, 0, (int) length - out.size())) != -1) {
                    out.write(bytes, 0, read);
                }
                Track track = Track.restore(new JSONObject(out.toString("UTF-8")));
                if (track.offline && !track.id.isEmpty() && key(track.id).equals(dir.getName())) rows.add(track);
            } catch (Exception invalid) {
                // Omitted.
            }
            if (rows.size() == MAX_ENTRIES) break;
        }
        return rows;
    }

    private static void erase(File entry) {
        new File(entry, "audio").delete();
        new File(entry, "track.json").delete();
        entry.delete();
    }

    private static String key(String id) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder(64);
            for (byte b : digest) {
                value.append(Character.forDigit((b & 255) >>> 4, 16));
                value.append(Character.forDigit(b & 15, 16));
            }
            return value.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
