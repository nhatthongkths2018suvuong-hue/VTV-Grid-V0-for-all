package com.vtv.grid;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

/**
 * "Hộp đen" ghi lỗi: khi app tự thoát, lần mở sau sẽ hiện nội dung lỗi lên màn hình để chụp ảnh lại.
 * Chỉ dùng để tìm lỗi, không thay đổi cách phát video.
 */
final class CrashLog {

    private CrashLog() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("vtvlog", Context.MODE_PRIVATE);
    }

    /** Bắt lỗi Java làm sập app và lưu lại. */
    static void install(Context context) {
        final Context c = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        if (old instanceof Handler) return;
        Thread.setDefaultUncaughtExceptionHandler(new Handler(c, old));
    }

    private static final class Handler implements Thread.UncaughtExceptionHandler {
        private final Context c;
        private final Thread.UncaughtExceptionHandler old;

        Handler(Context c, Thread.UncaughtExceptionHandler old) {
            this.c = c;
            this.old = old;
        }

        @Override
        public void uncaughtException(Thread t, Throwable e) {
            try {
                StringWriter s = new StringWriter();
                e.printStackTrace(new PrintWriter(s));
                String text = s.toString();
                if (text.length() > 6000) text = text.substring(0, 6000);
                prefs(c).edit().putString("crash", text).commit();
            } catch (Throwable ignored) {
            }
            if (old != null) old.uncaughtException(t, e);
        }
    }

    /** Đánh dấu ExoPlayer đang chạy. Nếu lần mở sau dấu vẫn còn nghĩa là app đã bị sập giữa chừng. */
    static void playing(Context c, boolean on) {
        prefs(c).edit().putBoolean("playing", on).commit();
    }

    /** Gọi lúc mở app: nếu lần trước bị sập thì hiện lỗi. */
    static void showLast(final Activity a) {
        SharedPreferences p = prefs(a);
        final String crash = p.getString("crash", "");
        boolean died = p.getBoolean("playing", false);
        if (crash.length() == 0 && !died) return;
        p.edit().clear().commit();

        final StringBuilder sb = new StringBuilder();
        sb.append("Máy: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" | Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") | ").append(Build.CPU_ABI).append("\n\n");
        if (crash.length() > 0) sb.append(crash).append('\n');
        sb.append("--- Nhật ký hệ thống ---\n").append(logcat());

        try {
            File dir = a.getExternalFilesDir(null);
            if (dir != null) {
                FileOutputStream out = new FileOutputStream(new File(dir, "loi.txt"));
                out.write(sb.toString().getBytes("UTF-8"));
                out.close();
            }
        } catch (Throwable ignored) {
        }

        TextView tv = new TextView(a);
        tv.setText(sb.toString());
        tv.setTextSize(12);
        tv.setPadding(16, 16, 16, 16);
        ScrollView sv = new ScrollView(a);
        sv.addView(tv);
        new AlertDialog.Builder(a)
                .setTitle("Lần trước app bị thoát - hãy chụp ảnh màn hình này")
                .setView(sv)
                .setPositiveButton("Đóng", null)
                .show();
    }

    /** Các dòng cảnh báo/lỗi gần nhất của riêng app này (kể cả lỗi mã máy "Fatal signal"). */
    private static String logcat() {
        List<String> lines = new ArrayList<String>();
        try {
            Process pr = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-v", "brief", "*:W"});
            BufferedReader r = new BufferedReader(new InputStreamReader(pr.getInputStream(), "UTF-8"));
            String l;
            while ((l = r.readLine()) != null) {
                lines.add(l);
                if (lines.size() > 60) lines.remove(0);
            }
            r.close();
        } catch (Throwable t) {
            return "không đọc được: " + t;
        }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        return sb.toString();
    }
}
