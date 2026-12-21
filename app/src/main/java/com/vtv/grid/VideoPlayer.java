package com.vtv.grid;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.TextureView;
import android.view.View;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.decoder.ffmpeg.FfmpegLibrary;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider;
import androidx.media3.exoplayer.drm.DrmSessionManager;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;

import org.json.JSONObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bộ phát video bằng media3 (ExoPlayer), cấu hình giống app IPTV Box để phát được nhiều loại link:
 *  - HLS (.m3u8), DASH (.mpd), MPEG-TS, MP4, MKV, FLV, WebM, MP3/AAC...; RTMP, RTSP, UDP multicast;
 *  - link KHÔNG có đuôi file, link chuyển hướng (xem LinkResolver);
 *  - tiêu đề HTTP riêng của từng kênh (User-Agent, Referer, Origin, Cookie...);
 *  - kênh mã hóa DRM: ClearKey (kid:key) và Widevine (qua máy chủ giấy phép);
 *  - box cũ: giải mã dự phòng, FFmpeg cho âm thanh AC3/E-AC3/DTS/TrueHD/MP2 mà phần cứng không giải mã được,
 *    TLS dự phòng khi bắt tay HTTPS lỗi.
 * Hình ảnh vẽ lên một TextureView nằm SAU WebView; WebView để trong suốt nên OSD/thông báo vẫn hiện đè lên video.
 * Mọi hàm public phải gọi từ luồng giao diện (UI thread).
 *
 * Chất lượng (quality):
 *  - "auto": ExoPlayer tự chọn theo băng thông, bị giới hạn theo kích thước màn hình TV (hành vi mặc định cũ).
 *  - "best": luôn chọn luồng độ phân giải cao nhất mà máy giải mã được (bỏ qua giới hạn theo màn hình).
 *  - "1080", "720", "480", "360"...: chọn luồng cao nhất không vượt quá chiều cao này (bỏ qua giới hạn theo màn hình);
 *    không có luồng nào thấp hơn thì lấy luồng thấp nhất.
 */
final class VideoPlayer {

    interface Listener {
        /**
         * type: "playing" | "waiting"
         *     | "error" (lỗi có thể thử lại) | "dead" (lỗi chắc chắn không khá hơn nếu thử lại: link chết, định dạng/DRM không hỗ trợ)
         *     | "note" (cảnh báo: máy không giải mã được video/âm thanh của kênh)
         *     | "fatal" (không khởi tạo được bộ phát) | "size" (detail = "1920x1080").
         */
        void onVideoEvent(String type, String detail);
    }

    /** Tùy chọn riêng của một kênh, do trang web gửi sang dạng JSON: {"a":lần thử,"h":{tiêu đề},"dt":loại DRM,"dk":khóa DRM}. */
    private static final class Opts {
        final Map<String, String> headers = new HashMap<String, String>();
        String drmType;
        String drmKey;
        int attempt;   // 0 = lần phát đầu; >= 1 = đang thử lại (dò kỹ link, đổi User-Agent)

