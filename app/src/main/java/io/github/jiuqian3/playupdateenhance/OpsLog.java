package io.github.jiuqian3.playupdateenhance;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Operation log: every change with a timestamp. Kept in the app files dir
 * and mirrored to Download/PlayUpdateEnhance/操作日志.txt via MediaStore
 * (no storage permission needed on Android 10+).
 */
final class OpsLog {

    static final String DOWNLOAD_DIR = "Download/PlayUpdateEnhance";
    static final String LOG_NAME = "操作日志.txt";

    private OpsLog() {}

    private static File localFile(Context ctx) {
        return new File(ctx.getFilesDir(), "ops.log");
    }

    static synchronized void append(Context ctx, String action) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                .format(new Date()) + "  " + action + "\n";
        try (FileOutputStream out = new FileOutputStream(localFile(ctx), true)) {
            out.write(line.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
        mirrorToDownload(ctx);
    }

    static List<String> readAll(Context ctx) {
        List<String> lines = new ArrayList<>();
        File file = localFile(ctx);
        if (!file.exists()) return lines;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        } catch (Throwable ignored) {}
        return lines;
    }

    private static void mirrorToDownload(Context ctx) {
        try {
            byte[] data;
            try (FileInputStream in = new FileInputStream(localFile(ctx))) {
                data = readAllBytes(in);
            }
            writeToDownload(ctx, LOG_NAME, "text/plain", data);
        } catch (Throwable ignored) {}
    }

    /** Write (or overwrite) a file under Download/PlayUpdateEnhance. */
    static boolean writeToDownload(Context ctx, String name, String mime, byte[] data) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver resolver = ctx.getContentResolver();
                Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                Uri existing = findInDownload(ctx, name);
                Uri target = existing;
                if (target == null) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    values.put(MediaStore.Downloads.MIME_TYPE, mime);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOAD_DIR);
                    target = resolver.insert(collection, values);
                }
                if (target == null) return false;
                try (OutputStream out = resolver.openOutputStream(target, "wt")) {
                    if (out == null) return false;
                    out.write(data);
                }
                return true;
            }
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "PlayUpdateEnhance");
            if (!dir.exists()) dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
                out.write(data);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Uri findInDownload(Context ctx, String name) {
        try {
            Cursor cursor = ctx.getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Downloads._ID},
                    MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                            + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                    new String[]{name, DOWNLOAD_DIR + "%"}, null);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        long id = cursor.getLong(0);
                        return Uri.withAppendedPath(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                String.valueOf(id));
                    }
                } finally {
                    cursor.close();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static byte[] readAllBytes(FileInputStream in) throws Exception {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) > 0) buffer.write(chunk, 0, n);
        return buffer.toByteArray();
    }
}
