package io.github.jiuqian3.playupdateenhance;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * Hook entry running inside Google Play (com.android.vending).
 *
 * Performance rules for this rewrite, learned from the old build's log
 * (614 KB of hot-path file logging, and a failing ad-enum DexKit scan
 * repeated on all 131 recorded Play starts):
 *  - no file logging in hook hot paths, ever;
 *  - config is cached in memory and refreshed at most every 3 s;
 *  - DEX scanning happens once per Play version on a background thread,
 *    and "not found" is cached too instead of rescanning every start.
 */
public class ModuleEntry extends XposedModule {

    private static final String TAG = "PlayEnhanceLite";
    private static final String PLAY_PKG = "com.android.vending";

    private static final String ANCHOR_BULK = "Bulk scheduling self-update";
    private static final String ANCHOR_SKIP = "Skipping DFE self-update";
    private static final String ANCHOR_UCHK = "not qualified for auto update v2";

    // ---- cached config snapshot ----
    private static volatile long configAt;
    private static volatile boolean cfgBlockUpdateCheck = Config.DEFAULT_BLOCK_UPDATE_CHECK;
    private static volatile boolean cfgBlockSelfUpdate = Config.DEFAULT_BLOCK_SELF_UPDATE;
    private static volatile Set<String> cfgBlocked = Collections.emptySet();

