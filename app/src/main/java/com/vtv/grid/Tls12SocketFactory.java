package com.vtv.grid;

import android.os.Build;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Bọc SSLSocketFactory của hệ thống để:
 *  - Android 4.1 - 4.4 (API 16-19): bật TLS 1.1/1.2 (máy có hỗ trợ nhưng KHÔNG bật sẵn cho kết nối đi;
 *    máy chủ hiện nay thường chỉ nhận TLS 1.2 nên nếu không bật thì bị lỗi bắt tay).
 *  - Máy chủ nào đã bị đánh dấu "cần bộ TLS dự phòng" (Net.markBc) thì tạo socket bằng BouncyCastle.
 */
final class Tls12SocketFactory extends SSLSocketFactory {

    private final SSLSocketFactory base;

    Tls12SocketFactory(SSLSocketFactory base) {
        this.base = base;
    }

    private SSLSocketFactory pick(String host) {
        if (host != null && Net.useBc(host)) {
            SSLSocketFactory f = Net.bcFactory();
            if (f != null) return f;
        }
        return base;
    }

    private Socket fix(Socket s, SSLSocketFactory used) {
        if (used == base && Build.VERSION.SDK_INT < 21 && s instanceof SSLSocket) {
            try {
                SSLSocket ss = (SSLSocket) s;
                List<String> supported = Arrays.asList(ss.getSupportedProtocols());
                List<String> ok = new ArrayList<String>();
                String[] want = {"TLSv1", "TLSv1.1", "TLSv1.2"};
                for (int i = 0; i < want.length; i++) if (supported.contains(want[i])) ok.add(want[i]);
                if (!ok.isEmpty()) ss.setEnabledProtocols(ok.toArray(new String[0]));
            } catch (Throwable ignored) {
                // máy không hỗ trợ: giữ cấu hình mặc định
            }
        }
        return s;
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return base.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return base.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        SSLSocketFactory f = pick(host);
        return fix(f.createSocket(s, host, port, autoClose), f);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        SSLSocketFactory f = pick(host);
        return fix(f.createSocket(host, port), f);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        SSLSocketFactory f = pick(host);
        return fix(f.createSocket(host, port, localHost, localPort), f);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return fix(base.createSocket(host, port), base);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return fix(base.createSocket(address, port, localAddress, localPort), base);
    }
}
