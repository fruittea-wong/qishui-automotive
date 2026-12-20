package org.qishuicar;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;

final class Catalog {
    static final int QUEUE_LIMIT = 100;
    static final String QUALITY_AUTO = "auto";
    static final String QUALITY_MEDIUM = "medium";
    static final String QUALITY_HIGHER = "higher";
    static final String QUALITY_HIGHEST = "highest";
    static final String QUALITY_LOSSLESS = "lossless";
    private static final String PREF_QUALITY = "audio_quality";
    private static final String PREF_SHOW_COVER = "show_cover";
    private static final String PREF_SHOW_LYRICS = "show_lyrics";
    private static final String PREF_BG_RELEASE_UI = "bg_release_ui";
    private static final String PREF_CHECKPOINT_SEC = "checkpoint_sec";
    private static final String API_BASE = "https://api.qishui.com";
    private static final String WEB_Q = "aid=386088&device_platform=web&channel=pc_web";
    private static final String WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final String SEO = "https://beta-luna.douyin.com/luna/h5/seo_track";
    private static final String[][] CHARTS = {
            {"7036274230471712007", "热歌榜", "官方榜单"},
            {"7060812597884869927", "新歌榜", "官方榜单"},
            {"7061475546400005410", "欧美榜", "官方榜单"},
            {"7415959718721494311", "音乐人歌曲榜", "官方榜单"}
    };

    static final class SceneItem {
        final String id;
        final String name;
        final String group;
        final boolean chart;

        SceneItem(String id, String name, String group, boolean chart) {
            this.id = id;
            this.name = name;
            this.group = group;
            this.chart = chart;
        }
    }

    static final class SearchItem {
        final String kind;
        final String id;
        final String title;
        final String subtitle;

        SearchItem(String kind, String id, String title, String subtitle) {
            this.kind = kind;
            this.id = id;
            this.title = title;
            this.subtitle = subtitle;
        }
    }

    static final class Lyrics {
        final long[] times;
        final String[] lines;

        Lyrics(long[] times, String[] lines) {
            this.times = times;
            this.lines = lines;
        }

        boolean isEmpty() { return times.length == 0; }

        String lineAt(long posMs) {
            if (times.length == 0 || posMs < times[0]) return "";
            int idx = Arrays.binarySearch(times, posMs);
            if (idx < 0) idx = -idx - 2;
            return idx >= 0 && idx < lines.length ? lines[idx] : "";
        }

        static Lyrics parse(String raw) {
            if (raw == null || raw.isEmpty()) return new Lyrics(new long[0], new String[0]);
            ArrayList<Long> tList = new ArrayList<>();
            ArrayList<String> lList = new ArrayList<>();
            String[] rows = raw.split("\\r?\\n");
            for (String row : rows) {
                String s = row.trim();
                if (!s.startsWith("[")) continue;
                int close = s.indexOf(']');
                if (close <= 1) continue;
                String tag = s.substring(1, close).trim();
                String body = stripAngleTags(s.substring(close + 1)).trim();
                long ms = parseTagMs(tag);
                if (ms < 0) continue;
                if (!tList.isEmpty() && ms < tList.get(tList.size() - 1)) continue;
                tList.add(ms);
                lList.add(body);
                if (tList.size() >= 600) break;
            }
            long[] times = new long[tList.size()];
            for (int i = 0; i < times.length; i++) times[i] = tList.get(i);
            return new Lyrics(times, lList.toArray(new String[0]));
        }

        private static long parseTagMs(String tag) {
            try {
                int comma = tag.indexOf(',');
                if (comma > 0) {
                    return Long.parseLong(tag.substring(0, comma).trim());
                }
                int colon = tag.indexOf(':');
                if (colon > 0) {
                    long min = Long.parseLong(tag.substring(0, colon).trim());
                    double sec = Double.parseDouble(tag.substring(colon + 1).trim());
                    return min * 60_000L + (long) (sec * 1000.0);
                }
            } catch (NumberFormatException ignored) {
                // Skip metadata tags like [ti:...]
            }
            return -1;
        }

