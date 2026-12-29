package io.github.jiuqian3.playupdateenhance;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Privileged actions against the Play store, always off the UI thread.
 * Work modes: 0 normal (no privileged actions), 1 Shizuku, 2 root.
 */
final class PlayManager {

    static final int MODE_NORMAL = 0;
    static final int MODE_SHIZUKU = 1;
    static final int MODE_ROOT = 2;

    interface Callback {
        void onResult(boolean ok, String message);
    }

    private PlayManager() {}

    static void stopAndRestart(int mode, Callback cb) {
        // NOTE: never relaunch via monkey — it flips the system
        // accelerometer_rotation setting and cancels the user's
        // orientation lock (verified on device 2026-12-29).
        run(mode, "am force-stop com.android.vending"
                + " && am start -a android.intent.action.MAIN"
                + " -c android.intent.category.LAUNCHER"
                + " -p com.android.vending", cb);
    }

    static void clearCache(int mode, Callback cb) {
        run(mode, "pm clear --cache-only com.android.vending", cb);
    }

    static void clearData(int mode, Callback cb) {
        run(mode, "pm clear com.android.vending", cb);
    }

    static void testRoot(Callback cb) {
        run(MODE_ROOT, "id", (ok, message) ->
                cb.onResult(ok && message.contains("uid=0"),
                        ok ? "Root 已授权" : "Root 未授权或被拒绝"));
    }

    /** Run a root shell command and return its stdout via callback. */
    static void runRoot(String command, Callback cb) {
        run(MODE_ROOT, command, cb);
    }

    private static void run(final int mode, final String command, final Callback cb) {
        new Thread(() -> {
            boolean ok = false;
            String message;
            if (mode == MODE_NORMAL) {
                message = "普通模式不能执行此操作，请到设置→权限中心切换 Root 模式";
            } else if (mode == MODE_SHIZUKU) {
                message = "Shizuku 模式尚未接通执行（需先安装并启动 Shizuku），"
                        + "请暂时使用 Root 模式";
            } else {
                try {
                    Process p = new ProcessBuilder("su", "-c", command)
                            .redirectErrorStream(true).start();
                    StringBuilder out = new StringBuilder();
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            out.append(line).append('\n');
                        }
                    }
                    ok = p.waitFor() == 0;
                    message = out.toString().trim();
                    if (message.isEmpty()) message = ok ? "完成" : "执行失败";
                } catch (Throwable t) {
                    message = "执行 su 失败，请先在设置→权限中心授权 Root";
                }
            }
            final boolean resultOk = ok;
            final String resultMessage = message;
            if (cb != null) cb.onResult(resultOk, resultMessage);
        }, "play-manager").start();
    }
}
