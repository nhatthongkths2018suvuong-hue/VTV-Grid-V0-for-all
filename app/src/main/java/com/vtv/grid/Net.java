package com.vtv.grid;

import android.content.Context;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Cấu hình HTTPS cho máy Android cũ (tới Android 7.1, API 25).
 *
 * Máy cũ thiếu các chứng chỉ gốc ra đời sau này (ví dụ ISRG Root X1 của Let's Encrypt) nên nhiều trang HTTPS
 * hiện nay bị từ chối. Lớp này:
 *  - giữ nguyên kho chứng chỉ của hệ thống, nếu hệ thống từ chối thì thử tiếp với gói chứng chỉ gốc kèm theo app
 *    (assets/cacerts.pem, lấy từ danh sách của Mozilla);
 *  - bật TLS 1.1/1.2 trên máy < Android 5.0 (xem Tls12SocketFactory);
 *  - đặt làm mặc định cho mọi HttpsURLConnection trong app, nhờ đó ExoPlayer cũng được hưởng.
 * Máy Android 8.0 trở lên không bị đụng tới.
 */
final class Net {

    /** Máy có API tới mức này mới cần "vá". */
    static final int MAX_PATCHED_SDK = 25;

    private static Context appCtx;
    private static Tls12SocketFactory factory;

    private Net() {
    }

    /** Gọi một lần lúc mở app; dựng sẵn ở luồng nền để lần gọi HTTPS đầu tiên không phải chờ. */
    static void init(Context c) {
        appCtx = c.getApplicationContext();
        if (Build.VERSION.SDK_INT > MAX_PATCHED_SDK) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    socketFactory();
                } catch (Throwable ignored) {
                }
            }
        }).start();
    }

    static synchronized Tls12SocketFactory socketFactory() throws Exception {
        if (factory == null) {
            factory = new Tls12SocketFactory(trustManagers());
            HttpsURLConnection.setDefaultSSLSocketFactory(factory);
        }
        return factory;
    }

    private static X509TrustManager x509(TrustManagerFactory tmf) throws Exception {
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) return (X509TrustManager) tm;
        }
        throw new IllegalStateException("Không có X509TrustManager");
    }

    private static TrustManager[] trustManagers() throws Exception {
        TrustManagerFactory sysF = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        sysF.init((KeyStore) null);
        final X509TrustManager sys = x509(sysF);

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

        return new TrustManager[]{new X509TrustManager() {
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
                return sys.getAcceptedIssuers();
            }
        }};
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
