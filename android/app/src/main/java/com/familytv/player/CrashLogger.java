package com.familytv.player;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;

final class CrashLogger {
    private static final String TAG = "FamilyTvCrash";
    private static final String DIRECTORY = "crash";
    private static final String PREFIX = "crash-";
    private static final int MAX_REPORTS = 5;
    private static volatile boolean installed;

    private CrashLogger() {
    }

    static void install(Context context) {
        if (installed) {
            return;
        }
        installed = true;
        final Context app = context.getApplicationContext();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            write(app, thread, error);
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }

    static File latest(Context context) {
        File[] reports = reports(context);
        return reports.length > 0 ? reports[0] : null;
    }

    static String read(Context context, File report) {
        File directory = directory(context);
        if (report == null || !report.getParentFile().equals(directory)) {
            return "";
        }
        try (InputStream input = new FileInputStream(report)) {
            byte[] buffer = new byte[(int) Math.min(report.length(), 16 * 1024)];
            int count = 0;
            while (count < buffer.length) {
                int read = input.read(buffer, count, buffer.length - count);
                if (read < 0) {
                    break;
                }
                count += read;
            }
            return new String(buffer, 0, count, StandardCharsets.UTF_8);
        } catch (IOException error) {
            return "";
        }
    }

    static void clear(Context context) {
        for (File report : reports(context)) {
            report.delete();
        }
    }

    private static File[] reports(Context context) {
        File directory = directory(context);
        File[] entries = directory.listFiles(file ->
            file.isFile() && file.getName().startsWith(PREFIX) && file.getName().endsWith(".txt"));
        if (entries == null) {
            return new File[0];
        }
        Arrays.sort(entries, new Comparator<File>() {
            @Override
            public int compare(File first, File second) {
                return Long.compare(second.lastModified(), first.lastModified());
            }
        });
        return entries;
    }

    private static File directory(Context context) {
        return new File(context.getFilesDir(), DIRECTORY);
    }

    private static void write(Context app, Thread thread, Throwable error) {
        File directory = directory(app);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            return;
        }
        File report = new File(directory,
            PREFIX + System.currentTimeMillis() + ".txt");
        try (Writer writer = new OutputStreamWriter(
                new FileOutputStream(report), StandardCharsets.UTF_8)) {
            writer.write("time=" + new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()) + "\n");
            writer.write("thread=" + thread.getName() + "\n");
            writer.write("app=" + appVersion(app) + "\n");
            writer.write("android=" + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ")\n");
            writer.write("device=" + Build.MANUFACTURER + " " + Build.MODEL + "\n\n");
            writer.write(stackTrace(error));
        } catch (IOException failure) {
            Log.e(TAG, "Could not write crash report", failure);
        }
        prune(directory);
    }

    private static String appVersion(Context app) {
        try {
            PackageInfo info = app.getPackageManager()
                .getPackageInfo(app.getPackageName(), 0);
            return info.versionName + " (" + info.versionCode + ")";
        } catch (PackageManager.NameNotFoundException error) {
            return "unknown";
        }
    }

    private static String stackTrace(Throwable error) {
        StringWriter buffer = new StringWriter();
        error.printStackTrace(new PrintWriter(buffer));
        return buffer.toString();
    }

    private static void prune(File directory) {
        File[] entries = directory.listFiles(file ->
            file.isFile() && file.getName().startsWith(PREFIX));
        if (entries == null) {
            return;
        }
        Arrays.sort(entries, new Comparator<File>() {
            @Override
            public int compare(File first, File second) {
                return Long.compare(second.lastModified(), first.lastModified());
            }
        });
        for (int index = MAX_REPORTS; index < entries.length; index++) {
            entries[index].delete();
        }
    }
}
