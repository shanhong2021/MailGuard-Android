package com.mailguard.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final java.util.Set<String> baselineDone = new java.util.HashSet<>();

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
        List<JSONObjectAcc> accounts = enabledAccounts();
        List<MailItem> arrivals = new ArrayList<>();
        int total = Math.max(1, accounts.size());
        for (int i = 0; i < accounts.size(); i++) {
            JSONObjectAcc acc = accounts.get(i);
            listener.onProgress(i + 1, total, "正在同步 " + acc.label() + " …");
            scanAccountInternal(acc, arrivals);
        }
        loadPanels();
        listener.onProgress(total, total, "同步完成");
        if (!arrivals.isEmpty()) listener.onNewArrivals(arrivals);
    }

    public void rescanAccount(String id) {
        org.json.JSONObject o = store.getAccount(id);
        if (o == null) return;
        JSONObjectAcc acc = JSONObjectAcc.from(o);
        List<MailItem> arrivals = new ArrayList<>();
        listener.onProgress(1, 1, "正在重连 " + acc.label() + " …");
        scanAccountInternal(acc, arrivals);
        loadPanels();
        listener.onProgress(1, 1, acc.label() + " 重连完成");
        if (!arrivals.isEmpty()) listener.onNewArrivals(arrivals);
    }

    public void scanAccount(JSONObjectAcc acc) {
        scanAccountInternal(acc, null);
    }

    private void scanAccountInternal(JSONObjectAcc acc, List<MailItem> arrivalsOut) {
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
            // 每个账号本次启动的第一次扫描视为历史基线，不对存量邮件响铃
            boolean isBaseline = !baselineDone.contains(acc.id);
            baselineDone.add(acc.id);
            int shade = Store.shadeIndex(store.getAccounts(), acc.id);
            int scope = store.getInt("notify_scope", 1); // 默认 1=只提醒白名单+码箱，0=除黑名单外全部

            for (String uid : candidates) {
                ImapClient.Mail mail = client.fetchMail(uid);
                if (mail == null) continue;
                Classifier.Result res = Classifier.classify(mail, rules);
                if (Store.CAT_WHITE.equals(res.category)) {
                    store.markUidProcessed(acc.id, "INBOX", uid);
                    listener.onLog("info", label, "留在收件箱（白箱）｜" + mail.sender + "｜" + mail.subject + "｜" + res.reason);
                    if (!isBaseline && arrivalsOut != null) addArrival(arrivalsOut, acc, shade, mail, Store.CAT_WHITE, "INBOX", Store.PANELS[1], uid, scope);
                    continue;
                }
                String dest = destFor(client, res.category, acc.provider);
                if (dest == null) {
                    listener.onLog("error", label, "未找到原生垃圾箱，未移动邮件｜" + mail.sender);
                    continue;
                }
                try {
                    client.moveUid(uid, dest);
                } catch (IOException e) {
                    listener.onStatus(acc.id, "offline");
                    listener.onLog("error", label, "移动邮件失败，未移动邮件且未修改名单：" + e.getMessage());
                    return;
                }
                store.markUidProcessed(acc.id, "INBOX", uid);
                String destName = Store.CAT_CODE.equals(res.category) ? "码箱"
                        : Store.CAT_GREY.equals(res.category) ? "灰箱" : client.junkDisplayName(dest);
                listener.onLog("info", label, "自动归类 → " + destName + "｜" + mail.sender + "｜" + mail.subject + "｜" + res.reason);
                if (!isBaseline && arrivalsOut != null) {
                    if (Store.CAT_CODE.equals(res.category)) {
                        addArrival(arrivalsOut, acc, shade, mail, res.category, Store.FOLDER_CODE, Store.PANELS[0], uid, scope);
                    } else if (Store.CAT_GREY.equals(res.category)) {
                        addArrival(arrivalsOut, acc, shade, mail, res.category, Store.FOLDER_GREY, Store.PANELS[2], uid, scope);
                    }
                    // 黑名单进垃圾箱，不提醒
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

    private void addArrival(List<MailItem> out, JSONObjectAcc acc, int shade, ImapClient.Mail mail,
                            String cat, String folder, String panel, String uid, int scope) {
        if (Store.CAT_BLACK.equals(cat)) return;
        if (scope == 1 && !(Store.CAT_WHITE.equals(cat) || Store.CAT_CODE.equals(cat))) return;
        MailItem it = new MailItem();
        it.key = acc.id + "|" + folder + "|" + uid;
        it.accountId = acc.id;
        it.accountLabel = acc.label();
        it.provider = acc.provider;
        it.shade = shade;
        it.panel = panel;
        it.folder = folder;
        it.uid = uid;
        it.sender = mail.sender;
        it.senderName = mail.senderName;
        it.subject = mail.subject;
        it.date = mail.date;
        it.snippet = mail.snippet;
        out.add(it);
    }

    public void loadPanels() {
        List<JSONObjectAcc> accounts = enabledAccounts();
        Map<String, List<MailItem>> result = new HashMap<>();
        for (String p : Store.PANELS) result.put(p, new ArrayList<>());
        List<org.json.JSONObject> all = store.getAccounts();
        Map<String, String> rules = store.getRules();

        for (int i = 0; i < accounts.size(); i++) {
            JSONObjectAcc acc = accounts.get(i);
            listener.onProgress(i + 1, accounts.size(), "正在同步 " + acc.label() + " …");
            try (ImapClient client = connect(acc)) {
                listener.onStatus(acc.id, "online");
                client.ensureFolder(Store.FOLDER_CODE);
                client.ensureFolder(Store.FOLDER_GREY);
                String junk = client.findJunk(acc.provider);
                if (junk == null) {
                    listener.onLog("warn", acc.label(), "未找到原生垃圾箱，垃圾箱面板跳过此账号");
                }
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
        listener.onPanels(result);
    }

    private void fetchFolder(ImapClient client, String displayName, String panel, JSONObjectAcc acc,
                             int shade, Map<String, List<MailItem>> result,
                             Map<String, String> rules, boolean whiteOnly) throws IOException {
        client.select(displayName);
        List<String> uids = client.searchUids();
        int cap = 300;
        int start = Math.max(0, uids.size() - cap);
        for (int i = start; i < uids.size(); i++) {
            String uid = uids.get(i);
            ImapClient.Mail mail = client.fetchMail(uid);
            if (mail == null) continue;
            if (whiteOnly && !Store.CAT_WHITE.equals(rules.get(Store.norm(mail.sender)))) continue;
            MailItem it = new MailItem();
            it.key = acc.id + "|" + displayName + "|" + uid;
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
            it.snippet = mail.snippet;
            result.get(panel).add(it);
        }
    }

    /** 判断是否为邮箱里用户自建/规则分流的自定义文件夹（排除收件箱、四箱目录、垃圾箱、发件箱等系统目录）。 */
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
        String oldRule = store.getRule(sender);
        boolean fromJunk = Store.PANELS[3].equals(item.panel);
        try (ImapClient client = connect(acc)) {
            listener.onStatus(acc.id, "online");
            String dest = destFor(client, targetCategory, acc.provider);
            if (dest == null) throw new IOException("未找到原生垃圾箱，无法移动（不新建文件夹）");
            client.select(item.folder);
            client.moveUid(item.uid, dest);
            // 仅移动成功后修改名单
            if (fromJunk && Store.CAT_BLACK.equals(oldRule)) {
                store.removeRule(sender);
                listener.onLog("info", label, "先从黑名单移除发件人：" + sender);
            }
            store.setRule(sender, targetCategory);
            store.markUidProcessed(acc.id, item.folder, item.uid);
            String destName = Store.CAT_WHITE.equals(targetCategory) ? "收件箱"
                    : Store.CAT_CODE.equals(targetCategory) ? "验证码箱"
                    : Store.CAT_GREY.equals(targetCategory) ? "灰箱" : client.junkDisplayName(dest);
            listener.onLog("info", label, "手动操作【加入" + Classifier.shortName(targetCategory) + "】｜" + sender
                    + "｜名单 " + (oldRule == null ? "无" : oldRule) + " → " + targetCategory + "｜邮件移至 " + destName);
            return true;
        } catch (IOException e) {
            listener.onStatus(acc.id, "offline");
            listener.onLog("error", label, "手动操作失败，未移动邮件且未修改名单：" + e.getMessage());
            return false;
        } catch (Exception e) {
            listener.onStatus(acc.id, "offline");
            listener.onLog("error", label, "手动操作异常：" + e.getMessage());
            return false;
        }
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
