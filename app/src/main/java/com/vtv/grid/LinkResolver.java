package com.vtv.grid;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/**
 * Dò một link kênh để biết nên đưa cho bộ phát như thế nào:
 *  - đi theo các lần chuyển hướng (link rút gọn, link .php trả về m3u8...) để lấy link thật;
 *  - nhận dạng HLS (.m3u8), DASH (.mpd) hay luồng thường (TS, MP4, MKV, FLV, MP3...) kể cả khi link KHÔNG có đuôi file,
 *    dựa vào Content-Type và nội dung đầu file;
 *  - link trỏ tới một "danh sách phát" bọc (file .m3u / .pls chỉ chứa vài link) thì lấy link đầu tiên bên trong;
 *  - một số máy chủ chặn trình duyệt, chỉ trả luồng cho trình phát: thử lần lượt vài kiểu User-Agent;
 *  - link rtmp://, rtsp://, udp:// đưa thẳng cho bộ phát.
 * Chạy ở luồng nền (có kết nối mạng, có thể mất vài giây).
 */
final class LinkResolver {

    static final String UA_CHROME =
            "Mozilla/5.0 (Linux; Android 6.0.1) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/100.0.0.0 Safari/537.36";
    static final String UA_VLC = "VLC/3.0.18 LibVLC/3.0.18";
    static final String UA_OKHTTP = "okhttp/4.9.3";

    /** mime = null: để bộ phát tự nhận dạng (TS, MP4, MKV, FLV, MP3, AAC... và rtmp/rtsp/udp). */
    static final class Result {
        final String url;
        final String mime;
        final String ua;
        final boolean good;   // false: bị đưa về trang web / máy chủ từ chối (đáng thử kiểu User-Agent khác)

        Result(String url, String mime, String ua, boolean good) {
            this.url = url;
            this.mime = mime;
            this.ua = ua;
            this.good = good;
        }
    }

    private static final String MIME_M3U8 = "application/x-mpegURL";
    private static final String MIME_MPD = "application/dash+xml";

    private static final String[] DIRECT_EXT = {
            ".ts", ".mp4", ".mkv", ".flv", ".webm", ".mp3", ".aac", ".m4a", ".ogg", ".opus", ".avi", ".mov", ".m2ts"
    };

    private static final Pattern PLS_FILE = Pattern.compile("^\\s*File1\\s*=\\s*(\\S+)\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

    private LinkResolver() {
    }

    static boolean isWeb(String u) {
        return u.regionMatches(true, 0, "http://", 0, 7) || u.regionMatches(true, 0, "https://", 0, 8);
    }

    private static String lowerPath(String u) {
        String l = u.toLowerCase(Locale.ROOT);
        int q = l.indexOf('?');
        if (q >= 0) l = l.substring(0, q);
        int h = l.indexOf('#');
        if (h >= 0) l = l.substring(0, h);
        return l;
    }

    private static String mimeByName(String path) {
        if (path.endsWith(".m3u8")) return MIME_M3U8;
        if (path.endsWith(".mpd")) return MIME_MPD;
        return null;
    }

    private static String guessMime(String u) {
        String l = u.toLowerCase(Locale.ROOT);
        if (l.contains(".m3u8")) return MIME_M3U8;
        if (l.contains(".mpd")) return MIME_MPD;
        return null;
    }

    /**
     * Đường tắt cho link đã rõ loại (đuôi .m3u8/.mpd/.ts/.mp4..., hoặc rtmp/rtsp/udp): bỏ bước dò, vào hình nhanh hơn.
     * Trả null nếu phải dò kỹ. Lần thử lại sẽ luôn dò kỹ.
     */
    static Result quick(String url, Map<String, String> hdr, String cachedUa, String defaultUa, int attempt) {
        String ua = hdr.get("User-Agent");
        if (ua == null) {
            // Lần thử lại: đổi kiểu User-Agent theo số lần (không cần gửi yêu cầu dò, tránh làm hỏng link dùng-một-lần)
            String[] rot = {cachedUa != null ? cachedUa : defaultUa, UA_CHROME, UA_VLC, UA_OKHTTP};
            ua = rot[attempt % rot.length];
        }
        if (!isWeb(url)) return new Result(url, null, ua, true);
        String path = lowerPath(url);
        String mime = mimeByName(path);
        if (mime != null) return new Result(url, mime, ua, true);
        for (int i = 0; i < DIRECT_EXT.length; i++) {
            if (path.endsWith(DIRECT_EXT[i])) return new Result(url, null, ua, true);
        }
        return null;
    }

    /** Dò kỹ, thử lần lượt vài kiểu User-Agent cho tới khi máy chủ trả về luồng thật. */
    static Result resolve(String start, Map<String, String> hdr, String defaultUa) {
        if (!isWeb(start)) return new Result(start, null, hdr.get("User-Agent") != null ? hdr.get("User-Agent") : defaultUa, true);
        String[] uas;
        String fixed = hdr.get("User-Agent");
        if (fixed != null) {
            uas = new String[]{fixed};
        } else {
            uas = new String[]{defaultUa, UA_CHROME, UA_VLC, UA_OKHTTP};
        }
        Result first = null;
        for (int i = 0; i < uas.length; i++) {
            if (i > 0 && uas[i].equals(uas[0])) continue;
            Result r = resolveOnce(start, uas[i], hdr, 0);
            if (first == null) first = r;
            if (r.good) return r;
        }
        return first;
    }

    private static boolean isHtml(String head) {
        String h = head.trim().toLowerCase(Locale.ROOT);
        if (h.length() > 600) h = h.substring(0, 600);
        return h.startsWith("<!doctype") || h.startsWith("<html") || h.contains("<html") || h.contains("<head>");
    }

    private static byte[] readUpTo(InputStream in, int max, byte[] already, int alreadyLen) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (alreadyLen > 0) bo.write(already, 0, alreadyLen);
        try {
            byte[] buf = new byte[4096];
            while (bo.size() < max) {
                int n = in.read(buf);
                if (n < 0) break;
                bo.write(buf, 0, n);
            }
        } catch (IOException ignored) {
            // đọc được tới đâu dùng tới đó
        }
        return bo.toByteArray();
    }