    private ClassLoader playClassLoader;
    private String playApkPath;
    private volatile boolean heavyHooksStarted;

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!PLAY_PKG.equals(param.getPackageName())) return;
        playClassLoader = param.getClassLoader();
        if (param.getApplicationInfo() != null) {
            playApkPath = param.getApplicationInfo().sourceDir;
        }
        refreshConfig(true);
        installVersionSpoof();
        installBootstrap();
        log(Log.INFO, TAG, "hooks installed (spoof), heavy hooks deferred");
    }

    private void refreshConfig(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - configAt < 3000) return;
        configAt = now;
        try {
            SharedPreferences prefs = getRemotePreferences(Config.GROUP);
            cfgBlockUpdateCheck = prefs.getBoolean(
                    Config.KEY_BLOCK_UPDATE_CHECK, Config.DEFAULT_BLOCK_UPDATE_CHECK);
            cfgBlockSelfUpdate = prefs.getBoolean(
                    Config.KEY_BLOCK_SELF_UPDATE, Config.DEFAULT_BLOCK_SELF_UPDATE);
            Set<String> blocked = prefs.getStringSet(Config.KEY_BLOCKED, null);
            cfgBlocked = blocked == null
                    ? Collections.<String>emptySet()
                    : new HashSet<>(blocked);
            if (cfgBlocked.isEmpty()) readConfigFallback();
        } catch (Throwable ignored) {
            // Keep the previous snapshot; defaults are safe.
        }
    }

    // ------------------------------------------------------------------
    // 1) Version spoof: Play sees blocked apps as already up to date.
    // ------------------------------------------------------------------
    private void installVersionSpoof() {
        try {
            Class<?> apm = Class.forName(
                    "android.app.ApplicationPackageManager", false, playClassLoader);
            for (Method m : apm.getDeclaredMethods()) {
                String name = m.getName();
                if ("getPackageInfo".equals(name)
                        || "getPackageInfoAsUser".equals(name)) {
                    hook(m).intercept(chain -> {
                        Object result = chain.proceed();
                        if (result instanceof PackageInfo) {
                            refreshConfig(false);
                            if (cfgBlockUpdateCheck) fakeIfBlocked((PackageInfo) result);
                        }
                        return result;
                    });
                } else if ("getInstalledPackages".equals(name)
                        || "getInstalledPackagesAsUser".equals(name)) {
                    hook(m).intercept(chain -> {
                        Object result = chain.proceed();
                        refreshConfig(false);
                        if (cfgBlockUpdateCheck && !cfgBlocked.isEmpty()
                                && result instanceof List) {
                            for (Object item : (List<?>) result) {
                                if (item instanceof PackageInfo) {
                                    fakeIfBlocked((PackageInfo) item);
                                }
                            }
                        }
                        return result;
                    });
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "version spoof install failed", t);
        }
    }

    private static void fakeIfBlocked(PackageInfo info) {
        if (info.packageName != null && cfgBlocked.contains(info.packageName)) {
            info.versionCode = Integer.MAX_VALUE;
            try {
                Field f = PackageInfo.class.getField("longVersionCode");
                f.setLong(info, Integer.MAX_VALUE);
            } catch (Throwable ignored) {
                // versionCode alone is enough for older Play builds.
            }
        }
    }

    // ------------------------------------------------------------------
    // 2) Heavy hooks (self-update / ads): need a Context for the cache
    //    file, and must never block Play startup.
    // ------------------------------------------------------------------
    private void installBootstrap() {
        try {
            Method attach = Application.class.getDeclaredMethod("attach", Context.class);
            hook(attach).intercept(chain -> {
                Object result = chain.proceed();
                Object app = chain.getThisObject();
                if (app instanceof Context && !heavyHooksStarted) {
                    heavyHooksStarted = true;
                    // getApplicationContext() is still null during attach;
                    // the Application itself is a usable Context.
                    final Context ctx = (Context) app;
                    Thread t = new Thread(() -> installHeavyHooks(ctx), "play-enhance-scan");
                    t.setDaemon(true);
                    t.start();
                }
                return result;
            });
        } catch (Throwable t) {
            log(Log.WARN, TAG, "bootstrap install failed", t);
        }
    }

    private void installHeavyHooks(Context ctx) {
        try {
            // Heartbeat for the settings UI: config loaded in Play process.
            try {
                refreshConfig(true);
                Properties beat = new Properties();
                beat.setProperty("time", String.valueOf(System.currentTimeMillis()));
                beat.setProperty("blocked", String.valueOf(cfgBlocked.size()));
                beat.setProperty("blockUpdateCheck", String.valueOf(cfgBlockUpdateCheck));
                beat.setProperty("blockSelfUpdate", String.valueOf(cfgBlockSelfUpdate));
                File beatFile = new File(ctx.getFilesDir(),
                        "play_enhance_heartbeat.properties");
                try (java.io.FileOutputStream out =
                             new java.io.FileOutputStream(beatFile)) {
                    beat.store(out, "play update enhance heartbeat");
                }
            } catch (Throwable ignored) {}
            // Let Play finish starting before we touch its APK.
            Thread.sleep(1500);
            long playVersion = playVersionCode(ctx);
            File cacheFile = new File(ctx.getFilesDir(), "play_enhance_lite_cache.properties");
            Properties cache = loadCache(cacheFile);
            boolean cacheFresh = String.valueOf(playVersion)
                    .equals(cache.getProperty("playVersion"));

            List<String> selfUpdateMethods;
            List<String> autoUpdateMethods;
            if (cacheFresh) {
                selfUpdateMethods = split(cache.getProperty("selfUpdate", ""));
                autoUpdateMethods = split(cache.getProperty("autoUpdate", ""));
                log(Log.INFO, TAG, "heavy hooks from cache, no scan");
            } else {
                long started = System.currentTimeMillis();
                DexScan.Result scan = DexScan.scan(playApkPath,
                        new String[]{ANCHOR_BULK, ANCHOR_SKIP, ANCHOR_UCHK});
                selfUpdateMethods = intersect(
                        scan.byAnchor.get(ANCHOR_BULK), scan.byAnchor.get(ANCHOR_SKIP));
                if (selfUpdateMethods.isEmpty()) {
                    selfUpdateMethods = scan.byAnchor.get(ANCHOR_BULK);
                }
                autoUpdateMethods = scan.byAnchor.get(ANCHOR_UCHK);
                cache.setProperty("playVersion", String.valueOf(playVersion));
                cache.setProperty("selfUpdate", join(selfUpdateMethods));
                cache.setProperty("autoUpdate", join(autoUpdateMethods));
                saveCache(cacheFile, cache);
                log(Log.INFO, TAG, "scan done in "
                        + (System.currentTimeMillis() - started) + "ms"
                        + " selfUpdate=" + selfUpdateMethods.size()
                        + " autoUpdate=" + autoUpdateMethods.size());
            }

            installSelfUpdateBlock(selfUpdateMethods);
            installAutoUpdateBlock(autoUpdateMethods);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "heavy hooks failed", t);
        }
    }

    private void installSelfUpdateBlock(List<String> descriptors) {
        for (String desc : descriptors) {
            Method m = DexScan.resolve(desc, playClassLoader);
            if (m == null) continue;
            final boolean returnsBoolean = m.getReturnType() == boolean.class;
            final boolean returnsVoid = m.getReturnType() == void.class;
            if (!returnsBoolean && !returnsVoid) continue;
            try {
                hook(m).intercept(chain -> {
                    refreshConfig(false);
                    if (cfgBlockSelfUpdate) {
                        return returnsBoolean ? Boolean.FALSE : null;
                    }
                    return chain.proceed();
                });
                log(Log.INFO, TAG, "self-update scheduler hooked: " + desc);
            } catch (Throwable t) {
                log(Log.WARN, TAG, "self-update hook failed: " + desc, t);
            }
        }
    }

    private void installAutoUpdateBlock(List<String> descriptors) {
        for (String desc : descriptors) {
            Method m = DexScan.resolve(desc, playClassLoader);
            if (m == null) continue;
            try {
                hook(m).intercept(chain -> {
                    refreshConfig(false);
                    if (cfgBlockSelfUpdate) {
                        for (Object arg : chain.getArgs()) {
                            if (arg instanceof List) removePlayEntries((List<?>) arg);
                        }
                    }
                    return chain.proceed();
                });
                log(Log.INFO, TAG, "auto-update v2 hooked: " + desc);
            } catch (Throwable t) {
                log(Log.WARN, TAG, "auto-update hook failed: " + desc, t);
            }
        }
    }

    /** Drop entries that clearly refer to the Play store itself. */
    private static void removePlayEntries(List<?> list) {
        try {
            Iterator<?> it = list.iterator();
            while (it.hasNext()) {
                Object item = it.next();
                if (item == null) continue;
                if (item instanceof String) {
                    if (PLAY_PKG.equals(item)) it.remove();
                    continue;
                }
                // Shallow field check: document objects carry the package
                // name in a String field.
                for (Field f : item.getClass().getDeclaredFields()) {
                    if (f.getType() != String.class) continue;
                    try {
                        f.setAccessible(true);
                        if (PLAY_PKG.equals(f.get(item))) {
                            it.remove();
                            break;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {
            // Unmodifiable list etc.: leave Play's data untouched.
        }
    }

    // ---- cache helpers ----
    private long playVersionCode(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager()
                    .getPackageInfo(PLAY_PKG, 0);
            return info.getLongVersionCode();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static Properties loadCache(File file) {
        Properties p = new Properties();
        if (file.exists()) {
            try (FileInputStream in = new FileInputStream(file)) {
                p.load(in);
            } catch (Throwable ignored) {}
        }
        return p;
    }

    private static void saveCache(File file, Properties p) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            p.store(out, "play-enhance-lite scan cache");
        } catch (Throwable ignored) {}
    }

    private static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        if (s != null && !s.isEmpty()) {
            for (String part : s.split("\n")) {
                if (!part.isEmpty()) out.add(part);
            }
        }
        return out;
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(s);
        }
        return sb.toString();
    }

    private static List<String> intersect(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>();
        if (a != null && b != null) {
            for (String s : a) if (b.contains(s)) out.add(s);
        }
        return out;
    }

    /** Fallback config written by the settings UI via root when the
     *  LSPosed service binder is stale. */
    private void readConfigFallback() {
        try {
            java.io.File file = new java.io.File(
                    "/data/local/tmp/play_update_enhance_config.txt");
            if (!file.exists()) return;
            java.util.Properties props = new java.util.Properties();
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                props.load(in);
            }
            cfgBlockUpdateCheck = Boolean.parseBoolean(props.getProperty(
                    "blockUpdateCheck", String.valueOf(cfgBlockUpdateCheck)));
            cfgBlockSelfUpdate = Boolean.parseBoolean(props.getProperty(
                    "blockSelfUpdate", String.valueOf(cfgBlockSelfUpdate)));
            String list = props.getProperty("blocked", "");
            if (!list.isEmpty()) {
                cfgBlocked = new HashSet<>(java.util.Arrays.asList(list.split(",")));
            }
        } catch (Throwable ignored) {}
    }
}
