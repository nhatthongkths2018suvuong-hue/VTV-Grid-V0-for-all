package com.vtv.grid;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public class MainActivity extends Activity {

    private WebView web;
    private String webUa = "";
    private TextureView videoView;   // nơi ExoPlayer vẽ hình, nằm sau WebView
    private Engine vp;               // null nếu máy/APK không dùng được ExoPlayer

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this); // ghi lại lỗi làm app tự thoát
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Net.init(this); // chứng chỉ gốc + TLS 1.2 cho máy cũ (chạy nền)

        // Khung chứa nền đen; WebView luôn giữ tỉ lệ 16:9 và nằm giữa (điện thoại màn hình dài sẽ có viền đen, không bị cắt)
        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        // Lớp dưới: TextureView cho ExoPlayer (ẩn cho tới khi phát). Lớp trên: WebView TRONG SUỐT.
        // Ở màn hình danh sách trang web tự tô nền đen; khi phát video trang web bỏ nền để lộ video bên dưới.
        videoView = new TextureView(this);
        videoView.setVisibility(View.GONE);
        root.addView(videoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        web = new WebView(this);
        web.setBackgroundColor(0x00000000);
        // WebView cũ (trước Android 4.4) chỉ trong suốt đúng khi vẽ bằng phần mềm
        if (Build.VERSION.SDK_INT < 19) web.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        setContentView(root);
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                fitWeb(r - l, b - t);
            }
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // Các hàm dưới đây chỉ có từ Android 4.2 / 4.1: máy cũ hơn bỏ qua (Android 4.0 vốn cho phép sẵn)
        if (Build.VERSION.SDK_INT >= 17) s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        if (Build.VERSION.SDK_INT >= 16) {
            s.setAllowFileAccessFromFileURLs(true);
            s.setAllowUniversalAccessFromFileURLs(true);
        }
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        webUa = s.getUserAgentString();

        // Bộ phát media3/ExoPlayer (nếu thư viện có trong APK); không có thì trang web tự quay về thẻ <video>
        try {
            Class.forName("androidx.media3.exoplayer.ExoPlayer");
            VideoPlayer.Listener listener = new VideoPlayer.Listener() {
                @Override
                public void onVideoEvent(String type, String detail) {
                    js("window.nativeVideo&&window.nativeVideo(" + org.json.JSONObject.quote(type) + ","
                            + org.json.JSONObject.quote(detail == null ? "" : detail) + ")");
                }
            };
            // Máy cũ (dưới Android 5.0, hoặc Galaxy Tab GT-P75xx) dùng bộ phát cũ; máy khác dùng bộ phát mới
            if (useLegacyPlayer()) vp = new LegacyPlayer(this, videoView, webUa, listener);
            else vp = new VideoPlayer(this, videoView, webUa, listener);
        } catch (Throwable t) {
            vp = null;
        }

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.loadUrl("file:///android_asset/index.html");
        web.requestFocus();
        CrashLog.showLast(this);
    }

    private static boolean useLegacyPlayer() {
        return Build.VERSION.SDK_INT < 21 || String.valueOf(Build.MODEL).startsWith("GT-P75");
    }

    private void fitWeb(int w, int h) {
        if (w <= 0 || h <= 0) return;
        int tw = w;
        int th = w * 9 / 16;
        if (th > h) {
            th = h;
            tw = h * 16 / 9;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) web.getLayoutParams();
        if (lp.width != tw || lp.height != th) {
            lp.width = tw;
            lp.height = th;
            lp.gravity = Gravity.CENTER;
            web.setLayoutParams(lp);
        }
        FrameLayout.LayoutParams vl = (FrameLayout.LayoutParams) videoView.getLayoutParams();
        if (vl.width != tw || vl.height != th) {
            vl.width = tw;
            vl.height = th;
            vl.gravity = Gravity.CENTER;
            videoView.setLayoutParams(vl);
        }
    }

    /** File channels.txt nằm ở: Android/data/com.vtv.grid/files/channels.txt trong bộ nhớ trong của box. */
    private File channelFile() {
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        return new File(dir, "channels.txt");
    }

    private final Object chLock = new Object();
    private boolean syncing = false;

    /** Lần chạy đầu chưa có file: chép file mẫu (trong app) ra làm bản dự phòng khi chưa tải được từ Drive. */
    private void ensureSampleFile() {
        synchronized (chLock) {
            File f = channelFile();
            if (f.exists() && f.length() > 0) return;
            try {
                InputStream in = getAssets().open("channels.txt");
                OutputStream out = new FileOutputStream(f);
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.close();
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Ghi đè file danh sách bằng bản tải từ Drive (ghi file tạm rồi đổi tên). true = nội dung có thay đổi. */
    private boolean saveChannels(String text) {
        synchronized (chLock) {
            try {
                File f = channelFile();
                byte[] data = text.getBytes("UTF-8");
                if (f.exists() && f.length() == data.length) {
                    InputStream in = new java.io.FileInputStream(f);
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                    in.close();
                    if (java.util.Arrays.equals(bo.toByteArray(), data)) return false;
                }
                File tmp = new File(f.getParentFile(), "channels.txt.tmp");
                OutputStream out = new FileOutputStream(tmp);
                out.write(data);
                out.close();
                if (!tmp.renameTo(f)) {
                    f.delete();
                    if (!tmp.renameTo(f)) return false;
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    private final android.os.Handler syncHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable syncTask = new Runnable() {
        @Override
        public void run() {
            syncChannels();
        }
    };
    private long lastOkSync = 0;   // lần tải THÀNH CÔNG gần nhất (thất bại thì không tính, để thử lại sớm)
    private int syncFails = 0;
    private boolean destroyed = false;

    /**
     * Tải danh sách kênh từ Google Drive ở luồng nền và lưu đè vào file trong app.
     * - Không vào được link (chưa có mạng...): giữ nguyên file đã lưu và tự thử lại sau 5s, 10s, 20s... tối đa mỗi 30s
     *   cho tới khi được, nên box vừa khởi động chưa có mạng vẫn cập nhật ngay khi mạng lên.
     * - Tải được: nghỉ, rồi tự tải lại sau 30 phút (launcher chạy suốt nhiều ngày vẫn có danh sách mới).
     * - Mở lại app trong vòng 10 phút kể từ lần thành công thì không gọi lại.
     */
    private void syncChannels() {
        long t = android.os.SystemClock.elapsedRealtime();
        if (syncing || destroyed || (lastOkSync != 0 && t - lastOkSync < 10 * 60 * 1000)) return;
        syncing = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false, changed = false;
                try {
                    ensureSampleFile();
                    String text = ChannelSync.fetch();
                    if (text != null) {
                        ok = true;
                        changed = saveChannels(text);
                    }
                } catch (Throwable ignored) {
                }
                final boolean fOk = ok, fChanged = changed;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        syncing = false;
                        if (destroyed) return;
                        syncHandler.removeCallbacks(syncTask);
                        if (fOk) {
                            syncFails = 0;
                            lastOkSync = android.os.SystemClock.elapsedRealtime();
                            syncHandler.postDelayed(syncTask, 30 * 60 * 1000L);
                        } else {
                            syncFails++;
                            long d = Math.min(30000L, 5000L << Math.min(syncFails - 1, 3));
                            syncHandler.postDelayed(syncTask, d);
                        }
                        if (fChanged) js("window.onChannelsUpdated&&window.onChannelsUpdated()");
                    }
                });
            }
        }).start();
    }

    private class Bridge {
        @JavascriptInterface
        public String readChannels() {
            try {
                ensureSampleFile();
                InputStream in = new java.io.FileInputStream(channelFile());
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                return bo.toString("UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String getPath() {
            return channelFile().getAbsolutePath();
        }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    finish();
                }
            });
        }

        /** Máy có dùng được ExoPlayer không; nếu không trang web sẽ phát bằng thẻ <video> như trước. */
        @JavascriptInterface
        public boolean hasNativePlayer() {
            return vp != null;
        }

        /**
         * Phát link bằng ExoPlayer (bản cũ, không có tùy chọn riêng của kênh). maxH > 0: giới hạn chiều cao ở chế độ "auto".
         * quality: "auto" | "best" | "1080" | "720" | "480" | "360"...
         */
        @JavascriptInterface
        public void playVideo(final String url, final int maxH, final String quality) {
            playVideoEx(url, maxH, quality, "");
        }

        /**
         * Phát link bằng ExoPlayer, kèm tùy chọn riêng của kênh dạng JSON
         * {"a":số lần đã thử lại,"h":{"User-Agent":"...","Referer":"..."},"dt":"loại DRM","dk":"khóa DRM"} (có thể rỗng).
         */
        @JavascriptInterface
        public void playVideoEx(final String url, final int maxH, final String quality, final String opts) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (vp == null) return;
                    CrashLog.playing(MainActivity.this, true);
                    vp.play(url, maxH, quality, opts);
                }
            });
        }

        /** Đổi chất lượng ExoPlayer ngay khi đang phát. */
        @JavascriptInterface
        public void setVideoQuality(final String quality, final int maxH) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (vp != null) vp.setQuality(quality, maxH);
                }
            });
        }

        @JavascriptInterface
        public void stopVideo() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    CrashLog.playing(MainActivity.this, false);
                    if (vp != null) vp.stop();
                }
            });
        }

        /**
         * Gọi API (POST JSON) bằng Java, không qua WebView nên không bị ràng buộc CORS / phiên bản WebView.
         * Kết quả trả về trang web qua window.nativeApiResult(token, mãHTTP, nộiDung, lỗi); mãHTTP = 0 nếu lỗi mạng.
         */
        @JavascriptInterface
        public void apiPost(final String token, final String url, final String body) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    Api.Result r = Api.post(url, body, webUa);
                    final String call = "window.nativeApiResult&&window.nativeApiResult("
                            + org.json.JSONObject.quote(token) + "," + r.status + ","
                            + org.json.JSONObject.quote(r.text) + "," + org.json.JSONObject.quote(r.err) + ")";
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            js(call);
                        }
                    });
                }
            }).start();
        }
    }

    /** Chạy một đoạn JavaScript trong trang. Android 4.4+ dùng evaluateJavascript; máy cũ hơn dùng javascript: URL. */
    private void js(String code) {
        if (web == null) return;
        if (Build.VERSION.SDK_INT >= 19) {
            web.evaluateJavascript(code, null);
        } else {
            // bọc hàm để không trả về giá trị (nếu không WebView sẽ thay cả trang bằng giá trị đó)
            web.loadUrl("javascript:(function(){try{" + android.net.Uri.encode(code) + "}catch(e){}})();");
        }
    }

    // Phím Back và CH+/CH- được xử lý ở đây rồi chuyển vào trang web; các phím khác (mũi tên, OK, số) WebView tự nhận.
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) js("window.nativeBack&&window.nativeBack()");
            return true;
        }
        if (k == KeyEvent.KEYCODE_CHANNEL_UP || k == KeyEvent.KEYCODE_CHANNEL_DOWN) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                js("window.nativeZap&&window.nativeZap(" + (k == KeyEvent.KEYCODE_CHANNEL_UP ? 1 : -1) + ")");
            }
            return true;
        }
        // Phím khác (trừ âm lượng, nguồn...): báo cho trang web để hiện thanh tùy chọn khi đang xem kênh
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0 && isOptionsKey(k)) {
            js("window.nativeAnyKey&&window.nativeAnyKey()");
        }
        return super.dispatchKeyEvent(e);
    }

    /** Phím có thể làm hiện thanh tùy chọn: mọi phím trừ âm lượng/tắt tiếng và các phím hệ thống (nguồn, Home, đổi nguồn...). */
    private static boolean isOptionsKey(int k) {
        // V0 không chặn phím ở Java: phím số, OK, ▲▼ vẫn tới WebView như cũ, nên phải loại ra ở đây (các phím này không làm hiện thanh)
        if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) return false;
        if (k >= KeyEvent.KEYCODE_NUMPAD_0 && k <= KeyEvent.KEYCODE_NUMPAD_9) return false;
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_UNKNOWN:
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_MUTE:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP:
            case KeyEvent.KEYCODE_APP_SWITCH:
            case KeyEvent.KEYCODE_ENDCALL:
            case KeyEvent.KEYCODE_SYSRQ:
            case KeyEvent.KEYCODE_TV_POWER:
            case KeyEvent.KEYCODE_STB_POWER:
            case KeyEvent.KEYCODE_TV_INPUT:
                return false;
        }
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (vp != null) vp.pause();
        web.onPause();
    }

    @Override
    protected void onStop() {
        CrashLog.playing(this, false);
        if (vp != null) vp.markClean(); // dừng bình thường: xóa dấu "đang dùng FFmpeg" (xem VideoPlayer)
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncChannels(); // lấy danh sách kênh mới từ Google Drive (nền)
        web.onResume();
        if (vp != null) vp.resume();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        syncHandler.removeCallbacksAndMessages(null);
        if (vp != null) vp.release();
        if (web != null) {
            web.removeJavascriptInterface("AndroidBridge");
            web.destroy();
        }
        super.onDestroy();
    }
}