    /** Link đầu tiên trong một danh sách phát bọc (m3u không phải HLS, hoặc pls). null nếu không có. */
    private static String firstEntry(String text, String base) {
        Matcher pm = PLS_FILE.matcher(text);
        if (pm.find()) return abs(base, pm.group(1));
        String[] lines = text.replace("\r", "").split("\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (l.length() == 0 || l.charAt(0) == '#') continue;
            int bar = l.indexOf('|');
            if (bar > 0) l = l.substring(0, bar).trim();
            return abs(base, l);
        }
        return null;
    }

    private static String abs(String base, String ref) {
        try {
            return new URL(new URL(base), ref).toString();
        } catch (Throwable t) {
            return ref;
        }
    }

    private static Result resolveOnce(String start, String ua, Map<String, String> hdr, int depth) {
        String u = start;
        boolean sslRetried = false;
        for (int hop = 0; hop < 8; hop++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u).openConnection();
                Net.configure(c);
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestProperty("User-Agent", ua);
                c.setRequestProperty("Accept", "*/*");
                for (Map.Entry<String, String> e : hdr.entrySet()) {
                    if (!"User-Agent".equals(e.getKey())) c.setRequestProperty(e.getKey(), e.getValue());
                }
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null) break;
                    u = new URL(new URL(u), loc).toString();
                    continue;
                }
                String byName = mimeByName(lowerPath(u));
                if (code < 200 || code >= 300) return new Result(u, byName, ua, false);

                String ct = c.getContentType() == null ? "" : c.getContentType().toLowerCase(Locale.ROOT);
                InputStream in = c.getInputStream();
                byte[] buf = new byte[2048];
                int len = 0;
                try {
                    while (len < buf.length) {
                        int n = in.read(buf, len, buf.length - len);
                        if (n < 0) break;
                        len += n;
                    }
                } catch (IOException ignored) {
                    // đọc được tới đâu dùng tới đó
                }
                String head = new String(buf, 0, len, "ISO-8859-1");
                if (isHtml(head)) return new Result(u, byName, ua, false);   // bị đưa về trang web

                String trimmed = head.trim();
                if (trimmed.startsWith("\u00EF\u00BB\u00BF")) trimmed = trimmed.substring(3).trim();   // BOM UTF-8
                boolean m3u = trimmed.startsWith("#EXTM3U");
                boolean pls = trimmed.regionMatches(true, 0, "[playlist]", 0, 10);
                if ((m3u || pls) && depth < 2) {
                    // Văn bản: đọc thêm để phân biệt HLS thật với danh sách phát bọc vài link
                    byte[] all = readUpTo(in, 65536, buf, len);
                    String text = new String(all, "UTF-8");
                    boolean hls = text.contains("#EXT-X-TARGETDURATION") || text.contains("#EXT-X-STREAM-INF")
                            || text.contains("#EXT-X-MEDIA-SEQUENCE") || text.contains("#EXT-X-PLAYLIST-TYPE");
                    if (!hls) {
                        String next = firstEntry(text, u);
                        if (next != null && !next.equals(u) && next.regionMatches(true, 0, "http", 0, 4)) {
                            return resolveOnce(next, ua, hdr, depth + 1);
                        }
                        if (next != null && !next.equals(u)) {
                            return new Result(next, null, ua, true);   // rtmp://, rtsp://, udp:// bên trong danh sách bọc
                        }
                    }
                    return new Result(u, MIME_M3U8, ua, true);
                }

                String mime;
                if (byName != null) mime = byName;
                else if (ct.contains("mpegurl") || m3u) mime = MIME_M3U8;
                else if (ct.contains("dash+xml") || head.contains("<MPD")) mime = MIME_MPD;
                else mime = null;
                return new Result(u, mime, ua, true);
            } catch (SSLException e) {
                // Chỉ khi BẮT TAY TLS lỗi mới chuyển sang bộ TLS dự phòng (không phải mọi lỗi ngắt kết nối)
                if (!sslRetried && e instanceof javax.net.ssl.SSLHandshakeException && Net.markBc(hostOf(u))) {
                    sslRetried = true;
                    hop--;
                    continue;
                }
                return new Result(u, guessMime(u), ua, true);
            } catch (Exception e) {
                // Lỗi mạng: thử kiểu UA khác cũng không khá hơn, để bộ phát tự thử
                return new Result(u, guessMime(u), ua, true);
            } finally {
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return new Result(u, guessMime(u), ua, false);
    }

    private static String hostOf(String u) {
        try {
            return new URL(u).getHost();
        } catch (Throwable t) {
            return null;
        }
    }
}
