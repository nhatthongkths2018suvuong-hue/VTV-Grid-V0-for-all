package com.vtv.grid;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceView;
import android.view.View;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.DefaultRenderersFactory;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.Tracks;
import com.google.android.exoplayer2.analytics.AnalyticsListener;
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory;
import com.google.android.exoplayer2.extractor.ts.DefaultTsPayloadReaderFactory;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.source.ProgressiveMediaSource;
import com.google.android.exoplayer2.source.hls.HlsMediaSource;
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;
import com.google.android.exoplayer2.trackselection.TrackSelectionOverride;
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource;
import com.google.android.exoplayer2.video.VideoSize;

/**
 * Bộ phát video bằng ExoPlayer (tự giải mã HLS, không phụ thuộc WebView / trình phát hệ thống của máy cũ).
 * Hình ảnh vẽ lên một SurfaceView nằm SAU WebView; WebView để trong suốt nên OSD/thông báo vẫn hiện đè lên video.
 * Mọi hàm phải gọi từ luồng giao diện (UI thread).
 *
 * Chất lượng (quality):
 *  - "auto": ExoPlayer tự chọn theo băng thông, bị giới hạn theo kích thước màn hình TV (hành vi mặc định cũ).
 *  - "best": luôn chọn luồng độ phân giải cao nhất mà máy giải mã được (bỏ qua giới hạn theo màn hình).
 *  - "1080", "720", "480", "360"...: chọn luồng cao nhất không vượt quá chiều cao này (bỏ qua giới hạn theo màn hình);
 *    không có luồng nào thấp hơn thì lấy luồng thấp nhất.
 */
final class VideoPlayer {

    interface Listener {
        /** type: "playing" | "waiting" | "error" | "fatal" (không khởi tạo được ExoPlayer) | "size" (detail = "1920x1080"). */
        void onVideoEvent(String type, String detail);
    }

    private final Context ctx;
    private final SurfaceView view;
    private final String userAgent;
    private final Listener listener;