        static Opts parse(String json) {
            Opts o = new Opts();
            if (json == null || json.length() == 0) return o;
            try {
                JSONObject j = new JSONObject(json);
                o.attempt = j.optInt("a", 0);
                JSONObject h = j.optJSONObject("h");
                if (h != null) {
                    Iterator<String> it = h.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        String v = h.optString(k, "");
                        if (k.length() > 0 && v.length() > 0) o.headers.put(k, v);
                    }
                }
                String dt = j.optString("dt", "");
                String dk = j.optString("dk", "");
                o.drmType = dt.length() > 0 ? dt : null;
                o.drmKey = dk.length() > 0 ? dk : null;
            } catch (Throwable ignored) {
                // tùy chọn hỏng: phát như link thường
            }
            return o;
        }
    }

    private static final Set<String> FF_MIMES = new HashSet<String>();

    static {
        FF_MIMES.add(MimeTypes.AUDIO_AC3);
        FF_MIMES.add(MimeTypes.AUDIO_E_AC3);
        FF_MIMES.add(MimeTypes.AUDIO_E_AC3_JOC);
        FF_MIMES.add(MimeTypes.AUDIO_DTS);
        FF_MIMES.add(MimeTypes.AUDIO_DTS_HD);
        FF_MIMES.add(MimeTypes.AUDIO_DTS_EXPRESS);
        FF_MIMES.add(MimeTypes.AUDIO_TRUEHD);
        FF_MIMES.add(MimeTypes.AUDIO_MPEG_L2);
    }

    private static final int MAX_SSL_RETRY = 4;

    private final Context ctx;
    private final TextureView view;
    private final String userAgent;      // User-Agent mặc định (của WebView)
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final SharedPreferences prefs;
    private final DefaultDrmSessionManagerProvider defaultDrm = new DefaultDrmSessionManagerProvider();
    private final ConcurrentHashMap<String, String> goodUa = new ConcurrentHashMap<String, String>();

    private ExoPlayer player;
    private boolean active = false;
    private boolean ready = false;       // đã lên hình (STATE_READY) ở lần kết nối hiện tại
    private String quality = "auto";
    private int capH = 0;
    private int token = 0;               // tăng mỗi lần phát/dừng, để bỏ kết quả dò link đã cũ
    private int sslRetry = 0;
    private boolean ffmpegOn = false;
    private boolean ffmpegBlocked = false;

    private String curUrl;
    private Opts curOpts = new Opts();

    // Đọc từ luồng tải dữ liệu của bộ phát nên để volatile
    private volatile Map<String, String> streamHeaders = Collections.emptyMap();
    private volatile String streamUa;
    private volatile DrmSessionManager drmManager;
    private MediaItem.DrmConfiguration curDrm;
    private WifiManager.MulticastLock mcLock;

    VideoPlayer(Context ctx, TextureView view, String userAgent, Listener listener) {
        this.ctx = ctx;
        this.view = view;
        this.userAgent = userAgent != null && userAgent.length() > 0 ? userAgent : LinkResolver.UA_CHROME;
        this.streamUa = this.userAgent;
        this.listener = listener;
        this.prefs = ctx.getSharedPreferences("vtvplayer", Context.MODE_PRIVATE);
        // Lần trước bộ giải mã FFmpeg làm app đóng đột ngột thì tắt nó đi (âm thầm)
        SharedPreferences cp = ctx.getSharedPreferences("vtvcrash", Context.MODE_PRIVATE);
        if (cp.getBoolean("ffmpeg", false)) {
            cp.edit().clear().commit();
            prefs.edit().putBoolean("ffmpeg_blocked", true).commit();
        }
        ffmpegBlocked = prefs.getBoolean("ffmpeg_blocked", false);
    }

    // ---------------------------------------------------------------------------------------------
    // Dựng bộ phát

    private void ensurePlayer() {
        if (player == null) buildPlayer(false);
    }

    /** Mặc định dùng bộ giải mã của máy. FFmpeg chỉ bật khi kênh có âm thanh mà máy không giải mã được. */
    private void buildPlayer(boolean withFfmpeg) {
        DefaultRenderersFactory rf = new DefaultRenderersFactory(ctx)
                .setExtensionRendererMode(withFfmpeg
                        ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                        : DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
                .setEnableDecoderFallback(true);

        DataSource.Factory http = new DataSource.Factory() {
            @Override
            public DataSource createDataSource() {
                Map<String, String> h = streamHeaders;
                String ua = h.get("User-Agent");
                Map<String, String> rest = new HashMap<String, String>(h);
                rest.remove("User-Agent");
                return new DefaultHttpDataSource.Factory()
                        .setUserAgent(ua != null ? ua : streamUa)
                        .setDefaultRequestProperties(rest)
                        .setAllowCrossProtocolRedirects(true)
                        .setConnectTimeoutMs(10000)
                        .setReadTimeoutMs(15000)
                        .createDataSource();
            }
        };
        // DefaultDataSource: ngoài http còn đọc udp:// (multicast), rtmp://...
        DataSource.Factory dataSources = new DefaultDataSource.Factory(ctx, http);
        // Luồng TS trực tiếp: cho phép bắt đầu ở khung hình I không phải IDR, vào hình nhanh hơn
        DefaultExtractorsFactory extractors = new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
                .setConstantBitrateSeekingEnabled(true);
        DefaultMediaSourceFactory sources = new DefaultMediaSourceFactory(dataSources, extractors)
                .setDrmSessionManagerProvider(new DrmSessionManagerProvider() {
                    @Override
                    public DrmSessionManager get(MediaItem item) {
                        DrmSessionManager m = drmManager;
                        return m != null ? m : defaultDrm.get(item);
                    }
                });
        // Máy ít RAM (box cũ): đệm ít hơn để đỡ giật, đỡ bị hệ thống đóng app
        boolean lowRam = false;
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            lowRam = am.isLowRamDevice() || am.getMemoryClass() <= 64;
        } catch (Throwable ignored) {
        }
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(lowRam ? 8000 : 15000, lowRam ? 15000 : 30000, 1500, 3000)
                .build();
        player = new ExoPlayer.Builder(ctx, rf)
                .setMediaSourceFactory(sources)
                .setLoadControl(load)
                .build();
        ffmpegOn = withFfmpeg;
        player.setVideoTextureView(view);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (!active) return;
                if (state == Player.STATE_READY) {
                    ready = true;
                    sslRetry = 0;
                    listener.onVideoEvent("playing", "");
                } else if (state == Player.STATE_BUFFERING) {
                    listener.onVideoEvent("waiting", "");
                } else if (state == Player.STATE_ENDED) {
                    // Truyền hình trực tiếp mà luồng kết thúc = bị ngắt: để trang web thử kết nối lại
                    listener.onVideoEvent("error", "luồng bị ngắt");
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                if (!active) return;
                boolean wasReady = ready;
                ready = false;
                handleError(error, wasReady);
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                if (!active) return;
                try {
                    applyOverride(tracks, false);
                } catch (Throwable ignored) {
                }
                try {
                    noteUnsupported(tracks);
                    maybeUseFfmpeg(tracks);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onVideoSizeChanged(VideoSize size) {
                if (!active || size == null || size.width <= 0 || size.height <= 0) return;
                listener.onVideoEvent("size", size.width + "x" + size.height);
            }
        });
        applyParams();   // bộ phát có thể được dựng lại (FFmpeg...): luôn áp lại chất lượng đã chọn
    }

    // ---------------------------------------------------------------------------------------------
    // FFmpeg (giải mã âm thanh dự phòng)

    private void maybeUseFfmpeg(Tracks tracks) {
        if (ffmpegOn || ffmpegBlocked || tracks == null) return;
        boolean needFf = false;
        List<Tracks.Group> groups = tracks.getGroups();
        for (int gi = 0; gi < groups.size(); gi++) {
            Tracks.Group g = groups.get(gi);
            if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
            for (int i = 0; i < g.length; i++) {
                String m = g.getTrackFormat(i).sampleMimeType;
                if (g.isTrackSelected(i) && m != null && FF_MIMES.contains(m)) needFf = true;
            }
        }
        boolean unsupported = tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO);
        if (needFf || unsupported) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    reloadWithFfmpeg();
                }
            });
        }
    }

    private void reloadWithFfmpeg() {
        if (!active || ffmpegOn || ffmpegBlocked || curUrl == null) return;
        // Android 4.4: thư viện FFmpeg (dựng cho Android 5+) không nạp được thì bỏ qua
        if (Build.VERSION.SDK_INT < 21) return;
        try {
            if (!FfmpegLibrary.isAvailable()) return;
        } catch (Throwable t) {
            return;
        }
        ctx.getSharedPreferences("vtvcrash", Context.MODE_PRIVATE).edit().putBoolean("ffmpeg", true).commit();
        try {
            player.release();
        } catch (Throwable ignored) {
        }
        buildPlayer(true);
        view.setVisibility(View.VISIBLE);
        begin();
    }

    /** Gọi khi app dừng bình thường: xóa dấu "đang dùng FFmpeg" (còn nguyên nghĩa là lần trước app bị đóng đột ngột). */
    void markClean() {
        ctx.getSharedPreferences("vtvcrash", Context.MODE_PRIVATE).edit().remove("ffmpeg").commit();
    }

    private static String mimeOf(Tracks tracks, int type) {
        List<Tracks.Group> groups = tracks.getGroups();
        for (int i = 0; i < groups.size(); i++) {
            Tracks.Group g = groups.get(i);
            if (g.getType() == type && g.length > 0) {
                String m = g.getTrackFormat(0).sampleMimeType;
                return m != null ? m : "?";
            }
        }
        return "?";
    }

    /** Kênh có video/âm thanh mà máy không giải mã được: báo rõ thay vì im lặng (màn hình đen / mất tiếng). */
    private void noteUnsupported(Tracks tracks) {
        StringBuilder sb = new StringBuilder();
        if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO)) {
            sb.append("máy không giải mã được VIDEO ").append(mimeOf(tracks, C.TRACK_TYPE_VIDEO));
        }
        if (tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO)) {
            if (sb.length() > 0) sb.append("; ");
            sb.append("máy không giải mã được ÂM THANH ").append(mimeOf(tracks, C.TRACK_TYPE_AUDIO));
        }
        if (sb.length() > 0) listener.onVideoEvent("note", sb.toString());
    }

    // ---------------------------------------------------------------------------------------------
    // Lỗi

    private static String describe(PlaybackException e) {
        String s = e.getErrorCodeName();
        Throwable c = e.getCause();
        if (c != null) {
            s += ": " + c.getClass().getSimpleName();
            String m = c.getMessage();
            if (m != null && m.length() > 0) s += " " + m;
        }
        return s.length() > 110 ? s.substring(0, 110) : s;
    }

    /** Tìm lỗi SSL/chứng chỉ trong chuỗi nguyên nhân; trả về địa chỉ máy chủ bị lỗi (có thể rỗng) nếu có, không thì null. */
    private static String sslFailedHost(PlaybackException e) {
        boolean ssl = false;
        String host = null;
        Throwable t = e;
        int n = 0;
        while (t != null && n++ < 8) {
            if (t instanceof javax.net.ssl.SSLException || t instanceof java.security.cert.CertificateException) ssl = true;
            if (t instanceof HttpDataSource.HttpDataSourceException) {
                try {
                    Uri u = ((HttpDataSource.HttpDataSourceException) t).dataSpec.uri;
                    if (u != null) host = u.getHost();
                } catch (Throwable ignored) {
                }
            }
            t = t.getCause();
        }
        return ssl ? (host != null ? host : "") : null;
    }

    /** Lỗi chắc chắn không khá hơn nếu thử lại thì báo ngay (đỡ chờ vô ích). null = có thể thử lại. */
    private String fatalReason(PlaybackException e, boolean wasReady) {
        Throwable c = e.getCause();
        // Đã lên hình rồi mà một đoạn bị 404/403 (token hết hạn...) thì cứ thử kết nối lại, không phải link chết
        if (c instanceof HttpDataSource.InvalidResponseCodeException && !wasReady) {
            int code = ((HttpDataSource.InvalidResponseCodeException) c).responseCode;
            if (code == 404 || code == 410) return "link không còn, HTTP " + code;
            if ((code == 401 || code == 403 || code == 451) && curOpts.attempt >= 1) return "máy chủ từ chối, HTTP " + code;
        }
        if (e.errorCode >= 6000 && e.errorCode <= 6999) return "kênh mã hóa DRM: thiếu khóa hoặc máy không hỗ trợ";
        if ((e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED) && curOpts.attempt >= 1) {
            return "định dạng luồng không được hỗ trợ";
        }
        return null;
    }

    private void handleError(PlaybackException error, boolean wasReady) {
        // 1) Bắt tay HTTPS lỗi: chuyển máy chủ đó sang bộ TLS dự phòng rồi phát lại ngay (âm thầm)
        String sslHost = sslFailedHost(error);
        if (sslHost != null && sslRetry < MAX_SSL_RETRY && Net.markBc(sslHost.length() > 0 ? sslHost : hostOf(curUrl))) {
            sslRetry++;
            begin();
            return;
        }
        // 2) Còn lại: báo cho trang web quyết định thử lại / đổi nguồn / dừng
        String fatal = fatalReason(error, wasReady);
        if (fatal != null) listener.onVideoEvent("dead", fatal + " [" + describe(error) + "]");
        else listener.onVideoEvent("error", describe(error));
    }

    private static String hostOf(String u) {
        try {
            return u == null ? null : Uri.parse(u).getHost();
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Chất lượng video

    private static String normalize(String q) {
        if (q == null) return "auto";
        q = q.trim();
        if ("best".equals(q)) return "best";
        if (q.matches("\\d{3,4}")) return q;
        return "auto";
    }

    /** Đặt lại tham số chọn luồng theo chế độ chất lượng hiện tại (xóa lựa chọn luồng cũ). */
    private void applyParams() {
        if (player == null) return;
        try {
            TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
            b.clearOverridesOfType(C.TRACK_TYPE_VIDEO);
            if ("auto".equals(quality)) {
                // như trước đây: tự động theo băng thông, không vượt kích thước màn hình TV
                b.setViewportSizeToPhysicalDisplaySize(ctx, true);
                b.setMaxVideoSize(Integer.MAX_VALUE, capH > 0 ? capH : Integer.MAX_VALUE);
            } else {
                // chọn tay: bỏ mọi giới hạn theo màn hình, việc chọn luồng do applyOverride làm
                b.setViewportSize(Integer.MAX_VALUE, Integer.MAX_VALUE, true);
                b.setMaxVideoSize(Integer.MAX_VALUE, Integer.MAX_VALUE);
            }
            player.setTrackSelectionParameters(b.build());
        } catch (Throwable ignored) {
        }
    }

    /** Chế độ chọn tay: ép dùng đúng một luồng video (cao nhất không vượt mục tiêu). Gọi lại nhiều lần vẫn an toàn. */
    private void applyOverride(Tracks tracks, boolean force) {
        if (player == null || tracks == null || "auto".equals(quality)) return;
        int target = "best".equals(quality) ? Integer.MAX_VALUE : Integer.parseInt(quality);
        List<Tracks.Group> groups = tracks.getGroups();
        for (int gi = 0; gi < groups.size(); gi++) {
            Tracks.Group g = groups.get(gi);
            if (g.getType() != C.TRACK_TYPE_VIDEO || g.length < 2) continue;
            boolean anySupported = false;
            for (int i = 0; i < g.length; i++) if (g.isTrackSupported(i)) anySupported = true;
            int best = -1, bestKey = -1, lowest = -1, lowKey = Integer.MAX_VALUE;
            for (int i = 0; i < g.length; i++) {
                if (anySupported && !g.isTrackSupported(i)) continue;
                Format f = g.getTrackFormat(i);
                // Link không ghi độ phân giải thì ước lượng theo băng thông (cùng cách tính với phía WebView)
                int key = f.height > 0 ? f.height : (f.bitrate > 0 ? f.bitrate / 3500 : 0);
                if (key < lowKey) {
                    lowKey = key;
                    lowest = i;
                }
                if (key <= target && (best < 0 || key > bestKey
                        || (key == bestKey && f.bitrate > g.getTrackFormat(best).bitrate))) {
                    best = i;
                    bestKey = key;
                }
            }
            int chosen = best >= 0 ? best : lowest;
            if (chosen < 0) return;
            if (!force && g.isTrackSelected(chosen)) {
                int n = 0;
                for (int i = 0; i < g.length; i++) if (g.isTrackSelected(i)) n++;
                if (n == 1) return; // đã đúng luồng này rồi, không đặt lại (tránh lặp vô hạn)
            }
            TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
            b.clearOverridesOfType(C.TRACK_TYPE_VIDEO);
            b.setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), chosen));
            player.setTrackSelectionParameters(b.build());
            return;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tiêu đề riêng và khóa giải mã của kênh

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /** "User-Agent=abc&Referer=https://x" (kiểu Kodi / TiviMate). */
    private static void parseHeaderPairs(String s, Map<String, String> into) {
        String[] parts = s.split("&");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            int e = p.indexOf('=');
            if (e <= 0) continue;
            String k = p.substring(0, e).trim();
            String v = p.substring(e + 1).trim();
            try {
                v = java.net.URLDecoder.decode(v.replace("+", "%2B"), "UTF-8");
            } catch (Throwable ignored) {
            }
            if (k.length() > 0 && v.length() > 0) into.put(k, v);
        }
    }

    private static String b64url(String hex) {
        byte[] b = new byte[hex.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return android.util.Base64.encodeToString(b,
                android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
    }

    /** ClearKey: "kid:key" (hex, nhiều cặp cách nhau dấu phẩy) hoặc JSON {"keys":[...]}. */
    private static DrmSessionManager clearKeyManager(String key) {
        String json;
        if (key.contains("\"keys\"")) {
            json = key;
        } else {
            Pattern re = Pattern.compile("^([0-9a-fA-F]{32}):([0-9a-fA-F]{32})$");
            StringBuilder keys = new StringBuilder();
            String[] pairs = key.split(",");
            for (int i = 0; i < pairs.length; i++) {
                Matcher m = re.matcher(pairs[i].replace("-", "").trim());
                if (!m.find()) continue;
                if (keys.length() > 0) keys.append(',');
                keys.append("{\"kty\":\"oct\",\"k\":\"").append(b64url(m.group(2)))
                        .append("\",\"kid\":\"").append(b64url(m.group(1))).append("\"}");
            }
            if (keys.length() == 0) return null;
            json = "{\"keys\":[" + keys + "],\"type\":\"temporary\"}";
        }
        try {
            return new DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .build(new LocalMediaDrmCallback(json.getBytes("UTF-8")));
        } catch (Throwable t) {
            return null;
        }
    }

    private void prepareOpts(Opts o) {
        streamHeaders = o.headers.isEmpty()
                ? Collections.<String, String>emptyMap()
                : new HashMap<String, String>(o.headers);
        drmManager = null;
        curDrm = null;
        String key = o.drmKey;
        if (key == null) return;
        String type = o.drmType == null ? "" : o.drmType.toLowerCase(Locale.ROOT);
        if (type.contains("widevine") || (type.length() == 0 && startsWithIgnoreCase(key, "http"))) {
            // Widevine: "url" hoặc "url|tiêu đề..." (kiểu Kodi)
            String[] parts = key.split("\\|", 2);
            MediaItem.DrmConfiguration.Builder b = new MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri(parts[0]);
            if (parts.length > 1) {
                Map<String, String> h = new HashMap<String, String>();
                parseHeaderPairs(parts[1], h);
                if (!h.isEmpty()) b.setLicenseRequestHeaders(h);
            }
            curDrm = b.build();
        } else if (startsWithIgnoreCase(key, "http")) {
            curDrm = new MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                    .setLicenseUri(key.split("\\|", 2)[0]).build();
        } else {
            drmManager = clearKeyManager(key);
        }
    }

    /** UDP multicast qua Wi-Fi cần giữ khóa multicast. */
    private void multicast(boolean on) {
        try {
            if (on) {
                if (mcLock == null) {
                    WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        mcLock = wm.createMulticastLock("vtvgrid");
                        mcLock.setReferenceCounted(false);
                    }
                }
                if (mcLock != null) mcLock.acquire();
            } else if (mcLock != null && mcLock.isHeld()) {
                mcLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Phát

    /**
     * Phát url. maxHeight > 0: giới hạn chiều cao ở chế độ "auto". quality: xem mô tả đầu lớp.
     * optsJson: tùy chọn riêng của kênh (tiêu đề HTTP, DRM, số lần đã thử lại), có thể null.
     */
    void play(String url, int maxHeight, String q, String optsJson) {
        try {
            ensurePlayer();
            active = true;
            capH = maxHeight;
            quality = normalize(q);
            sslRetry = 0;
            curUrl = url;
            curOpts = Opts.parse(optsJson);
            applyParams();
            view.setVisibility(View.VISIBLE);
            begin();
        } catch (Throwable t) {
            active = false;
            listener.onVideoEvent("fatal", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** Dò link ở luồng nền rồi giao cho bộ phát. */
    private void begin() {
        final int my = ++token;
        final String url = curUrl;
        final Opts o = curOpts;
        ready = false;
        try {
            prepareOpts(o);
            player.stop();
        } catch (Throwable ignored) {
        }
        try {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    LinkResolver.Result r = null;
                    try {
                        Net.await();
                        if (o.attempt == 0) r = LinkResolver.quick(url, o.headers, goodUa.get(url), userAgent);
                        if (r == null) r = LinkResolver.resolve(url, o.headers, userAgent);
                        if (r != null && r.good) goodUa.put(url, r.ua);
                    } catch (Throwable ignored) {
                        // lỗi khi dò: cứ đưa nguyên link cho bộ phát
                    }
                    if (r == null) r = new LinkResolver.Result(url, null, userAgent, false);
                    final LinkResolver.Result fr = r;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (my == token && active) start(fr);
                        }
                    });
                }
            });
        } catch (Throwable t) {
            // luồng nền đã đóng (app đang thoát)
        }
    }

    private void start(LinkResolver.Result r) {
        try {
            streamUa = r.ua;
            MediaItem.Builder b = new MediaItem.Builder().setUri(Uri.parse(r.url));
            if (r.mime != null) b.setMimeType(r.mime);
            if (curDrm != null) b.setDrmConfiguration(curDrm);
            multicast(startsWithIgnoreCase(r.url, "udp://"));
            player.setMediaItem(b.build());
            player.prepare();
            player.setPlayWhenReady(true);
        } catch (Throwable t) {
            listener.onVideoEvent("error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** Đổi chất lượng ngay khi đang phát (không tải lại kênh). */
    void setQuality(String q, int maxHeight) {
        quality = normalize(q);
        capH = maxHeight;
        if (player == null) return;
        try {
            applyParams();
            if (active && !"auto".equals(quality)) applyOverride(player.getCurrentTracks(), true);
        } catch (Throwable ignored) {
        }
    }

    void stop() {
        active = false;
        ++token;
        try {
            if (player != null) {
                player.stop();
                player.clearMediaItems();
            }
        } catch (Throwable ignored) {
        }
        multicast(false);
        view.setVisibility(View.GONE);
    }

    void pause() {
        try {
            if (player != null && active) player.setPlayWhenReady(false);
        } catch (Throwable ignored) {
        }
    }

    void resume() {
        try {
            if (player != null && active) player.setPlayWhenReady(true);
        } catch (Throwable ignored) {
        }
    }

    void release() {
        active = false;
        ++token;
        ui.removeCallbacksAndMessages(null);
        multicast(false);
        try {
            if (player != null) player.release();
        } catch (Throwable ignored) {
        }
        player = null;
        try {
            io.shutdownNow();
        } catch (Throwable ignored) {
        }
    }
}
