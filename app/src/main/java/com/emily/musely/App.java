package com.emily.musely;

import android.app.Application;
import android.os.Process;
import android.widget.Toast;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            try {
                StringWriter sw = new StringWriter();
                ex.printStackTrace(new PrintWriter(sw));
                File dir = getExternalFilesDir(null);
                if (dir != null) {
                    File f = new File(dir, "crash.log");
                    if (f.exists() && f.length() > 512 * 1024) f.delete(); // 防无限增长
                    try (FileWriter w = new FileWriter(f, true)) {
                        w.write("==== " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                                + " thread=" + thread.getName()
                                + " Musely " + Diagnostics.versionName(this)
                                + " (" + Diagnostics.versionCode(this) + ")"
                                + " " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                                + " Android " + android.os.Build.VERSION.RELEASE + " ====\n");
                        w.write(Diagnostics.scrub(sw.toString())); // 落盘前脱敏完整URL/token
                        w.write("\n");
                    }
                }
                String friendly = ex instanceof OutOfMemoryError
                        ? "内存不足，Musely 已记录日志，重新打开即可"
                        : "Musely 出了点问题，已记录日志，重新打开即可";
                Toast.makeText(this, friendly, Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
            if (prev != null) {
                prev.uncaughtException(thread, ex);
            } else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        });
    }
}
