package io.github.jiuqian3.playupdateenhance;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * Play更新增强 2.2 — four pages (主页/列表/功能/设置), KernelSU-style
 * green status card, permission center, operation log.
 * Plain Android Views; app list file-cached, icons memory+disk cached.
 */
public class MainActivity extends Activity {

    private static final int BLUE = 0xFF1A73E8;
    private static final int TEAL = 0xFF009688;
    private static final int GREEN = 0xFF188038;
    private static final int GREEN_CARD = 0xFFDFFAE4;
    private static final int GREEN_CHECK = 0xFF36D167;
    private static final int RED = 0xFFD93025;
    private static final int RED_CARD = 0xFFFCE8E6;
    private static final int AMBER = 0xFFB06000;
    private static final int AMBER_CARD = 0xFFFEF7E0;
    private static final int TEXT = 0xFF202124;
    private static final int SUBTEXT = 0xFF5F6368;
    private static final int CARD = 0xFFFFFFFF;
    private static final int BG = 0xFFF6F7F9;
    private static final int DIVIDER = 0xFFE8EAED;
    private static final String PLAY_PKG = "com.android.vending";
    private static final int REQ_RESTORE = 42;
    private static final int REQ_EXPORT = 43;
    private static final int REQ_EXPORT_LOG = 44;

    private static final String[] FILTER_NAMES =
            {"默认", "全部软件", "系统软件", "用户软件", "所有未屏蔽", "所有已屏蔽"};
    private static final String[] SOURCE_NAMES = {"全部来源", "商店", "本地"};
    private static final String[] PAGE_NAMES = {"主页", "列表", "功能", "设置"};
    private static final String[] PAGE_ICONS = {"⌂", "☰", "✦", "⚙"};

    private SharedPreferences local;
    private volatile XposedService service;
    private volatile boolean everBound = false;
    private volatile boolean lspEnabledByRoot = false;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(4);
    private final LruCache<String, Bitmap> iconCache = new LruCache<>(192);

    private final List<AppItem> allApps = new ArrayList<>();
    private final Set<String> blocked = new HashSet<>();
    private String query = "";
    private int filter = 0;
    private int sourceFilter = 0;
    private int sortMode = 0; // 0 default risk, 1 name, 2 package
    private int page = 0;
    private int workMode = PlayManager.MODE_NORMAL;
    private boolean rootGranted = false;

    private LinearLayout[] pages;
    private LinearLayout overlay;
    private TextView[] navViews;
    private View bottomNav;
    private TextView filterSelector;
    private TextView sourceSelector;
    private AppAdapter adapter;
    private TextView countView;
    private TextView statusTitle;
    private TextView statusSub;
    private StatusCardView statusCard;
    private TextView googleVersionsView;
    private Runnable pendingPush;

    private static final class AppItem {
        String pkg;
        String label;
        String versionName = "";
        String installer = "";
        boolean system;
        boolean fromPlay() { return PLAY_PKG.equals(installer); }
        boolean sideloaded() { return !system && !fromPlay(); }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        local = getSharedPreferences("settings", MODE_PRIVATE);
        blocked.addAll(local.getStringSet(Config.KEY_BLOCKED, Collections.emptySet()));
        workMode = local.getInt("work_mode", PlayManager.MODE_NORMAL);
        rootGranted = local.getBoolean("root_granted", false);
        setContentView(buildUi());
        registerServiceListener();
        loadAppsCachedThenRefresh();
        main.postDelayed(this::maybeFirstRunPermissionCheck, 600);
    }

    private void registerServiceListener() {
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService s) {
                service = s;
                everBound = true;
                pushAllToRemote();
                main.post(() -> refreshHome());
            }
            @Override public void onServiceDied(XposedService s) {
                if (service == s) service = null;
                main.post(() -> refreshHome());
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The service binder can drop while backgrounded; re-registering
        // rebinds and re-pushes the full config so toggles made while
        // disconnected still reach the Play process.
        if (service == null) {
            registerServiceListener();
            checkLspViaRoot();
        }
        refreshHome();
    }

    /**
     * The libxposed service binder is only delivered when this app's
     * process starts while the module is enabled; enabling the module
     * while the app sits in the background never delivers it. Fall back
     * to checking the LSPosed config via root so the status is truthful.
     */
    private void checkLspViaRoot() {
        if (workMode != PlayManager.MODE_ROOT || service != null) return;
        PlayManager.runRoot(
                "/data/data/com.termux/files/usr/bin/sqlite3"
                        + " /data/adb/lspd/config/modules_config.db"
                        + " \"select count(*) from modules_state"
                        + " where module_pkg_name='io.github.jiuqian3.playupdateenhance'"
                        + " and enabled=1;\""
                        + " 2>/dev/null || echo 0",
                (ok, message) -> main.post(() -> {
                    boolean enabled = ok && message.trim().startsWith("1");
                    if (enabled != lspEnabledByRoot) {
                        lspEnabledByRoot = enabled;
                        refreshHome();
                    }
                    if (enabled) pushConfigFallbackFile();
                }));
    }


