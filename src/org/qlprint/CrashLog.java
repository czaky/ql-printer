package org.qlprint;

import android.content.Context;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Writes crash and status logs to a file viewable inside the app. */
public final class CrashLog {

    private static final long MAX_LOG_BYTES = 256L * 1024L;
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private CrashLog() {
    }

    public static File file(Context c) {
        return new File(c.getFilesDir(), "crash_log.txt");
    }

    private static void rotateIfNeeded(File f) {
        if (f.exists() && f.length() > MAX_LOG_BYTES) {
            File old = new File(f.getParentFile(), f.getName() + ".old");
            if (old.exists()) old.delete();
            if (!f.renameTo(old)) f.delete();
        }
    }

    public static synchronized void write(Context c, String where, Throwable t) {
        if (c == null) return;
        try {
            File f = file(c);
            rotateIfNeeded(f);
            StringWriter sw = new StringWriter();
            sw.write("---- ");
            sw.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            sw.write(" | ");
            sw.write(where != null ? where : "Error");
            sw.write(" ----\n");
            if (t != null) t.printStackTrace(new PrintWriter(sw));
            sw.write("\n");
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(f, true), StandardCharsets.UTF_8))) {
                w.write(sw.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    /** Writes an informational status message (not an error) to the log. */
    public static synchronized void writeInfo(Context c, String msg) {
        if (c == null) return;
        try {
            File f = file(c);
            rotateIfNeeded(f);
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(f, true), StandardCharsets.UTF_8))) {
                w.write("---- ");
                w.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
                w.write(" | INFO | ");
                w.write(msg != null ? msg : "");
                w.write("\n");
            }
        } catch (Throwable ignored) {
        }
    }

    /** Installs an uncaught exception handler (idempotently) that logs crashes before delegating. */
    public static void install(Context c) {
        if (c == null || !INSTALLED.compareAndSet(false, true)) return;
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

    public static synchronized String read(Context c) {
        if (c == null) return "";
        try (FileInputStream in = new FileInputStream(file(c))) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
            String s = new String(o.toByteArray(), StandardCharsets.UTF_8);
            if (s.length() > 20000) s = "\u2026 (truncated)\n" + s.substring(s.length() - 20000);
            return s;
        } catch (IOException e) {
            return "";
        }
    }

    public static synchronized void clear(Context c) {
        if (c == null) return;
        file(c).delete();
    }
}