    private ExoPlayer player;
    private DefaultTrackSelector selector;
    private boolean active = false;
    private String quality = "auto";
    private int capH = 0;
    private int autoCap = 0;        // trần chất lượng ở chế độ "auto" (0 = không giới hạn)
    private long lastStepDown = 0;
    private String curUrl;          // link đang phát
    private boolean curHls;         // đang đọc link theo kiểu HLS
    private boolean curLive;        // luồng TS liên tục: máy chủ ngắt thì nối lại
    private long lastReconnect = 0;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Chờ có hình mới mở tiếng; quá 6 giây vẫn mở (kênh chỉ có tiếng, máy không báo khung hình đầu). */
    private final Runnable unmute = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);
            if (player != null) player.setVolume(1f);
        }
    };

    /** Trần độ phân giải theo sức máy: 0 = máy khỏe, 480 = rất yếu (tối đa 2 nhân), 720 = yếu. */
    static int deviceCap(Context c) {
        if (Runtime.getRuntime().availableProcessors() <= 2) return 480;
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ((ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(mi);
        return (mi.totalMem < 1400L * 1024 * 1024 || Build.VERSION.SDK_INT < 21) ? 720 : 0;
    }

    VideoPlayer(Context ctx, SurfaceView view, String userAgent, Listener listener) {
        this.ctx = ctx;
        this.view = view;
        this.userAgent = userAgent;
        this.listener = listener;
        this.autoCap = deviceCap(ctx);
    }

    private void ensurePlayer() {
        if (player != null) return;
        selector = new DefaultTrackSelector(ctx);
        // Bộ đệm nhỏ (mặc định ExoPlayer giữ tới 50 giây) cho box ít RAM; truyền hình trực tiếp không cần đệm xa
        DefaultLoadControl lc = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(8000, 20000, 2000, 4000)
                .build();
        // Bộ giải mã chính lỗi thì thử bộ giải mã khác của máy
        DefaultRenderersFactory rf = new DefaultRenderersFactory(ctx).setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(ctx, rf).setTrackSelector(selector).setLoadControl(lc).build();
        player.setVideoSurfaceView(view);
        // Rớt nhiều khung hình (máy giải mã không kịp): ở chế độ "auto" tự hạ một bậc chất lượng
        player.addAnalyticsListener(new AnalyticsListener() {
            @Override
            public void onDroppedVideoFrames(AnalyticsListener.EventTime time, int dropped, long elapsedMs) {
                if (active && elapsedMs < 10000) stepDown();
            }
        });
        player.addListener(new Player.Listener() {
            @Override
            public void onRenderedFirstFrame() {
                unmute.run();
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                if (!active) return;
                if (state == Player.STATE_ENDED && curLive) {
                    reconnect();
                } else if (state == Player.STATE_READY) {
                    listener.onVideoEvent("playing", "");
                } else if (state == Player.STATE_BUFFERING) {
                    listener.onVideoEvent("waiting", "");
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                if (!active) return;
                // Link không phải m3u8 (ví dụ luồng TS thẳng): thử lại một lần theo kiểu luồng liên tục
                if (curHls && error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) {
                    try {
                        curLive = true;
                        load(false);
                        return;
                    } catch (Throwable ignored) {
                    }
                }
                listener.onVideoEvent("error", describe(error));
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                if (!active) return;
                try {
                    applyOverride(tracks, false);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onVideoSizeChanged(VideoSize size) {
                if (!active || size == null || size.width <= 0 || size.height <= 0) return;
                listener.onVideoEvent("size", size.width + "x" + size.height);
            }
        });
    }

    private void stepDown() {
        long now = SystemClock.elapsedRealtime();
        if (!"auto".equals(quality) || now - lastStepDown < 10000) return;
        Format f = player.getVideoFormat();
        if (f == null || f.height <= 240) return;
        lastStepDown = now;
        autoCap = f.height > 720 ? 720 : (f.height > 480 ? 480 : (f.height > 360 ? 360 : 240));
        applyParams();
    }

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

    private static boolean isProgressive(String url) {
        String u = url.toLowerCase(java.util.Locale.ROOT);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith(".mp4") || u.endsWith(".mkv") || u.endsWith(".webm") || u.endsWith(".mp3")
                || u.endsWith(".aac") || u.endsWith(".flv") || u.endsWith(".avi");
    }

    /** Link chuyển multicast sang HTTP (udpxy, msd_lite...): http://máy:cổng/rtp/232.x.x.x:cổng hoặc /udp/... */
    private static boolean isUdpProxy(String url) {
        String u = url.toLowerCase(java.util.Locale.ROOT);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.matches("https?://[^/]+/(rtp|udp)/[^/]+:\\d+/?");
    }

    private static String normalize(String q) {
        if (q == null) return "auto";
        q = q.trim();
        if ("best".equals(q)) return "best";
        if (q.matches("\\d{3,4}")) return q;
        return "auto";
    }

    /** Đặt lại tham số chọn luồng theo chế độ chất lượng hiện tại (xóa lựa chọn luồng cũ). */
    private void applyParams() {
        DefaultTrackSelector.Parameters.Builder b = selector.buildUponParameters();
        b.clearOverridesOfType(C.TRACK_TYPE_VIDEO);
        if ("auto".equals(quality)) {
            // như trước đây: tự động theo băng thông, không vượt kích thước màn hình TV
            b.setViewportSizeToPhysicalDisplaySize(ctx, true);
            int cap = capH > 0 ? capH : (autoCap > 0 ? autoCap : Integer.MAX_VALUE);
            b.setMaxVideoSize(Integer.MAX_VALUE, cap);
        } else {
            // chọn tay: bỏ mọi giới hạn theo màn hình, việc chọn luồng do applyOverride làm
            b.setViewportSize(Integer.MAX_VALUE, Integer.MAX_VALUE, true);
            b.setMaxVideoSize(Integer.MAX_VALUE, Integer.MAX_VALUE);
        }
        selector.setParameters(b.build());
    }

    /** Chế độ chọn tay: ép dùng đúng một luồng video (cao nhất không vượt mục tiêu). Gọi lại nhiều lần vẫn an toàn. */
    private void applyOverride(Tracks tracks, boolean force) {
        if (player == null || selector == null || tracks == null || "auto".equals(quality)) return;
        int target = "best".equals(quality) ? Integer.MAX_VALUE : Integer.parseInt(quality);
        java.util.List<Tracks.Group> groups = tracks.getGroups();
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
            DefaultTrackSelector.Parameters.Builder b = selector.buildUponParameters();
            b.clearOverridesOfType(C.TRACK_TYPE_VIDEO);
            b.setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), chosen));
            selector.setParameters(b.build());
            return;
        }
    }

    /** Phát url. maxHeight > 0: giới hạn chiều cao ở chế độ "auto". quality: xem mô tả đầu lớp. */
    void play(String url, int maxHeight, String q) {
        try {
            ensurePlayer();
            active = true;
            capH = maxHeight;
            quality = normalize(q);
            applyParams();
            view.setVisibility(View.VISIBLE);
            handler.removeCallbacks(unmute);
            player.setVolume(0f);
            handler.postDelayed(unmute, 6000);
            curUrl = url;
            curLive = isUdpProxy(url);
            lastReconnect = 0;
            load(!curLive && !isProgressive(url) && !url.toLowerCase(java.util.Locale.ROOT).split("\\?", 2)[0].endsWith(".ts"));
            player.setPlayWhenReady(true);
        } catch (Throwable t) {
            active = false;
            listener.onVideoEvent("fatal", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** Nạp curUrl vào trình phát, đọc theo kiểu HLS hoặc kiểu file/luồng liên tục. */
    private void load(boolean hls) {
        curHls = hls;
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10000)
                .setReadTimeoutMs(10000);
        MediaItem item = MediaItem.fromUri(curUrl);
        MediaSource src;
        if (hls) {
            src = new HlsMediaSource.Factory(http).createMediaSource(item);
        } else {
            // Luồng TV bắt giữa chừng có thể không có khung IDR: cho phép bắt đầu từ khung I thường
            DefaultExtractorsFactory ex = new DefaultExtractorsFactory().setTsExtractorFlags(
                    DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
                            | DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS);
            src = new ProgressiveMediaSource.Factory(http, ex).createMediaSource(item);
        }
        player.setMediaSource(src);
        player.prepare();
    }

    /** Máy chủ đóng luồng trực tiếp: nối lại; vừa nối đã đứt tiếp thì báo lỗi, tránh lặp liên tục. */
    private void reconnect() {
        long now = SystemClock.elapsedRealtime();
        if (lastReconnect != 0 && now - lastReconnect < 10000) {
            listener.onVideoEvent("error", "máy chủ ngắt luồng");
            return;
        }
        lastReconnect = now;
        try {
            load(false);
        } catch (Throwable t) {
            listener.onVideoEvent("error", t.getClass().getSimpleName());
        }
    }

    /** Đổi chất lượng ngay khi đang phát (không tải lại kênh). */
    void setQuality(String q, int maxHeight) {
        quality = normalize(q);
        capH = maxHeight;
        if (player == null || selector == null) return;
        try {
            applyParams();
            if (active && !"auto".equals(quality)) applyOverride(player.getCurrentTracks(), true);
        } catch (Throwable ignored) {
        }
    }

    void stop() {
        active = false;
        handler.removeCallbacks(unmute);
        try {
            if (player != null) {
                player.stop();
                player.clearMediaItems();
            }
        } catch (Throwable ignored) {
        }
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
        handler.removeCallbacks(unmute);
        try {
            if (player != null) player.release();
        } catch (Throwable ignored) {
        }
        player = null;
    }
}