        private static String stripAngleTags(String text) {
            if (text.indexOf('<') < 0) return text;
            StringBuilder sb = new StringBuilder(text.length());
            boolean in = false;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '<') in = true;
                else if (c == '>') in = false;
                else if (!in) sb.append(c);
            }
            return sb.toString();
        }
    }

    static final class TrackExtras {
        final String coverUrl;
        final Lyrics lyrics;

        TrackExtras(String coverUrl, Lyrics lyrics) {
            this.coverUrl = coverUrl == null ? "" : coverUrl;
            this.lyrics = lyrics == null ? new Lyrics(new long[0], new String[0]) : lyrics;
        }
    }
    private static final Pattern ID = Pattern.compile("[0-9]{10,24}");
    private static final Pattern URL_TEXT = Pattern.compile("https://[^\\s<>\"，。；！]+");
    private static final Pattern ID_IN_LINK = Pattern.compile(
            "(?:[?&]track_id=|/(?:track|song)/)([0-9]{10,24})(?=[^0-9]|$)");

    static final class ApiException extends IOException {
        final int status;
        final String code;

        ApiException(String message) {
            this(0, "", message);
        }

        ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code == null ? "" : code;
        }
    }

    static String userMessage(Throwable error, String fallback) {
        if (error instanceof ApiException && error.getMessage() != null && !error.getMessage().isEmpty()) {
            return error.getMessage();
        }
        if (error instanceof SocketTimeoutException) return "请求超时，请检查网络";
        if (error instanceof UnknownHostException) return "无法连接服务，请检查网络或地址";
        if (error instanceof SSLException) return "HTTPS 证书或 TLS 连接失败";
        return fallback;
    }

    static final class Source {
        final Uri uri;
        final boolean preview;
        final Map<String, String> headers;
        final boolean cacheable;
        final File file;
        final String qualityLabel;

        Source(Uri uri, boolean preview, Map<String, String> headers) {
            this(uri, preview, headers, false, null, "");
        }

        Source(Uri uri, boolean preview, Map<String, String> headers, boolean cacheable, File file) {
            this(uri, preview, headers, cacheable, file, "");
        }

        Source(Uri uri, boolean preview, Map<String, String> headers, boolean cacheable,
               File file, String qualityLabel) {
            this.uri = uri;
            this.preview = preview;
            this.headers = headers;
            this.cacheable = cacheable;
            this.file = file;
            this.qualityLabel = qualityLabel == null ? "" : qualityLabel;
        }
    }

    private final Context context;
    private final String bridge;
    private final String token;

    Catalog(Context context) {
        this.context = context.getApplicationContext();
        SharedPreferences config = config(context);
        bridge = config.getString("bridge", "");
        token = config.getString("token", "");
    }

    static SharedPreferences config(Context context) {
        return context.getSharedPreferences("connection", Context.MODE_PRIVATE);
    }

    static String qualityPreference(Context context) {
        String value = config(context).getString(PREF_QUALITY, QUALITY_AUTO);
        if (QUALITY_MEDIUM.equals(value) || QUALITY_HIGHER.equals(value)
                || QUALITY_HIGHEST.equals(value) || QUALITY_LOSSLESS.equals(value)) {
            return value;
        }
        return QUALITY_AUTO;
    }

    static void setQualityPreference(Context context, String value) {
        config(context).edit().putString(PREF_QUALITY, value).apply();
    }

    static String qualityName(String pref) {
        if (QUALITY_MEDIUM.equals(pref)) return "流畅";
        if (QUALITY_HIGHER.equals(pref)) return "标准";
        if (QUALITY_HIGHEST.equals(pref)) return "极高";
        if (QUALITY_LOSSLESS.equals(pref)) return "无损";
        return "自动";
    }

    static boolean showCover(Context context) {
        return config(context).getBoolean(PREF_SHOW_COVER, true);
    }

    static void setShowCover(Context context, boolean enabled) {
        config(context).edit().putBoolean(PREF_SHOW_COVER, enabled).apply();
    }

    static boolean showLyrics(Context context) {
        return config(context).getBoolean(PREF_SHOW_LYRICS, true);
    }

    static void setShowLyrics(Context context, boolean enabled) {
        config(context).edit().putBoolean(PREF_SHOW_LYRICS, enabled).apply();
    }

    static boolean bgReleaseUi(Context context) {
        return config(context).getBoolean(PREF_BG_RELEASE_UI, false);
    }

    static void setBgReleaseUi(Context context, boolean enabled) {
        config(context).edit().putBoolean(PREF_BG_RELEASE_UI, enabled).apply();
    }

    static int checkpointSec(Context context) {
        int value = config(context).getInt(PREF_CHECKPOINT_SEC, 15);
        if (value == 0 || value == 15 || value == 30 || value == 60) return value;
        return 15;
    }

    static void setCheckpointSec(Context context, int sec) {
        int clean = (sec == 0 || sec == 15 || sec == 30 || sec == 60) ? sec : 15;
        config(context).edit().putInt(PREF_CHECKPOINT_SEC, clean).apply();
    }

    static boolean isHttps(Uri uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                && uri.getUserInfo() == null;
    }

    static boolean isValidBridge(String value) {
        if (value.isEmpty()) return true;
        Uri uri = Uri.parse(value);
        return isHttps(uri) && uri.getQuery() == null && uri.getFragment() == null;
    }

    List<Track> find(String query) throws Exception {
        String id = trackId(query);
        if (id != null) {
            JSONObject track = seo(id).getJSONObject("seo_track").getJSONObject("track");
            if (!id.equals(track.optString("id"))) throw new ApiException("单曲 ID 与返回数据不一致");
            Track result = Track.fromApiTrack(track);
            if (result == null) throw new ApiException("无法解析单曲信息");
            return Collections.singletonList(result);
        }
        if (bridge.isEmpty()) throw new ApiException("请切换上方「歌单 / 歌手 / 专辑」搜索，或粘贴汽水单曲链接");
        JSONArray items = bridgeRequest("/v1/search?q=" + Uri.encode(query), 12000)
                .getJSONArray("tracks");
        return parseTracks(items);
    }

    boolean looksLikeTrackLinkOrId(String query) {
        if (query == null) return false;
        String trimmed = query.trim();
        return ID.matcher(trimmed).matches() || URL_TEXT.matcher(trimmed).find();
    }

    private static List<Track> parseTracks(JSONArray items) throws Exception {
        List<Track> tracks = new ArrayList<>();
        for (int i = 0; i < Math.min(items.length(), QUEUE_LIMIT); i++) {
            Track track = Track.remote(items.getJSONObject(i));
            if (ID.matcher(track.id).matches()) tracks.add(track);
        }
        return tracks;
    }

    Source resolve(Track track) throws Exception {
        OfflineStore store = new OfflineStore(context);
        File cached = store.fileById(track.id);
        if (cached != null) {
            store.touch(track.id);
            return new Source(null, false, Collections.emptyMap(), false, cached);
        }
        if (track.offline) {
            throw new ApiException("找不到已缓存音频，请重新缓存");
        }
        if (!track.local.isEmpty()) {
            Uri uri = Uri.parse(track.local);
            if (!"content".equals(uri.getScheme())) throw new ApiException("本地文件地址无效");
            return new Source(uri, false, Collections.emptyMap());
        }
        if (!ID.matcher(track.id).matches()) throw new ApiException("曲目 ID 无效");
        if (bridge.isEmpty()) return publicSource(track.id);
        JSONObject response = bridgeRequest("/v1/play?id=" + track.id
                + "&quality=" + Uri.encode(qualityPreference(context)), 90000);
        String path = response.optString("path");
        Uri uri;
        Map<String, String> headers = Collections.emptyMap();
        if (path.matches("/v1/audio/[a-z0-9]{1,80}")) {
            uri = Uri.parse(bridge + path);
            headers = authorization();
        } else {
            uri = Uri.parse(response.optString("url"));
        }
        if (!isHttps(uri)) throw new ApiException("播放地址无效");
        return new Source(uri, response.optBoolean("preview"), headers);
    }

    boolean connected() { return !bridge.isEmpty(); }

    JSONObject account() throws Exception { return bridgeRequest("/v1/account", 12000); }

    JSONObject auth(String action, JSONObject payload) throws Exception {
        if (!connected()) throw new ApiException("请先配置私有音乐服务");
        return read(Uri.parse(bridge + "/v1/auth/" + action), 23000, authorization(), payload);
    }

    List<SceneItem> sceneList() throws Exception {
        List<SceneItem> items = new ArrayList<>();
        items.add(new SceneItem("fresh", "新鲜推荐", "猜你喜欢", false));
        items.add(new SceneItem("familiar", "熟悉口味", "猜你喜欢", false));
        for (String[] chart : CHARTS) {
            items.add(new SceneItem(chart[0], chart[1], chart[2], true));
        }
        HashSet<String> seen = new HashSet<>();
        if (connected()) {
            JSONArray values = bridgeRequest("/v1/scenes", 23000).getJSONArray("scenes");
            for (int i = 0; i < Math.min(50, values.length()); i++) {
                JSONObject s = values.optJSONObject(i);
                if (s == null) continue;
                String id = s.optString("id");
                if (id.isEmpty() || "fresh".equals(id) || "familiar".equals(id) || !seen.add(id)) continue;
                items.add(new SceneItem(id, s.optString("name", "听歌模式"), "场景模式", false));
            }
            return items;
        }
        JSONObject body = read(Uri.parse(API_BASE + "/luna/pc/feed/mode?" + WEB_Q),
                12000, webHeaders(), new JSONObject());
        JSONArray blocks = body.optJSONArray("feed_mode_block");
        for (int b = 0; blocks != null && b < blocks.length(); b++) {
            JSONObject block = blocks.optJSONObject(b);
            if (block == null) continue;
            String group = block.optString("title", "场景音乐").trim();
            JSONArray modes = block.optJSONArray("feed_mode");
            for (int m = 0; modes != null && m < modes.length(); m++) {
                JSONObject mode = modes.optJSONObject(m);
                if (mode == null) continue;
                JSONObject entity = mode.optJSONObject("entity");
                JSONObject sm = entity == null ? null : entity.optJSONObject("feed_scene_mode");
                long sid = sm == null ? 0 : sm.optLong("scene_mode_id", 0);
                String name = mode.optString("text", "").trim();
                if (sid <= 0 || name.isEmpty()) continue;
                String id = String.valueOf(sid);
                if (!seen.add(id)) continue;
                items.add(new SceneItem(id, name, group.isEmpty() ? "场景音乐" : group, false));
                if (seen.size() >= 48) return items;
            }
        }
        return items;
    }

    List<Track> sceneTracks(SceneItem scene) throws Exception {
        if (scene.chart) return chartTracks(scene.id);
        if (connected()) {
            return parseTracks(bridgeRequest("/v1/scenes/tracks?id=" + Uri.encode(scene.id), 23000)
                    .getJSONArray("tracks"));
        }
        List<Track> tracks = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        JSONObject pref = new JSONObject();
        if ("fresh".equals(scene.id) || "familiar".equals(scene.id)) {
            pref.put("preference_mode", scene.id);
        } else {
            pref.put("scene_mode_id", Long.parseLong(scene.id));
        }
        long nowSec = System.currentTimeMillis() / 1000L;
        for (int round = 0; round < 2; round++) {
            JSONArray played = new JSONArray();
            for (Track t : tracks) {
                played.put(new JSONObject().put("id", t.id).put("type", "track"));
            }
            JSONObject payload = new JSONObject()
                    .put("feed_preference", pref)
                    .put("played_media", played)
                    .put("did_first_use_time", nowSec)
                    .put("is_first_request", round == 0)
                    .put("is_did_first_request", round == 0)
                    .put("feed_counts", new JSONObject().put("mix_session_count", 1));
            JSONObject res = read(Uri.parse(API_BASE + "/luna/pc/feed/song-tab?" + WEB_Q),
                    15000, webHeaders(), payload);
            JSONArray items = res.optJSONArray("items");
            int added = 0;
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null || !"track".equals(item.optString("type"))) continue;
                JSONObject entity = item.optJSONObject("entity");
                JSONObject tw = entity == null ? null : entity.optJSONObject("track_wrapper");
                Track track = Track.fromApiTrack(tw == null ? null : tw.optJSONObject("track"));
                if (track != null && ID.matcher(track.id).matches() && seen.add(track.id)) {
                    tracks.add(track);
                    added++;
                }
            }
            if (added == 0 || !res.optBoolean("has_more") || tracks.size() >= 18) break;
        }
        return tracks;
    }

    List<Track> fetchMoreSceneTracks(String sceneId, List<String> playedIds) throws Exception {
        if (sceneId == null || sceneId.isEmpty() || connected()) return Collections.emptyList();
        JSONObject pref = new JSONObject();
        if ("fresh".equals(sceneId) || "familiar".equals(sceneId)) {
            pref.put("preference_mode", sceneId);
        } else {
            pref.put("scene_mode_id", Long.parseLong(sceneId));
        }
        HashSet<String> seen = new HashSet<>(playedIds);
        JSONArray played = new JSONArray();
        int start = Math.max(0, playedIds.size() - 40);
        for (int i = start; i < playedIds.size(); i++) {
            played.put(new JSONObject().put("id", playedIds.get(i)).put("type", "track"));
        }
        JSONObject payload = new JSONObject()
                .put("feed_preference", pref)
                .put("played_media", played)
                .put("did_first_use_time", System.currentTimeMillis() / 1000L)
                .put("is_first_request", false)
                .put("is_did_first_request", false)
                .put("feed_counts", new JSONObject().put("mix_session_count", 1));
        JSONObject res = read(Uri.parse(API_BASE + "/luna/pc/feed/song-tab?" + WEB_Q),
                12000, webHeaders(), payload);
        JSONArray items = res.optJSONArray("items");
        List<Track> tracks = new ArrayList<>();
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !"track".equals(item.optString("type"))) continue;
            JSONObject entity = item.optJSONObject("entity");
            JSONObject tw = entity == null ? null : entity.optJSONObject("track_wrapper");
            Track track = Track.fromApiTrack(tw == null ? null : tw.optJSONObject("track"));
            if (track != null && ID.matcher(track.id).matches() && seen.add(track.id)) {
                tracks.add(track);
            }
        }
        return tracks;
    }

    TrackExtras fetchTrackExtras(String trackId) throws Exception {
        if (trackId == null || !ID.matcher(trackId).matches()) {
            return new TrackExtras("", null);
        }
        JSONObject data = seo(trackId);
        String coverUrl = "";
        JSONObject seoTrack = data.optJSONObject("seo_track");
        JSONObject track = seoTrack == null ? null : seoTrack.optJSONObject("track");
        JSONObject album = track == null ? null : track.optJSONObject("album");
        JSONObject cover = album == null ? null : album.optJSONObject("url_cover");
        if (cover != null) {
            String uri = cover.optString("uri", "").trim();
            String prefix = cover.optString("template_prefix", "tplv-b829550vbb").trim();
            JSONArray urls = cover.optJSONArray("urls");
            String base = urls != null && urls.length() > 0 ? urls.optString(0, "").trim() : "";
            if (!base.isEmpty() && !uri.isEmpty()) {
                coverUrl = base + uri + "~" + prefix + "-resize:240:240.jpeg";
            }
        }
        JSONObject lyr = data.optJSONObject("lyric");
        String rawLyric = lyr == null ? "" : lyr.optString("content", "");
        return new TrackExtras(coverUrl, Lyrics.parse(rawLyric));
    }

    byte[] fetchCoverBytes(String rawUrl) throws Exception {
        if (rawUrl == null || rawUrl.isEmpty()) return null;
        Uri uri = Uri.parse(rawUrl);
        if (!isHttps(uri)) return null;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (!(host.endsWith(".douyinpic.com") || host.endsWith(".byteimg.com")
                || host.endsWith(".qishui.com"))) return null;
        Map<String, String> headers = Collections.singletonMap("User-Agent", WEB_UA);
        HttpURLConnection conn = connect(uri, 8000, headers);
        conn.setRequestProperty("Accept", "image/jpeg, image/webp, image/png");
        try {
            if (conn.getResponseCode() != 200) return null;
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted()) return null;
                    if (out.size() + n > 256 * 1024) return null;
                    out.write(buf, 0, n);
                }
                return out.size() > 0 ? out.toByteArray() : null;
            }
        } finally {
            conn.disconnect();
        }
    }

    private List<Track> chartTracks(String chartId) throws Exception {
        JSONObject res;
        try {
            res = read(Uri.parse(API_BASE + "/luna/pc/charts/" + Uri.encode(chartId) + "?" + WEB_Q),
                    15000, webHeaders());
        } catch (Exception primary) {
            res = read(Uri.parse("https://api5-lf.qishui.com/luna/charts/" + Uri.encode(chartId) + "?charge=0"),
                    15000, webHeaders());
        }
        JSONObject chart = res.optJSONObject("chart");
        JSONArray ranks = chart == null ? null : chart.optJSONArray("track_ranks");
        List<Track> tracks = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; ranks != null && i < Math.min(ranks.length(), QUEUE_LIMIT); i++) {
            JSONObject entry = ranks.optJSONObject(i);
            Track track = Track.fromApiTrack(entry == null ? null : entry.optJSONObject("track"));
            if (track != null && ID.matcher(track.id).matches() && seen.add(track.id)) tracks.add(track);
        }
        return tracks;
    }

    List<SearchItem> searchCollections(String kind, String keyword) throws Exception {
        String url = API_BASE + "/luna/pc/search/" + kind
                + "?q=" + Uri.encode(keyword.trim())
                + "&cursor=0&count=20&search_id=" + UUID.randomUUID()
                + "&search_method=input&debug_params=&from_search_id=&search_scene=&" + WEB_Q;
        JSONObject res = read(Uri.parse(url), 12000, webHeaders());
        JSONArray groups = res.optJSONArray("result_groups");
        List<SearchItem> out = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (int g = 0; groups != null && g < groups.length(); g++) {
            JSONObject group = groups.optJSONObject(g);
            JSONArray data = group == null ? null : group.optJSONArray("data");
            for (int i = 0; data != null && i < data.length(); i++) {
                JSONObject row = data.optJSONObject(i);
                JSONObject entity = row == null ? null : row.optJSONObject("entity");
                JSONObject obj = entity == null ? null : entity.optJSONObject(kind);
                if (obj == null) continue;
                String id = obj.optString("id").trim();
                if (id.isEmpty() || !seen.add(id)) continue;
                if ("playlist".equals(kind)) {
                    String title = obj.optString("title", "歌单").trim();
                    int cnt = obj.optInt("count_tracks", 0);
                    out.add(new SearchItem(kind, id, title, cnt > 0 ? "歌单 · " + cnt + " 首" : "歌单"));
                } else if ("album".equals(kind)) {
                    String title = obj.optString("name", "专辑").trim();
                    JSONArray artists = obj.optJSONArray("artists");
                    String artist = artists != null && artists.length() > 0
                            ? artists.optJSONObject(0).optString("name", "") : "";
                    int cnt = obj.optInt("count_tracks", 0);
                    String sub = artist.isEmpty() ? "专辑" : artist;
                    if (cnt > 0) sub += " · " + cnt + " 首";
                    out.add(new SearchItem(kind, id, title, sub));
                } else if ("artist".equals(kind)) {
                    String name = obj.optString("name", "歌手").trim();
                    int cnt = obj.optInt("count_tracks", 0);
                    out.add(new SearchItem(kind, id, name, cnt > 0 ? "歌手 · " + cnt + " 首" : "歌手"));
                }
                if (out.size() >= 30) return out;
            }
        }
        return out;
    }

    List<Track> collectionTracks(String kind, String id) throws Exception {
        List<Track> tracks = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        if ("playlist".equals(kind)) {
            String url = API_BASE + "/luna/pc/playlist/detail?playlist_id=" + Uri.encode(id)
                    + "&count=100&" + pcQuery();
            JSONObject res = read(Uri.parse(url), 15000, pcHeaders());
            JSONArray media = res.optJSONArray("media_resources");
            for (int i = 0; media != null && i < Math.min(media.length(), QUEUE_LIMIT); i++) {
                JSONObject item = media.optJSONObject(i);
                JSONObject entity = item == null ? null : item.optJSONObject("entity");
                JSONObject tw = entity == null ? null : entity.optJSONObject("track_wrapper");
                JSONObject tObj = tw != null ? tw.optJSONObject("track")
                        : (entity == null ? null : entity.optJSONObject("track"));
                Track track = Track.fromApiTrack(tObj);
                if (track != null && ID.matcher(track.id).matches() && seen.add(track.id)) tracks.add(track);
            }
        } else if ("album".equals(kind)) {
            String url = API_BASE + "/luna/pc/albums/" + Uri.encode(id) + "?" + WEB_Q;
            JSONObject res = read(Uri.parse(url), 15000, webHeaders());
            JSONArray arr = res.optJSONArray("tracks");
            for (int i = 0; arr != null && i < Math.min(arr.length(), QUEUE_LIMIT); i++) {
                Track track = Track.fromApiTrack(arr.optJSONObject(i));
                if (track != null && ID.matcher(track.id).matches() && seen.add(track.id)) tracks.add(track);
            }
        } else if ("artist".equals(kind)) {
            String url = API_BASE + "/luna/pc/artists/" + Uri.encode(id) + "/tracks?count=50&" + WEB_Q;
            JSONObject res = read(Uri.parse(url), 15000, webHeaders());
            JSONArray arr = res.optJSONArray("tracks");
            for (int i = 0; arr != null && i < Math.min(arr.length(), QUEUE_LIMIT); i++) {
                Track track = Track.fromApiTrack(arr.optJSONObject(i));
                if (track != null && ID.matcher(track.id).matches() && seen.add(track.id)) tracks.add(track);
            }
        }
        return tracks;
    }

    List<SearchItem> myPlaylists() throws Exception {
        if (!DirectQr.isLoggedIn(context)) {
            throw new ApiException("请先在「账号」页扫码登录");
        }
        List<SearchItem> out = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        Map<String, String> headers = pcHeaders();
        String pq = pcQuery();
        boolean fetchedOwn = false;
        try {
            JSONObject res = read(Uri.parse(API_BASE + "/luna/pc/me/playlist?cursor=&count=50&" + pq),
                    12000, headers);
            if (res.optInt("status_code") == 0) {
                fetchedOwn = true;
                appendPlaylists(res.optJSONArray("playlists"), false, seen, out);
            } else {
                AppLog.w("me", "me/playlist status_code=" + res.optInt("status_code"));
            }
        } catch (Exception err) {
            AppLog.w("me", "me/playlist err=" + err.getClass().getSimpleName());
        }
        if (!fetchedOwn || out.isEmpty()) {
            try {
                JSONObject me = read(Uri.parse(API_BASE + "/luna/pc/me?" + pq), 12000, headers);
                JSONObject info = me.optJSONObject("my_info");
                String uid = info == null ? "" : info.optString("id").trim();
                if (!uid.isEmpty()) {
                    JSONObject res = read(Uri.parse(API_BASE + "/luna/pc/user/playlist?user_id="
                            + Uri.encode(uid) + "&cursor=&count=50&" + pq), 12000, headers);
                    if (res.optInt("status_code") == 0) {
                        appendPlaylists(res.optJSONArray("playlists"), false, seen, out);
                    }
                }
            } catch (Exception err) {
                AppLog.w("me", "user/playlist err=" + err.getClass().getSimpleName());
            }
        }
        try {
            JSONObject col = read(Uri.parse(API_BASE
                    + "/luna/me/collection/mixed?cursor=&count=50&item_types=playlist&" + pq),
                    12000, headers);
            JSONArray mixed = col.optJSONArray("mixed_collections");
            for (int i = 0; mixed != null && i < mixed.length(); i++) {
                JSONObject item = mixed.optJSONObject(i);
                JSONObject pl = item == null ? null : item.optJSONObject("playlist");
                if (pl == null) continue;
                String id = pl.optString("id").trim();
                if (id.isEmpty() || !seen.add(id)) continue;
                String title = playlistTitle(pl);
                int cnt = pl.optInt("count_tracks", 0);
                out.add(new SearchItem("playlist", id, title, cnt > 0 ? "收藏歌单 · " + cnt + " 首" : "收藏歌单"));
            }
        } catch (Exception ignored) {
            // Optional collected playlists; ignore if empty or unavailable.
        }
        AppLog.i("me", "myPlaylists loaded count=" + out.size());
        return out;
    }

    private static void appendPlaylists(JSONArray arr, boolean collected, HashSet<String> seen,
                                        List<SearchItem> out) {
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject pl = arr.optJSONObject(i);
            if (pl == null) continue;
            String id = pl.optString("id").trim();
            if (id.isEmpty() || !seen.add(id)) continue;
            String title = playlistTitle(pl);
            int cnt = pl.optInt("count_tracks", 0);
            boolean fav = pl.optBoolean("is_default") || title.contains("我喜欢");
            String tag = fav ? "♥ 我喜欢的音乐" : collected ? "收藏歌单" : "我的歌单";
            String display = fav && !title.startsWith("♥") ? "♥ " + title : title;
            String sub = cnt > 0 ? tag + " · " + cnt + " 首" : tag;
            SearchItem entry = new SearchItem("playlist", id, display, sub);
            if (fav) out.add(0, entry);
            else out.add(entry);
        }
    }

    private static String playlistTitle(JSONObject pl) {
        String t = pl.optString("public_title", "").trim();
        if (t.isEmpty()) t = pl.optString("title", "").trim();
        if (t.isEmpty()) t = pl.optString("name", "歌单").trim();
        return t.isEmpty() ? "歌单" : t;
    }

    private String pcQuery() {
        SharedPreferences prefs = config(context);
        String did = prefs.getString("qr_device_id", "");
        String iid = prefs.getString("qr_install_id", "");
        return "aid=386088&app_name=luna_pc&region=cn&geo_region=cn&os_region=cn&sim_region="
                + "&device_id=" + Uri.encode(did)
                + "&cdid=&iid=" + Uri.encode(iid)
                + "&version_name=3.3.0&version_code=30030000&channel=official&build_mode=master"
                + "&network_carrier=&ac=wifi&tz_name=Asia%2FShanghai&resolution="
                + "&device_platform=windows&device_type=Windows&os_version=Windows+11"
                + "&fp=" + Uri.encode(did);
    }

    private Map<String, String> pcHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "LunaPC/3.0.0(290101097)");
        headers.put("x-luna-background-type", "foreground");
        headers.put("x-luna-is-background-req", "0");
        headers.put("x-luna-is-local-user", "1");
        String ck = DirectQr.cookie(context);
        if (!ck.isEmpty()) headers.put("Cookie", ck);
        return headers;
    }

    private Map<String, String> webHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", WEB_UA);
        String ck = DirectQr.cookie(context);
        if (!ck.isEmpty()) headers.put("Cookie", ck);
        return headers;
    }

    void copyForOffline(Track track, OutputStream out, long maxBytes) throws Exception {
        if (!track.local.isEmpty()) {
            Uri uri = Uri.parse(track.local);
            if (!"content".equals(uri.getScheme())) throw new ApiException("本地文件地址无效");
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                copyBounded(in, out, maxBytes);
            }
            return;
        }
        if (!ID.matcher(track.id).matches()) throw new ApiException("曲目 ID 无效");
        Source source = publicSource(track.id);
        if (!source.cacheable) throw new ApiException("这首歌目前未确认可以离线缓存");
        HttpURLConnection connection = connect(source.uri, 12000, Collections.emptyMap());
        connection.setRequestProperty("Accept", "audio/mp4, audio/*, application/octet-stream");
        try {
            int code = connection.getResponseCode();
            if (code != 200) {
                AppLog.w("offline", "download status=" + code + " id=" + track.id);
                throw new ApiException("下载失败，请重新缓存");
            }
            String type = connection.getContentType();
            if (type == null || !(type.startsWith("audio/") || type.startsWith("video/mp4")
                    || type.startsWith("application/octet-stream"))) {
                throw new ApiException("收到的内容不是可缓存音频");
            }
            long length = parseContentLength(connection);
            if (length > maxBytes) throw new ApiException("曲目已超出缓存空间");
            try (InputStream in = connection.getInputStream()) {
                copyBounded(in, out, maxBytes);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static long parseContentLength(HttpURLConnection connection) {
        String header = connection.getHeaderField("Content-Length");
        if (header == null) return -1;
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    private static void copyBounded(InputStream in, OutputStream out, long limit) throws IOException {
        if (in == null) throw new ApiException("读取音频失败");
        byte[] block = new byte[16384];
        long written = 0;
        int count;
        while ((count = in.read(block)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new ApiException("缓存已取消");
            written += count;
            if (written > limit) throw new ApiException("曲目已超出缓存空间");
            out.write(block, 0, count);
        }
        if (written == 0) throw new ApiException("音频为空");
    }

    private static boolean sodaLink(Uri uri) {
        if (!isHttps(uri)) return false;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.equals("qishui.douyin.com") || host.equals("qishui.com")
                || host.equals("www.qishui.com") || host.equals("music.douyin.com");
    }

    private static String trackId(String query) throws Exception {
        if (ID.matcher(query).matches()) return query;
        Matcher link = URL_TEXT.matcher(query);
        while (link.find()) {
            Uri uri = Uri.parse(link.group());
            if (!sodaLink(uri)) continue;
            for (int retry = 0; retry < 5; retry++) {
                Matcher match = ID_IN_LINK.matcher(Uri.decode(uri.toString()));
                if (match.find()) return match.group(1);
                HttpURLConnection connection = connect(uri, 5000, Collections.emptyMap());
                try {
                    int status = connection.getResponseCode();
                    String location = connection.getHeaderField("Location");
                    if (status < 300 || status >= 400 || location == null) break;
                    uri = Uri.parse(new URL(new URL(uri.toString()), location).toString());
                    if (!sodaLink(uri)) break;
                } finally {
                    connection.disconnect();
                }
            }
            throw new ApiException("链接中没有可识别的单曲，请使用单曲分享链接");
        }
        return null;
    }

    private static JSONObject seo(String id) throws Exception {
        JSONObject result = read(Uri.parse(SEO + "?track_id=" + id + "&device_platform=web"),
                10000, Collections.emptyMap());
        if (result.optInt("status_code") != 0) throw new ApiException("汽水暂未提供这首歌");
        return result;
    }

    private static JSONObject unwrapVideoModel(JSONObject player) {
        Object value = player.opt("video_model");
        for (int depth = 0; depth < 3; depth++) {
            if (value instanceof JSONObject) return (JSONObject) value;
            if (!(value instanceof String)) return null;
            String text = ((String) value).trim();
            if (text.isEmpty() || "null".equals(text)) return null;
            try {
                if (text.startsWith("{")) return new JSONObject(text);
                if (text.startsWith("\"")) {
                    value = new org.json.JSONTokener(text).nextValue();
                    continue;
                }
                return null;
            } catch (Exception invalid) {
                return null;
            }
        }
        return value instanceof JSONObject ? (JSONObject) value : null;
    }

    private String effectivePublicQuality() {
        String pref = qualityPreference(context);
        if (QUALITY_AUTO.equals(pref)) {
            try {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null && !cm.isActiveNetworkMetered()) return QUALITY_HIGHEST;
            } catch (RuntimeException ignored) {
                // Default to balanced higher tier.
            }
            return QUALITY_HIGHER;
        }
        if (QUALITY_LOSSLESS.equals(pref)) return QUALITY_HIGHEST;
        return pref;
    }

    private Source publicSource(String id) throws Exception {
        JSONObject data = seo(id);
        JSONObject track = data.getJSONObject("seo_track").getJSONObject("track");
        JSONObject player = data.getJSONObject("track_player");
        JSONObject model = unwrapVideoModel(player);
        if (model != null && !hasAuth(model) && !hasAuth(player)) {
            JSONArray list = model.optJSONArray("video_list");
            String target = effectivePublicQuality();
            long targetBps = QUALITY_MEDIUM.equals(target) ? 64000L
                    : QUALITY_HIGHEST.equals(target) ? 260000L : 128000L;
            JSONObject best = null;
            JSONObject bestMeta = null;
            boolean exactMatched = false;
            long distance = Long.MAX_VALUE;
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject entry = list.getJSONObject(i);
                JSONObject meta = entry.optJSONObject("video_meta");
                if (meta == null || hasAuth(entry) || hasAuth(meta)
                        || !"m4a".equalsIgnoreCase(meta.optString("vtype"))) continue;
                if (mediaUrl(entry) == null) continue;
                String q = meta.optString("quality", "").toLowerCase(Locale.ROOT).trim();
                boolean match = target.equals(q);
                long delta = Math.abs(meta.optLong("bitrate", 128000) - targetBps);
                if (match && (!exactMatched || delta < distance)) {
                    best = entry;
                    bestMeta = meta;
                    exactMatched = true;
                    distance = delta;
                } else if (!exactMatched && delta < distance) {
                    best = entry;
                    bestMeta = meta;
                    distance = delta;
                }
            }
            if (best != null) {
                double duration = model.optDouble("video_duration", 0);
                double full = track.optDouble("duration", 0) / 1000.0;
                JSONObject labels = track.optJSONObject("label_info");
                boolean restricted = labels != null && labels.optBoolean("only_vip_playable");
                boolean preview = duration > 0 && full > 0 ? duration + 5 < full : restricted;
                boolean cacheable = !preview && duration > 0 && full > 0 && !restricted;
                return new Source(mediaUrl(best), preview, Collections.emptyMap(), cacheable, null,
                        formatStreamQuality(bestMeta));
            }
        }
        throw new ApiException("这首歌没有可直放的公开音频，请连接私有服务后重试");
    }

    private static String formatStreamQuality(JSONObject meta) {
        if (meta == null) return "";
        String q = meta.optString("quality", "").toLowerCase(Locale.ROOT).trim();
        long br = meta.optLong("bitrate", 0);
        long kbps = br > 1000 ? br / 1000 : br;
        String tier = q.contains("lossless") ? "无损"
                : q.contains("highest") ? "极高"
                : q.contains("higher") ? "标准"
                : q.contains("medium") || q.contains("low") ? "流畅"
                : kbps >= 220 ? "极高" : kbps >= 100 ? "标准" : kbps > 0 ? "流畅" : "";
        if (tier.isEmpty()) return "";
        return kbps > 0 ? tier + " " + kbps + "k" : tier;
    }

    private static Uri mediaUrl(JSONObject item) {
        Uri url = Uri.parse(item.optString("main_url"));
        if (isHttps(url)) return url;
        url = Uri.parse(item.optString("backup_url"));
        return isHttps(url) ? url : null;
    }

    private static boolean hasAuth(JSONObject item) {
        for (String key : new String[]{"play_auth", "PlayAuth", "spade_a", "SpadeA", "spadeA", "encrypt_info", "EncryptInfo", "encryptInfo"}) {
            if (item.has(key) && !item.isNull(key) && !item.optString(key).trim().isEmpty()) return true;
        }
        return false;
    }

    private Map<String, String> authorization() {
        return Collections.singletonMap("Authorization", "Bearer " + token);
    }

    private JSONObject bridgeRequest(String path, int timeout) throws Exception {
        if (!connected()) throw new ApiException("请先配置私有音乐服务");
        return read(Uri.parse(bridge + path), timeout, authorization());
    }

    private static JSONObject read(Uri uri, int timeout, Map<String, String> headers) throws Exception {
        return read(uri, timeout, headers, null);
    }

    private static JSONObject read(Uri uri, int timeout, Map<String, String> headers, JSONObject payload)
            throws Exception {
        HttpURLConnection connection = connect(uri, timeout, headers);
        String safePath = uri.getPath() == null ? "/" : uri.getPath();
        try {
            if (payload != null) {
                byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) { out.write(body); }
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                String code = readErrorCode(connection.getErrorStream());
                AppLog.w("net", "http status=" + status + " path=" + safePath
                        + (code.isEmpty() ? "" : " code=" + code));
                throw classifyHttpError(status, code);
            }
            try (InputStream in = connection.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new ApiException("请求已取消");
                    if (out.size() + count > 768 * 1024) throw new ApiException("返回数据过大");
                    out.write(buffer, 0, count);
                }
                String text = out.toString("UTF-8").trim();
                if (text.isEmpty()) {
                    AppLog.w("net", "empty body path=" + safePath);
                    throw new ApiException("服务返回空数据，请稍后重试");
                }
                return new JSONObject(text);
            }
        } catch (IOException failure) {
            if (!(failure instanceof ApiException)) {
                AppLog.w("net", "io err=" + failure.getClass().getSimpleName() + " path=" + safePath);
            }
            throw failure;
        } finally {
            connection.disconnect();
        }
    }

    private static String readErrorCode(InputStream stream) {
        if (stream == null) return "";
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = in.read(buffer)) != -1) {
                int take = Math.min(count, 4096 - out.size());
                if (take <= 0) break;
                out.write(buffer, 0, take);
            }
            String text = out.toString("UTF-8").trim();
            if (!text.startsWith("{")) return "";
            String code = new JSONObject(text).optString("error", "").trim();
            return code.length() > 64 ? code.substring(0, 64) : code;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static ApiException classifyHttpError(int status, String code) {
        if (status == 401) return new ApiException(status, code, "连接令牌无效，请检查设置");
        if (status == 403) return new ApiException(status, code, "请先登录汽水账号");
        if (status == 400) {
            switch (code) {
                case "phone": return new ApiException(status, code, "请输入有效的 11 位手机号");
                case "code": return new ApiException(status, code, "请输入 6 位验证码");
                case "code_rejected": return new ApiException(status, code, "验证码错误，请重试");
                case "sms_expired": return new ApiException(status, code, "验证码已过期，请重新获取");
                case "Invalid search term": return new ApiException(status, code, "请输入有效的搜索关键词");
                case "Invalid track ID": return new ApiException(status, code, "曲目 ID 无效");
                case "invalid_scene": return new ApiException(status, code, "无效的场景模式");
                default: return new ApiException(status, code, "请求参数无效（HTTP 400）");
            }
        }
        if (status == 404 && code.startsWith("Audio expired")) {
            return new ApiException(status, code, "暂存音频已过期，请重新播放");
        }
        if (status == 409 && "session_changed".equals(code)) {
            return new ApiException(status, code, "登录状态已变化，请重试");
        }
        if (status == 413) return new ApiException(status, code, "音频文件过大，超出服务限制");
        if (status == 429) {
            switch (code) {
                case "qr_limited": return new ApiException(status, code, "刷新二维码太频繁，请稍后再试");
                case "sms_limited": return new ApiException(status, code, "获取验证码太频繁，请稍后再试");
                case "auth_busy": return new ApiException(status, code, "正在处理账号操作，请稍后再试");
                default: return new ApiException(status, code, "操作太频繁，请稍后再试");
            }
        }
        if (status == 501) return new ApiException(status, code, "私有服务尚未接入手机号登录");
        if (status == 502) {
            if ("qr_render".equals(code)) return new ApiException(status, code, "二维码生成失败，请刷新重试");
            if ("scene_queue_invalid".equals(code)) return new ApiException(status, code, "场景返回数据异常，请稍后重试");
            return new ApiException(status, code, "服务返回异常数据（HTTP 502）");
        }
        if (status == 503) {
            switch (code) {
                case "Search signer is not configured":
                case "signer_required":
                    return new ApiException(status, code, "私有服务未配置签名器，暂不可用");
                case "The bridge is preparing another track":
                    return new ApiException(status, code, "私有服务正在准备另一首歌，请稍候");
                case "host_browser":
                    return new ApiException(status, code, "无法在私有服务主机打开验证浏览器");
                case "Upstream search failed":
                    return new ApiException(status, code, "搜索服务暂不可用，请检查签名或网络");
                case "scene_upstream":
                case "scene_queue_upstream":
                    return new ApiException(status, code, "读取场景失败，请检查签名或网络");
                case "qr_upstream":
                    return new ApiException(status, code, "二维码服务暂不可用，请稍后重试");
                case "sms_provider":
                    return new ApiException(status, code, "短信服务暂不可用，请稍后重试");
                case "Upstream playback resolution failed":
                case "Upstream audio transfer failed":
                    return new ApiException(status, code, "音频获取失败，请检查网络或账号权益");
                default:
                    return new ApiException(status, code, "私有服务暂时不可用，请检查签名或登录配置");
            }
        }
        return new ApiException(status, code, "服务请求失败（HTTP " + status + "）");
    }

    private static HttpURLConnection connect(Uri uri, int timeout, Map<String, String> headers)
            throws IOException {
        if (!isHttps(uri)) throw new ApiException("需要 HTTPS 地址");
        HttpURLConnection connection = (HttpURLConnection) new URL(uri.toString()).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(6000);
        connection.setReadTimeout(timeout);
        connection.setRequestProperty("Accept", "application/json");
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            connection.setRequestProperty(entry.getKey(), entry.getValue());
        }
        return connection;
    }
}
