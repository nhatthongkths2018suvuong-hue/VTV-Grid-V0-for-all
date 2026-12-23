package com.vtv.grid;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.util.Base64;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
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
    private SurfaceView videoView;   // nơi ExoPlayer vẽ hình, nằm sau WebView
    private VideoPlayer vp;          // null nếu máy/APK không dùng được ExoPlayer
    private boolean resumed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Net.init(this); // chứng chỉ gốc + TLS 1.2 cho máy cũ (chạy nền, không dùng mạng)

        // Khung chứa nền đen; WebView luôn giữ tỉ lệ 16:9 và nằm giữa (điện thoại màn hình dài sẽ có viền đen, không bị cắt)
        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        // Lớp dưới: SurfaceView cho ExoPlayer (ẩn cho tới khi phát). Lớp trên: WebView TRONG SUỐT.
        // Ở màn hình chọn kênh trang web tự tô nền đen; khi phát video trang web bỏ nền để lộ video bên dưới.
        videoView = new SurfaceView(this);
        videoView.setVisibility(View.GONE);
        root.addView(videoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        web = new WebView(this);
        web.setBackgroundColor(0x00000000);
        // WebView cũ (trước Android 4.4) chỉ trong suốt đúng khi vẽ bằng phần mềm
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
        s.setTextZoom(100); // không để cỡ chữ hệ thống làm vỡ khung 1280x720
        webUa = s.getUserAgentString();

        // Bộ phát ExoPlayer (nếu thư viện có trong APK); không có thì trang web tự quay về thẻ <video>
        try {
            Class.forName("com.google.android.exoplayer2.ExoPlayer");
            vp = new VideoPlayer(this, videoView, webUa, new VideoPlayer.Listener() {
                @Override
                public void onVideoEvent(String type, String detail) {
                    js("window.nativeVideo&&window.nativeVideo(" + org.json.JSONObject.quote(type) + ","
                            + org.json.JSONObject.quote(detail == null ? "" : detail) + ")");
                }
            });
        } catch (Throwable t) {
            vp = null;
        }

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        // Chuẩn bị hình nền ở luồng nền ngay khi khởi động để trang chủ lên nhanh
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    loadBg();
                } catch (Throwable ignored) {
                }
            }
        }).start();
        web.loadUrl("file:///android_asset/index.html");
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.requestFocus();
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

    /** File channels.txt nằm ở: Android/data/com.vtv.grid.app/files/channels.txt trong bộ nhớ trong của box. */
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
     * - Tải được: nghỉ, rồi tự tải lại sau 30 phút (app chạy lâu vẫn có danh sách mới).
     * - Mở lại app trong vòng 10 phút kể từ lần thành công thì không gọi lại.
     */
    private void syncChannels() {
        long t = android.os.SystemClock.elapsedRealtime();
        if (syncing || destroyed) return;
        if (lastOkSync != 0 && t - lastOkSync < 10 * 60 * 1000) return;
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

    // ---------- Hình nền: chọn ngẫu nhiên 1 ảnh trong thư mục (cùng thư mục với channels.txt), chỉ chọn lại khi app khởi động lại ----------
    private String bgStamp = "";
    private String bgUri = "";
    private File bgChosen = null;
    private final java.util.HashSet<String> bgBad = new java.util.HashSet<String>();

    private static final int BG_W = 1920; // vừa khít TV Full HD
    private static final int BG_H = 1080;

    private static boolean isImage(File f) {
        String n = f.getName().toLowerCase(java.util.Locale.ROOT);
        return f.isFile() && f.length() > 0 && !n.startsWith(".")
                && (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp"));
    }

    /** Chọn ngẫu nhiên 1 ảnh, giữ nguyên suốt lần chạy này của app. Không có ảnh -> null. */
    private File bgFile() {
        if (bgChosen != null && isImage(bgChosen)) return bgChosen;
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        File[] all = dir.listFiles();
        java.util.ArrayList<File> imgs = new java.util.ArrayList<File>();
        if (all != null) {
            for (int i = 0; i < all.length; i++) {
                if (isImage(all[i]) && !bgBad.contains(all[i].getName())) imgs.add(all[i]);
            }
        }
        if (imgs.isEmpty()) {
            bgChosen = null;
            return null;
        }
        // Tránh trùng ảnh của lần chạy trước (nếu có từ 2 ảnh trở lên)
        android.content.SharedPreferences sp = getSharedPreferences("bg", MODE_PRIVATE);
        String last = sp.getString("last", "");
        if (imgs.size() > 1) {
            for (int i = 0; i < imgs.size(); i++) {
                if (imgs.get(i).getName().equals(last)) {
                    imgs.remove(i);
                    break;
                }
            }
        }
        bgChosen = imgs.get(new java.util.Random().nextInt(imgs.size()));
        sp.edit().putString("last", bgChosen.getName()).apply();
        return bgChosen;
    }

    /**
     * Trả về file ảnh để WebView đọc thẳng (không qua base64):
     * ảnh đã vừa cỡ Full HD thì dùng nguyên bản gốc (không nén lại, giữ nguyên chất lượng);
     * ảnh lớn hơn thì thu về tối đa 1920px một lần duy nhất rồi lưu vào bộ nhớ đệm để các lần sau dùng lại.
     */
    private File prepareBg(File f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        if (o.outWidth <= BG_W && o.outHeight <= 1200) return f;

        String key = Integer.toHexString((f.getName() + ":" + f.lastModified() + ":" + f.length()).hashCode());
        File out = new File(getCacheDir(), "bg_" + key + ".jpg");
        if (out.isFile() && out.length() > 0) return out;

        int sample = 1;
        while (o.outWidth / (sample * 2) >= BG_W && o.outHeight / (sample * 2) >= BG_H) sample *= 2;
        o.inJustDecodeBounds = false;
        o.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        if (b == null) return null;
        if (b.getWidth() > BG_W) {
            float r = (float) BG_W / b.getWidth();
            Bitmap sc = Bitmap.createScaledBitmap(b, BG_W, Math.max(1, Math.round(b.getHeight() * r)), true);
            if (sc != b) b.recycle();
            b = sc;
        }
        File tmp = new File(getCacheDir(), "bg_" + key + ".tmp");
        FileOutputStream fo = null;
        try {
            fo = new FileOutputStream(tmp);
            b.compress(Bitmap.CompressFormat.JPEG, 92, fo);
            fo.close();
            fo = null;
            if (!tmp.renameTo(out)) return null;
            return out;
        } catch (Throwable t) {
            return null;
        } finally {
            if (fo != null) try { fo.close(); } catch (Exception ignored) { }
            b.recycle();
            if (tmp.exists()) tmp.delete();
        }
    }

    /** Chuẩn bị hình nền (chạy 1 lần khi khởi động; các lần gọi sau chỉ so dấu hiệu rồi thoát ngay). */
    private synchronized void loadBg() {
        File f = bgFile();
        if (f == null) {
            bgStamp = "";
            bgUri = "";
            return;
        }
        String st = f.getName() + ":" + f.lastModified() + ":" + f.length();
        if (st.equals(bgStamp)) return;
        File use = null;
        try {
            use = prepareBg(f);
        } catch (Throwable ignored) {
        }
        if (use == null) {
            // Ảnh hỏng/không đọc được: bỏ ảnh này, lần sau chọn ảnh khác (hoặc về nền mặc định nếu hết ảnh)
            bgBad.add(f.getName());
            bgChosen = null;
            bgStamp = "";
            bgUri = "";
            return;
        }
        bgStamp = st;
        bgUri = android.net.Uri.fromFile(use).toString();
    }

    /** WebView trước Android 4.4 chỉ trong suốt đúng khi vẽ bằng phần mềm: chỉ bật lúc đang phát, để cuộn lưới vẫn mượt. */
    private void videoLayer(boolean playing) {
        if (Build.VERSION.SDK_INT < 19) {
            web.setLayerType(playing ? View.LAYER_TYPE_SOFTWARE : View.LAYER_TYPE_NONE, null);
        }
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
        public boolean isLowEnd() {
            return VideoPlayer.deviceCap(MainActivity.this) > 0;
        }

        @JavascriptInterface
        public boolean hasNativePlayer() {
            return vp != null;
        }

        /**
         * Phát link (HLS...) bằng ExoPlayer. maxH > 0: giới hạn chiều cao ở chế độ "auto".
         * quality: "auto" | "best" | "1080" | "720" | "480" | "360"...
         */
        @JavascriptInterface
        public void playVideo(final String url, final int maxH, final String quality) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    videoLayer(true);
                    if (vp != null) vp.play(url, maxH, quality);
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
                    if (vp != null) vp.stop();
                    videoLayer(false);
                }
            });
        }

        /**
         * Box đã sẵn sàng gọi mạng chưa: có kết nối (Wi-Fi / LAN đã nhận IP) VÀ phân giải được tên máy chủ API.
         * Lúc mới bật box thường có "kết nối" trước khi DNS dùng được; chờ thêm bước này để không gọi API quá sớm.
         * Sau 20 giây có kết nối mà DNS vẫn chưa được thì cho phép thử luôn (đã có cơ chế tự thử lại).
         */
        @JavascriptInterface
        public boolean isOnline() {
            return netReady();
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

        /** Dấu hiệu nhận biết hình nền (rỗng nếu thư mục không có ảnh); đổi khi file thay đổi. */
        @JavascriptInterface
        public String getBackgroundStamp() {
            loadBg();
            return bgStamp;
        }

        @JavascriptInterface
        public String getBackground() {
            loadBg();
            return bgUri;
        }
    }

    private static final String API_HOST = "api.vtvdigital.org";
    private volatile boolean dnsOk = false;
    private volatile boolean dnsChecking = false;
    private volatile long connectedSince = 0;

    private boolean connected() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Throwable t) {
            return true; // không hỏi được trạng thái mạng: cứ thử gọi thật
        }
    }

    private boolean netReady() {
        if (!connected()) {
            dnsOk = false;
            connectedSince = 0;
            return false;
        }
        if (dnsOk) return true;
        long now = SystemClock.elapsedRealtime();
        if (connectedSince == 0) connectedSince = now;
        if (!dnsChecking) {
            dnsChecking = true;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        java.net.InetAddress.getByName(API_HOST);
                        dnsOk = true;
                    } catch (Throwable ignored) {
                        // chưa phân giải được: lần hỏi sau thử lại
                    } finally {
                        dnsChecking = false;
                    }
                }
            }).start();
        }
        return now - connectedSince > 20000;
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

    /** Đổi mã phím Android sang mã phím web (keyCode của JavaScript); 0 nếu không phải phím cần chuyển. */
    private static int toWebKey(int k) {
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_UP: return 38;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 40;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 37;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 39;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 13;
            case KeyEvent.KEYCODE_MENU: return 82;
            case KeyEvent.KEYCODE_PAGE_UP: return 33;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 34;
        }
        if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) return 48 + (k - KeyEvent.KEYCODE_0);
        if (k >= KeyEvent.KEYCODE_NUMPAD_0 && k <= KeyEvent.KEYCODE_NUMPAD_9) return 48 + (k - KeyEvent.KEYCODE_NUMPAD_0);
        return 0;
    }

    // Phím Back và CH+/CH- được xử lý ở đây rồi chuyển vào trang web; các phím khác (mũi tên, OK, số) WebView tự nhận.
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) js("window.nativeBack&&window.nativeBack()");
            return true;
        }
        int wk = toWebKey(k);
        if (wk > 0) {
            int act = e.getAction();
            if (act == KeyEvent.ACTION_DOWN) {
                js("window.nativeKey&&window.nativeKey(true," + wk + "," + (e.getRepeatCount() > 0) + ")");
            } else if (act == KeyEvent.ACTION_UP) {
                js("window.nativeKey&&window.nativeKey(false," + wk + ",false)");
            }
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
        switch (k) {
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
        resumed = false;
        if (vp != null) vp.pause();
        js("window.nativePause&&window.nativePause()");
        web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Lần mở đầu: chờ giao diện lên xong rồi mới tải danh sách, đỡ tranh CPU trên máy yếu
        if (lastOkSync == 0) {
            syncHandler.removeCallbacks(syncTask);
            syncHandler.postDelayed(syncTask, 4000);
        } else {
            syncChannels();
        }
        resumed = true;
        web.onResume();
        if (vp != null) vp.resume();
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.requestFocus();
        js("window.nativeRefresh&&window.nativeRefresh()");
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
