package com.mailguard.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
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

    private Store store;
    private Engine engine;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private Map<String, List<Engine.MailItem>> panels = new HashMap<>();
    private int currentPanel = 0;
    private final Set<String> checkedKeys = new HashSet<>();
    private String selectedKey = null;
    private boolean busy = false;
    private String pendingImport = null;

    private TextView progressText;
    private ProgressBar progressBar;
    private LinearLayout progressRow;
    private LinearLayout accountStrip;
    private LinearLayout tabRow;
    private Button[] tabButtons = new Button[4];
    private TextView panelTitle, panelCount, previewText, logText, statusText;
    private Button btnClear, btnSelectAll;
    private final Map<String, Button> actionButtons = new HashMap<>();
    private ListView listView;
    private MailAdapter adapter;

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
        });

        appendLog("info", "系统", "软件已启动，名单与已处理 UID 已从本地加载");
        refreshAccountStrip();
        switchPanel(0);
        if (!store.getAccounts().isEmpty()) {
            runTask(() -> engine.syncAllAndLoad());
        } else {
            appendLog("warn", "系统", "尚未添加邮箱账号，请点击右上角【账号】添加（仅授权码）");
        }
        scheduleScan();
    }

    // ---------- 界面 ----------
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

    private TextView label(String text, int sizeSp, String color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sizeSp);
        t.setTextColor(Color.parseColor(color));
        if (bold) t.setTypeface(null, Typeface.BOLD);
        return t;
    }

    private Button button(String text, String fg, String bg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setTextColor(Color.parseColor(fg));
        b.setBackgroundColor(Color.parseColor(bg));
        b.setPadding(16, 8, 16, 8);
        b.setAllCaps(false);
        return b;
    }

    private void buildUi() {
        LinearLayout root = vbox();
        root.setBackgroundColor(Color.parseColor("#F3F6FB"));
        setContentView(root);

        // 顶部栏
        LinearLayout header = hbox();
        header.setBackgroundColor(Color.parseColor("#2563EB"));
        header.setPadding(16, 12, 12, 12);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleBox = vbox();
        titleBox.addView(label("✉ 邮件四分类管家", 17, "#FFFFFF", true));
        titleBox.addView(label("验证码 > 白名单 > 黑名单 > 灰名单 · 只自动识别验证码", 10, "#DBEAFE", false));
        header.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button bAcc = button("账号", "#FFFFFF", "#1D4ED8");
        bAcc.setOnClickListener(v -> showAccountDialog());
        Button bRules = button("名单", "#FFFFFF", "#1D4ED8");
        bRules.setOnClickListener(v -> showRulesDialog());
        Button bRefresh = button("刷新", "#FFFFFF", "#1D4ED8");
        bRefresh.setOnClickListener(v -> runTask(() -> engine.syncAllAndLoad()));
        header.addView(bAcc);
        header.addView(bRules);
        header.addView(bRefresh);
        root.addView(header);

        // 同步进度
        progressRow = hbox();
        progressRow.setPadding(16, 6, 16, 2);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        progressText = label("", 11, "#1D4ED8", false);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressRow.addView(progressText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        progressRow.addView(progressBar, new LinearLayout.LayoutParams(120, ViewGroup.LayoutParams.WRAP_CONTENT));
        progressRow.setVisibility(View.GONE);
        root.addView(progressRow);

        // 账号状态
        HorizontalScrollView accScroll = new HorizontalScrollView(this);
        accScroll.setBackgroundColor(Color.parseColor("#FAFBFE"));
        accountStrip = hbox();
        accountStrip.setPadding(12, 6, 12, 6);
        accScroll.addView(accountStrip);
        root.addView(accScroll);

        // 四个面板标签
        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setBackgroundColor(Color.WHITE);
        tabRow = hbox();
        tabRow.setPadding(10, 6, 10, 6);
        for (int i = 0; i < 4; i++) {
            Button b = button(Store.PANEL_NAMES[i], "#4B5563", "#F3F6FB");
            final int idx = i;
            b.setOnClickListener(v -> switchPanel(idx));
            tabButtons[i] = b;
            tabRow.addView(b);
        }
        tabScroll.addView(tabRow);
        root.addView(tabScroll);

        // 操作栏
        LinearLayout toolbar = hbox();
        toolbar.setPadding(12, 8, 12, 6);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        panelTitle = label("码箱", 15, "#111827", true);
        panelCount = label("0 封", 11, "#64748B", false);
        toolbar.addView(panelTitle);
        toolbar.addView(panelCount);
        for (String cat : new String[]{Store.CAT_WHITE, Store.CAT_GREY, Store.CAT_BLACK, Store.CAT_CODE}) {
            String[] st = styleFor(cat);
            Button b = button("加入" + Classifier.shortName(cat), st[0], st[1]);
            b.setOnClickListener(v -> onManualAction(cat));
            actionButtons.put(cat, b);
            toolbar.addView(b);
        }
        btnSelectAll = new Button(this);
        btnSelectAll.setText("全选");
        btnSelectAll.setTextSize(11);
        btnSelectAll.setBackgroundColor(Color.TRANSPARENT);
        btnSelectAll.setTextColor(Color.parseColor("#475569"));
        btnSelectAll.setOnClickListener(v -> {
            boolean check = checkedKeys.size() < currentItems().size();
            checkedKeys.clear();
            if (check) for (Engine.MailItem it : currentItems()) checkedKeys.add(it.key);
            renderList();
        });
        btnClear = button("清除选中", "#FFFFFF", "#DC2626");
        btnClear.setOnClickListener(v -> onDeleteSelected());
        toolbar.addView(btnSelectAll);
        toolbar.addView(btnClear);
        root.addView(toolbar);

        // 邮件列表
        listView = new ListView(this);
        listView.setBackgroundColor(Color.WHITE);
        listView.setDividerHeight(1);
        adapter = new MailAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f));

        // 预览 + 日志
        LinearLayout bottom = hbox();
        LinearLayout previewBox = vbox();
        previewBox.setBackgroundColor(Color.WHITE);
        previewBox.addView(label("邮件预览（简短正文）", 12, "#334155", true));
        previewText = label("选中一封邮件后在此显示发件人、主题与正文摘要…", 11, "#64748B", false);
        ScrollView pvScroll = new ScrollView(this);
        pvScroll.addView(previewText);
        previewBox.addView(pvScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout logBox = vbox();
        logBox.setBackgroundColor(Color.WHITE);
        logBox.addView(label("运行日志", 12, "#334155", true));
        logText = label("", 10, "#334155", false);
        ScrollView logScroll = new ScrollView(this);
        logScroll.addView(logText);
        logBox.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        bottom.addView(previewBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bottom.addView(logBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        root.addView(bottom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f));

        statusText = label("准备就绪", 10, "#64748B", false);
        statusText.setBackgroundColor(Color.parseColor("#E8EEF9"));
        statusText.setPadding(12, 6, 12, 6);
        root.addView(statusText);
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

    private void refreshAccountStrip() {
        accountStrip.removeAllViews();
        List<org.json.JSONObject> accounts = store.getAccounts();
        for (org.json.JSONObject a : accounts) {
            Engine.JSONObjectAcc acc = Engine.JSONObjectAcc.from(a);
            int shade = Store.shadeIndex(accounts, acc.id);
            String[] st = providerStyle(acc.provider, shade);
            LinearLayout chip = hbox();
            chip.setBackgroundColor(Color.parseColor(st[1]));
            chip.setPadding(8, 4, 8, 4);
            chip.addView(label("● " + acc.label(), 11, st[0], true));
            boolean enabled = acc.enabled;
            chip.addView(label(enabled ? "在线" : "停用", 10, enabled ? "#10B981" : "#94A3B8", false));
            if (enabled) {
                Button re = button("重连", "#475569", "#FFFFFF");
                re.setTextSize(9);
                re.setOnClickListener(v -> runTask(() -> engine.rescanAccount(acc.id)));
                chip.addView(re);
            }
            accountStrip.addView(chip);
            accountStrip.addView(label("  ", 10, "#FFFFFF", false));
        }
        int online = 0, total = 0;
        for (org.json.JSONObject a : accounts) {
            if (a.optBoolean("enabled", true)) total++;
        }
        statusText.setText("账号 " + online + "/" + total + " 已连接 · 数据目录：" + store.dataDir());
    }

    private void switchPanel(int idx) {
        currentPanel = idx;
        checkedKeys.clear();
        selectedKey = null;
        previewText.setText("选中一封邮件后在此显示发件人、主题与正文摘要…");
        String panel = Store.PANELS[idx];
        for (int i = 0; i < 4; i++) {
            tabButtons[i].setBackgroundColor(Color.parseColor(i == idx ? "#E5EEFF" : "#F3F6FB"));
            tabButtons[i].setTextColor(Color.parseColor(i == idx ? "#1D4ED8" : "#4B5563"));
        }
        panelTitle.setText(Store.PANEL_NAMES[idx]);
        String[] allowed = panelButtons(panel);
        for (Button b : actionButtons.values()) b.setVisibility(View.GONE);
        for (String c : allowed) actionButtons.get(c).setVisibility(View.VISIBLE);
        btnClear.setVisibility(idx == 0 || idx == 2 ? View.VISIBLE : View.GONE);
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

    private List<Engine.MailItem> currentItems() {
        return panels.getOrDefault(Store.PANELS[currentPanel], new ArrayList<>());
    }

    private void refreshTabs() {
        for (int i = 0; i < 4; i++) {
            List<Engine.MailItem> list = panels.getOrDefault(Store.PANELS[i], new ArrayList<>());
            tabButtons[i].setText(Store.PANEL_NAMES[i] + " " + list.size());
        }
    }

    private void renderList() {
        List<Engine.MailItem> list = currentItems();
        panelCount.setText(list.size() + " 封");
        btnSelectAll.setText(checkedKeys.size() == list.size() && !list.isEmpty() ? "取消全选" : "全选");
        btnClear.setEnabled(!busy && (currentPanel == 0 || currentPanel == 2) && !checkedKeys.isEmpty());
        for (Button b : actionButtons.values()) b.setEnabled(!busy && selectedKey != null);
        adapter.notifyDataSetChanged();
    }

    private class MailAdapter extends BaseAdapter {
        @Override public int getCount() { return currentItems().size(); }
        @Override public Object getItem(int i) { return currentItems().get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View convertView, ViewGroup parent) {
            Engine.MailItem it = currentItems().get(i);
            LinearLayout row = hbox();
            row.setPadding(8, 8, 8, 8);
            row.setBackgroundColor(Color.parseColor(it.key.equals(selectedKey) ? "#EAF2FF" : (i % 2 == 0 ? "#FFFFFF" : "#FAFBFE")));
            CheckBox chk = new CheckBox(MainActivity.this);
            chk.setChecked(checkedKeys.contains(it.key));
            chk.setOnCheckedChangeListener((b, c) -> {
                if (c) checkedKeys.add(it.key); else checkedKeys.remove(it.key);
                renderList();
            });
            row.addView(chk);
            LinearLayout body = vbox();
            String[] st = providerStyle(it.provider, it.shade);
            String tag = "QQ".equals(it.provider) ? "QQ" : "Gmail".equals(it.provider) ? "Gmail" : "YahooJP";
            body.addView(label(tag + " " + it.accountLabel + "   " + (it.senderName.isEmpty() ? it.sender : it.senderName + " <" + it.sender + ">"),
                    10, st[0], true));
            body.addView(label(it.subject, 12, "#1F2937", false));
            body.addView(label(it.date + "  " + it.snippet, 9, "#94A3B8", false));
            row.addView(body, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.setOnClickListener(v -> {
                selectedKey = it.key;
                StringBuilder sb = new StringBuilder();
                sb.append(it.subject).append("\n")
                  .append("账号：").append(it.accountLabel).append("   ").append(it.folder).append("\n")
                  .append("发件人：").append(it.sender).append("\n")
                  .append("时间：").append(it.date).append("\n\n")
                  .append(it.snippet.isEmpty() ? "（无正文内容）" : it.snippet);
                previewText.setText(sb.toString());
                renderList();
            });
            return row;
        }
    }

    // ---------- 任务与日志 ----------
    private void runTask(Runnable r) {
        if (busy) return;
        busy = true;
        setBusy(true);
        executor.execute(() -> {
            try {
                r.run();
            } catch (Exception e) {
                ui.post(() -> appendLog("error", "系统", "后台任务异常：" + e.getMessage()));
            } finally {
                ui.post(() -> setBusy(false));
            }
        });
    }

    private void setBusy(boolean b) {
        busy = b;
        if (!b) progressRow.setVisibility(View.GONE);
        refreshAccountStrip();
        renderList();
    }

    private void appendLog(String level, String label, String msg) {
        int color = "error".equals(level) ? Color.parseColor("#DC2626")
                : "warn".equals(level) ? Color.parseColor("#B45309") : Color.parseColor("#334155");
        TextView line = new TextView(this);
        line.setText("[" + label + "] " + msg);
        line.setTextColor(color);
        line.setTextSize(10);
        logText.append(line.getText() + "\n");
        if (logText.getLineCount() > 400) {
            String all = logText.getText().toString();
            int idx = all.indexOf('\n', all.length() / 2);
            if (idx > 0) logText.setText(all.substring(idx + 1));
        }
    }

    private void scheduleScan() {
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!busy && !store.getAccounts().isEmpty()) runTask(() -> engine.syncAllAndLoad());
                scheduleScan();
            }
        }, Math.max(15000, store.getInt("interval_sec", 60) * 1000L));
    }

    // ---------- 手动操作 ----------
    private void onManualAction(String category) {
        Engine.MailItem it = findSelected();
        if (it == null) return;
        new AlertDialog.Builder(this)
                .setTitle("确认人工分类")
                .setMessage("将发件人 " + it.sender + " 加入【" + Classifier.categoryName(category) + "】？\n\n"
                        + "• 覆盖全局分类记录（全部账号共用）\n• 当前邮件移动到对应文件夹\n• 以后该发件人的新邮件按新分类处理")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> runTask(() -> {
                    boolean ok = engine.manualAction(it, category);
                    if (ok) runOnUiThread(() -> Toast.makeText(this, "已加入" + Classifier.categoryName(category), Toast.LENGTH_SHORT).show());
                }))
                .show();
    }

    private void onDeleteSelected() {
        if (currentPanel != 0 && currentPanel != 2) return;
        List<Engine.MailItem> chosen = new ArrayList<>();
        for (Engine.MailItem it : currentItems()) if (checkedKeys.contains(it.key)) chosen.add(it);
        if (chosen.isEmpty()) {
            Toast.makeText(this, "请先勾选邮件", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("⚠️ 永久删除二次确认")
                .setMessage("即将永久删除 " + chosen.size() + " 封邮件，无法恢复！确定继续吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("永久删除", (d, w) -> runTask(() -> {
                    int n = engine.deleteSelected(chosen);
                    checkedKeys.clear();
                    runOnUiThread(() -> Toast.makeText(this, "已清除 " + n + " 封", Toast.LENGTH_SHORT).show());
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
        form.setPadding(20, 10, 20, 4);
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

        new AlertDialog.Builder(this)
                .setTitle("账号管理")
                .setView(form)
                .setNeutralButton("查看已有账号", (d, w) -> showAccountList())
                .setNegativeButton("关闭", null)
                .setPositiveButton("添加账号", (d, w) -> {
                    String provider = sp.getSelectedItem().toString();
                    String u = user.getText().toString().trim();
                    String c = code.getText().toString().trim();
                    if (!u.contains("@") || c.isEmpty()) {
                        Toast.makeText(this, "请填写完整邮箱与授权码", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    for (org.json.JSONObject a : store.getAccounts()) {
                        if (provider.equals(a.optString("provider")) && u.equalsIgnoreCase(a.optString("username"))) {
                            Toast.makeText(this, "该账号已存在", Toast.LENGTH_SHORT).show();
                            return;
                        }
                    }
                    store.addAccount(provider, alias.getText().toString(), u, c, enabled.isChecked());
                    refreshAccountStrip();
                    appendLog("info", "系统", "已添加账号 " + Store.preset(provider)[1] + " " + u);
                    runTask(() -> engine.syncAllAndLoad());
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
        if (res != Activity.RESULT_OK || data == null || data.getData() == null) return;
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
