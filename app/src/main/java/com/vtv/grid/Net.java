package com.vtv.grid;

import android.content.Context;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Cấu hình HTTPS cho box/điện thoại Android cũ (tới Android 7.1, API 25) và cho máy có đồng hồ sai.
 *
 * Gồm 4 việc (đều VẪN kiểm tra chứng chỉ đầy đủ, KHÔNG tắt bảo mật):
 *  1. Bổ sung chứng chỉ gốc hiện hành (assets/cacerts.pem, từ Mozilla) vào kho tin cậy của hệ thống,
 *     vì máy cũ thiếu các chứng chỉ gốc ra đời sau này (ISRG Root X1 của Let's Encrypt...).
 *  2. Bật TLS 1.1/1.2 trên máy &lt; Android 5.0 (xem Tls12SocketFactory).
 *  3. Box cũ hay không đồng bộ giờ: đồng hồ sai thì MỌI chứng chỉ bị coi là "chưa hợp lệ/hết hạn".
 *     Lấy giờ chuẩn từ tiêu đề "Date" của vài máy chủ http rồi kiểm tra chứng chỉ theo giờ chuẩn đó.
 *  4. Bộ TLS dự phòng BouncyCastle (thuần Java, có TLS 1.2/1.3 và bộ mã hóa hiện đại): máy chủ nào bắt tay TLS
 *     của máy bị lỗi thì từ lần sau kết nối tới máy chủ đó sẽ đi qua BouncyCastle.
 *
 * Bộ cấu hình được đặt làm mặc định cho mọi HttpsURLConnection trong app, nên bộ phát video cũng được hưởng.
 * Máy Android 8.0 trở lên có đồng hồ đúng thì không bị đụng tới.
 */
final class Net {

    /** Máy có API tới mức này mới cần "vá". */
    static final int MAX_PATCHED_SDK = 25;

    /** 01/01/2025: đồng hồ nhỏ hơn mốc này chắc chắn là sai. */
    private static final long MIN_OK_MS = 1735689600000L;

    private static Context appCtx;
    private static volatile SSLSocketFactory factory;     // null = không "vá" (dùng mặc định của hệ thống)
    private static volatile X509TrustManager trust;
    private static volatile SSLSocketFactory bcFactory;
    private static boolean bcTried = false;
    private static final Set<String> bcHosts = Collections.synchronizedSet(new HashSet<String>());
    private static final CountDownLatch ready = new CountDownLatch(1);

    private Net() {
    }

    /** Gọi một lần lúc mở app; dựng ở luồng nền để mở app nhanh. Các lệnh gọi mạng gọi Net.await() trước. */
    static void init(Context c) {
        appCtx = c.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    install();
                } catch (Throwable ignored) {
                    // không cài được thì dùng cấu hình mặc định của máy
                } finally {
                    ready.countDown();
                }
            }
        }).start();
    }

    /** Chờ phần cấu hình ở luồng nền xong (tối đa 10 giây). KHÔNG gọi từ luồng giao diện. */
    static void await() {
        try {
            ready.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Áp cấu hình TLS cho một kết nối (nếu là HTTPS và máy cần "vá"). */
    static void configure(HttpURLConnection c) {
        await();
        SSLSocketFactory f = factory;
        if (f != null && c instanceof HttpsURLConnection) {
            ((HttpsURLConnection) c).setSSLSocketFactory(f);
        }
    }

    /**
     * Đánh dấu máy chủ này cần đi qua bộ TLS dự phòng (gọi khi bắt tay TLS bình thường bị lỗi).
     * Trả về true nếu vừa mới đánh dấu (đáng để thử lại); false nếu không có bộ dự phòng
     * hoặc máy chủ này đã dùng bộ dự phòng rồi mà vẫn lỗi.
     */
    static boolean markBc(String host) {
        if (host == null || factory == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (bcHosts.contains(h)) return false;
        if (bcFactory() == null) return false;
        bcHosts.add(h);
        return true;
    }

    static boolean useBc(String host) {
        return host != null && bcHosts.contains(host.toLowerCase(Locale.ROOT));
    }

    /** Bộ TLS dự phòng (BouncyCastle). Nạp bằng reflection để không ảnh hưởng nếu thiếu thư viện. */
    static synchronized SSLSocketFactory bcFactory() {
        if (bcTried) return bcFactory;
        bcTried = true;
        try {
            java.security.Provider bc = (java.security.Provider) Class
                    .forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
                    .getDeclaredConstructor().newInstance();
            java.security.Provider jsse = (java.security.Provider) Class
                    .forName("org.bouncycastle.jsse.provider.BouncyCastleJsseProvider")
                    .getConstructor(java.security.Provider.class).newInstance(bc);
            X509TrustManager tm = trust;
            if (tm == null) tm = x509(systemFactory());
            SSLContext sc = SSLContext.getInstance("TLS", jsse);
            sc.init(null, new TrustManager[]{tm}, new SecureRandom());
            bcFactory = sc.getSocketFactory();
        } catch (Throwable t) {
            bcFactory = null;
        }
        return bcFactory;
    }

    // ---------------------------------------------------------------------------------------------

    private static TrustManagerFactory systemFactory() throws Exception {
        TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        f.init((KeyStore) null);
        return f;
    }

    private static X509TrustManager x509(TrustManagerFactory tmf) throws Exception {
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) return (X509TrustManager) tm;
        }
        throw new IllegalStateException("Không có X509TrustManager");
    }

    /** Độ lệch (ms) giữa giờ chuẩn và đồng hồ máy, lấy từ tiêu đề "Date" của vài máy chủ http. 0 nếu không lấy được. */
    private static long clockSkewMs() {
        String[] hosts = {
                "http://connectivitycheck.gstatic.com/generate_204",
                "http://clients3.google.com/generate_204",
                "http://www.msftconnecttest.com/connecttest.txt"
        };
        for (int i = 0; i < hosts.length; i++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(hosts[i]).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(3000);
                c.setReadTimeout(3000);
                c.setRequestMethod("HEAD");
                long d = c.getHeaderFieldDate("Date", 0L);
                if (d > MIN_OK_MS) return d - System.currentTimeMillis();
            } catch (Throwable ignored) {
                // thử máy chủ kế tiếp
            } finally {
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return 0L;
    }

    /**
     * Kiểm tra chuỗi chứng chỉ đầy đủ (PKIX) nhưng tính theo GIỜ CHUẨN thay vì đồng hồ sai của máy.
     * Vẫn xác minh chữ ký, chuỗi tin cậy và hạn dùng; chỉ khác là "bây giờ" lấy từ máy chủ giờ.
     */
    private static final class SkewedTrustManager implements X509TrustManager {
        private final java.util.Set<TrustAnchor> anchors;
        private final long offsetMs;
        private final X509Certificate[] accepted;

        SkewedTrustManager(java.util.Set<TrustAnchor> anchors, long offsetMs, X509Certificate[] accepted) {
            this.anchors = anchors;
            this.offsetMs = offsetMs;
            this.accepted = accepted;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("client certificate not supported");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("empty chain");
            List<X509Certificate> list = new ArrayList<X509Certificate>();
            Collections.addAll(list, chain);
            // Máy chủ gửi kèm chứng chỉ gốc tự ký thì bỏ nó đi (đã có trong danh sách tin cậy)
            while (list.size() > 1) {
                X509Certificate last = list.get(list.size() - 1);
                if (last.getSubjectX500Principal().equals(last.getIssuerX500Principal())) {
                    list.remove(list.size() - 1);
                } else {
                    break;
                }
            }
            try {
                java.security.cert.CertPath path = CertificateFactory.getInstance("X.509").generateCertPath(list);
                PKIXParameters p = new PKIXParameters(anchors);
                p.setRevocationEnabled(false);
                p.setDate(new Date(System.currentTimeMillis() + offsetMs));
                CertPathValidator.getInstance("PKIX").validate(path, p);
            } catch (CertificateException e) {
                throw e;
            } catch (Exception e) {
                throw new CertificateException(e.toString(), e);
            }
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return accepted;
        }
    }

    private static void install() throws Exception {
        boolean oldApi = Build.VERSION.SDK_INT <= MAX_PATCHED_SDK;
        // Chỉ dò giờ khi máy cũ hoặc đồng hồ rõ ràng sai (năm < 2025)
        long skew = (oldApi || System.currentTimeMillis() < MIN_OK_MS) ? clockSkewMs() : 0L;
        boolean fixDate = Math.abs(skew) > 12L * 3600L * 1000L;
        if (!oldApi && !fixDate) return;

        final X509TrustManager sys = x509(systemFactory());
        X509TrustManager extraTm = null;
        try {
            KeyStore ks = bundleKeyStore();
            if (ks != null) {
                TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                f.init(ks);
                extraTm = x509(f);
            }
        } catch (Throwable ignored) {
            // không đọc được gói chứng chỉ: chỉ dùng kho của hệ thống
        }
        final X509TrustManager extra = extraTm;

        List<X509Certificate> acc = new ArrayList<X509Certificate>();
        Collections.addAll(acc, sys.getAcceptedIssuers());
        if (extra != null) Collections.addAll(acc, extra.getAcceptedIssuers());
        final X509Certificate[] accepted = acc.toArray(new X509Certificate[0]);

        X509TrustManager tm;
        if (fixDate) {
            Set<TrustAnchor> anchors = new HashSet<TrustAnchor>();
            for (int i = 0; i < accepted.length; i++) anchors.add(new TrustAnchor(accepted[i], null));
            tm = new SkewedTrustManager(anchors, skew, accepted);
        } else {
            tm = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    sys.checkClientTrusted(chain, authType);
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    try {
                        sys.checkServerTrusted(chain, authType);
                    } catch (CertificateException first) {
                        if (extra == null) throw first;
                        try {
                            extra.checkServerTrusted(chain, authType);
                        } catch (CertificateException second) {
                            throw first;
                        }
                    }
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return accepted;
                }
            };
        }
        trust = tm;

        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, new TrustManager[]{tm}, null);
        Tls12SocketFactory f = new Tls12SocketFactory(sc.getSocketFactory());
        factory = f;
        HttpsURLConnection.setDefaultSSLSocketFactory(f);
    }

    /** Đọc assets/cacerts.pem; từng chứng chỉ được nạp riêng để một chứng chỉ lỗi không làm hỏng cả gói. */
    private static KeyStore bundleKeyStore() throws Exception {
        if (appCtx == null) return null;
        InputStream in = appCtx.getAssets().open("cacerts.pem");
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        String pem = bo.toString("US-ASCII");

        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        final String begin = "-----BEGIN CERTIFICATE-----";
        final String end = "-----END CERTIFICATE-----";
        int pos = 0, count = 0;
        while (true) {
            int a = pem.indexOf(begin, pos);
            if (a < 0) break;
            int b = pem.indexOf(end, a);
            if (b < 0) break;
            String body = pem.substring(a + begin.length(), b);
            pos = b + end.length();
            try {
                byte[] der = Base64.decode(body, Base64.DEFAULT);
                X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
                ks.setCertificateEntry("ca" + (count++), cert);
            } catch (Throwable ignored) {
                // bỏ qua chứng chỉ máy này không đọc được
            }
        }
        return count > 0 ? ks : null;
    }
}
