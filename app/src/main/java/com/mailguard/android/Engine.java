package com.mailguard.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;

/** 多账号扫描、面板加载、人工分类、批量清除。所有网络操作在后台线程执行。 */
public class Engine {
    public interface Listener {
        void onLog(String level, String accountLabel, String message);
        void onProgress(int current, int total, String text);
        void onStatus(String accountId, String state);
        void onPanels(Map<String, List<MailItem>> panels);
        void onBusy(boolean busy);
        default void onCustomFolder(String folderName, List<MailItem> items) {}
        default void onNewArrivals(List<MailItem> items) {}
        default void onCheckedNoNew() {}
    }

    public static class MailItem {
        public String key;
        public String accountId;
        public String accountLabel;
        public String provider;
        public int shade;
        public String panel;
        public String folder;
        public String uid;
        public String sender;
        public String senderName;
        public String subject;
        public String date;
        public String snippet;
    }

    private final Store store;
    private final Listener listener;
    /** 本次启动中已完成首轮基线扫描的账号；首轮历史积压不触发提醒，只提醒之后新到的邮件。 */
    private final java.util.Set<String> baselineDone = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private final Map<String, MailItem> summaryCache = new java.util.concurrent.ConcurrentHashMap<>();
    public volatile int lastManualGathered = 0;

    private static final long RECENT_WINDOW_MS = 20L * 60 * 1000;

