package org.qlprint;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Writes crash and status logs to a file viewable inside the app. */
public final class CrashLog {

    private CrashLog() {
    }

    public static File file(Context c) {
        return new File(c.getFilesDir(), "crash_log.txt");
    }

    public static synchronized void write(Context c, String where, Throwable t) {
        try {
            StringWriter sw = new StringWriter();
            sw.write("---- ");
            sw.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            sw.write(" | ");
            sw.write(where);
            sw.write(" ----\n");
            t.printStackTrace(new PrintWriter(sw));
            sw.write("\n");
            FileWriter f = new FileWriter(file(c), true);
            f.write(sw.toString());
            f.close();
        } catch (IOException ignored) {
        }
    }

    /** Writes an informational status message (not an error) to the log. */
    public static synchronized void writeInfo(Context c, String msg) {
        try {
            FileWriter f = new FileWriter(file(c), true);
            f.write("---- ");
            f.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            f.write(" | INFO | ");
            f.write(msg);
            f.write("\n");
            f.close();
        } catch (IOException ignored) {
        }
    }

    /** Installs an uncaught exception handler that logs crashes before delegating to the system. */
    public static void install(Context c) {
        final Context app = c.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable t) {
                write(app, "Crash (Thread " + thread.getName() + ")", t);
                if (previous != null) {
                    previous.uncaughtException(thread, t);
                }
            }
        });
    }

    public static String read(Context c) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(file(c));
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
            in.close();
            String s = o.toString("UTF-8");
            if (s.length() > 20000) s = "… (truncated)\n" + s.substring(s.length() - 20000);
            return s;
        } catch (IOException e) {
            return "";
        }
    }

    public static void clear(Context c) {
        file(c).delete();
    }
}
