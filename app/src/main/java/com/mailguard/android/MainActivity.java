package com.mailguard.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_EXPORT = 1001;
    private static final int REQ_IMPORT = 1002;
    private static final int REQ_ATTACH = 1003;
    private static final int REQ_SYNC_PKG = 1004;
    private AlertDialog currentAccountDialog;

    private Store store;
    private Engine engine;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService userExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean syncing = false;

    private Map<String, List<Engine.MailItem>> panels = new HashMap<>();
    private int currentPanel = 0;
    private final Set<String> checkedKeys = new HashSet<>();
    private String selectedKey = null;
    private boolean busy = false;
    private boolean destroyed = false;
    private boolean inForeground = false;
    private boolean notifPermAsked = false;
    private AlertDialog newMailDialog;
    private TextView permStatusText;
    private TextView alertVolText;
    private Runnable scanRunnable;
    private Button bAlert;
    private Button bNewMail;
    private volatile boolean manualRefreshPending = false;
    private volatile String lastCheckSummary = "尚未检查";
    private String pendingImport = null;
    private android.view.ScaleGestureDetector scaleDetector;
    private static int sRestorePanel = -1;
    private static String sRestoreKey = null;
    private static String sRestoreAccFilter = null;
    private static String sRestoreFolder = null;
    private String accountFilterId = null;      // null = 全部账号
    private String customFolder = null;         // null = 四箱视图；非空 = 正在查看自定义文件夹
    private List<Engine.MailItem> customFolderItems = new ArrayList<>();
    private boolean customLoading = false;
    private int customReqToken = 0;

    private TextView progressText;
    private ProgressBar progressBar;
    private LinearLayout progressRow;
    private LinearLayout accountStrip;
    private LinearLayout tabRow;
    private LinearLayout actionRow;
    private Button[] tabButtons = new Button[4];
    private TextView panelTitle, panelCount, logText, statusText;
    private Button btnClear, btnSelectAll, btnReply, btnFolder;
    private String lastLogMsg = null;
    private final Map<String, ReplySupport.ReplyContext> bodyCache = new HashMap<>();
    private final Map<String, Button> actionButtons = new HashMap<>();
    private ListView listView;
    private MailAdapter adapter;

    // 回复对话框临时状态（当前窗口旋转不会销毁重建，由 configChanges 保证）
    private EditText replyToInput, replySubjInput, replyBodyInput;
    private TextView replyAttSummary;
    private final List<Uri> replyAttUris = new ArrayList<>();
    private final List<String> replyAttNames = new ArrayList<>();
    private final List<Long> replyAttSizes = new ArrayList<>();
    private ReplySupport.ReplyContext activeReplyCtx;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new Store(this);
        for (String p : Store.PANELS) panels.put(p, new ArrayList<>());
        buildUi();

        engine = new Engine(store, new Engine.Listener() {
            @Override public void onLog(String level, String label, String msg) {
                ui.post(() -> appendLog(level, label, msg));
            }
            @Override public void onProgress(int cur, int total, String text) {
                ui.post(() -> {
                    progressRow.setVisibility(View.VISIBLE);
                    progressText.setText(text);
                    progressBar.setMax(Math.max(1, total));
                    progressBar.setProgress(cur);
                });
            }
            @Override public void onStatus(String id, String state) {
                ui.post(() -> refreshAccountStrip());
            }
            @Override public void onPanels(Map<String, List<Engine.MailItem>> data) {
                ui.post(() -> {
                    panels = data;
                    refreshTabs();
                    renderList();
                });
            }
            @Override public void onBusy(boolean b) {
                ui.post(() -> setBusy(b));
            }
            @Override public void onCustomFolder(String folderName, List<Engine.MailItem> data) {
                ui.post(() -> {
                    if (destroyed || folderName == null || !folderName.equals(customFolder)) return;
                    customFolderItems = data;
                    customLoading = false;
                    refreshAccountStrip();
                    renderList();
                });
            }
            @Override public void onNewArrivals(List<Engine.MailItem> items) {
                ui.post(() -> handleNewArrivals(items));
            }
            @Override public void onCheckedNoNew() {
                ui.post(() -> {
                    lastCheckSummary = new java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new java.util.Date());
                    if (manualRefreshPending && !destroyed) {
                        manualRefreshPending = false;
                        Toast.makeText(MainActivity.this, "检查完成（" + lastCheckSummary + "），暂无符合条件的新邮件", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
        AlertNotifier.ensureChannel(this);

        appendLog("info", "系统", "软件已启动（v" + appVersionName() + "），名单与已处理 UID 已从本地加载");
        accountFilterId = sRestoreAccFilter;
        sRestoreAccFilter = null;
        refreshAccountStrip();
        int initialPanel = sRestorePanel >= 0 ? sRestorePanel : 0;
        sRestorePanel = -1;
        switchPanel(initialPanel);
        String initFolder = sRestoreFolder;
        sRestoreFolder = null;
        if (initFolder != null) openCustomFolder(initFolder);
        if (sRestoreKey != null) {
            selectedKey = sRestoreKey;
            sRestoreKey = null;
            renderList();
        }
        if (!store.getAccounts().isEmpty()) {
            runSyncTask(() -> engine.syncAllAndLoad(), false);
        } else {
            appendLog("warn", "系统", "尚未添加邮箱账号，请点击右上角【账号】添加（仅授权码）");
        }
        scheduleScan();
    }

    // ---------- 界面 ----------
    @Override
    protected void onResume() {
        super.onResume();
        inForeground = true;
        refreshNewMailBadge();
        updatePermStatusText();
        if (android.os.Build.VERSION.SDK_INT >= 33 && !notifPermAsked
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifPermAsked = true;
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1005);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onPause() {
        inForeground = false;
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        updatePermStatusText();
    }

    private void updatePermStatusText() {
        if (permStatusText == null) return;
        boolean ok = AlertNotifier.notificationsEnabled(this);
        String diag = AlertNotifier.getLastBadgeDiag();
        permStatusText.setText((ok ? "系统通知权限：已开启（切后台也能收到通知栏提醒）"
                : "系统通知权限：未开启（前台弹框和铃声不受影响，建议开启）")
                + "\n桌面角标已适配华为/荣耀、小米/红米、OPPO、vivo、三星等桌面；可用下方「测试桌面角标（3）」立即验证。"
                + (diag == null || diag.isEmpty() ? "" : "\n角标接口返回：" + diag));
        permStatusText.setTextColor(Color.parseColor(ok ? "#15803D" : "#B45309"));
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        inForeground = false;
        if (scanRunnable != null) ui.removeCallbacks(scanRunnable);
        if (newMailDialog != null && newMailDialog.isShowing()) {
            try { newMailDialog.dismiss(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    private String appVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.2.0";
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private float fontMul() {
        int pct = store != null ? store.getInt("ui_font_pct", 115) : 115;
        return pct / 100f;
    }

    // 随字体档位同步增长的组件高度，防止字变大后在固定高度里被截断
    private int sh(float baseDp) {
        return dp(baseDp * Math.max(1f, fontMul()));
    }

    private LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    private GradientDrawable roundBg(String color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(color));
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private TextView label(String text, float sizeDp, String color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        // 用 DIP 固定显示尺寸，避免系统字体调得很大时把按钮和列表撑爆
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp * fontMul());
        t.setTextColor(Color.parseColor(color));
        if (bold) t.setTypeface(null, Typeface.BOLD);
        return t;
    }

    private Button button(String text, String fg, String bg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f * fontMul());
        b.setTextColor(Color.parseColor(fg));
        b.setBackgroundTintList(null);
        b.setBackground(roundBg(bg, 6));
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setIncludeFontPadding(false);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setGravity(Gravity.CENTER);
        b.setAllCaps(false);
        b.setLineSpacing(0, 1.0f);
        return b;
    }

    private static String actionLabel(String cat) {
        switch (cat) {
            case Store.CAT_WHITE: return "加入白名单";
            case Store.CAT_BLACK: return "加入黑名单";
            case Store.CAT_CODE: return "加入码箱";
            default: return "加入灰箱";
        }
    }

    private static String shortTabName(int idx) {
        return new String[]{"码箱", "白箱", "灰箱", "垃圾箱"}[idx];
    }

    private void buildUi() {
        getWindow().setStatusBarColor(Color.parseColor("#1D4ED8"));
        LinearLayout root = vbox();
        root.setBackgroundColor(Color.parseColor("#F3F6FB"));
        setContentView(root);

        // 1. 顶栏：单行紧凑（固定 48dp 高）
        LinearLayout header = hbox();
        header.setBackgroundColor(Color.parseColor("#2563EB"));
        header.setPadding(dp(12), 0, dp(8), 0);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label("管家", 15.5f, "#FFFFFF", true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bNewMail = button("新邮件 0", "#FFFFFF", "#EF4444");
        bNewMail.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f * fontMul());
        bNewMail.setPadding(dp(6), 0, dp(6), 0);
        bNewMail.setOnClickListener(v -> showNewMailCenterDialog());
        LinearLayout.LayoutParams nmLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, sh(32));
        nmLp.setMarginStart(dp(4));
        header.addView(bNewMail, nmLp);
        refreshNewMailBadge();
        Button bAcc = button("账号", "#FFFFFF", "#1D4ED8");
        bAcc.setOnClickListener(v -> showAccountDialog());
        Button bRules = button("名单", "#FFFFFF", "#1D4ED8");
        bRules.setOnClickListener(v -> showRulesDialog());
        Button bRefresh = button("刷新", "#FFFFFF", "#1D4ED8");
        bRefresh.setOnClickListener(v -> runSyncTask(() -> engine.syncAllAndLoad(), true));
        for (Button b : new Button[]{bAcc, bRules, bRefresh}) {
            b.setPadding(dp(7), 0, dp(7), 0);
            LinearLayout.LayoutParams p = lp(ViewGroup.LayoutParams.WRAP_CONTENT, sh(32));
            p.setMarginStart(dp(5));
            header.addView(b, p);
        }
        root.addView(header, lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(50)));

        // 2. 同步进度（仅同步时显示）
        progressRow = hbox();
        progressRow.setPadding(dp(10), dp(2), dp(10), dp(2));
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        progressText = label("", 11, "#1D4ED8", false);
        progressText.setSingleLine(true);
        progressText.setEllipsize(TextUtils.TruncateAt.END);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressRow.addView(progressText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams pbLp = lp(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.setMarginStart(dp(8));
        progressRow.addView(progressBar, pbLp);
        progressRow.setVisibility(View.GONE);
        root.addView(progressRow);

        // 3. 账号状态胶囊行：横向可滑，高度固定一行
        HorizontalScrollView accScroll = new HorizontalScrollView(this);
        accScroll.setHorizontalScrollBarEnabled(false);
        accScroll.setBackgroundColor(Color.parseColor("#F8FAFC"));
        accountStrip = hbox();
        accountStrip.setPadding(dp(8), 0, dp(8), 0);
        accountStrip.setGravity(Gravity.CENTER_VERTICAL);
        accScroll.addView(accountStrip);
        root.addView(accScroll, lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(40)));

        // 4. 四个面板标签：等宽一行，无需横滑
        tabRow = hbox();
        tabRow.setBackgroundColor(Color.WHITE);
        tabRow.setPadding(dp(6), dp(4), dp(6), dp(4));
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < 4; i++) {
            Button b = button(shortTabName(i) + " 0", "#4B5563", "#F3F4F6");
            final int idx = i;
            b.setOnClickListener(v -> switchPanel(idx));
            tabButtons[i] = b;
            LinearLayout.LayoutParams tp = lp(0, sh(36));
            tp.weight = 1f;
            if (i > 0) tp.setMarginStart(dp(6));
            tabRow.addView(b, tp);
        }
        root.addView(tabRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(48)));

        // 5. 工具栏：第一行标题/数量/全选/删除，第二行三个分类按钮（各 1/3 宽）
        LinearLayout toolbar = vbox();
        toolbar.setBackgroundColor(Color.WHITE);
        toolbar.setPadding(dp(10), dp(2), dp(10), dp(6));

        LinearLayout toolTop = hbox();
        toolTop.setGravity(Gravity.CENTER_VERTICAL);
        panelTitle = label("码箱", 15, "#111827", true);
        panelCount = label("0 封", 12.5f, "#64748B", false);
        LinearLayout.LayoutParams pcLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pcLp.setMarginStart(dp(6));
        toolTop.addView(panelTitle);
        toolTop.addView(panelCount, pcLp);
        View spacer = new View(this);
        toolTop.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        btnFolder = button("自定义文件夹", "#0D9488", "#E6F7F4");
        btnFolder.setOnClickListener(v -> {
            if (customFolder != null) switchPanel(currentPanel);
            else showFolderDialog();
        });
        LinearLayout.LayoutParams bfFolderLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, sh(32));
        bfFolderLp.setMarginEnd(dp(6));
        toolTop.addView(btnFolder, bfFolderLp);
        btnSelectAll = button("全选", "#2563EB", "#EFF6FF");
        btnSelectAll.setOnClickListener(v -> {
            boolean check = checkedKeys.size() < currentItems().size();
            checkedKeys.clear();
            if (check) for (Engine.MailItem it : currentItems()) checkedKeys.add(it.key);
            renderList();
        });
        toolTop.addView(btnSelectAll, lp(ViewGroup.LayoutParams.WRAP_CONTENT, sh(32)));
        toolbar.addView(toolTop, lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(36)));

        actionRow = hbox();
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        for (String cat : new String[]{Store.CAT_WHITE, Store.CAT_GREY, Store.CAT_BLACK, Store.CAT_CODE}) {
            String[] st = styleFor(cat);
            Button b = button(actionLabel(cat), st[0], st[1]);
            b.setPadding(dp(4), 0, dp(4), 0);
            b.setOnClickListener(v -> onManualAction(cat));
            actionButtons.put(cat, b);
            LinearLayout.LayoutParams ap = lp(0, sh(38));
            ap.weight = 1f;
            if (actionRow.getChildCount() > 0) ap.setMarginStart(dp(6));
            actionRow.addView(b, ap);
        }
        btnClear = button("删除", "#DC2626", "#FEE2E2");
        btnClear.setPadding(dp(4), 0, dp(4), 0);
        btnClear.setOnClickListener(v -> onDeleteSelected());
        LinearLayout.LayoutParams bcLp = lp(0, sh(38));
        bcLp.weight = 1f;
        bcLp.setMarginStart(dp(6));
        actionRow.addView(btnClear, bcLp);
        toolbar.addView(actionRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(44)));
        root.addView(toolbar, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 6. 邮件列表：占满所有剩余空间（不再与预览/日志挤分高度）
        listView = new ListView(this);
        listView.setBackgroundColor(Color.WHITE);
        listView.setDivider(new android.graphics.drawable.ColorDrawable(Color.parseColor("#E5E7EB")));
        listView.setDividerHeight(dp(1));
        adapter = new MailAdapter();
        listView.setAdapter(adapter);
        setupPinchZoom();
        root.addView(listView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 7. 底部固定回复栏 + 字号调节 + 日志入口
        LinearLayout replyBar = hbox();
        replyBar.setBackgroundColor(Color.WHITE);
        replyBar.setPadding(dp(10), dp(6), dp(10), dp(6));
        replyBar.setGravity(Gravity.CENTER_VERTICAL);
        btnReply = button("回复选中邮件", "#FFFFFF", "#2563EB");
        btnReply.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f * fontMul());
        btnReply.setOnClickListener(v -> startReplySelected());
        replyBar.addView(btnReply, new LinearLayout.LayoutParams(0, sh(42), 1f));
        Button bFont = button("字号", "#1D4ED8", "#DBEAFE");
        bFont.setPadding(dp(4), 0, dp(4), 0);
        bFont.setOnClickListener(v -> showFontScaleDialog());
        LinearLayout.LayoutParams bfLp = lp(dp(54), sh(42));
        bfLp.setMarginStart(dp(6));
        replyBar.addView(bFont, bfLp);
        bAlert = button("提醒", "#1D4ED8", "#DBEAFE");
        bAlert.setPadding(dp(4), 0, dp(4), 0);
        bAlert.setOnClickListener(v -> showAlertSettingsDialog());
        LinearLayout.LayoutParams baLp = lp(dp(56), sh(42));
        baLp.setMarginStart(dp(6));
        replyBar.addView(bAlert, baLp);
        refreshAlertButton();
        Button bLog = button("日志", "#334155", "#EEF2F7");
        bLog.setPadding(dp(4), 0, dp(4), 0);
        bLog.setOnClickListener(v -> showLogDialog());
        LinearLayout.LayoutParams blLp = lp(dp(54), sh(42));
        blLp.setMarginStart(dp(6));
        replyBar.addView(bLog, blLp);
        root.addView(replyBar, lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(54)));

        logText = label("", 11, "#334155", false);
        logText.setTextIsSelectable(true);
        logText.setPadding(dp(12), dp(6), dp(12), dp(6));

        statusText = label("准备就绪", 10, "#64748B", false);
        statusText.setBackgroundColor(Color.parseColor("#E8EEF9"));
        statusText.setSingleLine(true);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        statusText.setGravity(Gravity.CENTER_VERTICAL);
        statusText.setPadding(dp(10), 0, dp(10), 0);
        root.addView(statusText, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)));
    }

    private void setupPinchZoom() {
        scaleDetector = new android.view.ScaleGestureDetector(this,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    private int startPct = 115;
                    private int targetPct = 115;

                    @Override public boolean onScaleBegin(android.view.ScaleGestureDetector d) {
                        startPct = store.getInt("ui_font_pct", 115);
                        targetPct = startPct;
                        return true;
                    }

                    @Override public boolean onScale(android.view.ScaleGestureDetector d) {
                        targetPct = Math.round(startPct * d.getScaleFactor());
                        targetPct = Math.max(85, Math.min(165, targetPct));
                        return true;
                    }

                    @Override public void onScaleEnd(android.view.ScaleGestureDetector d) {
                        if (targetPct != store.getInt("ui_font_pct", 115)) {
                            store.setInt("ui_font_pct", targetPct);
                            sRestorePanel = currentPanel;
                    sRestoreAccFilter = accountFilterId;
                    sRestoreFolder = customFolder;
                            sRestoreAccFilter = accountFilterId;
                            sRestoreFolder = customFolder;
                            sRestoreKey = selectedKey;
                            recreate();
                        }
                    }
                });
        listView.setOnTouchListener(new View.OnTouchListener() {
            private boolean pinchHandling = false;

            @Override public boolean onTouch(View v, android.view.MotionEvent ev) {
                scaleDetector.onTouchEvent(ev);
                int action = ev.getActionMasked();
                if (ev.getPointerCount() >= 2 || scaleDetector.isInProgress()) pinchHandling = true;
                if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                    boolean ret = pinchHandling;
                    pinchHandling = false;
                    return ret;
                }
                return pinchHandling;
            }
        });
    }

    private void showFontScaleDialog() {
        int cur = store.getInt("ui_font_pct", 115);
        String[] labels = {"紧凑（100%）", "标准偏大 · 默认（115%）", "特大（130%）", "超大（150%）"};
        final int[] vals = {100, 115, 130, 150};
        int checked = 1;
        for (int i = 0; i < vals.length; i++) if (vals[i] == cur) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("调整界面字号（也可在列表上双指捏合缩放）")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    store.setInt("ui_font_pct", vals[which]);
                    sRestorePanel = currentPanel;
                    sRestoreAccFilter = accountFilterId;
                    sRestoreFolder = customFolder;
                    sRestoreKey = selectedKey;
                    d.dismiss();
                    recreate();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showFolderDialog() {
        Toast.makeText(this, "正在获取自定义文件夹列表…", Toast.LENGTH_SHORT).show();
        final String accScope = accountFilterId;
        final String accLabel = accountLabelById(accountFilterId);
        new Thread(() -> {
            Map<String, List<String>> byAcc = new java.util.LinkedHashMap<>();
            try {
                byAcc = engine.listCustomFoldersByAccount(accScope);
            } catch (Exception ignored) {}
            final Map<String, List<String>> result = byAcc;
            ui.post(() -> {
                if (destroyed || isFinishing()) return;
                LinearLayout box = vbox();
                box.setPadding(dp(16), dp(6), dp(16), dp(8));
                String hint = accScope != null
                        ? ("当前只看「" + accLabel + "」的文件夹（点顶部【全部账号】可看所有邮箱的文件夹）")
                        : "邮箱网页版里自建或规则自动分流的文件夹（如「朋友」「工作」）都在这里，点开只读查看，不会自动移动邮件：";
                TextView h = label(hint, 12, "#475569", false);
                h.setLineSpacing(dp(3), 1f);
                box.addView(h);

                int totalFolders = 0;
                List<org.json.JSONObject> accounts = store.getAccounts();
                for (org.json.JSONObject a : accounts) {
                    String id = a.optString("id");
                    List<String> folders = result.get(id);
                    if (folders == null || folders.isEmpty()) continue;
                    if (accScope != null && !accScope.equals(id)) continue;
                    Engine.JSONObjectAcc acc = Engine.JSONObjectAcc.from(a);
                    String tag = "QQ".equals(acc.provider) ? "QQ" : "Gmail".equals(acc.provider) ? "Gmail" : "YahooJP".equals(acc.provider) ? "Yahoo" : acc.provider;
                    TextView accTitle = label("● " + tag + "·" + acc.label(), 12.5f, providerStyle(acc.provider, 0)[0], true);
                    accTitle.setPadding(0, dp(10), 0, dp(4));
                    box.addView(accTitle);
                    for (String fname : folders) {
                        totalFolders++;
                        Button fb = button(fname + "  ›", "#1E293B", "#F1F5F9");
                        fb.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                        fb.setPadding(dp(14), 0, dp(10), 0);
                        final String chosen = fname;
                        fb.setOnClickListener(v -> {
                            Object tagObj = fb.getTag();
                            if (tagObj instanceof AlertDialog) ((AlertDialog) tagObj).dismiss();
                            openCustomFolder(chosen);
                        });
                        LinearLayout.LayoutParams flp = lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(44));
                        flp.setMargins(0, 0, 0, dp(5));
                        box.addView(fb, flp);
                    }
                }
                if (totalFolders == 0) {
                    TextView empty = label("当前范围内没有找到自定义文件夹。", 13, "#64748B", false);
                    empty.setPadding(0, dp(18), 0, dp(10));
                    box.addView(empty);
                }
                ScrollView sv = new ScrollView(this);
                sv.addView(box);
                AlertDialog folderDlg = new AlertDialog.Builder(this)
                        .setTitle("自定义文件夹")
                        .setView(sv)
                        .setNegativeButton("关闭", null)
                        .show();
                // 给弹窗内每个文件夹按钮绑定所在弹窗引用，点中即关弹窗
                for (int idx = 0; idx < box.getChildCount(); idx++) {
                    android.view.View child = box.getChildAt(idx);
                    if (child instanceof Button) child.setTag(folderDlg);
                }
            });
        }, "MG-List-Custom-Folders").start();
    }

    private void openCustomFolder(String folderName) {
        if (folderName == null || folderName.trim().isEmpty()) return;
        customFolder = folderName;
        customFolderItems = new ArrayList<>();
        customLoading = true;
        customReqToken++;
        checkedKeys.clear();
        selectedKey = null;
        if (btnFolder != null) btnFolder.setText("返回四箱");
        String[] allowed = new String[]{Store.CAT_WHITE, Store.CAT_BLACK, Store.CAT_CODE};
        for (Button b : actionButtons.values()) b.setVisibility(View.GONE);
        for (String c : allowed) actionButtons.get(c).setVisibility(View.VISIBLE);
        renderList();
        final String targetFolder = folderName;
        new Thread(() -> engine.loadCustomFolder(targetFolder, accountFilterId), "MG-Custom-Folder").start();
        Toast.makeText(this, "正在读取文件夹【" + folderName + "】…", Toast.LENGTH_SHORT).show();
    }

    private void showLogDialog() {
        ScrollView sv = new ScrollView(this);
        if (logText.getParent() instanceof ViewGroup) ((ViewGroup) logText.getParent()).removeView(logText);
        sv.addView(logText);
        new AlertDialog.Builder(this)
                .setTitle("运行日志（v" + appVersionName() + "）")
                .setView(sv)
                .setNeutralButton("清空日志", (d, w) -> logText.setText(""))
                .setPositiveButton("关闭", null)
                .show();
    }

    private static String[] styleFor(String cat) {
        switch (cat) {
            case Store.CAT_CODE: return new String[]{"#4F46E5", "#EEF2FF"};
            case Store.CAT_WHITE: return new String[]{"#0D9488", "#E6F7F4"};
            case Store.CAT_GREY: return new String[]{"#B45309", "#FEF3C7"};
            default: return new String[]{"#DC2626", "#FEE2E2"};
        }
    }

    private static String[] providerStyle(String provider, int shade) {
        String fg, bg1, bg2, bg3;
        if ("Gmail".equals(provider)) {
            fg = "#D93025"; bg1 = "#FDECEA"; bg2 = "#FBDAD6"; bg3 = "#FFF5F4";
        } else if ("YahooJP".equals(provider)) {
            fg = "#7B3FE4"; bg1 = "#F2EAFF"; bg2 = "#E6D8FF"; bg3 = "#F9F5FF";
        } else {
            fg = "#1E6FD9"; bg1 = "#E4F0FF"; bg2 = "#D2E6FF"; bg3 = "#F1F7FF";
        }
        String[] bgs = {bg1, bg2, bg3};
        return new String[]{fg, bgs[shade % 3]};
    }

    private android.graphics.drawable.GradientDrawable chipBg(String bg, String stroke) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(Color.parseColor(bg));
        g.setCornerRadius(dp(14));
        if (stroke != null) g.setStroke(dp(2), Color.parseColor(stroke));
        return g;
    }

    private void refreshAccountStrip() {
        if (accountStrip == null || statusText == null) return;
        accountStrip.removeAllViews();
        List<org.json.JSONObject> accounts = store.getAccounts();

        boolean allSel = accountFilterId == null;
        TextView allChip = label("全部账号", 11.5f, allSel ? "#FFFFFF" : "#1D4ED8", true);
        allChip.setGravity(Gravity.CENTER);
        allChip.setPadding(dp(12), 0, dp(12), 0);
        allChip.setBackground(chipBg(allSel ? "#2563EB" : "#E8F0FE", allSel ? "#1D4ED8" : null));
        allChip.setOnClickListener(v -> setAccountFilter(null));
        LinearLayout.LayoutParams allLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, sh(30));
        allLp.setMarginEnd(dp(8));
        accountStrip.addView(allChip, allLp);

        for (org.json.JSONObject a : accounts) {
            Engine.JSONObjectAcc acc = Engine.JSONObjectAcc.from(a);
            int shade = Store.shadeIndex(accounts, acc.id);
            String[] st = providerStyle(acc.provider, shade);
            final boolean sel = acc.id.equals(accountFilterId);
            LinearLayout chip = hbox();
            chip.setBackground(chipBg(sel ? st[1] : "#FFFFFF", sel ? st[0] : "#E2E8F0"));
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setAlpha(acc.enabled || sel ? 1f : 0.7f);
            chip.setPadding(dp(10), 0, dp(4), 0);
            TextView name = label((sel ? "▶ " : "● ") + acc.label() + " " + (acc.enabled ? "在线" : "停用"), 11.5f, st[0], true);
            name.setSingleLine(true);
            chip.addView(name);
            chip.setOnClickListener(v -> setAccountFilter(acc.id));
            if (acc.enabled) {
                TextView re = label("重连", 10.5f, "#1D4ED8", true);
                re.setGravity(Gravity.CENTER);
                re.setPadding(dp(8), 0, dp(8), 0);
                re.setBackground(roundBg("#F1F5F9", 10));
                re.setOnClickListener(v -> runTask(() -> engine.rescanAccount(acc.id)));
                LinearLayout.LayoutParams reLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, sh(24));
                reLp.setMarginStart(dp(8));
                chip.addView(re, reLp);
            }
            LinearLayout.LayoutParams clp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, sh(30));
            clp.setMarginEnd(dp(6));
            accountStrip.addView(chip, clp);
        }
        updateStatusLine();
    }

    private String accountLabelById(String id) {
        if (id == null) return "全部账号";
        for (org.json.JSONObject a : store.getAccounts()) {
            if (id.equals(a.optString("id"))) {
                String alias = a.optString("alias", "").trim();
                String user = a.optString("username", "").trim();
                String prov = a.optString("provider", "");
                String tag = "QQ".equals(prov) ? "QQ" : "Gmail".equals(prov) ? "Gmail" : "YahooJP".equals(prov) ? "Yahoo" : prov;
                return alias.isEmpty() ? (tag + "·" + user) : (tag + "·" + alias);
            }
        }
        return id;
    }

    private void updateStatusLine() {
        if (statusText == null) return;
        int total = store.getAccounts().size();
        String base = total == 0 ? "尚未添加账号，点左上角「账号」添加"
                : ("点账号胶囊只看该邮箱 · 当前：" + accountLabelById(accountFilterId) + "（点【全部账号】看全部）");
        statusText.setText(lastLogMsg == null ? base : (base + " | " + lastLogMsg));
    }

    private void setAccountFilter(String accId) {
        accountFilterId = accId;
        checkedKeys.clear();
        selectedKey = null;
        refreshAccountStrip();
        refreshTabs();
        if (customFolder != null) {
            customLoading = true;
            customReqToken++;
            renderList();
            new Thread(() -> engine.loadCustomFolder(customFolder, accountFilterId), "MG-Custom-Folder").start();
        } else {
            renderList();
        }
        Toast.makeText(this, accId == null ? "已切换为：全部账号" : ("只看：" + accountLabelById(accId)), Toast.LENGTH_SHORT).show();
    }

    private void switchPanel(int idx) {
        customFolder = null;
        customLoading = false;
        customReqToken++;
        currentPanel = idx;
        checkedKeys.clear();
        selectedKey = null;
        if (btnFolder != null) btnFolder.setText("自定义文件夹");
        String panel = Store.PANELS[idx];
        for (int i = 0; i < 4; i++) {
            boolean sel = i == idx;
            tabButtons[i].setBackground(roundBg(sel ? "#2563EB" : "#F3F4F6", 7));
            tabButtons[i].setTextColor(Color.parseColor(sel ? "#FFFFFF" : "#4B5563"));
            tabButtons[i].setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
        }
        panelTitle.setText(Store.PANEL_NAMES[idx].replace("查看", ""));
        String[] allowed = panelButtons(panel);
        for (Button b : actionButtons.values()) b.setVisibility(View.GONE);
        for (String c : allowed) actionButtons.get(c).setVisibility(View.VISIBLE);
        btnClear.setVisibility(customFolder != null ? View.GONE : View.VISIBLE);
        renderList();
    }

    private static String[] panelButtons(String panel) {
        switch (panel) {
            case "code": return new String[]{Store.CAT_WHITE, Store.CAT_GREY, Store.CAT_BLACK};
            case "white": return new String[]{Store.CAT_GREY, Store.CAT_BLACK, Store.CAT_CODE};
            case "grey": return new String[]{Store.CAT_WHITE, Store.CAT_BLACK, Store.CAT_CODE};
            default: return new String[]{Store.CAT_WHITE, Store.CAT_GREY, Store.CAT_CODE};
        }
    }

    private List<Engine.MailItem> filterByAccount(List<Engine.MailItem> src) {
        if (accountFilterId == null) return new ArrayList<>(src);
        List<Engine.MailItem> out = new ArrayList<>();
        for (Engine.MailItem it : src) if (accountFilterId.equals(it.accountId)) out.add(it);
        return out;
    }

    private List<Engine.MailItem> currentItems() {
        if (customFolder != null) return filterByAccount(customFolderItems);
        return filterByAccount(panels.getOrDefault(Store.PANELS[currentPanel], new ArrayList<>()));
    }

    private void refreshTabs() {
        for (int i = 0; i < 4; i++) {
            List<Engine.MailItem> list = filterByAccount(panels.getOrDefault(Store.PANELS[i], new ArrayList<>()));
            tabButtons[i].setText(shortTabName(i) + " " + list.size());
        }
    }

    private void renderList() {
        List<Engine.MailItem> list = currentItems();
        panelCount.setText(customFolder != null && customLoading ? "读取中…" : (list.size() + " 封"));
        if (customFolder != null) {
            panelTitle.setText(customFolder);
            for (int i = 0; i < 4; i++) {
                tabButtons[i].setBackground(roundBg("#F3F4F6", 7));
                tabButtons[i].setTextColor(Color.parseColor("#4B5563"));
                tabButtons[i].setTypeface(null, Typeface.NORMAL);
            }
        }
        btnClear.setVisibility(customFolder != null ? View.GONE : View.VISIBLE);
        btnSelectAll.setText(checkedKeys.size() == list.size() && !list.isEmpty() ? "取消全选" : "全选");
        btnClear.setEnabled(!busy);
        btnClear.setAlpha(busy ? 0.5f : 1f);
        for (Button b : actionButtons.values()) {
            b.setEnabled(true);
            b.setAlpha(1f);
        }
        if (btnReply != null) {
            btnReply.setEnabled(true);
            btnReply.setAlpha(selectedKey != null ? 1f : 0.85f);
        }
        adapter.notifyDataSetChanged();
    }

    private static String shortDate(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        int comma = t.indexOf(", ");
        if (comma >= 0 && comma <= 4) t = t.substring(comma + 2);
        int gmt = t.indexOf(" GMT");
        if (gmt > 0) t = t.substring(0, gmt);
        t = t.replaceAll("\\s+(GMT|UTC|[+-]\\d{2}:?\\d{2}).*$", "");
        if (t.length() >= 19 && t.charAt(16) == ':') t = t.substring(0, 16);
        return t;
    }

    private class MailAdapter extends BaseAdapter {
        @Override public int getCount() { return currentItems().size(); }
        @Override public Object getItem(int i) { return currentItems().get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View convertView, ViewGroup parent) {
            Engine.MailItem it = currentItems().get(i);
            LinearLayout row = hbox();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), dp(10), dp(8), dp(10));
            row.setBackgroundColor(Color.parseColor(it.key.equals(selectedKey) ? "#E0ECFF" : (i % 2 == 0 ? "#FFFFFF" : "#F8FAFC")));

            CheckBox chk = new CheckBox(MainActivity.this);
            chk.setMinWidth(0);
            chk.setMinimumWidth(0);
            chk.setPadding(0, 0, 0, 0);
            chk.setOnCheckedChangeListener(null);
            chk.setChecked(checkedKeys.contains(it.key));
            chk.setOnCheckedChangeListener((b, c) -> {
                if (c) checkedKeys.add(it.key); else checkedKeys.remove(it.key);
                renderList();
            });
            row.addView(chk, lp(dp(36), sh(54)));

            LinearLayout body = vbox();
            String[] st = providerStyle(it.provider, it.shade);
            String tag = "QQ".equals(it.provider) ? "QQ" : "Gmail".equals(it.provider) ? "Gmail" : "YahooJP";
            String senderTxt = it.senderName == null || it.senderName.isEmpty() ? it.sender : it.senderName;
            TextView l1 = label(tag + "·" + it.accountLabel + "  " + senderTxt, 12.5f, st[0], true);
            l1.setSingleLine(true);
            l1.setEllipsize(TextUtils.TruncateAt.END);
            TextView l2 = label(it.subject == null || it.subject.isEmpty() ? "（无主题）" : it.subject, 15.5f, "#111827", true);
            l2.setSingleLine(true);
            l2.setEllipsize(TextUtils.TruncateAt.END);
            String snip = it.snippet == null ? "" : it.snippet.replace('\n', ' ').trim();
            String l3txt = shortDate(it.date) + (snip.isEmpty() ? "" : "  " + snip);
            TextView l3 = label(l3txt, 12, "#6B7280", false);
            l3.setSingleLine(true);
            l3.setEllipsize(TextUtils.TruncateAt.END);
            body.addView(l1);
            LinearLayout.LayoutParams l2p = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            l2p.topMargin = dp(2);
            body.addView(l2, l2p);
            LinearLayout.LayoutParams l3p = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            l3p.topMargin = dp(2);
            body.addView(l3, l3p);
            row.addView(body, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView arrow = label("›", 18, "#94A3B8", false);
            arrow.setGravity(Gravity.CENTER);
            row.addView(arrow, lp(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT));

            row.setOnClickListener(v -> openMailDetail(it));
            return row;
        }
    }

    // 点开邮件：弹出大字全文阅读窗，底部固定回复与分类按钮
    private void openMailDetail(Engine.MailItem it) {
        selectedKey = it.key;
        renderList();

        // 标题与发件人固定在弹窗顶部，正文再长、再怎么滚动都不会把标题滚没
        LinearLayout header = vbox();
        header.setPadding(dp(14), dp(10), dp(14), dp(8));
        header.setBackgroundColor(Color.parseColor("#F8FAFC"));
        TextView subj = label("主题：" + (it.subject == null || it.subject.isEmpty() ? "（无主题）" : it.subject),
                17.5f, "#111827", true);
        subj.setSingleLine(false);
        header.addView(subj);

        String fromTxt = it.senderName == null || it.senderName.isEmpty() ? it.sender : (it.senderName + " <" + it.sender + ">");
        TextView meta = label("发件人：" + fromTxt + "\n账号：" + it.accountLabel + "（" + it.folder + "）\n时间：" + it.date,
                12.5f, "#64748B", false);
        meta.setLineSpacing(dp(2), 1f);
        meta.setPadding(0, dp(6), 0, 0);
        header.addView(meta);

        LinearLayout content = vbox();
        content.setPadding(dp(14), dp(8), dp(14), dp(8));
        final TextView bodyView = label("", 15.5f, "#1F2937", false);
        bodyView.setTextIsSelectable(true);
        bodyView.setLineSpacing(dp(3), 1.05f);
        ReplySupport.ReplyContext cached = bodyCache.get(it.key);
        if (cached != null) {
            bodyView.setText(cached.body == null || cached.body.isEmpty() ? (it.snippet + "\n") : cached.body);
        } else {
            bodyView.setText((it.snippet == null || it.snippet.isEmpty() ? "" : it.snippet + "\n\n") + "正在加载完整正文…");
        }
        content.addView(bodyView);

        final ScrollView sv = new ScrollView(this);
        // 阻止可选择的正文抢焦点把滚动区拉到正文开头（否则标题会被顶出屏幕）
        sv.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        sv.addView(content);
        int scrollPx = (int) (getResources().getDisplayMetrics().heightPixels * 0.32f);

        LinearLayout container = vbox();
        container.addView(header);
        container.addView(sv, lp(ViewGroup.LayoutParams.MATCH_PARENT, scrollPx));

        // 底部固定按钮区：不受正文长短影响，永远可点
        LinearLayout catRow = hbox();
        catRow.setPadding(dp(12), dp(4), dp(12), dp(2));
        catRow.setGravity(Gravity.CENTER_VERTICAL);
        final AlertDialog[] dlgRef = new AlertDialog[1];
        for (String cat : panelButtons(it.panel)) {
            String[] st = styleFor(cat);
            Button cb = button(actionLabel(cat), st[0], st[1]);
            cb.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12 * fontMul());
            cb.setPadding(dp(2), 0, dp(2), 0);
            cb.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                selectedKey = it.key;
                onManualActionFor(it, cat);
            });
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, sh(38));
            cp.weight = 1f;
            if (catRow.getChildCount() > 0) cp.setMarginStart(dp(6));
            catRow.addView(cb, cp);
        }
        container.addView(catRow);

        LinearLayout btnRow = hbox();
        btnRow.setPadding(dp(12), dp(4), dp(12), dp(8));
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        Button bReply = button("回复此邮件", "#FFFFFF", "#2563EB");
        bReply.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f * fontMul());
        bReply.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            startReplyForItem(it);
        });
        Button bClose = button("关闭", "#334155", "#EEF2F7");
        bClose.setOnClickListener(v -> { if (dlgRef[0] != null) dlgRef[0].dismiss(); });
        btnRow.addView(bReply, new LinearLayout.LayoutParams(0, sh(42), 1f));
        LinearLayout.LayoutParams bcLp = lp(dp(74), sh(42));
        bcLp.setMarginStart(dp(8));
        btnRow.addView(bClose, bcLp);
        container.addView(btnRow);

        AlertDialog dlg = new AlertDialog.Builder(this).setView(container).create();
        dlgRef[0] = dlg;
        dlg.show();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        sv.post(() -> sv.scrollTo(0, 0));

        if (cached == null) {
            new Thread(() -> {
                ReplySupport.ReplyContext ctx = null;
                String err = null;
                try {
                    ctx = engine.fetchReplyContext(it.accountId, it.folder, it.uid);
                    if (ctx != null) bodyCache.put(it.key, ctx);
                } catch (Exception e) {
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                final String fBody = ctx != null && ctx.body != null && !ctx.body.isEmpty() ? ctx.body : null;
                final String fErr = err;
                ui.post(() -> {
                    if (dlg.isShowing()) {
                        if (fBody != null) bodyView.setText(fBody);
                        else bodyView.setText((it.snippet == null || it.snippet.isEmpty() ? "" : it.snippet + "\n\n")
                                + "（完整正文加载失败：" + (fErr == null ? "正文为空" : fErr) + "）");
                    }
                });
            }, "MailGuard-Read-Full").start();
        }
    }

    // ---------- 任务与日志 ----------
    private void runTask(Runnable r) {
        if (destroyed) return;
        userExecutor.execute(() -> {
            try {
                r.run();
            } catch (Exception e) {
                if (!destroyed) ui.post(() -> { if (!destroyed) appendLog("error", "系统", "操作异常：" + e.getMessage()); });
            }
        });
    }

    private void runSyncTask(Runnable r, boolean manualRefresh) {
        if (destroyed) return;
        if (syncing) {
            if (manualRefresh) {
                Toast.makeText(this, "正在检查新邮件，马上就好，请稍等几秒…", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        syncing = true;
        if (manualRefresh) manualRefreshPending = true;
        executor.execute(() -> {
            try {
                r.run();
            } catch (Exception e) {
                manualRefreshPending = false;
                if (!destroyed) ui.post(() -> {
                    if (!destroyed) {
                        appendLog("error", "系统", "同步异常：" + e.getMessage());
                        if (manualRefresh) Toast.makeText(this, "同步出错：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            } finally {
                syncing = false;
                if (!destroyed) ui.post(() -> { if (!destroyed) progressRow.setVisibility(View.GONE); });
            }
        });
    }

    private void setBusy(boolean b) {
        if (destroyed) return;
        busy = b;
        if (!b) progressRow.setVisibility(View.GONE);
        refreshAccountStrip();
        renderList();
    }

    private void appendLog(String level, String label, String msg) {
        if (logText == null) return;
        int color = "error".equals(level) ? Color.parseColor("#DC2626")
                : "warn".equals(level) ? Color.parseColor("#B45309") : Color.parseColor("#334155");
        String line = "[" + label + "] " + msg;
        SpannableString sp = new SpannableString(line + "\n");
        sp.setSpan(new ForegroundColorSpan(color), 0, line.length(), 0);
        logText.append(sp);
        if (logText.getLineCount() > 400) {
            String all = logText.getText().toString();
            int idx = all.indexOf('\n', all.length() / 2);
            if (idx > 0) logText.setText(all.substring(idx + 1));
        }
        lastLogMsg = line;
        updateStatusLine();
    }

    private void scheduleScan() {
        if (destroyed) return;
        if (scanRunnable != null) ui.removeCallbacks(scanRunnable);
        scanRunnable = new Runnable() {
            @Override public void run() {
                if (destroyed) return;
                if (!syncing && !store.getAccounts().isEmpty()) {
                    runSyncTask(() -> engine.syncAllAndLoad(), false);
                    scheduleScan();
                } else {
                    ui.postDelayed(this, 10000L);
                }
            }
        };
        ui.postDelayed(scanRunnable, Math.max(15000, store.getInt("interval_sec", 60) * 1000L));
    }

    private void refreshAlertButton() {
        if (bAlert == null || store == null) return;
        boolean on = store.getInt("notify_enabled", 1) == 1;
        bAlert.setText(on ? "提醒" : "静音");
        bAlert.setTextColor(Color.parseColor(on ? "#1D4ED8" : "#6B7280"));
        bAlert.setBackground(roundBg(on ? "#DBEAFE" : "#F3F4F6", 6));
    }

    private void handleNewArrivals(List<Engine.MailItem> items) {
        if (destroyed || items == null || items.isEmpty()) return;
        manualRefreshPending = false;
        lastCheckSummary = new java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new java.util.Date());
        // 新邮件数统计与提醒声音开关解耦：只要是非黑名单的新邮件都先计入「新邮件 N」与记录
        recordNewArrivals(items);

        if (store.getInt("notify_enabled", 1) != 1) return;
        boolean soundOn = store.getInt("notify_sound", 1) == 1;
        boolean popupOn = store.getInt("notify_popup", 1) == 1;
        boolean sysOn = store.getInt("notify_sysbar", 1) == 1;

        appendLog("info", "新邮件提醒", "新到 " + items.size() + " 封："
                + items.get(0).sender + "｜" + items.get(0).subject + (inForeground ? "" : "（后台）"));

        if (inForeground) {
            // 前台：直接播放器响铃 + 弹窗；同时发一条静默计数通知，驱动桌面图标数字角标（不会双重响铃）
            String playRes = soundOn ? AlertNotifier.playSound(this, ui) : "铃声开关已关闭";
            appendLog("info", "新邮件提醒", playRes);
            if (popupOn) {
                showNewMailPopup(items);
            }
            if (sysOn && AlertNotifier.notificationsEnabled(this)) {
                AlertNotifier.postNotification(this, items, false, store.getInt("new_mail_unread", 0));
            }
        } else {
            // 后台：优先走系统高优先级通知（自带铃声与震动、桌面角标），没开通知权限时用铃声兜底
            if (sysOn && AlertNotifier.notificationsEnabled(this)) {
                AlertNotifier.postNotification(this, items, soundOn, store.getInt("new_mail_unread", 0));
            } else if (soundOn) {
                AlertNotifier.playSound(this, ui);
            }
        }
    }

    private void refreshNewMailBadge() {
        if (bNewMail == null || store == null) return;
        int n = store.getInt("new_mail_unread", 0);
        bNewMail.setText("新邮件 " + n);
        bNewMail.setBackground(roundBg(n > 0 ? "#DC2626" : "#1E40AF", 8));
        bNewMail.setTextColor(Color.WHITE);
        AlertNotifier.syncBadge(this, n);
    }

    private void recordNewArrivals(List<Engine.MailItem> items) {
        int unread = store.getInt("new_mail_unread", 0) + items.size();
        store.setInt("new_mail_unread", unread);
        org.json.JSONArray old = store.getRecentNewItems();
        org.json.JSONArray merged = new org.json.JSONArray();
        List<Engine.MailItem> all = new ArrayList<>(items);
        // 新的排在最前
        if (old != null) {
            for (int i = 0; i < old.length(); i++) {
                Engine.MailItem m = mailFromJson(old.optJSONObject(i));
                if (m != null) all.add(m);
            }
        }
        int cap = Math.min(all.size(), 100);
        for (int i = 0; i < cap; i++) merged.put(mailToJson(all.get(i)));
        store.saveRecentNewItems(merged);
        refreshNewMailBadge();
    }

    private static org.json.JSONObject mailToJson(Engine.MailItem it) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("key", it.key).put("accountId", it.accountId).put("accountLabel", it.accountLabel)
                    .put("provider", it.provider).put("shade", it.shade).put("panel", it.panel)
                    .put("folder", it.folder).put("uid", it.uid).put("sender", it.sender)
                    .put("senderName", it.senderName).put("subject", it.subject)
                    .put("date", it.date).put("snippet", it.snippet);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static Engine.MailItem mailFromJson(org.json.JSONObject o) {
        if (o == null) return null;
        Engine.MailItem it = new Engine.MailItem();
        it.key = o.optString("key"); it.accountId = o.optString("accountId");
        it.accountLabel = o.optString("accountLabel"); it.provider = o.optString("provider");
        it.shade = o.optInt("shade"); it.panel = o.optString("panel", Store.PANELS[1]);
        it.folder = o.optString("folder"); it.uid = o.optString("uid");
        it.sender = o.optString("sender"); it.senderName = o.optString("senderName");
        it.subject = o.optString("subject"); it.date = o.optString("date"); it.snippet = o.optString("snippet");
        return it;
    }

    private void openArrivalItem(Engine.MailItem it, AlertDialog dialog) {
        if (dialog != null) dialog.dismiss();
        int idx = 1;
        for (int k = 0; k < Store.PANELS.length; k++) if (Store.PANELS[k].equals(it.panel)) idx = k;
        switchPanel(idx);
        openMailDetail(it);
    }

    private void showNewMailCenterDialog() {
        final AlertDialog[] ref = new AlertDialog[1];
        LinearLayout box = vbox();
        box.setPadding(dp(14), dp(6), dp(14), dp(6));
        org.json.JSONArray arr = store.getRecentNewItems();
        final List<Engine.MailItem> list = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                Engine.MailItem m = mailFromJson(arr.optJSONObject(i));
                if (m != null) list.add(m);
            }
        }
        if (list.isEmpty()) {
            box.addView(label("目前还没有新邮件记录。\n\n新到的非黑名单邮件会自动累计在这里和顶部的「新邮件 N」里。", 14, "#64748B", false));
        } else {
            box.addView(label("最近收到的新邮件（点任意一封看全文）：", 13, "#475569", false));
            for (Engine.MailItem it : list) {
                LinearLayout row = vbox();
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                row.setBackground(roundBg("#F8FAFC", 8));
                String tag = AlertNotifier.categoryLabel(it.panel);
                String tagColor = Store.PANELS[0].equals(it.panel) ? "#7C3AED"
                        : (Store.PANELS[1].equals(it.panel) ? "#15803D" : "#B45309");
                row.addView(label("[" + tag + "] " + it.accountLabel + "　" + shortDate(it.date), 12, tagColor, true));
                TextView who = label(it.senderName == null || it.senderName.trim().isEmpty() ? it.sender : it.senderName.trim(), 14, "#111827", true);
                who.setSingleLine(true); who.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(who);
                TextView sub = label(it.subject == null || it.subject.isEmpty() ? "（无主题）" : it.subject, 13, "#334155", false);
                sub.setSingleLine(true); sub.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(sub);
                LinearLayout.LayoutParams rp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rp.topMargin = dp(8);
                row.setOnClickListener(v -> openArrivalItem(it, ref[0]));
                box.addView(row, rp);
            }
        }
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        ref[0] = new AlertDialog.Builder(this)
                .setTitle("新邮件记录")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .setPositiveButton("清空记录", (d, w) -> {
                    store.saveRecentNewItems(new org.json.JSONArray());
                    store.setInt("new_mail_unread", 0);
                    AlertNotifier.clearNotification(this);
                    refreshNewMailBadge();
                })
                .show();
        // 打开查看即视为已读：清零新邮件角标并清掉通知栏旧通知
        store.setInt("new_mail_unread", 0);
        AlertNotifier.clearNotification(this);
        refreshNewMailBadge();
    }

    private void showNewMailPopup(List<Engine.MailItem> items) {
        try {
            if (newMailDialog != null && newMailDialog.isShowing()) newMailDialog.dismiss();
            LinearLayout box = vbox();
            box.setPadding(dp(14), dp(4), dp(14), dp(4));
            box.addView(label("本次收到 " + items.size() + " 封新邮件，点任意一封可直接查看全文：", 13, "#475569", false));

            int maxShow = Math.min(items.size(), 20);
            for (int i = 0; i < maxShow; i++) {
                final Engine.MailItem it = items.get(i);
                LinearLayout row = vbox();
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                row.setBackground(roundBg("#F8FAFC", 8));
                String tag = AlertNotifier.categoryLabel(it.panel);
                String tagColor = Store.PANELS[0].equals(it.panel) ? "#7C3AED"
                        : (Store.PANELS[1].equals(it.panel) ? "#15803D" : "#B45309");
                row.addView(label("[" + tag + "] " + it.accountLabel, 12, tagColor, true));
                String who = it.senderName == null || it.senderName.trim().isEmpty() ? it.sender : it.senderName.trim();
                TextView tSender = label(who, 14, "#111827", true);
                tSender.setSingleLine(true);
                tSender.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(tSender);
                TextView tSubj = label(it.subject == null || it.subject.isEmpty() ? "（无主题）" : it.subject, 13, "#334155", false);
                tSubj.setSingleLine(true);
                tSubj.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(tSubj);
                LinearLayout.LayoutParams rp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rp.topMargin = dp(8);
                row.setOnClickListener(v -> {
                    if (newMailDialog != null) newMailDialog.dismiss();
                    int idx = 1;
                    for (int k = 0; k < Store.PANELS.length; k++) if (Store.PANELS[k].equals(it.panel)) idx = k;
                    switchPanel(idx);
                    openMailDetail(it);
                });
                box.addView(row, rp);
            }
            if (items.size() > maxShow) box.addView(label("…其余 " + (items.size() - maxShow) + " 封请在列表中查看", 12, "#64748B", false));
            ScrollView sv = new ScrollView(this);
            sv.addView(box);

            newMailDialog = new AlertDialog.Builder(this)
                    .setTitle("收到 " + items.size() + " 封新邮件")
                    .setView(sv)
                    .setNegativeButton("知道了", null)
                    .setPositiveButton("查看邮件", (d, w) -> {
                        Engine.MailItem it = items.get(0);
                        int idx = 1;
                        for (int k = 0; k < Store.PANELS.length; k++) if (Store.PANELS[k].equals(it.panel)) idx = k;
                        switchPanel(idx);
                        openMailDetail(it);
                    })
                    .show();
        } catch (Exception ignored) {
        }
    }

    private android.widget.CheckBox alertCheckBox(String text, String key, int def, Runnable onChanged) {
        android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setText(text);
        cb.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f * fontMul());
        cb.setTextColor(Color.parseColor("#111827"));
        cb.setMinHeight(0);
        cb.setMinimumHeight(0);
        cb.setMinimumWidth(0);
        cb.setChecked(store.getInt(key, def) == 1);
        cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
            store.setInt(key, isChecked ? 1 : 0);
            refreshAlertButton();
            if (onChanged != null) onChanged.run();
        });
        return cb;
    }

    private void showAlertSettingsDialog() {
        LinearLayout form = vbox();
        form.setPadding(dp(16), dp(6), dp(16), dp(8));

        final android.widget.CheckBox cbMaster = alertCheckBox("启用新邮件到达提醒（总开关）", "notify_enabled", 1, null);
        form.addView(cbMaster);
        final android.widget.CheckBox cbSound = alertCheckBox("响铃声（静音或通知音量为0时自动用闹钟音量兜底）", "notify_sound", 1, null);
        form.addView(cbSound);
        final android.widget.CheckBox cbPopup = alertCheckBox("弹出提醒弹框（软件在前台时弹出，可直接点开看信）", "notify_popup", 1, null);
        form.addView(cbPopup);
        final android.widget.CheckBox cbSys = alertCheckBox("显示系统通知栏消息（软件切后台时收到通知）", "notify_sysbar", 1, null);
        form.addView(cbSys);

        Runnable syncSubState = () -> {
            boolean m = cbMaster.isChecked();
            cbSound.setEnabled(m); cbSound.setAlpha(m ? 1f : 0.45f);
            cbPopup.setEnabled(m); cbPopup.setAlpha(m ? 1f : 0.45f);
            cbSys.setEnabled(m); cbSys.setAlpha(m ? 1f : 0.45f);
        };
        syncSubState.run();
        cbMaster.setOnCheckedChangeListener((b, checked) -> {
            store.setInt("notify_enabled", checked ? 1 : 0);
            refreshAlertButton();
            syncSubState.run();
        });

        form.addView(label("提醒范围（黑名单永远进垃圾箱，绝不提醒、不计新邮件数）：", 12.5f, "#475569", false));
        android.widget.RadioGroup rg = new android.widget.RadioGroup(this);
        android.widget.RadioButton rbImportant = new android.widget.RadioButton(this);
        rbImportant.setId(101);
        rbImportant.setText("只提醒白名单 + 码箱（灰箱广告也不提醒）");
        rbImportant.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f * fontMul());
        rbImportant.setTextColor(Color.parseColor("#1F2937"));
        android.widget.RadioButton rbAll = new android.widget.RadioButton(this);
        rbAll.setId(102);
        rbAll.setText("码箱 + 白箱 + 灰箱都提醒（只屏蔽黑名单，推荐）");
        rbAll.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f * fontMul());
        rbAll.setTextColor(Color.parseColor("#1F2937"));
        rg.addView(rbAll);
        rg.addView(rbImportant);
        rg.check(store.getInt("notify_scope_v2", 0) == 0 ? 102 : 101);
        rg.setOnCheckedChangeListener((group, checkedId) -> store.setInt("notify_scope_v2", checkedId == 102 ? 0 : 1));
        form.addView(rg);

        form.addView(label("最近检查：" + lastCheckSummary
                + "　未读新邮件：" + store.getInt("new_mail_unread", 0)
                + " 封　总开关：" + (store.getInt("notify_enabled", 1) == 1 ? "开" : "关")
                + "　范围：" + (store.getInt("notify_scope_v2", 0) == 0 ? "非黑名单全部" : "仅白+码")
                + "　间隔：" + store.getInt("interval_sec", 60) + "s", 11.5f, "#64748B", false));

        final int[] intervals = {30, 60, 120, 300};
        final String[] intervalNames = {"30 秒", "1 分钟", "2 分钟", "5 分钟"};
        Button bInterval = button("自动检查间隔：当前 " + store.getInt("interval_sec", 60) + " 秒（点按切换）", "#1D4ED8", "#EFF6FF");
        bInterval.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13 * fontMul());
        bInterval.setOnClickListener(v -> {
            int cur = store.getInt("interval_sec", 60);
            int next = 60;
            for (int i = 0; i < intervals.length; i++) if (intervals[i] == cur) next = intervals[(i + 1) % intervals.length];
            store.setInt("interval_sec", next);
            String nm = String.valueOf(next) + " 秒";
            for (int i = 0; i < intervals.length; i++) if (intervals[i] == next) nm = intervalNames[i];
            bInterval.setText("自动检查间隔：当前 " + nm + "（点按切换）");
            scheduleScan();
            Toast.makeText(this, "已改为每 " + nm + " 自动检查一次", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams biLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(40));
        biLp.topMargin = dp(8);
        form.addView(bInterval, biLp);

        permStatusText = label("", 12, "#B45309", false);
        LinearLayout.LayoutParams psLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        psLp.topMargin = dp(10);
        form.addView(permStatusText, psLp);
        updatePermStatusText();

        Button bGrant = button("开启系统通知权限", "#0D9488", "#E6F7F4");
        bGrant.setOnClickListener(v -> {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1005); } catch (Exception ignored) {}
            }
            AlertNotifier.openNotificationSettings(this);
            ui.postDelayed(this::updatePermStatusText, 1500);
        });
        LinearLayout.LayoutParams bgLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(36));
        bgLp.topMargin = dp(8);
        form.addView(bGrant, bgLp);

        LinearLayout badgeRow = hbox();
        badgeRow.setPadding(0, dp(8), 0, 0);
        Button bBadgeTest = button("测试桌面角标（3）", "#6D28D9", "#F3E8FF");
        bBadgeTest.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12 * fontMul());
        bBadgeTest.setOnClickListener(v -> {
            String res = BadgeCompat.setBadge(this, 3);
            AlertNotifier.setLastBadgeDiag(res);
            updatePermStatusText();
            Toast.makeText(this, "已发送角标数字 3，请回桌面看图标", Toast.LENGTH_SHORT).show();
        });
        Button bBadgeClear = button("清除角标（0）", "#475569", "#F1F5F9");
        bBadgeClear.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12 * fontMul());
        bBadgeClear.setOnClickListener(v -> {
            String res = BadgeCompat.setBadge(this, 0);
            AlertNotifier.setLastBadgeDiag(res);
            updatePermStatusText();
            Toast.makeText(this, "已清除桌面角标", Toast.LENGTH_SHORT).show();
        });
        badgeRow.addView(bBadgeTest, new LinearLayout.LayoutParams(0, sh(36), 1f));
        LinearLayout.LayoutParams bcLp = new LinearLayout.LayoutParams(0, sh(36), 1f);
        bcLp.setMarginStart(dp(8));
        badgeRow.addView(bBadgeClear, bcLp);
        form.addView(badgeRow);

        ScrollView sv = new ScrollView(this);
        sv.addView(form);

        // 固定底部操作区：不随上方选项滚动，打开「提醒」就能直接看到
        LinearLayout container = vbox();
        container.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bottomArea = vbox();
        bottomArea.setPadding(dp(16), dp(4), dp(16), dp(4));
        alertVolText = label(AlertNotifier.volumeSummary(this), 12, "#475569", false);
        bottomArea.addView(alertVolText);

        LinearLayout testRow = hbox();
        Button bTest = button("试听铃声", "#FFFFFF", "#2563EB");
        Button bSim = button("模拟测试", "#FFFFFF", "#7C3AED");
        Button bVol = button("调大音量", "#B45309", "#FEF3C7");
        for (Button b : new Button[]{bTest, bSim, bVol}) {
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f * fontMul());
            b.setPadding(dp(4), 0, dp(4), 0);
        }
        bTest.setOnClickListener(v -> {
            store.setInt("notify_sound", 1);
            cbSound.setChecked(true);
            String res = AlertNotifier.playSound(this, ui);
            if (alertVolText != null) alertVolText.setText(AlertNotifier.volumeSummary(this) + "\n播放结果：" + res);
            Toast.makeText(this, res, Toast.LENGTH_SHORT).show();
        });
        final AlertDialog[] dlgRef = new AlertDialog[1];
        bSim.setOnClickListener(v -> {
            store.setInt("notify_enabled", 1);
            cbMaster.setChecked(true);
            Engine.MailItem sample = new Engine.MailItem();
            sample.key = "test|" + System.currentTimeMillis();
            sample.accountId = ""; sample.accountLabel = "测试提醒";
            sample.provider = "QQ"; sample.panel = Store.PANELS[1]; sample.folder = "INBOX"; sample.uid = "0";
            sample.sender = "test@example.com"; sample.senderName = "新邮件提醒测试";
            sample.subject = "这是一封测试提醒邮件，能听到声音说明已生效";
            sample.date = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).format(new java.util.Date());
            sample.snippet = "测试正文：声音与弹窗正常。";
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            handleNewArrivals(new ArrayList<>(Arrays.asList(sample)));
        });
        bVol.setOnClickListener(v -> {
            try {
                android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
                am.adjustStreamVolume(android.media.AudioManager.STREAM_NOTIFICATION, android.media.AudioManager.ADJUST_UNMUTE, android.media.AudioManager.FLAG_SHOW_UI);
                am.adjustStreamVolume(android.media.AudioManager.STREAM_NOTIFICATION, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI);
            } catch (Exception e) {
                Toast.makeText(this, "请直接按手机侧面音量键调大音量", Toast.LENGTH_SHORT).show();
            }
            ui.postDelayed(() -> { if (alertVolText != null) alertVolText.setText(AlertNotifier.volumeSummary(this)); }, 800);
        });
        testRow.addView(bTest, new LinearLayout.LayoutParams(0, sh(40), 1f));
        LinearLayout.LayoutParams simLp = new LinearLayout.LayoutParams(0, sh(40), 1f);
        simLp.setMarginStart(dp(8));
        testRow.addView(bSim, simLp);
        LinearLayout.LayoutParams bvLp = new LinearLayout.LayoutParams(0, sh(40), 1f);
        bvLp.setMarginStart(dp(8));
        testRow.addView(bVol, bvLp);

        LinearLayout.LayoutParams trLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.topMargin = dp(6);
        bottomArea.addView(testRow, trLp);
        container.addView(bottomArea);

        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("新邮件提醒设置（v" + appVersionName() + "）")
                .setView(container)
                .setPositiveButton("完成", null)
                .setOnDismissListener(dlg -> { permStatusText = null; alertVolText = null; refreshAlertButton(); })
                .show();
        dlgRef[0] = d;
    }

    // ---------- 回复邮件与附件 ----------
    private void startReplySelected() {
        Engine.MailItem it = findSelected();
        if (it == null) {
            Toast.makeText(this, "请先点击列表中的一封邮件（也可直接点「回复此邮件」）", Toast.LENGTH_SHORT).show();
            return;
        }
        startReplyForItem(it);
    }

    private void startReplyForItem(Engine.MailItem it) {
        replyAttUris.clear();
        replyAttNames.clear();
        replyAttSizes.clear();
        activeReplyCtx = null;
        ReplySupport.ReplyContext cached = bodyCache.get(it.key);
        if (cached != null) {
            showReplyDialog(it, cached, null);
            return;
        }
        Toast.makeText(this, "正在读取原邮件，请稍候…", Toast.LENGTH_SHORT).show();
        // 独立后台线程读取回复上下文，不排队在整库同步任务后面
        new Thread(() -> {
            ReplySupport.ReplyContext ctx = null;
            String err = null;
            try {
                ctx = engine.fetchReplyContext(it.accountId, it.folder, it.uid);
                if (ctx != null) bodyCache.put(it.key, ctx);
            } catch (Exception e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final ReplySupport.ReplyContext fCtx = ctx;
            final String fErr = err;
            ui.post(() -> {
                if (!isFinishing()) showReplyDialog(it, fCtx, fErr);
            });
        }, "MailGuard-Reply-Fetch").start();
    }

    private void showReplyDialog(Engine.MailItem it, ReplySupport.ReplyContext ctx, String loadErr) {
        activeReplyCtx = ctx;
        org.json.JSONObject accObj = store.getAccount(it.accountId);
        String accUser = accObj != null ? accObj.optString("username") : "";
        String fromDisp = ReplySupport.fromAddressFor(it.provider, accUser,
                ctx != null ? ctx.loginUser : "", ctx != null ? ctx.deliveredTo : "", ctx != null ? ctx.toHeader : "");

        LinearLayout form = vbox();
        form.setPadding(dp(16), dp(8), dp(16), dp(8));
        form.addView(label("发件账号：" + it.accountLabel + "   <" + fromDisp + ">", 12.5f, "#64748B", false));
        form.addView(label("收件人（多个地址用逗号分隔）", 12.5f, "#334155", true));
        replyToInput = new EditText(this);
        replyToInput.setSingleLine(true);
        replyToInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f * fontMul());
        replyToInput.setText(ctx != null && !ctx.to.isEmpty() ? ctx.to : it.sender);
        replyToInput.setInputType(android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        form.addView(replyToInput);

        form.addView(label("主题", 12.5f, "#334155", true));
        replySubjInput = new EditText(this);
        replySubjInput.setSingleLine(true);
        replySubjInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f * fontMul());
        replySubjInput.setText(ctx != null && !ctx.subject.isEmpty() ? ctx.subject : ReplySupport.replySubject(it.subject));
        form.addView(replySubjInput);

        form.addView(label("回复内容（上方直接输入，下方引用原文可删减）", 12.5f, "#334155", true));
        replyBodyInput = new EditText(this);
        replyBodyInput.setMinLines(7);
        replyBodyInput.setGravity(Gravity.TOP | Gravity.START);
        replyBodyInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f * fontMul());
        String quote = ctx != null
                ? ReplySupport.formatQuote(ctx.origFrom, ctx.origDate, ctx.origSubject, ctx.body)
                : ReplySupport.formatQuote(it.senderName.isEmpty() ? it.sender : it.senderName + " <" + it.sender + ">",
                        it.date, it.subject, it.snippet);
        replyBodyInput.setText(quote);
        replyBodyInput.setSelection(0);
        form.addView(replyBodyInput);

        // 附件管理行
        LinearLayout attRow = hbox();
        attRow.setGravity(Gravity.CENTER_VERTICAL);
        Button bAdd = button("添加文件", "#1D4ED8", "#EFF6FF");
        bAdd.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(intent, REQ_ATTACH);
        });
        Button bClear = button("清空", "#475569", "#F1F5F9");
        bClear.setOnClickListener(v -> {
            replyAttUris.clear();
            replyAttNames.clear();
            replyAttSizes.clear();
            updateReplyAttSummary();
        });
        attRow.addView(bAdd);
        attRow.addView(bClear);
        form.addView(attRow);
        replyAttSummary = label("", 11, "#64748B", false);
        replyAttSummary.setPadding(0, 8, 0, 4);
        replyAttSummary.setOnClickListener(v -> showRemoveAttachmentDialog());
        form.addView(replyAttSummary);
        updateReplyAttSummary();

        form.addView(label(loadErr == null
                ? "发送按钮固定在本窗口右下角；回复会关联原邮件会话。"
                : "完整引用读取失败（" + loadErr + "），已用现有摘要填充，可直接发送。",
                10, loadErr == null ? "#2563EB" : "#B45309", false));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("回复邮件")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("发送回复", null) // 先置 null 防止点击即自动关闭窗口
                .create();
        dlg.show();
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(
                v -> performSendReply(it, dlg, ctx));
    }

    private void updateReplyAttSummary() {
        if (replyAttSummary == null) return;
        if (replyAttUris.isEmpty()) {
            replyAttSummary.setText("未添加附件（支持文档 / 图片 / 压缩包，总大小上限 18MB）");
            replyAttSummary.setTextColor(Color.parseColor("#64748B"));
            return;
        }
        long total = 0;
        for (Long s : replyAttSizes) total += s;
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < replyAttNames.size() && i < 3; i++) {
            if (i > 0) names.append("、");
            names.append(replyAttNames.get(i));
        }
        if (replyAttNames.size() > 3) names.append(" 等");
        boolean over = total > ReplySupport.MAX_ATTACHMENT_BYTES;
        replyAttSummary.setText("共 " + replyAttNames.size() + " 个附件（约 "
                + String.format(Locale.US, "%.2f", total / (1024.0 * 1024.0)) + "MB）：" + names
                + (over ? "\n已超 18MB 上限，请点此处移除部分附件！" : "\n点这里选择移除某个附件"));
        replyAttSummary.setTextColor(Color.parseColor(over ? "#DC2626" : "#1D4ED8"));
    }

    private void showRemoveAttachmentDialog() {
        if (replyAttNames.isEmpty()) {
            Toast.makeText(this, "尚未添加附件", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[replyAttNames.size()];
        for (int i = 0; i < items.length; i++) {
            long s = replyAttSizes.get(i);
            items[i] = replyAttNames.get(i) + "  (" + (s / 1024) + " KB)";
        }
        final boolean[] checked = new boolean[items.length];
        new AlertDialog.Builder(this)
                .setTitle("选择要移除的附件")
                .setMultiChoiceItems(items, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setNegativeButton("取消", null)
                .setPositiveButton("移除所选", (d, w) -> {
                    for (int i = items.length - 1; i >= 0; i--) {
                        if (checked[i]) {
                            replyAttUris.remove(i);
                            replyAttNames.remove(i);
                            replyAttSizes.remove(i);
                        }
                    }
                    updateReplyAttSummary();
                })
                .show();
    }

    private void appendAttachmentUri(Uri uri) {
        String key = uri.toString();
        for (Uri u : replyAttUris) if (u.toString().equals(key)) return;
        String name = null;
        long size = 0;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.trim().isEmpty()) name = uri.getLastPathSegment() == null ? "附件" : uri.getLastPathSegment();
        replyAttUris.add(uri);
        replyAttNames.add(name);
        replyAttSizes.add(size);
    }

    private byte[] readAttachmentBytes(Uri uri) throws java.io.IOException {
        InputStream is = getContentResolver().openInputStream(uri);
        if (is == null) throw new java.io.IOException("无法读取所选附件文件");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[65536];
        int n;
        try {
            while ((n = is.read(tmp)) != -1) {
                if (buf.size() + n > ReplySupport.MAX_ATTACHMENT_BYTES) {
                    throw new java.io.IOException("单个附件超过 18MB 上限，请压缩或分批发送");
                }
                buf.write(tmp, 0, n);
            }
        } finally {
            is.close();
        }
        return buf.toByteArray();
    }

    private void performSendReply(Engine.MailItem it, AlertDialog dlg, ReplySupport.ReplyContext ctx) {
        final String toText = replyToInput.getText().toString().trim();
        final String subject = replySubjInput.getText().toString().trim();
        final String body = replyBodyInput.getText().toString();
        if (ReplySupport.parseRecipients(toText).isEmpty()) {
            Toast.makeText(this, "请填写正确的收件人邮箱地址", Toast.LENGTH_SHORT).show();
            return;
        }
        long estimated = 0;
        for (Long s : replyAttSizes) estimated += s;
        if (estimated > ReplySupport.MAX_ATTACHMENT_BYTES) {
            Toast.makeText(this, "附件总大小超过 18MB，请移除部分附件后再发送", Toast.LENGTH_LONG).show();
            return;
        }
        final List<Uri> uris = new ArrayList<>(replyAttUris);
        final List<String> names = new ArrayList<>(replyAttNames);
        final Button sendBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        sendBtn.setEnabled(false);
        sendBtn.setText("发送中…");
        Toast.makeText(this, "正在发送回复（带附件时多等几秒）…", Toast.LENGTH_SHORT).show();

        new Thread(() -> {
            try {
                List<ReplySupport.Attachment> atts = new ArrayList<>();
                long total = 0;
                for (int i = 0; i < uris.size(); i++) {
                    byte[] data = readAttachmentBytes(uris.get(i));
                    total += data.length;
                    if (total > ReplySupport.MAX_ATTACHMENT_BYTES) {
                        throw new java.io.IOException("附件总大小超过 18MB 上限，请分批发送或先压缩");
                    }
                    String mime = getContentResolver().getType(uris.get(i));
                    atts.add(new ReplySupport.Attachment(names.get(i), mime, data));
                }
                ReplySupport.validateAttachmentSizes(atts);
                final String fromAddr = engine.sendReply(it.accountId, toText, subject, body, ctx, atts);
                ui.post(() -> {
                    if (!dlg.isShowing()) return;
                    appendLog("info", it.accountLabel, "已回复邮件给 " + toText + "（发件箱：" + fromAddr + "）");
                    Toast.makeText(this, "已从 " + fromAddr + " 发送回复", Toast.LENGTH_LONG).show();
                    dlg.dismiss();
                });
            } catch (Exception e) {
                final String err = e.getMessage() == null ? e.toString() : e.getMessage();
                ui.post(() -> {
                    if (!dlg.isShowing()) return;
                    sendBtn.setEnabled(true);
                    sendBtn.setText("发送回复");
                    appendLog("error", it.accountLabel, "回复发送失败：" + err);
                    new AlertDialog.Builder(this)
                            .setTitle("回复发送失败（正文和附件已保留）")
                            .setMessage(err)
                            .setPositiveButton("知道了", null)
                            .show();
                });
            }
        }, "MailGuard-Reply-Send").start();
    }

    // ---------- 手动操作 ----------
    private void onManualAction(String category) {
        Engine.MailItem it = findSelected();
        if (it == null) {
            Toast.makeText(this, "请先点击列表中的一封邮件（弹出详情后再点分类也可以）", Toast.LENGTH_SHORT).show();
            return;
        }
        onManualActionFor(it, category);
    }

    private void onManualActionFor(Engine.MailItem it, String category) {
        new AlertDialog.Builder(this)
                .setTitle("确认人工分类")
                .setMessage("将发件人 " + it.sender + " 加入【" + Classifier.categoryName(category) + "】？\n\n"
                        + "• 覆盖本机名单记录（本软件全部账号共用）\n• 当前邮件移动到对应文件夹\n• 以后该发件人的新邮件按新分类处理\n（注意：电脑或另一台手机的名单各自独立，需同步后才一致）")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> {
                    Toast.makeText(this, "正在加入" + Classifier.categoryName(category) + "…", Toast.LENGTH_SHORT).show();
                    runTask(() -> {
                        boolean ok = engine.manualAction(it, category);
                        if (ok) {
                            engine.loadPanels();
                            if (customFolder != null) engine.loadCustomFolder(customFolder, accountFilterId);
                            runOnUiThread(() -> {
                                if (!destroyed) Toast.makeText(this, "已加入" + Classifier.categoryName(category)
                                        + "，归拢 " + engine.lastManualGathered + " 封，并已推送名单到电脑", Toast.LENGTH_SHORT).show();
                            });
                        } else {
                            runOnUiThread(() -> {
                                if (!destroyed) Toast.makeText(this, "加入失败：网络或服务器未响应，请稍后重试（详情见日志）", Toast.LENGTH_LONG).show();
                            });
                        }
                    });
                })
                .show();
    }

    private void onDeleteSelected() {
        if (customFolder != null) return;
        List<Engine.MailItem> chosen = new ArrayList<>();
        for (Engine.MailItem it : currentItems()) if (checkedKeys.contains(it.key)) chosen.add(it);
        if (chosen.isEmpty()) {
            Toast.makeText(this, "请先勾选要删除的邮件（点邮件左侧的方框）", Toast.LENGTH_SHORT).show();
            return;
        }
        final String panelKey = Store.PANELS[currentPanel];
        new AlertDialog.Builder(this)
                .setTitle("⚠️ 永久删除二次确认")
                .setMessage("即将永久删除 " + chosen.size() + " 封邮件，无法恢复！确定继续吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("永久删除", (d, w) -> runTask(() -> {
                    java.util.Set<String> removed = new java.util.HashSet<>();
                    int n = engine.deleteSelected(chosen, removed);
                    checkedKeys.removeAll(removed);
                    runOnUiThread(() -> {
                        List<Engine.MailItem> cur = panels.get(panelKey);
                        if (cur != null) {
                            List<Engine.MailItem> kept = new ArrayList<>();
                            for (Engine.MailItem it : cur) if (!removed.contains(it.key)) kept.add(it);
                            panels.put(panelKey, kept);
                        }
                        if (removed.contains(selectedKey)) selectedKey = null;
                        refreshTabs();
                        renderList();
                        Toast.makeText(MainActivity.this, "已删除 " + n + " 封" + (n < chosen.size() ? "（部分失败请看日志）" : ""), Toast.LENGTH_LONG).show();
                    });
                }))
                .show();
    }

    private Engine.MailItem findSelected() {
        for (Engine.MailItem it : currentItems()) if (it.key.equals(selectedKey)) return it;
        return null;
    }

    // ---------- 账号管理 ----------
    private void showAccountDialog() {
        LinearLayout form = vbox();
        form.setPadding(dp(14), dp(8), dp(14), dp(8));

        // 顶部：账号统一导入（免逐个录入）
        LinearLayout syncBox = vbox();
        syncBox.setBackground(roundBg("#EFF6FF", 12));
        syncBox.setPadding(dp(12), dp(10), dp(12), dp(12));
        syncBox.addView(label("账号一键同步（不用逐个输授权码）", 14, "#1D4ED8", true));
        syncBox.addView(label("把电脑已登录好的邮箱和黑白灰名单直接搬到手机", 11, "#475569", false));

        Button bLan = button("从电脑一键同步（同一 Wi-Fi）", "#FFFFFF", "#2563EB");
        bLan.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13 * fontMul());
        bLan.setOnClickListener(v -> {
            if (currentAccountDialog != null) currentAccountDialog.dismiss();
            showLanSyncDialog();
        });
        LinearLayout.LayoutParams bLanLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(42));
        bLanLp.topMargin = dp(8);
        syncBox.addView(bLan, bLanLp);

        Button bPkg = button("从同步包文件导入（微信 / LanDrop）", "#1D4ED8", "#FFFFFF");
        bPkg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13 * fontMul());
        bPkg.setOnClickListener(v -> {
            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            try {
                startActivityForResult(it, REQ_SYNC_PKG);
            } catch (Exception e) {
                Toast.makeText(this, "无法打开文件选择器：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams bPkgLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(40));
        bPkgLp.topMargin = dp(8);
        syncBox.addView(bPkg, bPkgLp);

        syncBox.addView(label("提示：电脑端打开【安卓版下载】点底部【同步账号到手机】，手机与本电脑同一 Wi-Fi 时选第一项最省事；不在同一网络就用电脑导出的 zip 同步包通过微信传过来导入。", 10, "#64748B", false));
        form.addView(syncBox, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        form.addView(label("手动添加单个邮箱（备用）", 13, "#334155", true));
        Spinner sp = new Spinner(this);
        sp.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"QQ", "Gmail", "YahooJP"}));
        form.addView(label("邮箱类型", 11, "#64748B", true));
        form.addView(sp);
        EditText alias = new EditText(this);
        alias.setHint("账号标识（如 QQ-账号1，可留空）");
        form.addView(alias);
        EditText user = new EditText(this);
        user.setHint("完整邮箱地址");
        user.setInputType(android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        form.addView(user);
        EditText code = new EditText(this);
        code.setHint("授权码 / 应用专用密码（禁止登录密码）");
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(code);
        CheckBox enabled = new CheckBox(this);
        enabled.setText("启用");
        enabled.setChecked(true);
        form.addView(enabled);
        form.addView(label("仅使用 QQ 授权码 / Gmail 应用专用密码 / Yahoo アプリパスワード。同类型可添加多个账号。",
                10, "#1E40AF", false));

        ScrollView accountScroll = new ScrollView(this);
        accountScroll.addView(form);
        AlertDialog.Builder accBuilder = new AlertDialog.Builder(this)
                .setTitle("账号管理")
                .setView(accountScroll)
                .setNeutralButton("已有账号", (d, w) -> showAccountList())
                .setNegativeButton("关闭", null)
                .setPositiveButton("添加账号", null);
        final AlertDialog accDialog = accBuilder.create();
        currentAccountDialog = accDialog;
        accDialog.setOnShowListener(d -> accDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String provider = sp.getSelectedItem().toString();
            String u = user.getText().toString().trim();
            String c = code.getText().toString().trim();
            if (!u.contains("@") || c.isEmpty()) {
                Toast.makeText(this, "请填写完整邮箱与授权码", Toast.LENGTH_SHORT).show();
                return;
            }
            for (org.json.JSONObject a : store.getAccounts()) {
                if (u.equalsIgnoreCase(a.optString("username"))) {
                    Toast.makeText(this, "该邮箱账号已存在，可用上方「一键同步」更新授权码", Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            store.addAccount(provider, alias.getText().toString(), u, c, enabled.isChecked());
            refreshAccountStrip();
            appendLog("info", "系统", "已添加账号 " + Store.preset(provider)[1] + " " + u);
            accDialog.dismiss();
            runSyncTask(() -> engine.syncAllAndLoad(), false);
        }));
        accDialog.show();
    }

    // ---------- 账号统一同步（从电脑免登录导入） ----------

    private void showLanSyncDialog() {
        final android.app.Dialog dlg = new android.app.Dialog(this);
        LinearLayout root = vbox();
        root.setBackground(roundBg("#FFFFFF", 16));
        root.setPadding(dp(16), dp(14), dp(16), dp(12));

        root.addView(label("从电脑一键同步账号", 17, "#111827", true));
        TextView sub = label("自动搜索同一 Wi-Fi 下的电脑，把邮箱账号（含授权码）和黑白灰名单搬过来", 11, "#64748B", false);
        sub.setPadding(0, dp(4), 0, dp(8));
        root.addView(sub);

        final TextView stTv = label("准备搜索…", 12, "#1D4ED8", false);
        stTv.setLineSpacing(dp(2), 1f);
        root.addView(stTv);

        ScrollView sv = new ScrollView(this);
        final LinearLayout foundBox = vbox();
        sv.addView(foundBox);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        svLp.topMargin = dp(8);
        svLp.bottomMargin = dp(8);
        root.addView(sv, svLp);

        LinearLayout bar = hbox();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        Button bAgain = button("重新搜索", "#1D4ED8", "#EFF6FF");
        Button bClose = button("关闭", "#FFFFFF", "#64748B");
        bar.addView(bAgain, new LinearLayout.LayoutParams(0, sh(42), 1f));
        LinearLayout.LayoutParams bcLp = new LinearLayout.LayoutParams(dp(96), sh(42));
        bcLp.setMarginStart(dp(10));
        bar.addView(bClose, bcLp);
        root.addView(bar, lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(46)));

        final SyncSupport.DiscoverySession[] sessRef = new SyncSupport.DiscoverySession[1];
        final java.util.LinkedHashMap<String, SyncSupport.PcTarget> targets = new java.util.LinkedHashMap<>();
        final java.util.HashSet<String> shownNames = new java.util.HashSet<>();
        final boolean[] connecting = new boolean[1];

        Runnable startSearch = new Runnable() {
            @Override public void run() {
                if (sessRef[0] != null) sessRef[0].cancel();
                targets.clear();
                shownNames.clear();
                foundBox.removeAllViews();
                TextView empty = label("正在发送搜索信号，请稍候（通常 1～3 秒出现电脑）…", 12, "#64748B", false);
                empty.setPadding(dp(4), dp(14), dp(4), dp(14));
                foundBox.addView(empty);
                connecting[0] = false;
                SyncSupport.DiscoverySession sess = new SyncSupport.DiscoverySession(new SyncSupport.DiscoveryListener() {
                    @Override public void onFound(SyncSupport.PcTarget t) {
                        ui.post(() -> {
                            if (destroyed || !dlg.isShowing() || connecting[0]) return;
                            boolean isNew = !targets.containsKey(t.key());
                            targets.put(t.key(), t);
                            if (!isNew || !shownNames.add(t.name)) return;
                            if (foundBox.getChildCount() == 1 && foundBox.getChildAt(0) instanceof TextView) {
                                foundBox.removeAllViews();
                            }
                            Button card = button("电脑：" + t.name + "\n" + t.addr.getHostAddress() + "   →  点这里同步账号到手机", "#1E3A8A", "#EFF6FF");
                            card.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                            card.setPadding(dp(14), dp(10), dp(12), dp(10));
                            LinearLayout.LayoutParams cp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                            cp.bottomMargin = dp(8);
                            foundBox.addView(card, cp);
                            card.setOnClickListener(v -> connectToPc(t));
                        });
                    }

                    @Override public void onStatus(String text) {
                        ui.post(() -> {
                            if (destroyed || !dlg.isShowing() || connecting[0]) return;
                            stTv.setText(text);
                        });
                    }
                });
                sessRef[0] = sess;
                new Thread(() -> sess.run(20000), "MG-LAN-Discover").start();
            }

            private void connectToPc(SyncSupport.PcTarget t) {
                connecting[0] = true;
                if (sessRef[0] != null) sessRef[0].cancel();
                stTv.setText("已向电脑「" + t.name + "」发出同步申请…\n\n请马上看电脑屏幕：在弹出的确认框里点击【是】允许发送，手机收到后自动导入。");
                new Thread(() -> {
                    try {
                        org.json.JSONObject bundle = SyncSupport.requestBundleFromPc(t, android.os.Build.MODEL);
                        SyncSupport.ApplyResult res = SyncSupport.applyBundle(store, bundle);
                        ui.post(() -> {
                            if (destroyed) return;
                            dlg.dismiss();
                            appendLog("info", "系统", "局域网同步成功：" + res.summary());
                            refreshAccountStrip();
                            Toast.makeText(MainActivity.this, "同步成功！" + res.summary() + "，正在自动收信…", Toast.LENGTH_LONG).show();
                            runSyncTask(() -> engine.syncAllAndLoad(), false);
                        });
                    } catch (Exception e) {
                        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                        ui.post(() -> {
                            if (destroyed || !dlg.isShowing()) return;
                            connecting[0] = false;
                            stTv.setText("本次未完成同步");
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("同步未完成")
                                    .setMessage(msg)
                                    .setPositiveButton("知道了", null)
                                    .show();
                        });
                    }
                }, "MG-LAN-Request").start();
            }
        };

        bAgain.setOnClickListener(v -> startSearch.run());
        bClose.setOnClickListener(v -> dlg.dismiss());
        dlg.setOnDismissListener(d -> {
            if (sessRef[0] != null) sessRef[0].cancel();
        });
        dlg.setContentView(root);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        }
        dlg.show();
        if (w != null) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            w.setLayout((int) (dm.widthPixels * 0.93f), (int) (dm.heightPixels * 0.78f));
        }
        startSearch.run();
    }

    private void importSyncPackage(Uri uri) {
        Toast.makeText(this, "正在读取同步包…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                java.io.InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new Exception("无法打开所选文件");
                byte[] bytes;
                try (java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    int total = 0;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > 20 * 1024 * 1024) throw new Exception("所选文件过大，不是同步包");
                        bos.write(buf, 0, n);
                    }
                    bytes = bos.toByteArray();
                    in.close();
                }
                final org.json.JSONObject bundle = SyncSupport.parseSyncPackage(bytes);
                ui.post(() -> { if (!destroyed) showSyncBundleConfirm(bundle); });
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                ui.post(() -> {
                    if (destroyed) return;
                    new AlertDialog.Builder(this)
                            .setTitle("无法导入这个文件")
                            .setMessage(msg + "\n\n请确认选的是电脑端【同步到手机】窗口里导出的「账号同步包.zip」原文件（不要选别的压缩包）。\n\n小提示：微信里下载的 zip 可以直接在这里选中；如果文件管理器里看不到，用 LanDrop 把 zip 发到手机 Download 目录再选。")
                            .setPositiveButton("知道了", null)
                            .show();
                });
            }
        }, "MG-SyncPkg-Read").start();
    }

    private void showSyncBundleConfirm(org.json.JSONObject bundle) {
        StringBuilder sb = new StringBuilder();
        org.json.JSONArray arr = bundle.optJSONArray("accounts");
        int count = arr == null ? 0 : arr.length();
        sb.append("电脑「").append(bundle.optString("device", "")).append("」导出的同步包：\n\n");
        for (int i = 0; i < count && i < 12; i++) {
            org.json.JSONObject a = arr.optJSONObject(i);
            if (a != null) {
                sb.append("• ").append(a.optString("provider")).append("  ")
                        .append(a.optString("username")).append("\n");
            }
        }
        if (count > 12) sb.append("…共 ").append(count).append(" 个账号\n");
        sb.append("\n发件人名单：").append(bundle.optJSONObject("rules") != null ? bundle.optJSONObject("rules").length() : 0).append(" 条\n\n");
        sb.append("说明：同邮箱已存在的只更新授权码和备注，不会重复添加；手机上原有的其它账号也会保留。");

        new AlertDialog.Builder(this)
                .setTitle("确认导入账号与名单（共 " + count + " 个账号）")
                .setMessage(sb.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("导入并自动收信", (d, w) -> {
                    Toast.makeText(this, "正在导入并连接邮箱…", Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        try {
                            SyncSupport.ApplyResult res = SyncSupport.applyBundle(store, bundle);
                            ui.post(() -> {
                                if (destroyed) return;
                                appendLog("info", "系统", "同步包导入成功：" + res.summary());
                                refreshAccountStrip();
                                Toast.makeText(this, "导入完成：" + res.summary(), Toast.LENGTH_LONG).show();
                                runSyncTask(() -> engine.syncAllAndLoad(), false);
                            });
                        } catch (Exception e) {
                            ui.post(() -> {
                                if (!destroyed) Toast.makeText(this, "导入失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                            });
                        }
                    }, "MG-SyncPkg-Apply").start();
                })
                .show();
    }

    private void showAccountList() {
        List<org.json.JSONObject> accounts = store.getAccounts();
        if (accounts.isEmpty()) {
            Toast.makeText(this, "暂无账号", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[accounts.size()];
        for (int i = 0; i < accounts.size(); i++) {
            org.json.JSONObject a = accounts.get(i);
            names[i] = Engine.JSONObjectAcc.from(a).label() + " " + a.optString("username")
                    + (a.optBoolean("enabled", true) ? "（启用）" : "（停用）");
        }
        new AlertDialog.Builder(this)
                .setTitle("选择账号操作")
                .setItems(names, (d, which) -> {
                    org.json.JSONObject a = accounts.get(which);
                    String id = a.optString("id");
                    new AlertDialog.Builder(this)
                            .setTitle(Engine.JSONObjectAcc.from(a).label() + " " + a.optString("username"))
                            .setItems(new String[]{"启用 / 停用", "重连并扫描", "删除账号"},
                                    (dd, op) -> {
                                        if (op == 0) {
                                            org.json.JSONObject upd = new org.json.JSONObject();
                                            try {
                                                upd.put("enabled", !a.optBoolean("enabled", true));
                                            } catch (Exception ignored) {
                                            }
                                            store.updateAccount(id, upd);
                                            refreshAccountStrip();
                                        } else if (op == 1) {
                                            runTask(() -> engine.rescanAccount(id));
                                        } else {
                                            store.deleteAccount(id);
                                            refreshAccountStrip();
                                            appendLog("info", "系统", "已删除账号 " + a.optString("username"));
                                        }
                                    })
                            .setNegativeButton("取消", null).show();
                })
                .setNegativeButton("关闭", null).show();
    }

    // ---------- 名单管理 ----------
    private void showRulesDialog() {
        LinearLayout form = vbox();
        form.setPadding(20, 10, 20, 4);
        EditText sender = new EditText(this);
        sender.setHint("发件人邮箱，例如 service@example.com");
        form.addView(sender);
        Spinner cat = new Spinner(this);
        cat.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"码箱", "白箱", "黑名单", "灰箱"}));
        cat.setSelection(1);
        form.addView(cat);

        Button bPushRules = button("同步名单到电脑", "#0D9488", "#E6F7F4");
        bPushRules.setOnClickListener(v -> {
            Toast.makeText(this, "正在搜索电脑，电脑上弹出确认框时请点「允许」…", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    String r = SyncSupport.pushRulesToPc(store, 6000L);
                    runOnUiThread(() -> { if (!destroyed) Toast.makeText(this, r, Toast.LENGTH_LONG).show(); });
                } catch (Exception e) {
                    runOnUiThread(() -> { if (!destroyed) Toast.makeText(this, "名单推送失败：" + e.getMessage(), Toast.LENGTH_LONG).show(); });
                }
            }, "MG-PushRulesUi").start();
        });
        LinearLayout.LayoutParams prLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, sh(38));
        prLp.topMargin = dp(8);
        form.addView(bPushRules, prLp);

        new AlertDialog.Builder(this)
                .setTitle("全局名单管理（所有账号共用）")
                .setView(form)
                .setNeutralButton("查看 / 删除记录", (d, w) -> showRulesList())
                .setNegativeButton("关闭", null)
                .setPositiveButton("添加", (d, w) -> {
                    String s = Store.norm(sender.getText().toString());
                    if (s.isEmpty()) {
                        Toast.makeText(this, "请输入发件人", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String target = new String[]{Store.CAT_CODE, Store.CAT_WHITE, Store.CAT_BLACK, Store.CAT_GREY}[cat.getSelectedItemPosition()];
                    String old = store.getRule(s);
                    if (old != null && !old.equals(target)) {
                        new AlertDialog.Builder(this)
                                .setTitle("重复发件人校验")
                                .setMessage("该发件人已存在于【" + Classifier.categoryName(old) + "】，是否覆盖为【"
                                        + Classifier.categoryName(target) + "】？")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("覆盖", (dd, ww) -> {
                                    store.setRule(s, target);
                                    appendLog("info", "系统", "名单更新 " + s + " → " + Classifier.categoryName(target));
                                }).show();
                    } else {
                        store.setRule(s, target);
                        appendLog("info", "系统", "名单添加 " + s + " → " + Classifier.categoryName(target));
                    }
                })
                .show();
    }

    private void showRulesList() {
        Map<String, String> rules = store.getRules();
        if (rules.isEmpty()) {
            Toast.makeText(this, "暂无名单记录", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] keys = rules.keySet().toArray(new String[0]);
        Arrays.sort(keys);
        String[] display = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            display[i] = keys[i] + "  →  " + Classifier.categoryName(rules.get(keys[i]));
        }
        new AlertDialog.Builder(this)
                .setTitle("发件人名单 · 点选可删除 / 改分类")
                .setItems(display, (d, which) -> {
                    String s = keys[which];
                    new AlertDialog.Builder(this)
                            .setTitle(s)
                            .setItems(new String[]{"改为码箱", "改为白箱", "改为黑名单", "改为灰箱", "删除记录"},
                                    (dd, op) -> {
                                        if (op == 4) store.removeRule(s);
                                        else store.setRule(s, new String[]{
                                                Store.CAT_CODE, Store.CAT_WHITE, Store.CAT_BLACK, Store.CAT_GREY}[op]);
                                        appendLog("info", "系统", "名单调整：" + s);
                                    })
                            .setNegativeButton("取消", null).show();
                })
                .setNeutralButton("导出 JSON", (d, w) -> exportBackup())
                .setPositiveButton("导入 JSON", (d, w) -> importBackup())
                .show();
    }

    private void exportBackup() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "mail_lists_backup.json");
        startActivityForResult(intent, REQ_EXPORT);
    }

    private void importBackup() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        startActivityForResult(intent, REQ_IMPORT);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != Activity.RESULT_OK || data == null) return;
        if (req != REQ_ATTACH && data.getData() == null) return;
        if (req == REQ_ATTACH) {
            int addedBefore = replyAttUris.size();
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                for (int i = 0; i < count; i++) {
                    Uri u = data.getClipData().getItemAt(i).getUri();
                    if (u != null) appendAttachmentUri(u);
                }
            } else if (data.getData() != null) {
                appendAttachmentUri(data.getData());
            }
            int added = replyAttUris.size() - addedBefore;
            updateReplyAttSummary();
            Toast.makeText(this, added > 0 ? "已添加 " + added + " 个附件" : "所选附件已在列表中", Toast.LENGTH_SHORT).show();
            return;
        }
        if (req == REQ_SYNC_PKG) {
            importSyncPackage(data.getData());
            return;
        }
        Uri uri = data.getData();
        try {
            if (req == REQ_EXPORT) {
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    os.write(store.exportLists().getBytes("UTF-8"));
                }
                Toast.makeText(this, "名单备份已导出", Toast.LENGTH_SHORT).show();
            } else if (req == REQ_IMPORT) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(getContentResolver().openInputStream(uri), "UTF-8"))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line).append('\n');
                }
                pendingImport = sb.toString();
                new AlertDialog.Builder(this)
                        .setTitle("导入方式")
                        .setMessage("【合并】保留现有名单并覆盖同名发件人；【替换】清空现有名单，仅保留备份。")
                        .setNegativeButton("取消", null)
                        .setNeutralButton("替换", (d, w) -> applyImport(false))
                        .setPositiveButton("合并", (d, w) -> applyImport(true))
                        .show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "备份操作失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void applyImport(boolean merge) {
        int n = store.importLists(pendingImport == null ? "" : pendingImport, merge);
        pendingImport = null;
        Toast.makeText(this, n >= 0 ? "已导入 " + n + " 条记录" : "备份格式不正确", Toast.LENGTH_SHORT).show();
    }
}
