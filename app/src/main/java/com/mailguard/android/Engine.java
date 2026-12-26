package com.mailguard.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 多账号扫描、面板加载、人工分类、批量清除。所有网络操作在后台线程执行。 */
public class Engine {
    public interface Listener {
        void onLog(String level, String accountLabel, String message);
        void onProgress(int current, int total, String text);
        void onStatus(String accountId, String state);
        void onPanels(Map<String, List<MailItem>> panels);
        void onBusy(boolean busy);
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
        int total = Math.max(1, accounts.size());
        for (int i = 0; i < accounts.size(); i++) {
            JSONObjectAcc acc = accounts.get(i);
            listener.onProgress(i + 1, total, "正在同步 " + acc.label() + " …");
            scanAccount(acc);
        }
        loadPanels();
        listener.onProgress(total, total, "同步完成");
    }

    public void rescanAccount(String id) {
        org.json.JSONObject o = store.getAccount(id);
        if (o == null) return;
        JSONObjectAcc acc = JSONObjectAcc.from(o);
        listener.onProgress(1, 1, "正在重连 " + acc.label() + " …");
        scanAccount(acc);
        loadPanels();
        listener.onProgress(1, 1, acc.label() + " 重连完成");
    }

    public void scanAccount(JSONObjectAcc acc) {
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
            for (String uid : candidates) {
                ImapClient.Mail mail = client.fetchMail(uid);
                if (mail == null) continue;
                Classifier.Result res = Classifier.classify(mail, rules);
                if (Store.CAT_WHITE.equals(res.category)) {
                    store.markUidProcessed(acc.id, "INBOX", uid);
                    listener.onLog("info", label, "留在收件箱（白箱）｜" + mail.sender + "｜" + mail.subject + "｜" + res.reason);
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

    public int deleteSelected(List<MailItem> items) {
        Map<String, List<MailItem>> groups = new HashMap<>();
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
                for (MailItem it : group) {
                    try {
                        client.deleteUid(it.uid);
                    } catch (IOException e) {
                        listener.onStatus(acc.id, "offline");
                        listener.onLog("error", acc.label(), "删除邮件失败：" + e.getMessage());
                        return deleted;
                    }
                    store.unmarkUidProcessed(acc.id, it.folder, it.uid);
                    deleted++;
                }
                listener.onLog("warn", acc.label(), "手动永久清除 " + group.size() + " 封邮件（" + first.folder + "）");
            } catch (IOException e) {
                listener.onStatus(acc.id, "offline");
                listener.onLog("error", acc.label(), "删除邮件失败：" + e.getMessage());
            }
        }
        return deleted;
    }
}
