package io.github.jiuqian3.playupdateenhance;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Operation log: every change with a timestamp.
 *
 * Kept only inside the app's private files dir, so it is removed
 * together with the app and never touches shared storage. The log is
 * capped at {@link #MAX_LINES} lines: once full, the oldest entries
 * are dropped, so it cannot grow without bound. A copy leaves the
 * app only when the user explicitly saves it from the log page.
 */
final class OpsLog {

    static final int MAX_LINES = 200;

    private OpsLog() {}

    private static File localFile(Context ctx) {
        return new File(ctx.getFilesDir(), "ops.log");
    }

    static synchronized void append(Context ctx, String action) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                .format(new Date()) + "  " + action;
        List<String> lines = readAll(ctx);
        lines.add(line);
        if (lines.size() > MAX_LINES) {
            lines = new ArrayList<>(
                    lines.subList(lines.size() - MAX_LINES, lines.size()));
        }
        writeAll(ctx, lines);
    }

    static synchronized List<String> readAll(Context ctx) {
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

    static synchronized void clear(Context ctx) {
        try {
            File file = localFile(ctx);
            if (file.exists()) file.delete();
        } catch (Throwable ignored) {}
    }

    /** Whole log as plain text, for the user-initiated save action. */
    static synchronized String asText(Context ctx) {
        StringBuilder sb = new StringBuilder();
        for (String line : readAll(ctx)) sb.append(line).append('\n');
        return sb.toString();
    }

    private static void writeAll(Context ctx, List<String> lines) {
        try (FileOutputStream out = new FileOutputStream(localFile(ctx), false)) {
            for (String line : lines) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }
}