    /** 判断邮件是否为最近 20 分钟到达：避免「刚发完信再打开软件」被首轮基线吞掉提醒。 */
    private static boolean isRecentDate(String dateStr) {
        if (dateStr == null || dateStr.trim().isEmpty()) return false;
        String s = dateStr.trim();
        String[] patterns = {
                "EEE, dd MMM yyyy HH:mm:ss Z",
                "EEE, d MMM yyyy HH:mm:ss Z",
                "dd MMM yyyy HH:mm:ss Z",
                "EEE, dd MMM yyyy HH:mm:ss z"
        };
        for (String p : patterns) {
            try {
                java.util.Date d = new java.text.SimpleDateFormat(p, Locale.US).parse(s);
                if (d != null) {
                    long diff = System.currentTimeMillis() - d.getTime();
                    return diff >= -10 * 60 * 1000L && diff <= RECENT_WINDOW_MS;
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    public Engine(Store store, Listener listener) {
        this.store = store;
        this.listener = listener;
    }

    private ImapClient connect(JSONObjectAcc acc) throws IOException {
        ImapClient client = new ImapClient();
        client.currentProvider = acc.provider;
        int timeout = store.getInt("timeout", 12);
        int attempts = store.getInt("retries", 2) + 1;
        IOException last = null;
        for (int i = 0; i < attempts; i++) {
            try {
                client.connect(acc.host, 993, acc.username, acc.authCode, timeout);
                return client;
            } catch (IOException e) {
                last = e;
                client.close();
                if (i + 1 < attempts) {
                    try {
                        Thread.sleep(800L * (i + 1));
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
        throw last;
    }

    public static class JSONObjectAcc {
        public String id, provider, host, username, authCode, alias;
        public boolean enabled;
        static JSONObjectAcc from(org.json.JSONObject o) {
            JSONObjectAcc a = new JSONObjectAcc();
            a.id = o.optString("id");
            a.provider = o.optString("provider", "QQ");
            a.host = Store.preset(a.provider)[0];
            a.username = o.optString("username");
            a.authCode = o.optString("auth_code");
            a.alias = o.optString("alias");
            a.enabled = o.optBoolean("enabled", true);
            return a;
        }
        String label() {
            return alias.isEmpty() ? "[" + Store.preset(provider)[1] + "]" : "[" + alias + "]";
        }
    }

    private List<JSONObjectAcc> enabledAccounts() {
        List<JSONObjectAcc> out = new ArrayList<>();
        for (org.json.JSONObject o : store.getAccounts()) {
            JSONObjectAcc a = JSONObjectAcc.from(o);
            if (a.enabled) out.add(a);
        }
        return out;
    }

    private String destFor(ImapClient client, String category, String provider) throws IOException {
        switch (category) {
            case Store.CAT_CODE:
                client.ensureFolder(Store.FOLDER_CODE);
                return client.getFolders().get(Store.FOLDER_CODE);
            case Store.CAT_GREY:
                client.ensureFolder(Store.FOLDER_GREY);
                return client.getFolders().get(Store.FOLDER_GREY);
            case Store.CAT_WHITE:
                return "INBOX";
            case Store.CAT_BLACK:
                return client.findJunk(provider);
            default:
                return null;
        }
    }

    public void syncAllAndLoad() {
        Set<String> baselineBefore = new HashSet<>(baselineDone);
        List<JSONObjectAcc> accounts = enabledAccounts();
        Map<String, List<MailItem>> result = new HashMap<>();
        for (String p : Store.PANELS) result.put(p, new ArrayList<>());
        int total = Math.max(1, accounts.size());
        int[] emitted = {0};
        for (int i = 0; i < accounts.size(); i++) {
            JSONObjectAcc acc = accounts.get(i);
            listener.onProgress(i + 1, total, "正在检查 " + acc.label() + " …");
            // 每个账号查完立刻提醒，绝不等其他账号加载完才统一弹
            Map<String, MailItem> perAcc = new LinkedHashMap<>();
            scanAccountInternal(acc, perAcc);
            loadAccountFolders(acc, result);
            collectFolderArrivals(acc, result, perAcc, baselineBefore);
            List<MailItem> ready = filterScope(perAcc);
            if (!ready.isEmpty()) {
                emitted[0] += ready.size();
                listener.onNewArrivals(ready);
            }
            listener.onPanels(new HashMap<String, List<MailItem>>(result));
        }
        store.setInt("last_check_ms_low", (int) (System.currentTimeMillis() % 1000000000L));
        listener.onProgress(total, total, "检查完成");
        if (emitted[0] == 0) listener.onCheckedNoNew();
    }

    public void rescanAccount(String id) {
        Set<String> baselineBefore = new HashSet<>(baselineDone);
        Map<String, List<MailItem>> result = new HashMap<>();
        for (String p : Store.PANELS) result.put(p, new ArrayList<>());
        org.json.JSONObject o = store.getAccount(id);
        if (o == null) return;
        JSONObjectAcc acc = JSONObjectAcc.from(o);
        listener.onProgress(1, 1, "正在重连 " + acc.label() + " …");
        Map<String, MailItem> perAcc = new LinkedHashMap<>();
        scanAccountInternal(acc, perAcc);
        loadAccountFolders(acc, result);
        collectFolderArrivals(acc, result, perAcc, baselineBefore);
        listener.onPanels(result);
        listener.onProgress(1, 1, acc.label() + " 重连完成");
        List<MailItem> ready = filterScope(perAcc);
        if (!ready.isEmpty()) listener.onNewArrivals(ready);
        else listener.onCheckedNoNew();
    }

    public void scanAccount(JSONObjectAcc acc) {
        scanAccountInternal(acc, null);
    }

    private static String sigOf(String accId, String sender, String subject, String date) {
        return accId + "|" + Store.norm(sender == null ? "" : sender) + "|"
                + (subject == null ? "" : subject) + "|" + (date == null ? "" : date);
    }

    static String sigOf(MailItem it) {
        return sigOf(it.accountId, it.sender, it.subject, it.date);
    }

    private List<MailItem> filterScope(Map<String, MailItem> arrivalsMap) {
        List<MailItem> list = new ArrayList<>();
        int scope = store.getInt("notify_scope_v2", 0); // 0=除黑名单外全部（默认），1=仅白名单+码箱
        for (MailItem it : arrivalsMap.values()) {
            if (it == null || Store.PANELS[3].equals(it.panel)) continue;
            if (scope == 1 && !(Store.PANELS[1].equals(it.panel) || Store.PANELS[0].equals(it.panel))) continue;
            list.add(it);
        }
        return list;
    }

    private static class CandArrival {
        String sig;
        MailItem item;
        CandArrival(String sig, MailItem item) { this.sig = sig; this.item = item; }
    }

    private void scanAccountInternal(JSONObjectAcc acc, Map<String, MailItem> arrivalsMap) {
        String label = acc.label();
        Map<String, String> rules = store.getRules();
        try (ImapClient client = connect(acc)) {
            listener.onStatus(acc.id, "online");
            client.ensureFolder(Store.FOLDER_CODE);
            client.ensureFolder(Store.FOLDER_GREY);
            String junk = client.findJunk(acc.provider);
            if (junk == null) {
                listener.onLog("warn", label, "未找到原生垃圾箱，黑名单邮件暂不移动（不新建文件夹）");
            }
            client.select("INBOX");
            List<String> uids = client.searchUids();
            List<String> candidates = new ArrayList<>();
            for (String uid : uids) {
                if (candidates.size() >= 100) break;
                if (!store.isUidProcessed(acc.id, "INBOX", uid)) candidates.add(uid);
            }
            if (!candidates.isEmpty()) {
                listener.onLog("info", label, "发现 " + candidates.size() + " 封待处理收件箱邮件");
            }
            boolean isBaseline = !baselineDone.contains(acc.id);
            baselineDone.add(acc.id);
            int shade = Store.shadeIndex(store.getAccounts(), acc.id);
            List<CandArrival> cands = new ArrayList<>();

            for (String uid : candidates) {
                ImapClient.Mail mail = client.fetchMail(uid);
                if (mail == null) continue;
                Classifier.Result res = Classifier.classify(mail, rules);
                String cat = res.category;
                String destFolder = "INBOX";
                String panel = Store.PANELS[1];
                if (Store.CAT_WHITE.equals(cat)) {
                    store.markUidProcessed(acc.id, "INBOX", uid);
                    listener.onLog("info", label, "留在收件箱（白箱）｜" + mail.sender + "｜" + mail.subject + "｜" + res.reason);
                } else {
                    String dest = destFor(client, cat, acc.provider);
                    if (dest == null) {
                        listener.onLog("error", label, "未找到原生垃圾箱，未移动邮件｜" + mail.sender);
                        continue;
                    }
                    try {
                        client.moveUid(uid, dest);
                    } catch (IOException e) {
                        listener.onStatus(acc.id, "offline");
                        listener.onLog("error", label, "移动邮件失败，稍后重试：" + e.getMessage());
                        continue;
                    }
                    store.markUidProcessed(acc.id, "INBOX", uid);
                    String destName = Store.CAT_CODE.equals(cat) ? "码箱"
                            : Store.CAT_GREY.equals(cat) ? "灰箱" : client.junkDisplayName(dest);
                    listener.onLog("info", label, "自动归类 → " + destName + "｜" + mail.sender + "｜" + mail.subject + "｜" + res.reason);
                    if (Store.CAT_CODE.equals(cat)) { destFolder = Store.FOLDER_CODE; panel = Store.PANELS[0]; }
                    else if (Store.CAT_GREY.equals(cat)) { destFolder = Store.FOLDER_GREY; panel = Store.PANELS[2]; }
                    else continue;
                }
                if ((!isBaseline || isRecentDate(mail.date)) && arrivalsMap != null) {
                    MailItem it = new MailItem();
                    it.key = acc.id + "|" + destFolder + "|" + uid;
                    it.accountId = acc.id;
                    it.accountLabel = acc.label();
                    it.provider = acc.provider;
                    it.shade = shade;
                    it.panel = panel;
                    it.folder = destFolder;
                    it.uid = uid;
                    it.sender = mail.sender;
                    it.senderName = mail.senderName;
                    it.subject = mail.subject;
                    it.date = mail.date;
                    it.snippet = mail.snippet;
                    cands.add(new CandArrival(sigOf(acc.id, mail.sender, mail.subject, mail.date), it));
                }
            }

            if (!cands.isEmpty() && arrivalsMap != null) {
                List<String> sigs = new ArrayList<>();
                for (CandArrival c : cands) sigs.add(c.sig);
                Set<String> fresh = store.filterNewSigs(acc.id, sigs);
                for (CandArrival c : cands) {
                    if (fresh.contains(c.sig)) arrivalsMap.put(c.sig, c.item);
                }
            }
        } catch (IOException e) {
            listener.onStatus(acc.id, "offline");
            listener.onLog("error", label, "同步失败（不移动邮件、不修改名单）：" + e.getMessage());
        } catch (Exception e) {
            listener.onStatus(acc.id, "offline");
            listener.onLog("error", label, "处理异常：" + e.getMessage());
        }
    }

    public void loadPanels() {
        Map<String, List<MailItem>> result = new HashMap<>();
        for (String p : Store.PANELS) result.put(p, new ArrayList<>());
        for (JSONObjectAcc acc : enabledAccounts()) loadAccountFolders(acc, result);
        listener.onPanels(result);
    }

    private void loadAccountFolders(JSONObjectAcc acc, Map<String, List<MailItem>> result) {
        List<org.json.JSONObject> all = store.getAccounts();
        Map<String, String> rules = store.getRules();
        try (ImapClient client = connect(acc)) {
            listener.onStatus(acc.id, "online");
            client.ensureFolder(Store.FOLDER_CODE);
            client.ensureFolder(Store.FOLDER_GREY);
            String junk = client.findJunk(acc.provider);
            int shade = Store.shadeIndex(all, acc.id);
            fetchFolder(client, Store.FOLDER_CODE, Store.PANELS[0], acc, shade, result, rules, false);
            fetchFolder(client, "INBOX", Store.PANELS[1], acc, shade, result, rules, true);
            fetchFolder(client, Store.FOLDER_GREY, Store.PANELS[2], acc, shade, result, rules, false);
            if (junk != null) {
                fetchFolder(client, client.junkDisplayName(junk), Store.PANELS[3], acc, shade, result, rules, false);
            }
        } catch (IOException e) {
            listener.onStatus(acc.id, "offline");
            listener.onLog("error", acc.label(), "读取邮件失败：" + e.getMessage());
        } catch (Exception e) {
            listener.onStatus(acc.id, "offline");
            listener.onLog("error", acc.label(), "读取邮件异常：" + e.getMessage());
        }
    }

    private void collectFolderArrivals(JSONObjectAcc acc, Map<String, List<MailItem>> result,
                                       Map<String, MailItem> perAcc, Set<String> baselineBefore) {
        List<String> sigs = new ArrayList<>();
        Map<String, MailItem> itemBySig = new LinkedHashMap<>();
        for (String p : new String[]{Store.PANELS[0], Store.PANELS[1], Store.PANELS[2]}) {
            for (MailItem it : result.getOrDefault(p, new ArrayList<MailItem>())) {
                if (!acc.id.equals(it.accountId)) continue;
                String sig = sigOf(it);
                if (!itemBySig.containsKey(sig)) sigs.add(sig);
                itemBySig.put(sig, it);
            }
        }
        Set<String> fresh = store.filterNewSigs(acc.id, sigs);
        boolean baseDone = baselineBefore.contains(acc.id);
        for (String sig : sigs) {
            if (perAcc.containsKey(sig)) {
                // 收件箱扫描已捕获：用列表里真实的目标箱 UID 覆盖，保证点开能读全文
                perAcc.put(sig, itemBySig.get(sig));
            } else if ((baseDone || isRecentDate(itemBySig.get(sig).date)) && fresh.contains(sig)) {
                // 邮件刚到就被电脑/另一台手机从收件箱搬走：在三箱里首次发现也算新到
                perAcc.put(sig, itemBySig.get(sig));
            }
        }
    }

    private void fetchFolder(ImapClient client, String displayName, String panel, JSONObjectAcc acc,
                             int shade, Map<String, List<MailItem>> result,
                             Map<String, String> rules, boolean whiteOnly) throws IOException {
        client.select(displayName);
        List<String> uids = client.searchUids();
        int cap = 80;
        int start = Math.max(0, uids.size() - cap);
        for (int i = start; i < uids.size(); i++) {
            String uid = uids.get(i);
            String cacheKey = acc.id + "|" + displayName + "|" + uid;
            MailItem it = summaryCache.get(cacheKey);
            if (it == null) {
                ImapClient.Mail mail = client.fetchSummary(uid);
                if (mail == null) continue;
                it = new MailItem();
                it.key = cacheKey;
                it.accountId = acc.id;
                it.accountLabel = acc.label();
                it.provider = acc.provider;
                it.shade = shade;
                it.panel = panel;
                it.folder = displayName;
                it.uid = uid;
                it.sender = mail.sender;
                it.senderName = mail.senderName;
                it.subject = mail.subject;
                it.date = mail.date;
                it.snippet = "";
                if (summaryCache.size() > 10000) summaryCache.clear();
                summaryCache.put(cacheKey, it);
            }
            if (whiteOnly && !Store.CAT_WHITE.equals(rules.get(Store.norm(it.sender)))) continue;
            it.panel = panel;
            result.get(panel).add(it);
        }
    }

    public static boolean isCustomFolderName(ImapClient client, String name, String junkDisplay) {
        if (name == null) return false;
        String trimmed = name.trim();
        String low = trimmed.toLowerCase(Locale.ROOT);
        if (low.isEmpty()) return false;
        if ("inbox".equals(low) || Store.FOLDER_CODE.equals(trimmed) || Store.FOLDER_GREY.equals(trimmed)) return false;
        if (junkDisplay != null && junkDisplay.equals(trimmed)) return false;
        if (low.equals("[gmail]") || low.startsWith("[gmail]/")) return false;
        java.util.Set<String> excluded = new java.util.HashSet<>(java.util.Arrays.asList(
                "sent", "sent messages", "draft", "drafts", "trash", "deleted",
                "deleted messages", "bulk mail", "junk", "spam", "junk email", "迷惑メール",
                "垃圾邮件", "垃圾箱", "已发送", "发件箱", "发件箱", "草稿", "草稿箱", "已删除", "回收站",
                "outbox", "ゴミ箱", "下書き", "送信済み", "sent mail", "inbox"
        ));
        if (excluded.contains(low)) return false;
        return true;
    }

    /** 获取各账号下的自定义文件夹列表。onlyAccountId 为 null 时获取全部启用账号。 */
    public Map<String, List<String>> listCustomFoldersByAccount(String onlyAccountId) {
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        List<JSONObjectAcc> accounts = enabledAccounts();
        for (JSONObjectAcc acc : accounts) {
            if (onlyAccountId != null && !onlyAccountId.equals(acc.id)) continue;
            try (ImapClient client = connect(acc)) {
                listener.onStatus(acc.id, "online");
                String junkRaw = client.findJunk(acc.provider);
                String junkDisp = junkRaw == null ? null : client.junkDisplayName(junkRaw);
                List<String> names = new ArrayList<>();
                for (String disp : client.getFolders().keySet()) {
                    if (isCustomFolderName(client, disp, junkDisp) && !names.contains(disp)) names.add(disp);
                }
                java.util.Collections.sort(names);
                out.put(acc.id, names);
            } catch (Exception e) {
                listener.onStatus(acc.id, "offline");
                listener.onLog("warn", acc.label(), "获取自定义文件夹列表失败：" + e.getMessage());
                out.put(acc.id, new ArrayList<>());
            }
        }
        return out;
    }

    /** 只读加载自定义文件夹邮件（不改动服务器分类、不自动移动邮件），结果回调 onCustomFolder。 */
    public void loadCustomFolder(String folderName, String onlyAccountId) {
        List<MailItem> merged = new ArrayList<>();
        List<JSONObjectAcc> accounts = enabledAccounts();
        Map<String, List<MailItem>> perAccPrev = new HashMap<>();
        List<org.json.JSONObject> all = store.getAccounts();
        for (JSONObjectAcc acc : accounts) {
            if (onlyAccountId != null && !onlyAccountId.equals(acc.id)) continue;
            listener.onProgress(1, 1, "正在读取文件夹【" + folderName + "】" + acc.label() + " …");
            List<MailItem> fresh = new ArrayList<>();
            boolean ok = false;
            try (ImapClient client = connect(acc)) {
                listener.onStatus(acc.id, "online");
                String actual = null;
                for (String k : client.getFolders().keySet()) {
                    if (k.equals(folderName)) { actual = k; break; }
                    if (actual == null && k.equalsIgnoreCase(folderName)) actual = k;
                }
                if (actual != null) {
                    client.select(actual);
                    List<String> uids = client.searchUids();
                    int cap = 300;
                    int start = Math.max(0, uids.size() - cap);
                    int shade = Store.shadeIndex(all, acc.id);
                    for (int i = uids.size() - 1; i >= start; i--) {  // 最新的排在最上面
                        String uid = uids.get(i);
                        ImapClient.Mail mail = client.fetchMail(uid);
                        if (mail == null) continue;
                        MailItem it = new MailItem();
                        it.key = acc.id + "|" + actual + "|" + uid;
                        it.accountId = acc.id;
                        it.accountLabel = acc.label();
                        it.provider = acc.provider;
                        it.shade = shade;
                        it.panel = "custom";
                        it.folder = actual;
                        it.uid = uid;
                        it.sender = mail.sender;
                        it.senderName = mail.senderName;
                        it.subject = mail.subject;
                        it.date = mail.date;
                        it.snippet = mail.snippet;
                        fresh.add(it);
                    }
                }
                ok = true;  // 该账号没有同名文件夹也视为成功，返回空列表
            } catch (Exception e) {
                listener.onStatus(acc.id, "offline");
                listener.onLog("warn", acc.label(), "读取文件夹【" + folderName + "】失败：" + e.getMessage());
            }
            if (ok) merged.addAll(fresh);
            else merged.addAll(perAccPrev.getOrDefault(acc.id, new ArrayList<>()));
        }
        listener.onCustomFolder(folderName, merged);
    }

    public boolean manualAction(MailItem item, String targetCategory) {
        org.json.JSONObject o = store.getAccount(item.accountId);
        if (o == null) return false;
        JSONObjectAcc acc = JSONObjectAcc.from(o);
        String label = acc.label();
        String sender = Store.norm(item.sender);
        if (sender.isEmpty() || !sender.contains("@")) {
            listener.onLog("error", label, "发件人地址无效，无法加入名单：" + sender);
            return false;
        }
        String oldRule = store.getRule(sender);
        boolean fromJunk = Store.PANELS[3].equals(item.panel);
        int gathered = 0;
        boolean primaryOk = false;

        // 与电脑端一致：先移动当前邮件，再按发件人全量归拢所有启用账号的 收件箱/码箱/灰箱/原生垃圾箱；
        // 全部移动成功后才覆盖全局名单，避免网络失败导致「名单改了但邮件没动」。
        for (JSONObjectAcc a : enabledAccounts()) {
            boolean primary = a.id.equals(acc.id);
            try (ImapClient client = connect(a)) {
                listener.onStatus(a.id, "online");
                String dest = destFor(client, targetCategory, a.provider);
                if (dest == null) {
                    if (primary) throw new IOException("未找到原生垃圾箱，无法移动（不新建文件夹）");
                    continue;
                }
                String destDisp = Store.CAT_WHITE.equals(targetCategory) ? "INBOX"
                        : Store.CAT_CODE.equals(targetCategory) ? Store.FOLDER_CODE
                        : Store.CAT_GREY.equals(targetCategory) ? Store.FOLDER_GREY
                        : client.junkDisplayName(dest);
                if (primary && item.folder != null && !item.folder.equals(destDisp)) {
                    client.select(item.folder);
                    client.moveUid(item.uid, dest);
                    gathered++;
                    store.markUidProcessed(acc.id, item.folder, item.uid);
                    primaryOk = true;
                } else if (primary) {
                    primaryOk = true;
                }
                List<String> folders = new ArrayList<>();
                folders.add("INBOX");
                folders.add(Store.FOLDER_CODE);
                folders.add(Store.FOLDER_GREY);
                String junk = client.findJunk(a.provider);
                if (junk != null) {
                    String junkDisp = client.junkDisplayName(junk);
                    if (junkDisp != null && !junkDisp.isEmpty()) folders.add(junkDisp);
                }
                if (primary && item.folder != null && !folders.contains(item.folder)) folders.add(item.folder);
                for (String folder : folders) {
                    if (folder.equals(destDisp)) continue;
                    try {
                        client.select(folder);
                    } catch (Exception e) {
                        continue;
                    }
                    List<String> uids;
                    try {
                        uids = client.searchFrom(sender);
                    } catch (IOException e) {
                        continue;
                    }
                    for (String uid : uids) {
                        if (primary && folder.equals(item.folder) && uid.equals(item.uid)) continue;
                        ImapClient.Mail m;
                        try {
                            m = client.fetchSummary(uid);
                        } catch (Exception e) {
                            continue;
                        }
                        if (m == null || !sender.equals(Store.norm(m.sender))) continue;
                        try {
                            client.moveUid(uid, dest);
                            gathered++;
                            if ("INBOX".equals(folder)) store.markUidProcessed(a.id, "INBOX", uid);
                        } catch (IOException e) {
                            listener.onLog("warn", a.label(), "归拢单封失败（" + folder + " UID " + uid + "）：" + e.getMessage());
                        }
                    }
                }
            } catch (IOException e) {
                listener.onStatus(a.id, "offline");
                if (primary) {
                    listener.onLog("error", label, "手动操作失败，未移动邮件且未修改名单：" + e.getMessage());
                    return false;
                }
                listener.onLog("warn", a.label(), "归拢跳过：" + e.getMessage());
            } catch (Exception e) {
                listener.onStatus(a.id, "offline");
                if (primary) {
                    listener.onLog("error", label, "手动操作异常：" + e.getMessage());
                    return false;
                }
                listener.onLog("warn", a.label(), "归拢异常：" + e.getMessage());
            }
        }
        if (!primaryOk) return false;

        if (fromJunk && Store.CAT_BLACK.equals(oldRule)) {
            store.removeRule(sender);
            listener.onLog("info", label, "先从黑名单移除发件人：" + sender);
        }
        store.setRule(sender, targetCategory);
        lastManualGathered = gathered;
        String destName = Store.CAT_WHITE.equals(targetCategory) ? "收件箱"
                : Store.CAT_CODE.equals(targetCategory) ? "验证码箱"
                : Store.CAT_GREY.equals(targetCategory) ? "灰箱" : "原生垃圾箱";
        listener.onLog("info", label, "手动操作【加入" + Classifier.shortName(targetCategory) + "】｜" + sender
                + "｜名单 " + (oldRule == null ? "无" : oldRule) + " → " + targetCategory
                + "｜归拢 " + gathered + " 封至 " + destName);
        SyncSupport.pushRulesAsync(store, listener);
        return true;
    }

    public int deleteSelected(List<MailItem> items, java.util.Set<String> removedKeys) {
        Map<String, List<MailItem>> groups = new java.util.LinkedHashMap<>();
        for (MailItem it : items) {
            groups.computeIfAbsent(it.accountId + "|" + it.folder, k -> new ArrayList<>()).add(it);
        }
        int deleted = 0;
        for (List<MailItem> group : groups.values()) {
            MailItem first = group.get(0);
            org.json.JSONObject o = store.getAccount(first.accountId);
            if (o == null) continue;
            JSONObjectAcc acc = JSONObjectAcc.from(o);
            try (ImapClient client = connect(acc)) {
                listener.onStatus(acc.id, "online");
                client.select(first.folder);
                int groupDeleted = 0;
                for (MailItem it : group) {
                    try {
                        client.deleteUid(it.uid);
                    } catch (IOException e) {
                        listener.onLog("error", acc.label(), "删除邮件失败（UID " + it.uid + "）：" + e.getMessage());
                        continue;
                    }
                    store.unmarkUidProcessed(acc.id, it.folder, it.uid);
                    if (removedKeys != null) removedKeys.add(it.key);
                    deleted++;
                    groupDeleted++;
                }
                listener.onLog("warn", acc.label(), "手动永久删除 " + groupDeleted + "/" + group.size() + " 封邮件（" + first.folder + "）");
            } catch (IOException e) {
                listener.onStatus(acc.id, "offline");
                listener.onLog("error", acc.label(), "删除邮件失败：" + e.getMessage());
            }
        }
        return deleted;
    }

    // ---------- 回复邮件（含文件附件） ----------
    /** 只读拉取原邮件回复信息（BODY.PEEK 不改已读状态），失败抛出带中文信息的 IOException。 */
    public ReplySupport.ReplyContext fetchReplyContext(String accountId, String folder, String uid) throws IOException {
        org.json.JSONObject o = store.getAccount(accountId);
        if (o == null) throw new IOException("找不到发件账号（可能已被删除）");
        JSONObjectAcc acc = JSONObjectAcc.from(o);
        try (ImapClient client = connect(acc)) {
            listener.onStatus(acc.id, "online");
            client.select(folder);
            byte[] raw = client.fetchRaw(uid);
            if (raw == null || raw.length == 0) throw new IOException("原邮件已不存在或已被移动");
            ReplySupport.ReplyContext ctx = ReplySupport.parseReplyContext(raw, "", "", "", "", "");
            ctx.loginUser = client.loginUserUsed != null ? client.loginUserUsed : "";
            return ctx;
        }
    }

    /** 通过账号自带 SMTP（复用授权码/密码）发送回复与附件，返回实际发件人地址。 */
    public String sendReply(String accountId, String toText, String subject, String fullBody,
                            ReplySupport.ReplyContext orig, List<ReplySupport.Attachment> attachments) throws IOException {
        org.json.JSONObject o = store.getAccount(accountId);
        if (o == null) throw new IOException("找不到发件账号（可能已被删除）");
        JSONObjectAcc acc = JSONObjectAcc.from(o);
        ReplySupport.ReplyContext ctx = orig != null ? orig : new ReplySupport.ReplyContext();
        String loginUser = ctx.loginUser == null ? "" : ctx.loginUser;
        String fromAddr = ReplySupport.fromAddressFor(acc.provider, acc.username, loginUser, ctx.deliveredTo, ctx.toHeader);
        byte[] mime = ReplySupport.buildMimeMessage(fromAddr, toText, subject, fullBody, ctx, attachments);
        List<String> recips = ReplySupport.parseRecipients(toText);
        List<String> candidates = ReplySupport.smtpLoginCandidates(acc.provider, acc.username, fromAddr, loginUser);
        String host = "Gmail".equals(acc.provider) ? "smtp.gmail.com"
                : "YahooJP".equals(acc.provider) ? "smtp.mail.yahoo.co.jp" : "smtp.qq.com";
        int timeout = Math.max(store.getInt("timeout", 12), 20);
        SmtpSender.send(host, 465, acc.authCode, candidates, fromAddr, recips, mime, timeout);
        listener.onLog("info", acc.label(), "已回复邮件给 " + String.join(", ", recips)
                + "（主题：" + ReplySupport.replySubject(subject) + (attachments != null && !attachments.isEmpty()
                ? "，附件 " + attachments.size() + " 个" : "") + "）");
        return fromAddr;
    }
}
