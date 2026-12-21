package com.vtv.grid;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Tải danh sách kênh từ file Google Drive (chia sẻ "bất kỳ ai có đường liên kết").
 * Chỉ trả về nội dung khi tải được VÀ trông đúng là danh sách kênh; còn lại trả null
 * để app tiếp tục dùng file đã lưu sẵn trong máy.
 */
final class ChannelSync {

    /** Mã file trong link https://drive.google.com/file/d/<ID>/view */
    static final String FILE_ID = "1G6403MpzYW3aszUX33vj3CmCwKN_wqKb";

    private static final String[] URLS = {
            "https://drive.usercontent.google.com/download?id=" + FILE_ID + "&export=download&confirm=t",
            "https://drive.google.com/uc?export=download&id=" + FILE_ID
    };

    private static final int MAX_BYTES = 2 * 1024 * 1024;

    private ChannelSync() {
    }

    /** Thử lần lượt các địa chỉ tải; trả về nội dung hợp lệ hoặc null nếu không vào được / nội dung sai. */
    static String fetch() {
        for (int i = 0; i < URLS.length; i++) {
            String t = get(URLS[i]);
            if (t != null && looksLikeChannelList(t)) return t;
        }
        return null;
    }

    /** Loại trang HTML (trang đăng nhập / báo lỗi của Google) và file rỗng, không có link nào. */
    static boolean looksLikeChannelList(String t) {
        if (t == null) return false;
        String head = t.substring(0, Math.min(t.length(), 1500)).toLowerCase();
        if (head.contains("<html") || head.contains("<!doctype") || head.contains("<head")) return false;
        return t.toLowerCase().contains("http");
    }

    private static String get(String url) {
        // Bắt tay TLS của máy cũ lỗi thì thử lại 1 lần qua bộ TLS dự phòng (Net.markBc)
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                Net.configure(c); // TLS 1.2 + chứng chỉ gốc + sửa đồng hồ sai cho máy cũ
                c.setRequestMethod("GET");
                c.setConnectTimeout(8000);
                c.setReadTimeout(12000);
                c.setUseCaches(false);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 Chrome/90 Safari/537.36");
                if (c.getResponseCode() != 200) return null;
                InputStream in = c.getInputStream();
                try {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bo.write(buf, 0, n);
                        if (bo.size() > MAX_BYTES) return null;
                    }
                    String s = bo.toString("UTF-8");
                    if (s.length() > 0 && s.charAt(0) == '\uFEFF') s = s.substring(1);
                    return s;
                } finally {
                    in.close();
                }
            } catch (javax.net.ssl.SSLException e) {
                if (attempt == 0 && Net.markBc(hostOf(url))) continue;
                return null;
            } catch (Throwable t) {
                return null;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

    private static String hostOf(String url) {
        try {
            return new URL(url).getHost();
        } catch (Throwable t) {
            return null;
        }
    }
}