    private void restartApp() {
        Intent intent = getPackageManager()
                .getLaunchIntentForPackage(getPackageName());
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            android.app.PendingIntent pending = android.app.PendingIntent
                    .getActivity(this, 0, intent,
                            android.app.PendingIntent.FLAG_CANCEL_CURRENT
                                    | android.app.PendingIntent.FLAG_IMMUTABLE);
            android.app.AlarmManager alarm = (android.app.AlarmManager)
                    getSystemService(ALARM_SERVICE);
            if (alarm != null) {
                alarm.set(android.app.AlarmManager.RTC,
                        System.currentTimeMillis() + 400, pending);
            }
        }
        finish();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    private void openAppDetailsSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            toast("无法跳转应用权限管理");
        }
    }


    /**
     * Config fallback channel: when the LSPosed service binder is stale,
     * write the config to a world-readable file via root; the hook in
     * the Play process reads it when remote preferences are empty.
     */
    private void pushConfigFallbackFile() {
        if (workMode != PlayManager.MODE_ROOT) return;
        io.execute(() -> {
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("blockUpdateCheck=").append(local.getBoolean(
                        Config.KEY_BLOCK_UPDATE_CHECK,
                        Config.DEFAULT_BLOCK_UPDATE_CHECK)).append('\n');
                sb.append("blockSelfUpdate=").append(local.getBoolean(
                        Config.KEY_BLOCK_SELF_UPDATE,
                        Config.DEFAULT_BLOCK_SELF_UPDATE)).append('\n');
                sb.append("blocked=");
                boolean first = true;
                for (String pkg : blocked) {
                    if (!first) sb.append(',');
                    sb.append(pkg);
                    first = false;
                }
                sb.append('\n');
                File tmp = new File(getFilesDir(), "config_fallback.txt");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                }
                PlayManager.runRoot(
                        "cp " + tmp.getAbsolutePath()
                                + " /data/local/tmp/play_update_enhance_config.txt"
                                + " && chmod 644"
                                + " /data/local/tmp/play_update_enhance_config.txt",
                        null);
            } catch (Throwable ignored) {}
        });
    }

    // ------------------------------------------------------------------ UI
    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        pages = new LinearLayout[4];
        pages[0] = buildHomePage();
        pages[1] = buildListPage();
        pages[2] = buildFeaturesPage();
        pages[3] = buildSettingsPage();
        for (int i = 0; i < 4; i++) {
            pages[i].setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            container.addView(pages[i], matchParent());
        }
        root.addView(container, matchParent());
        bottomNav = buildBottomNav();
        root.addView(bottomNav, bottomNavParams());
        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setBackgroundColor(BG);
        overlay.setElevation(dp(16));
        overlay.setVisibility(View.GONE);
        root.addView(overlay, matchParent());
        return root;
    }

    private LinearLayout.LayoutParams matchParent() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private FrameLayout.LayoutParams bottomNavParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = dp(16);
        return lp;
    }

    private View buildBottomNav() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackground(rounded(CARD, 32));
        nav.setPadding(dp(6), dp(6), dp(6), dp(6));
        nav.setElevation(dp(6));
        navViews = new TextView[4];
        for (int i = 0; i < 4; i++) {
            final int index = i;
            TextView item = text(PAGE_ICONS[i] + " " + PAGE_NAMES[i], 14, SUBTEXT, true);
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(16), dp(10), dp(16), dp(10));
            item.setOnClickListener(v -> showPage(index));
            navViews[i] = item;
            nav.addView(item);
        }
        styleNav();
        return nav;
    }

    private void styleNav() {
        for (int i = 0; i < 4; i++) {
            boolean selected = i == page;
            navViews[i].setTextColor(selected ? Color.WHITE : SUBTEXT);
            navViews[i].setBackground(selected ? rounded(BLUE, 26) : null);
        }
    }

    private void showPage(int index) {
        if (index == page) return;
        int direction = index > page ? 1 : -1;
        page = index;
        for (int i = 0; i < 4; i++) {
            pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
        View target = pages[index];
        target.setAlpha(0f);
        target.setTranslationX(dp(36) * direction);
        target.animate().alpha(1f).translationX(0f).setDuration(240)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
        styleNav();
        if (index == 0) refreshHome();
    }

    /** Green status card with the big cropped check, KernelSU style. */
    private final class StatusCardView extends FrameLayout {
        private boolean ok = true;
        StatusCardView() {
            super(MainActivity.this);
            setBackground(rounded(GREEN_CARD, 20));
            setClipToOutline(true);
        }
        void setOk(boolean value) {
            ok = value;
            setBackground(rounded(ok ? GREEN_CARD : RED_CARD, 20));
            invalidate();
        }
        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            int w = getWidth(), h = getHeight();
            float r = h * 0.58f;
            float cx = w - r * 0.42f, cy = h - r * 0.30f;
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(11));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(ok ? GREEN_CHECK : RED);
            paint.setAlpha(205);
            canvas.drawCircle(cx, cy, r, paint);
            Path check = new Path();
            check.moveTo(cx - r * 0.42f, cy - r * 0.02f);
            check.lineTo(cx - r * 0.10f, cy + r * 0.34f);
            check.lineTo(cx + r * 0.48f, cy - r * 0.38f);
            canvas.drawPath(check, paint);
        }
    }

    // ---------------------------------------------------------------- home
    private TextView infoView;
    private TextView workView;

    private LinearLayout sectionCard(String title, TextView content) {
        LinearLayout card = card();
        LinearLayout texts = paddedTexts();
        texts.addView(text(title, 17, TEXT, true));
        content.setPadding(0, dp(8), 0, 0);
        content.setLineSpacing(dp(4), 1f);
        texts.addView(content);
        card.addView(texts);
        return card;
    }

    private LinearLayout buildHomePage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = pageBody();
        scroll.addView(body);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text("Play更新增强", 30, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView restart = text("⟳", 24, SUBTEXT, false);
        restart.setPadding(dp(12), dp(4), dp(4), dp(4));
        restart.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("重启应用")
                .setMessage("将重启本软件，并刷新主页的检测状态。确定吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("重启", (d, w) -> restartApp())
                .show());
        titleRow.addView(restart);
        body.addView(titleRow);
        TextView sub = text("屏蔽指定应用的 Play 更新，防止商店版覆盖本地安装版",
                14, SUBTEXT, false);
        sub.setPadding(0, dp(6), 0, dp(18));
        body.addView(sub);

        statusCard = new StatusCardView();
        LinearLayout statusTexts = new LinearLayout(this);
        statusTexts.setOrientation(LinearLayout.VERTICAL);
        statusTexts.setPadding(dp(20), dp(20), dp(20), dp(20));
        statusTitle = text("正在连接 LSPosed…", 24, TEXT, true);
        statusSub = text("", 14, SUBTEXT, false);
        statusSub.setPadding(0, dp(8), 0, 0);
        statusTexts.addView(statusTitle);
        statusTexts.addView(statusSub);
        statusCard.addView(statusTexts);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(14);
        body.addView(statusCard, cardLp);

        // 第一板块：模块与设备
        infoView = text("读取中…", 14, SUBTEXT, false);
        body.addView(sectionCard("设备信息", infoView));

        // 第二板块：工作状态
        workView = text("读取中…", 14, SUBTEXT, false);
        LinearLayout workCard = sectionCard("工作状态", workView);
        workCard.setOnClickListener(v -> {
            filter = 5;
            updateSelectors();
            refreshList();
            showPage(1);
        });
        body.addView(workCard);

        // 第三板块：Google Play
        googleVersionsView = text("读取中…", 14, SUBTEXT, false);
        body.addView(sectionCard("Google Play", googleVersionsView));

        // 第四板块：操作指引
        TextView how = text("1. 到「列表」找到应用（本地安装的优先排在前面）\n"
                + "2. 点开它，打开「停用 Play 更新」开关\n"
                + "3. 重启一次 Play 商店，之后商店就不会再更新它\n\n"
                + "想手动更新时，先在详情里恢复，再重启商店即可。",
                14, SUBTEXT, false);
        body.addView(sectionCard("操作指引", how));

        return wrapScroll(scroll);
    }

    private void refreshHome() {
        if (statusTitle == null) return;
        if (service != null) {
            statusCard.setOk(true);
            statusTitle.setText("工作中");
            statusSub.setText("工作方式：" + service.getFrameworkName()
                    + service.getFrameworkVersion());
        } else if (everBound || lspEnabledByRoot) {
            statusCard.setOk(true);
            statusTitle.setText("工作中");
            statusSub.setText("工作方式：LSPosed（已启用，重启应用恢复连接）");
        } else {
            statusCard.setOk(false);
            statusTitle.setText("未激活");
            statusSub.setText("请在 LSPosed 里启用本模块并勾选 Play 商店");
        }
        infoView.setText("模块版本：2.4.0"
                + "\n设备型号：" + Build.MANUFACTURER + " " + Build.MODEL
                + "\nAndroid 版本：" + Build.VERSION.RELEASE
                + "（SDK " + Build.VERSION.SDK_INT + "）");
        workView.setText("工作方式：" + workModeName()
                + "\n已停止更新：" + blocked.size() + " 个应用"
                + (allApps.size() <= 2
                        ? "\n⚠ 应用列表异常（只读到 " + allApps.size()
                                + " 个），可能被隐藏应用工具拦截，"
                                + "请到设置→权限中心查看"
                        : ""));
        googleVersionsView.setText(
                "Google Play 商店：" + versionOf(PLAY_PKG)
                + "\nGoogle Play 服务：" + versionOf("com.google.android.gms")
                + "\nGoogle 服务框架：" + versionOf("com.google.android.gsf"));
    }

    private String versionOf(String pkg) {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(pkg, 0);
            return info.versionName != null ? info.versionName : "未知";
        } catch (Throwable t) {
            return "未安装/不可见";
        }
    }

    private String workModeName() {
        if (workMode == PlayManager.MODE_ROOT) return "Root";
        if (workMode == PlayManager.MODE_SHIZUKU) return "Shizuku";
        return "普通";
    }

    // ---------------------------------------------------------------- list
    private LinearLayout buildListPage() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(24), dp(20), 0);
        layout.addView(text("列表", 30, TEXT, true));
        countView = text("点开应用即可开关它的 Play 更新", 14, SUBTEXT, false);
        countView.setPadding(0, dp(6), 0, dp(14));
        layout.addView(countView);

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText search = new EditText(this);
        search.setHint("搜索应用名或包名，如 deep / com.deepseek");
        search.setSingleLine(true);
        search.setTextSize(15);
        search.setBackground(rounded(0xFFF1F3F4, 26));
        search.setPadding(dp(18), dp(12), dp(18), dp(12));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                refreshList();
            }
        });
        searchRow.addView(search, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView sort = text("⇅", 22, SUBTEXT, false);
        sort.setPadding(dp(14), dp(6), dp(4), dp(6));
        sort.setOnClickListener(v -> showSortMenu());
        searchRow.addView(sort);
        layout.addView(searchRow);

        LinearLayout selectorRow = new LinearLayout(this);
        selectorRow.setOrientation(LinearLayout.HORIZONTAL);
        selectorRow.setPadding(0, dp(14), 0, dp(6));
        filterSelector = selectorButton();
        filterSelector.setOnClickListener(v -> showSelector(true));
        sourceSelector = selectorButton();
        sourceSelector.setOnClickListener(v -> showSelector(false));
        LinearLayout.LayoutParams selLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        selLp.rightMargin = dp(10);
        selectorRow.addView(filterSelector, selLp);
        selectorRow.addView(sourceSelector, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        layout.addView(selectorRow);
        updateSelectors();

        adapter = new AppAdapter();
        ListView list = new ListView(this);
        list.setAdapter(adapter);
        list.setDivider(null);
        list.setDividerHeight(dp(10));
        list.setPadding(0, dp(4), 0, dp(110));
        list.setClipToPadding(false);
        layout.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return layout;
    }

    private TextView selectorButton() {
        TextView button = text("", 15, TEXT, false);
        button.setGravity(Gravity.CENTER);
        button.setBackground(rounded(CARD, 22));
        button.setPadding(dp(14), dp(13), dp(14), dp(13));
        button.setElevation(dp(1));
        return button;
    }

    private void updateSelectors() {
        if (filterSelector != null) {
            filterSelector.setText(FILTER_NAMES[filter] + "  ▾");
        }
        if (sourceSelector != null) {
            sourceSelector.setText("来源：" + SOURCE_NAMES[sourceFilter] + "  ▾");
        }
    }

    private void showSelector(final boolean isFilter) {
        String[] names = isFilter ? FILTER_NAMES : SOURCE_NAMES;
        int current = isFilter ? filter : sourceFilter;
        new AlertDialog.Builder(this)
                .setTitle(isFilter ? "选择类别" : "来源筛选")
                .setSingleChoiceItems(names, current, (d, which) -> {
                    if (isFilter) filter = which;
                    else sourceFilter = which;
                    updateSelectors();
                    refreshList();
                    d.dismiss();
                })
                .show();
    }

    private void showSortMenu() {
        String[] options = {"默认（风险优先）", "按应用名", "按包名"};
        new AlertDialog.Builder(this)
                .setTitle("排序")
                .setSingleChoiceItems(options, sortMode, (d, which) -> {
                    sortMode = which;
                    refreshList();
                    d.dismiss();
                })
                .show();
    }

    private List<AppItem> visibleApps() {
        List<AppItem> out = new ArrayList<>();
        String[] tokens = query.isEmpty() ? new String[0] : query.split("\\s+");
        for (AppItem item : allApps) {
            switch (filter) {
                case 0: if (item.system) continue; break; // 默认 hides system
                case 1: break; // 全部软件
                case 2: if (!item.system) continue; break; // 系统软件
                case 3: if (item.system) continue; break; // 用户软件
                case 4: if (blocked.contains(item.pkg)) continue; break; // 所有未屏蔽
                case 5: if (!blocked.contains(item.pkg)) continue; break; // 所有已屏蔽
                default: break;
            }
            if (sourceFilter == 1 && !item.fromPlay()) continue;
            if (sourceFilter == 2 && !item.sideloaded()) continue;
            boolean match = true;
            String label = item.label.toLowerCase(Locale.ROOT);
            String pkg = item.pkg.toLowerCase(Locale.ROOT);
            for (String token : tokens) {
                if (!label.contains(token) && !pkg.contains(token)) {
                    match = false;
                    break;
                }
            }
            if (match) out.add(item);
        }
        Collections.sort(out, (a, b) -> {
            if (sortMode == 2) return a.pkg.compareToIgnoreCase(b.pkg);
            if (sortMode == 0 && filter == 0) {
                int ra = rank(a), rb = rank(b);
                if (ra != rb) return ra - rb;
            }
            return a.label.compareToIgnoreCase(b.label);
        });
        return out;
    }

    private int rank(AppItem item) {
        if (blocked.contains(item.pkg)) return 0;
        if (item.sideloaded()) return 1;
        if (!item.system) return 2;
        return 3;
    }

    private void refreshList() {
        if (adapter == null) return;
        List<AppItem> visible = visibleApps();
        adapter.setItems(visible);
        countView.setText(visible.size() + " 个应用 · 点开即可开关它的 Play 更新");
    }

    private final class AppAdapter extends BaseAdapter {
        private List<AppItem> items = Collections.emptyList();
        void setItems(List<AppItem> newItems) {
            items = newItems;
            notifyDataSetChanged();
        }
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final AppItem item = items.get(position);
            LinearLayout row;
            ImageView icon;
            TextView label;
            TextView pkg;
            TextView badge;
            TextView source;
            if (convertView == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(rounded(CARD, 20));
                row.setPadding(dp(16), dp(14), dp(16), dp(14));
                icon = new ImageView(MainActivity.this);
                row.addView(icon, new LinearLayout.LayoutParams(dp(46), dp(46)));
                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(14), 0, dp(10), 0);
                label = text("", 16, TEXT, false);
                label.setSingleLine(true);
                pkg = text("", 12, SUBTEXT, false);
                pkg.setSingleLine(true);
                source = text("", 11, SUBTEXT, false);
                texts.addView(label);
                texts.addView(pkg);
                texts.addView(source);
                row.addView(texts, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                badge = text("", 12, SUBTEXT, true);
                badge.setGravity(Gravity.CENTER);
                badge.setPadding(dp(10), dp(5), dp(10), dp(5));
                row.addView(badge);
                row.setTag(new Object[]{icon, label, pkg, badge, source});
            } else {
                row = (LinearLayout) convertView;
                Object[] holder = (Object[]) row.getTag();
                icon = (ImageView) holder[0];
                label = (TextView) holder[1];
                pkg = (TextView) holder[2];
                badge = (TextView) holder[3];
                source = (TextView) holder[4];
            }
            label.setText(item.label);
            pkg.setText(item.pkg);
            source.setText(item.system ? "系统预装"
                    : item.fromPlay() ? "商店安装" : "本地安装");
            source.setTextColor(item.sideloaded() ? AMBER : SUBTEXT);
            boolean isBlocked = blocked.contains(item.pkg);
            badge.setText(isBlocked ? "已停用更新" : "正常更新");
            badge.setTextColor(isBlocked ? GREEN : SUBTEXT);
            badge.setBackground(rounded(isBlocked ? 0xFFE6F4EA : 0xFFF1F3F4, 14));
            row.setOnClickListener(v -> openDetail(item));
            loadIcon(item.pkg, icon);
            return row;
        }
    }

    // -------------------------------------------------------------- detail
    private void openDetail(final AppItem item) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = pageBody();
        scroll.addView(body);
        body.addView(backButton());

        LinearLayout head = card();
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        headRow.setPadding(dp(16), dp(16), dp(16), dp(16));
        ImageView icon = new ImageView(this);
        headRow.addView(icon, new LinearLayout.LayoutParams(dp(56), dp(56)));
        loadIcon(item.pkg, icon);
        LinearLayout headTexts = new LinearLayout(this);
        headTexts.setOrientation(LinearLayout.VERTICAL);
        headTexts.setPadding(dp(14), 0, 0, 0);
        headTexts.addView(text(item.label, 20, TEXT, true));
        TextView pkgView = text(item.pkg, 13, SUBTEXT, false);
        pkgView.setPadding(0, dp(4), 0, 0);
        headTexts.addView(pkgView);
        headRow.addView(headTexts);
        head.addView(headRow);
        body.addView(head);

        LinearLayout toggleCard = card();
        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        toggleRow.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout toggleTexts = new LinearLayout(this);
        toggleTexts.setOrientation(LinearLayout.VERTICAL);
        toggleTexts.addView(text("停用 Play 更新", 17, TEXT, true));
        final TextView stateView = text("", 13, SUBTEXT, false);
        stateView.setPadding(0, dp(4), dp(12), 0);
        toggleTexts.addView(stateView);
        toggleRow.addView(toggleTexts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(blocked.contains(item.pkg));
        updateDetailState(stateView, sw.isChecked());
        sw.setOnCheckedChangeListener((button, checked) -> {
            setBlocked(item, checked, true);
            updateDetailState(stateView, checked);
        });
        toggleRow.addView(sw);
        toggleCard.addView(toggleRow);
        body.addView(toggleCard);

        LinearLayout info = card();
        info.addView(infoRow("当前版本",
                item.versionName.isEmpty() ? "未知" : item.versionName));
        info.addView(divider());
        info.addView(infoRow("安装来源", installerLabel(item)));
        info.addView(divider());
        info.addView(infoRow("类型", item.system ? "系统应用" : "用户应用"));
        body.addView(info);

        TextView note = text("停用后，Play 商店会以为这个应用已是最新版本，"
                + "不再提示更新，也不会自动更新覆盖本地版本。",
                13, SUBTEXT, false);
        note.setPadding(dp(4), dp(4), dp(4), dp(16));
        body.addView(note);

        body.addView(primaryButton("停止并重启商店（立即生效）",
                v -> runPlayAction(0)));
        if (blocked.contains(item.pkg)) {
            TextView temp = text("临时放行：恢复更新并重启商店，更新完记得回来重新停用",
                    14, BLUE, false);
            temp.setGravity(Gravity.CENTER);
            temp.setPadding(0, dp(16), 0, 0);
            temp.setOnClickListener(v -> {
                setBlocked(item, false, true);
                log("临时放行 " + item.label + "（" + item.pkg + "）");
                runPlayAction(0);
                closeOverlay();
            });
            body.addView(temp);
        }
        showOverlay(scroll);
    }

    private void updateDetailState(TextView view, boolean isBlocked) {
        view.setText(isBlocked
                ? "已停用更新：商店不会再更新它"
                : "正常更新：商店可提示并自动更新它");
        view.setTextColor(isBlocked ? GREEN : SUBTEXT);
    }

    private String installerLabel(AppItem item) {
        if (item.system) return "系统预装";
        if (item.fromPlay()) return "Google Play 商店";
        if (item.installer.isEmpty()) return "本地安装（未知来源）";
        return "本地安装（" + item.installer + "）";
    }

    private void setBlocked(AppItem item, boolean value, boolean record) {
        boolean before = blocked.contains(item.pkg);
        if (value) blocked.add(item.pkg);
        else blocked.remove(item.pkg);
        saveBlocked();
        if (record && before != value) {
            local.edit()
                    .putString("last_pkg", item.pkg)
                    .putBoolean("last_before", before)
                    .putString("last_label", item.label)
                    .apply();
            log((value ? "停用更新 " : "恢复更新 ")
                    + item.label + "（" + item.pkg + "）");
        }
        refreshList();
        refreshHome();
    }

    // ------------------------------------------------------------ features
    /** 二次确认与说明菜单：先讲清功能与后果，确认后才执行。 */
    private void confirmExplain(String title, String explain, Runnable action) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(explain)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> action.run())
                .show();
    }

    private LinearLayout buildFeaturesPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = pageBody();
        scroll.addView(body);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text("功能", 30, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView logButton = text("日志", 15, BLUE, true);
        logButton.setBackground(rounded(0xFFE8F0FE, 20));
        logButton.setPadding(dp(16), dp(8), dp(16), dp(8));
        logButton.setOnClickListener(v -> confirmExplain("操作日志",
                "查看本软件记录的每次修改：时间与做了什么。打开日志页吗？",
                this::openLogPage));
        titleRow.addView(logButton);
        body.addView(titleRow);
        TextView sub = text("针对 Play 商店的增强与名单管理", 14, SUBTEXT, false);
        sub.setPadding(0, dp(6), 0, dp(18));
        body.addView(sub);

        LinearLayout switches = card();
        switches.addView(switchRow("阻止应用更新检查",
                "已停用更新的应用，在商店里显示为最新版本",
                Config.KEY_BLOCK_UPDATE_CHECK, Config.DEFAULT_BLOCK_UPDATE_CHECK));
        switches.addView(divider());
        switches.addView(switchRow("屏蔽商店自身更新",
                "阻断 Play 商店后台静默下载与覆盖升级",
                Config.KEY_BLOCK_SELF_UPDATE, Config.DEFAULT_BLOCK_SELF_UPDATE));
        body.addView(switches);

        LinearLayout batch = card();
        batch.addView(actionRow("一键停用本地安装应用",
                "不是从 Play 安装的，最可能被商店版覆盖",
                v -> confirmBlockSideloaded()));
        batch.addView(divider());
        batch.addView(actionRow("恢复全部",
                "清空已停用名单，全部恢复正常更新",
                v -> confirmRestoreAll()));
        batch.addView(divider());
        batch.addView(actionRow("撤销上一步",
                "撤销最近一次停用/恢复操作",
                v -> confirmExplain("撤销上一步",
                        "将撤销最近一次停用/恢复操作，让那个应用回到"
                                + "操作前的状态。确定吗？",
                        this::undoLast)));
        body.addView(batch);

        LinearLayout actions = card();
        actions.addView(actionRow("停止并重启商店", "更改设置后重启商店即可生效",
                v -> confirmExplain("停止并重启商店",
                        "将强制停止 Google Play 商店并重新打开，"
                                + "让刚改的屏蔽设置立即生效。"
                                + "商店当前页面会被关闭。确定吗？",
                        () -> runPlayAction(0))));
        actions.addView(divider());
        actions.addView(actionRow("清除商店缓存", "仅清缓存，不影响登录",
                v -> confirmExplain("清除商店缓存",
                        "只清除 Google Play 商店的缓存文件，"
                                + "不影响账号登录和已安装应用。"
                                + "商店下次打开会重新加载。确定吗？",
                        () -> runPlayAction(1))));
        actions.addView(divider());
        actions.addView(actionRow("清除商店数据", "会退出商店登录，慎用",
                v -> confirmClearData()));
        body.addView(actions);

        return wrapScroll(scroll);
    }

    private void confirmBlockSideloaded() {
        List<AppItem> targets = new ArrayList<>();
        for (AppItem item : allApps) {
            if (item.sideloaded() && !blocked.contains(item.pkg)) targets.add(item);
        }
        if (targets.isEmpty()) {
            toast("没有需要停用的本地安装应用");
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("将停用以下 ").append(targets.size())
                .append(" 个应用的 Play 更新。停用后商店会以为它们已是最新版本，"
                + "不再提示或自动更新，保护本地安装版不被商店版覆盖：\n\n");
        for (int i = 0; i < Math.min(targets.size(), 12); i++) {
            sb.append("· ").append(targets.get(i).label).append('\n');
        }
        if (targets.size() > 12) sb.append("…等\n");
        new AlertDialog.Builder(this)
                .setTitle("一键停用更新")
                .setMessage(sb.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("停用", (d, w) -> {
                    for (AppItem item : targets) blocked.add(item.pkg);
                    saveBlocked();
                    log("一键停用本地安装应用 " + targets.size() + " 个");
                    refreshList();
                    refreshHome();
                    toast("已停用 " + targets.size() + " 个应用的更新，重启商店后生效");
                })
                .show();
    }

    private void confirmRestoreAll() {
        if (blocked.isEmpty()) {
            toast("名单已经是空的");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("恢复全部")
                .setMessage("将清空已停用名单（" + blocked.size()
                        + " 个应用），全部恢复正常更新。"
                        + "之后商店可能再次提示或自动更新它们，"
                        + "本地安装版有被商店版覆盖的风险。确定吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> {
                    blocked.clear();
                    saveBlocked();
                    log("恢复全部：清空已停用名单");
                    refreshList();
                    refreshHome();
                    toast("已清空名单，重启商店后生效");
                })
                .show();
    }

    private void undoLast() {
        String pkg = local.getString("last_pkg", "");
        if (pkg.isEmpty()) {
            toast("没有可撤销的操作");
            return;
        }
        boolean before = local.getBoolean("last_before", false);
        String label = local.getString("last_label", pkg);
        if (before) blocked.add(pkg);
        else blocked.remove(pkg);
        saveBlocked();
        local.edit().remove("last_pkg").apply();
        log("撤销上一步：" + label + " 回到" + (before ? "已停用" : "正常更新"));
        refreshList();
        refreshHome();
        toast("已撤销：" + label);
    }

    private String buildBackupJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"app\": \"Play更新增强\",\n  \"version\": \"2.4.0\",\n");
        sb.append("  \"time\": \"").append(new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date()))
                .append("\",\n");
        sb.append("  \"blockUpdateCheck\": ").append(local.getBoolean(
                Config.KEY_BLOCK_UPDATE_CHECK, Config.DEFAULT_BLOCK_UPDATE_CHECK))
                .append(",\n");
        sb.append("  \"blockSelfUpdate\": ").append(local.getBoolean(
                Config.KEY_BLOCK_SELF_UPDATE, Config.DEFAULT_BLOCK_SELF_UPDATE))
                .append(",\n  \"blocked\": [");
        boolean first = true;
        for (String pkg : blocked) {
            if (!first) sb.append(", ");
            sb.append('"').append(pkg).append('"');
            first = false;
        }
        sb.append("]\n}\n");
        return sb.toString();
    }

    /** Export via the system save dialog: choosing the location is
     *  the confirmation; nothing is written before that. */
    private void backupList() {
        String name = "名单备份-" + new SimpleDateFormat(
                "yyyyMMdd-HHmm", Locale.CHINA).format(new Date()) + ".json";
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.setType("application/json");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(intent, REQ_EXPORT);
        } catch (Throwable t) {
            toast("无法打开保存位置选择器");
        }
    }

    private void pickRestoreFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(intent, REQ_RESTORE);
        } catch (Throwable t) {
            toast("无法打开文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        if (requestCode == REQ_EXPORT) {
            io.execute(() -> {
                boolean ok = false;
                try (java.io.OutputStream out =
                        getContentResolver().openOutputStream(uri)) {
                    if (out != null) {
                        out.write(buildBackupJson()
                                .getBytes(StandardCharsets.UTF_8));
                        ok = true;
                    }
                } catch (Throwable ignored) {}
                final boolean done = ok;
                main.post(() -> {
                    if (done) {
                        log("导出名单备份");
                        toast("名单备份已导出");
                    } else {
                        toast("导出失败，请换个位置重试");
                    }
                });
            });
            return;
        }
        if (requestCode == REQ_EXPORT_LOG) {
            io.execute(() -> {
                boolean ok = false;
                try (java.io.OutputStream out =
                        getContentResolver().openOutputStream(uri)) {
                    if (out != null) {
                        out.write(OpsLog.asText(this)
                                .getBytes(StandardCharsets.UTF_8));
                        ok = true;
                    }
                } catch (Throwable ignored) {}
                final boolean done = ok;
                main.post(() -> toast(done ? "日志已保存" : "保存失败，请换个位置重试"));
            });
            return;
        }
        if (requestCode != REQ_RESTORE) return;
        io.execute(() -> {
            String content = "";
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in != null) {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(in, StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line);
                    content = sb.toString();
                }
            } catch (Throwable ignored) {}
            final Set<String> found = new HashSet<>();
            Matcher array = Pattern.compile("\"blocked\"\\s*:\\s*\\[([^\\]]*)\\]")
                    .matcher(content);
            if (array.find()) {
                Matcher str = Pattern.compile("\"([^\"]+)\"").matcher(array.group(1));
                while (str.find()) found.add(str.group(1));
            }
            main.post(() -> {
                if (found.isEmpty()) {
                    toast("备份文件里没有名单");
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("还原名单")
                        .setMessage("备份含 " + found.size()
                                + " 个应用。合并到当前名单，还是覆盖当前名单？")
                        .setNegativeButton("取消", null)
                        .setNeutralButton("覆盖", (d, w) -> applyRestore(found, true))
                        .setPositiveButton("合并", (d, w) -> applyRestore(found, false))
                        .show();
            });
        });
    }

    private void applyRestore(Set<String> found, boolean overwrite) {
        if (overwrite) blocked.clear();
        blocked.addAll(found);
        saveBlocked();
        log("还原名单（" + (overwrite ? "覆盖" : "合并") + "）" + found.size() + " 个");
        refreshList();
        refreshHome();
        toast("已还原 " + found.size() + " 个应用，重启商店后生效");
    }

    private void backupStoreApk() {
        if (workMode != PlayManager.MODE_ROOT) {
            toast("备份商店版本需要 Root 模式，请到设置→权限中心切换");
            return;
        }
        String version = versionOf(PLAY_PKG).replaceAll("[^A-Za-z0-9.\\-]", "_");
        String dest = "/sdcard/Download/PlayUpdateEnhance/PlayStore-"
                + version + ".apk";
        toast("正在备份商店 APK…");
        PlayManager.runRoot(
                "mkdir -p /sdcard/Download/PlayUpdateEnhance"
                        + " && cp $(pm path com.android.vending | head -1 | cut -d: -f2) "
                        + dest + " && ls -lh " + dest,
                (ok, message) -> main.post(() -> {
                    if (ok) {
                        log("备份商店版本 " + version);
                        toast("商店版本已备份：PlayStore-" + version + ".apk");
                    } else {
                        toast("备份失败：" + message);
                    }
                }));
    }

    // ----------------------------------------------------------------- log
    private void openLogPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = pageBody();
        scroll.addView(body);
        body.addView(backButton());
        body.addView(text("操作日志", 26, TEXT, true));
        TextView sub = text("记录每次修改的时间与内容，只保存在应用内部，"
                + "最多保留最近 " + OpsLog.MAX_LINES + " 条，卸载应用即删除",
                13, SUBTEXT, false);
        sub.setPadding(0, dp(6), 0, dp(16));
        body.addView(sub);
        LinearLayout logCard = card();
        LinearLayout logTexts = paddedTexts();
        List<String> lines = OpsLog.readAll(this);
        if (lines.isEmpty()) {
            logTexts.addView(text("暂无记录", 14, SUBTEXT, false));
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = lines.size() - 1; i >= 0; i--) {
                sb.append(lines.get(i)).append('\n');
            }
            TextView logView = text(sb.toString().trim(), 13, TEXT, false);
            logView.setLineSpacing(dp(5), 1f);
            logTexts.addView(logView);
        }
        logCard.addView(logTexts);
        body.addView(logCard);
        LinearLayout logActions = card();
        logActions.addView(actionRow("保存日志",
                "主动保存一份到你选择的位置，不保存则不会产生日志文件",
                v -> confirmExplain("保存日志",
                        "通过系统保存弹窗选择位置，确认后才写入一份日志副本。",
                        this::saveLog)));
        logActions.addView(divider());
        logActions.addView(actionRow("清空日志",
                "删除应用内部保存的全部操作记录",
                v -> confirmExplain("清空日志",
                        "应用内部的操作记录将被全部删除，此操作不可恢复。",
                        () -> {
                            OpsLog.clear(this);
                            toast("日志已清空");
                            openLogPage();
                        })));
        body.addView(logActions);
        showOverlay(scroll);
    }

    /** Save a copy of the log only when the user asks, via the
     *  system save dialog; nothing is written before that. */
    private void saveLog() {
        if (OpsLog.readAll(this).isEmpty()) {
            toast("暂无日志可保存");
            return;
        }
        String name = "操作日志-" + new SimpleDateFormat(
                "yyyyMMdd-HHmm", Locale.CHINA).format(new Date()) + ".txt";
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.setType("text/plain");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(intent, REQ_EXPORT_LOG);
        } catch (Throwable t) {
            toast("无法打开保存位置选择器");
        }
    }

    private void log(String action) {
        io.execute(() -> OpsLog.append(this, action));
    }

    // ------------------------------------------------------------ settings
    private LinearLayout buildSettingsPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = pageBody();
        scroll.addView(body);
        body.addView(text("设置", 30, TEXT, true));
        TextView sub = text("权限、偏好与关于", 14, SUBTEXT, false);
        sub.setPadding(0, dp(6), 0, dp(18));
        body.addView(sub);

        LinearLayout permCard = card();
        permCard.addView(actionRow("权限中心",
                "工作方式（普通 / Shizuku / Root）与各项授权状态",
                v -> openPermissionCenter()));
        body.addView(permCard);

        LinearLayout prefCard = card();
        prefCard.addView(actionRow("刷新应用列表",
                "重新读取已安装应用并更新缓存",
                v -> confirmExplain("刷新应用列表",
                        "将重新读取设备上已安装的应用并更新缓存，"
                                + "新装或卸载的应用会随之增减。确定刷新吗？",
                        () -> {
                            toast("正在刷新…");
                            loadAppsCachedThenRefresh();
                        })));
        prefCard.addView(divider());
        prefCard.addView(actionRow("清除图标缓存",
                "图标显示异常时使用",
                v -> confirmExplain("清除图标缓存",
                        "将删除已缓存的应用图标，列表下次打开时重新加载。"
                                + "不影响名单与任何设置。确定清除吗？",
                        this::clearIconCache)));
        body.addView(prefCard);

        LinearLayout backupCard = card();
        backupCard.addView(actionRow("备份名单",
                "选择保存位置，导出已停用名单",
                v -> backupList()));
        backupCard.addView(divider());
        backupCard.addView(actionRow("还原名单",
                "从备份文件导入（合并或覆盖）",
                v -> confirmExplain("还原名单",
                        "将打开文件选择器，挑选之前导出的名单备份文件；"
                                + "导入前还会再确认合并还是覆盖。继续吗？",
                        this::pickRestoreFile)));
        body.addView(backupCard);

        LinearLayout storeBackupCard = card();
        storeBackupCard.addView(actionRow("备份商店版本",
                "把当前 Play 商店 APK 备份一份（需 Root 模式）",
                v -> confirmExplain("备份商店版本",
                        "将把当前 Google Play 商店的安装包备份一份保存起来。"
                                + "日后商店被静默升级到不想要的版本时，"
                                + "可以装回这一版。需要 Root 模式。确定备份吗？",
                        this::backupStoreApk)));
        body.addView(storeBackupCard);

        LinearLayout aboutCard = card();
        LinearLayout aboutTexts = paddedTexts();
        aboutTexts.addView(text("关于", 17, TEXT, true));
        TextView about = text("Play更新增强 2.4.0\n"
                + "作用域：Google Play 商店（com.android.vending）\n"
                + "原理：让商店以为已停用的应用已是最新版本，"
                + "从而不再提示或自动更新，保护本地安装版不被商店版覆盖。",
                14, SUBTEXT, false);
        about.setPadding(0, dp(8), 0, 0);
        about.setLineSpacing(dp(4), 1f);
        aboutTexts.addView(about);
        aboutCard.addView(aboutTexts);
        body.addView(aboutCard);

        return wrapScroll(scroll);
    }

    private void clearIconCache() {
        io.execute(() -> {
            try {
                File dir = new File(getCacheDir(), "icons");
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) f.delete();
                }
            } catch (Throwable ignored) {}
            iconCache.evictAll();
            main.post(() -> {
                refreshList();
                toast("图标缓存已清除");
            });
        });
    }

    // ---------------------------------------------------- permission center
    // Switch states: OFF / ON / OFF_LOCKED (cannot turn on) /
    // ON_LOCKED (cannot turn off). Default is OFF; tapping an OFF switch
    // attempts authorization once — if no authorization can be invoked
    // it becomes OFF_LOCKED, if authorization fails it stays OFF, if it
    // succeeds (or the permission is already held) it becomes ON.
    // Tapping an ON switch tries to revoke, or jumps to the system
    // settings page for manual revocation; if neither is possible it
    // is shown ON_LOCKED.
    private enum PermState { OFF, ON }

    private void openPermissionCenter() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = pageBody();
        scroll.addView(body);
        body.addView(backButton());
        body.addView(text("权限中心", 26, TEXT, true));
        TextView sub = text("核心屏蔽功能不需要任何额外权限；"
                + "以下授权只用于商店管理、名单备份等增强操作。\n"
                + "开启状态点击尝试关闭或跳转对应权限管理；"
                + "关闭状态点击尝试申请或跳转。",
                13, SUBTEXT, false);
        sub.setPadding(0, dp(6), 0, dp(18));
        body.addView(sub);

        // Work mode
        body.addView(sectionTitle("工作方式"));
        LinearLayout modeCard = card();
        modeCard.addView(permRow("普通",
                "只做更新屏蔽，不执行特权操作",
                workMode == PlayManager.MODE_NORMAL
                        ? PermState.ON : PermState.OFF,
                () -> {
                    setWorkMode(PlayManager.MODE_NORMAL);
                    openPermissionCenter();
                }));
        modeCard.addView(divider());
        modeCard.addView(permRow("Shizuku",
                shizukuInstalled()
                        ? "已检测到 Shizuku（执行通道尚未接通）"
                        : "未安装 Shizuku 本体，无法开启",
                shizukuInstalled()
                        ? (workMode == PlayManager.MODE_SHIZUKU
                                ? PermState.ON : PermState.OFF)
                        : PermState.OFF,
                () -> {
                    if (!shizukuInstalled()) {
                        toast("未安装 Shizuku 本体，无法开启");
                        return;
                    }
                    setWorkMode(PlayManager.MODE_SHIZUKU);
                    openPermissionCenter();
                }));
        modeCard.addView(divider());
        modeCard.addView(permRow("Root",
                rootGranted
                        ? (workMode == PlayManager.MODE_ROOT
                                ? "已授权，正在以 Root 方式运行"
                                : "已获取 Root 权限，点击选择以 Root 方式运行")
                        : "未获取到 Root 权限，点击尝试授权",
                workMode == PlayManager.MODE_ROOT && rootGranted
                        ? PermState.ON : PermState.OFF,
                () -> {
                    if (workMode == PlayManager.MODE_ROOT && rootGranted) {
                        setWorkMode(PlayManager.MODE_NORMAL);
                        openPermissionCenter();
                    } else if (!rootGranted) {
                        requestRoot();
                    } else {
                        confirmRootMode();
                    }
                }));
        body.addView(modeCard);

        // Required
        body.addView(sectionTitle("必备权限"));
        LinearLayout required = card();
        boolean listOk = allApps.size() > 2;
        required.addView(permRow("读取应用列表",
                listOk ? "已获取，点击跳转应用权限管理"
                        : "权限已给，但只读到 " + allApps.size()
                                + " 个应用，可能被 HMA 等隐藏工具拦截，"
                                + "请在 HMA 里对本应用放行后点此刷新",
                PermState.ON,
                () -> {
                    if (!listOk) {
                        toast("正在重新读取应用列表…");
                        loadAppsCachedThenRefresh();
                        main.postDelayed(this::openPermissionCenter, 1200);
                    } else {
                        openAppDetailsSettings();
                    }
                }));
        body.addView(required);

        // Extended
        body.addView(sectionTitle("扩展权限组"));
        LinearLayout extended = card();
        boolean installOk = Build.VERSION.SDK_INT < 26
                || getPackageManager().canRequestPackageInstalls();
        extended.addView(permRow("软件安装权限",
                installOk ? "已允许安装未知来源应用，点击跳转设置手动取消"
                        : "关闭状态，点击跳转设置尝试授权"
                                + "（用于装回备份的商店版本）",
                installOk ? PermState.ON : PermState.OFF,
                this::openInstallPermissionSettings));
        body.addView(extended);

        showOverlay(scroll);
    }

    private TextView sectionTitle(String title) {
        TextView view = text(title, 15, TEAL, true);
        view.setPadding(dp(4), dp(10), 0, dp(10));
        return view;
    }

    private View permRow(String title, String desc, PermState state,
                         Runnable onTap) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(16), dp(16), dp(16));
        row.setOnClickListener(v -> {
            if (onTap != null) onTap.run();
        });
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 16, TEXT, false));
        TextView d = text(desc, 13, SUBTEXT, false);
        d.setPadding(0, dp(4), dp(12), 0);
        texts.addView(d);
        String stateLabel = state == PermState.ON ? "开启" : "关闭";
        int stateColor = state == PermState.ON ? GREEN : SUBTEXT;
        TextView stateView = text(stateLabel, 12, stateColor, true);
        stateView.setPadding(0, dp(6), 0, 0);
        texts.addView(stateView);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(state == PermState.ON);
        sw.setOnCheckedChangeListener((button, checked) -> {
            sw.setChecked(state == PermState.ON);
            if (onTap != null) onTap.run();
        });
        row.addView(sw);
        return row;
    }

    private void setWorkMode(int mode) {
        workMode = mode;
        local.edit().putInt("work_mode", mode).apply();
        log("切换工作方式为" + workModeName());
        refreshHome();
    }

    private void requestRoot() {
        new AlertDialog.Builder(this)
                .setTitle("申请 Root 权限")
                .setMessage("Root 将用于：停止与重启 Play 商店、清除商店缓存与数据、"
                        + "备份商店版本。\n\n"
                        + "核心的更新屏蔽功能不需要 Root。确定申请吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定申请", (d, w) -> {
                    toast("正在申请 Root，请在 KernelSU 弹窗中允许…");
                    PlayManager.testRoot((ok, message) -> main.post(() -> {
                        rootGranted = ok;
                        local.edit().putBoolean("root_granted", ok).apply();
                        log(ok ? "Root 授权成功" : "Root 授权失败/被拒绝");
                        if (ok) {
                            confirmRootMode();
                        } else {
                            toast("未获取到 Root 权限，无法选择 Root 工作方式");
                            openPermissionCenter();
                        }
                    }));
                })
                .show();
    }

    private void confirmRootMode() {
        new AlertDialog.Builder(this)
                .setTitle("以 Root 方式运行")
                .setMessage("已获取 Root 权限。今后将以 Root 方式运行，"
                        + "可停止/重启商店、清除缓存与数据。确定吗？")
                .setNegativeButton("取消", (d, w) -> openPermissionCenter())
                .setPositiveButton("确定", (d, w) -> {
                    setWorkMode(PlayManager.MODE_ROOT);
                    toast("已切换为 Root 工作方式");
                    openPermissionCenter();
                })
                .show();
    }


    private boolean shizukuInstalled() {
        try {
            getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void openInstallPermissionSettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            toast("无法跳转系统设置，此权限无法在此开启/关闭");
        }
    }

    /** First run: forced permission check + authorization prompt. */
    private void maybeFirstRunPermissionCheck() {
        if (local.getBoolean("first_run_perm_checked", false)) return;
        local.edit().putBoolean("first_run_perm_checked", true).apply();
        boolean installOk = Build.VERSION.SDK_INT < 26
                || getPackageManager().canRequestPackageInstalls();
        String report = "首次运行权限检查：\n\n"
                + "· Root 权限：关闭（点击可尝试授权）\n"
                + "· 读取应用列表：开启（安装时授权）\n"
                + "· 软件安装权限：" + (installOk ? "开启" : "关闭") + "\n"
                + "· Shizuku：" + (shizukuInstalled()
                        ? "已安装" : "未安装，关闭") + "\n"
                + "\n"
                + "核心屏蔽功能不需要额外权限；Root 用于重启商店、"
                + "清缓存等增强操作。";
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("权限检查")
                .setMessage(report)
                .setCancelable(false)
                .setPositiveButton("去权限中心授权", (d, w) -> openPermissionCenter())
                .setNegativeButton("稍后再说", null)
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
        log("首次运行权限检查弹窗已显示");
    }

    // -------------------------------------------------------- data loading
    private File cacheFile() {
        return new File(getFilesDir(), "app_cache.tsv");
    }

    private void loadAppsCachedThenRefresh() {
        io.execute(() -> {
            List<AppItem> cached = readCache();
            if (cached.size() > 2) {
                main.post(() -> {
                    allApps.clear();
                    allApps.addAll(cached);
                    refreshList();
                    refreshHome();
                });
            }
            List<AppItem> fresh = queryInstalledApps();
            if (fresh.size() > 2 || cached.isEmpty()) writeCache(fresh);
            final List<AppItem> effective =
                    (fresh.size() <= 2 && cached.size() > 2) ? cached : fresh;
            main.post(() -> {
                allApps.clear();
                allApps.addAll(effective);
                refreshList();
                refreshHome();
                if (effective.size() <= 2
                        && workMode == PlayManager.MODE_ROOT) {
                    loadAppsViaRoot();
                }
            });
        });
    }

    /** When HMA-style hiding leaves the list nearly empty, read the
     *  full package list via root (root shell is not hidden from). */
    private void loadAppsViaRoot() {
        PlayManager.runRoot(
                "echo USER; pm list packages -i -3; echo SYSTEM;"
                        + " pm list packages -i -s",
                (ok, message) -> {
                    if (!ok) return;
                    List<AppItem> items = new ArrayList<>();
                    boolean system = false;
                    PackageManager pm = getPackageManager();
                    for (String line : message.split("\n")) {
                        line = line.trim();
                        if (line.equals("USER")) { system = false; continue; }
                        if (line.equals("SYSTEM")) { system = true; continue; }
                        if (!line.startsWith("package:")) continue;
                        String rest = line.substring("package:".length());
                        String[] parts = rest.split("\\s+installer=");
                        AppItem item = new AppItem();
                        item.pkg = parts[0].trim();
                        item.installer = parts.length > 1
                                && !"null".equals(parts[1].trim())
                                ? parts[1].trim() : "";
                        item.system = system;
                        item.label = item.pkg;
                        try {
                            ApplicationInfo ai = pm.getApplicationInfo(item.pkg, 0);
                            CharSequence label = ai.loadLabel(pm);
                            if (label != null) item.label = label.toString();
                            item.versionName = pm.getPackageInfo(item.pkg, 0)
                                    .versionName;
                            if (item.versionName == null) item.versionName = "";
                        } catch (Throwable ignored) {}
                        items.add(item);
                    }
                    if (items.size() <= 2) return;
                    io.execute(() -> writeCache(items));
                    main.post(() -> {
                        allApps.clear();
                        allApps.addAll(items);
                        refreshList();
                        refreshHome();
                        log("应用列表经 Root 读取 " + items.size() + " 个"
                                + "（普通读取被隐藏工具拦截）");
                    });
                });
    }

    private List<AppItem> queryInstalledApps() {
        List<AppItem> items = new ArrayList<>();
        try {
            PackageManager pm = getPackageManager();
            for (PackageInfo info : pm.getInstalledPackages(0)) {
                AppItem item = new AppItem();
                item.pkg = info.packageName;
                item.versionName = info.versionName != null ? info.versionName : "";
                ApplicationInfo ai = info.applicationInfo;
                item.system = ai != null
                        && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                CharSequence label = ai != null ? ai.loadLabel(pm) : null;
                item.label = label != null ? label.toString() : item.pkg;
                item.installer = installerOf(pm, item.pkg);
                items.add(item);
            }
        } catch (Throwable ignored) {}
        return items;
    }

    private String installerOf(PackageManager pm, String pkg) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                InstallSourceInfo source = pm.getInstallSourceInfo(pkg);
                String installing = source.getInstallingPackageName();
                return installing != null ? installing : "";
            }
            String installer = pm.getInstallerPackageName(pkg);
            return installer != null ? installer : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private List<AppItem> readCache() {
        List<AppItem> items = new ArrayList<>();
        File file = cacheFile();
        if (!file.exists()) return items;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split("\t", -1);
                if (parts.length < 5) continue;
                AppItem item = new AppItem();
                item.pkg = parts[0];
                item.label = parts[1];
                item.system = "1".equals(parts[2]);
                item.installer = parts[3];
                item.versionName = parts[4];
                items.add(item);
            }
        } catch (Throwable ignored) {}
        return items;
    }

    private void writeCache(List<AppItem> items) {
        try (OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(cacheFile()), StandardCharsets.UTF_8)) {
            for (AppItem item : items) {
                writer.write(item.pkg.replace('\t', ' ') + '\t'
                        + item.label.replace('\t', ' ').replace('\n', ' ') + '\t'
                        + (item.system ? "1" : "0") + '\t'
                        + item.installer + '\t'
                        + item.versionName.replace('\t', ' ') + '\n');
            }
        } catch (Throwable ignored) {}
    }

    private void loadIcon(final String pkg, final ImageView view) {
        Bitmap cached = iconCache.get(pkg);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        view.setTag(pkg);
        io.execute(() -> {
            Bitmap bitmap = readDiskIcon(pkg);
            if (bitmap == null) {
                try {
                    Drawable d = getPackageManager().getApplicationIcon(pkg);
                    int size = dp(48);
                    bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bitmap);
                    d.setBounds(0, 0, size, size);
                    d.draw(canvas);
                    writeDiskIcon(pkg, bitmap);
                } catch (Throwable ignored) {}
            }
            if (bitmap != null) {
                iconCache.put(pkg, bitmap);
                final Bitmap result = bitmap;
                main.post(() -> {
                    if (pkg.equals(view.getTag())) view.setImageBitmap(result);
                });
            }
        });
    }

    private File iconFile(String pkg) {
        File dir = new File(getCacheDir(), "icons");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, pkg + ".png");
    }

    private Bitmap readDiskIcon(String pkg) {
        try {
            File file = iconFile(pkg);
            if (file.exists()) return BitmapFactory.decodeFile(file.getAbsolutePath());
        } catch (Throwable ignored) {}
        return null;
    }

    private void writeDiskIcon(String pkg, Bitmap bitmap) {
        try (FileOutputStream out = new FileOutputStream(iconFile(pkg))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 90, out);
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------- config
    private void saveBlocked() {
        local.edit().putStringSet(Config.KEY_BLOCKED, new HashSet<>(blocked)).apply();
        pushConfigFallbackFile();
        if (pendingPush != null) main.removeCallbacks(pendingPush);
        pendingPush = this::pushBlockedToRemote;
        main.postDelayed(pendingPush, 400);
    }

    private void pushBlockedToRemote() {
        XposedService s = service;
        if (s == null) return;
        final Set<String> snapshot = new HashSet<>(blocked);
        io.execute(() -> {
            try {
                s.getRemotePreferences(Config.GROUP).edit()
                        .putStringSet(Config.KEY_BLOCKED, snapshot).apply();
            } catch (Throwable ignored) {}
        });
    }

    private void pushToRemote(String key, boolean value) {
        XposedService s = service;
        if (s == null) return;
        io.execute(() -> {
            try {
                s.getRemotePreferences(Config.GROUP).edit()
                        .putBoolean(key, value).apply();
            } catch (Throwable ignored) {}
        });
    }

    private void pushAllToRemote() {
        XposedService s = service;
        if (s == null) return;
        io.execute(() -> {
            try {
                s.getRemotePreferences(Config.GROUP).edit()
                        .putBoolean(Config.KEY_BLOCK_UPDATE_CHECK, local.getBoolean(
                                Config.KEY_BLOCK_UPDATE_CHECK,
                                Config.DEFAULT_BLOCK_UPDATE_CHECK))
                        .putBoolean(Config.KEY_BLOCK_SELF_UPDATE, local.getBoolean(
                                Config.KEY_BLOCK_SELF_UPDATE,
                                Config.DEFAULT_BLOCK_SELF_UPDATE))
                        .putStringSet(Config.KEY_BLOCKED, new HashSet<>(blocked))
                        .apply();
            } catch (Throwable ignored) {}
        });
    }

    // ------------------------------------------------------------- actions
    private void runPlayAction(int which) {
        String[] names = {"停止并重启商店", "清除商店缓存", "清除商店数据"};
        PlayManager.Callback cb = (ok, message) -> main.post(() -> {
            log(names[which] + (ok ? " 成功" : " 失败：" + message));
            toast(ok ? names[which] + "完成" : message);
            if (which == 0 && ok) {
            }
        });
        if (which == 0) PlayManager.stopAndRestart(workMode, cb);
        else if (which == 1) PlayManager.clearCache(workMode, cb);
        else PlayManager.clearData(workMode, cb);
    }

    private void confirmClearData() {
        new AlertDialog.Builder(this)
                .setTitle("清除商店数据")
                .setMessage("将清除 Google Play 商店的全部数据，"
                        + "包括账号登录状态、商店设置与下载记录，"
                        + "之后需要重新登录。已安装的应用不受影响。"
                        + "确定继续吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> runPlayAction(2))
                .show();
    }

    // --------------------------------------------------------------- views
    private LinearLayout pageBody() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(24), dp(20), dp(110));
        return body;
    }

    private LinearLayout wrapScroll(ScrollView scroll) {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.addView(scroll, matchParent());
        return wrapper;
    }

    private LinearLayout paddedTexts() {
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(16), dp(16), dp(16), dp(16));
        return texts;
    }

    private void showOverlay(View content) {
        overlay.removeAllViews();
        overlay.addView(content, matchParent());
        overlay.setVisibility(View.VISIBLE);
        if (bottomNav != null) bottomNav.setVisibility(View.GONE);
        overlay.setAlpha(0f);
        overlay.setTranslationY(dp(48));
        overlay.animate().alpha(1f).translationY(0f).setDuration(260)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
    }

    private void closeOverlay() {
        overlay.animate().alpha(0f).translationY(dp(36)).setDuration(180)
                .withEndAction(() -> {
                    overlay.setVisibility(View.GONE);
                    overlay.removeAllViews();
                    overlay.setAlpha(1f);
                    overlay.setTranslationY(0f);
                    if (bottomNav != null) bottomNav.setVisibility(View.VISIBLE);
                }).start();
    }

    private TextView backButton() {
        TextView back = text("‹ 返回", 16, BLUE, false);
        back.setPadding(0, 0, 0, dp(14));
        back.setOnClickListener(v -> closeOverlay());
        return back;
    }

    @Override
    public void onBackPressed() {
        if (overlay.getVisibility() == View.VISIBLE) closeOverlay();
        else super.onBackPressed();
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(CARD, 20));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private View switchRow(String title, String desc, final String key, boolean def) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 16, TEXT, false));
        TextView d = text(desc, 13, SUBTEXT, false);
        d.setPadding(0, dp(4), dp(12), 0);
        texts.addView(d);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(local.getBoolean(key, def));
        final boolean[] guard = {false};
        sw.setOnCheckedChangeListener((button, checked) -> {
            if (guard[0]) return;
            guard[0] = true;
            sw.setChecked(!checked);
            guard[0] = false;
            String explain = desc + "。\n\n"
                    + (checked
                            ? "确定开启「" + title + "」吗？"
                            : "确定关闭「" + title + "」吗？关闭后该增强将失效。")
                    + "\n更改后重启 Play 商店生效。";
            confirmExplain(title, explain, () -> {
                guard[0] = true;
                sw.setChecked(checked);
                guard[0] = false;
                local.edit().putBoolean(key, checked).apply();
                pushToRemote(key, checked);
                log(title + (checked ? " 开启" : " 关闭"));
                toast("已保存，重启 Play 商店后生效");
            });
        });
        row.addView(sw);
        return row;
    }

    private View actionRow(String title, String desc, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(16), dp(16), dp(16));
        row.setOnClickListener(click);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 16, TEXT, false));
        TextView d = text(desc, 13, SUBTEXT, false);
        d.setPadding(0, dp(4), dp(8), 0);
        texts.addView(d);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(text("›", 20, SUBTEXT, false));
        return row;
    }

    private View infoRow(String key, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        row.addView(text(key, 15, SUBTEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(text(value, 15, TEXT, false));
        return row;
    }

    private TextView primaryButton(String label, View.OnClickListener click) {
        TextView button = text(label, 15, Color.WHITE, true);
        button.setGravity(Gravity.CENTER);
        button.setBackground(rounded(BLUE, 24));
        button.setPadding(dp(16), dp(13), dp(16), dp(13));
        button.setOnClickListener(click);
        return button;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.leftMargin = dp(16);
        lp.rightMargin = dp(16);
        v.setLayoutParams(lp);
        return v;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }
}
