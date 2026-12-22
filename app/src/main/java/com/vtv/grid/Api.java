package com.vtv.grid;

import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import javax.net.ssl.HttpsURLConnection;

/** Gọi API (POST JSON) bằng Java thuần, không phụ thuộc phiên bản WebView của máy. */
final class Api {

    private Api() {
    }

    static final class Result {
        int status = 0;     // mã HTTP; 0 = lỗi mạng
        String text = "";
        String err = "";
    }

    static Result post(String url, String body, String userAgent) {
        Result r = new Result();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            // Android 7.1 trở xuống: bật TLS 1.2 (máy < 5.0 mặc định tắt) và bổ sung chứng chỉ gốc mới
            if (Build.VERSION.SDK_INT < Net.MAX_PATCHED_SDK + 1 && c instanceof HttpsURLConnection) {
                ((HttpsURLConnection) c).setSSLSocketFactory(Net.socketFactory());
            }
            c.setRequestMethod("POST");
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json, text/plain, */*");
            if (userAgent != null && userAgent.length() > 0) c.setRequestProperty("User-Agent", userAgent);
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
            r.status = c.getResponseCode();
            InputStream in;
            try {
                in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
            } catch (java.io.IOException e) {
                in = c.getErrorStream();
            }
            if (in != null) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                r.text = bo.toString("UTF-8");
            }
        } catch (Throwable t) {
            r.status = 0;
            r.err = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
        } finally {
            if (c != null) c.disconnect();
        }
        return r;
    }
}
