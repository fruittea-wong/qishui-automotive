package org.qishuicar;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

final class Track {
    final String id;
    final String title;
    final String artist;
    final String local;
    final boolean offline;
    final long durationMs;

    Track(String id, String title, String artist, String local) {
        this(id, title, artist, local, false, 0);
    }

    Track(String id, String title, String artist, String local, long durationMs) {
        this(id, title, artist, local, false, durationMs);
    }

    private Track(String id, String title, String artist, String local, boolean offline, long durationMs) {
        this.id = id;
        this.title = title;
        this.artist = artist;
        this.local = local;
        this.offline = offline;
        this.durationMs = Math.max(0, durationMs);
    }

    Track offline() { return new Track(id, title, artist, local, true, durationMs); }

    Track withDuration(long ms) {
        return ms > 0 ? new Track(id, title, artist, local, offline, ms) : this;
    }

    static Track remote(JSONObject item) {
        long dur = item.optLong("duration", 0);
        if (dur > 0 && dur < 36000) dur *= 1000;
        return new Track(item.optString("id"), item.optString("name", "汽水曲目"),
                item.optString("artist"), "", dur);
    }

    static Track fromApiTrack(JSONObject track) {
        if (track == null) return null;
        String id = track.optString("id").trim();
        if (id.isEmpty()) return null;
        String name = track.optString("name", "汽水曲目").trim();
        if (name.isEmpty()) name = "汽水曲目";
        JSONArray artists = track.optJSONArray("artists");
        StringBuilder names = new StringBuilder();
        if (artists != null) {
            for (int i = 0; i < Math.min(8, artists.length()); i++) {
                JSONObject a = artists.optJSONObject(i);
                if (a == null) continue;
                String an = a.optString("name").trim();
                if (an.isEmpty()) continue;
                if (names.length() > 0) names.append(" / ");
                names.append(an);
            }
        }
        long dur = track.optLong("duration", 0);
        return new Track(id, name, names.toString(), "", dur);
    }

    static Track local(Uri uri, String title) {
        return new Track(uri.toString(), title, "本地音频", uri.toString(), 0);
    }

    static Track restore(JSONObject item) {
        return new Track(item.optString("id"), item.optString("title"), item.optString("artist"),
                item.optString("local"), item.optBoolean("offline"), item.optLong("durationMs", 0));
    }

    JSONObject save() throws JSONException {
        return new JSONObject().put("id", id).put("title", title).put("artist", artist)
                .put("local", local).put("offline", offline).put("durationMs", durationMs);
    }

    static String formatDuration(long ms) {
        if (ms <= 0) return "";
        long sec = ms / 1000;
        return String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60);
    }
}
