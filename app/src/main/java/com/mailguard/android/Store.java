package com.mailguard.android;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 本地 JSON 持久化：账号、全局发件人名单、已处理 UID、设置。 */
public class Store {
    public static final String CAT_CODE = "code";
    public static final String CAT_WHITE = "white";
    public static final String CAT_BLACK = "black";
    public static final String CAT_GREY = "grey";
    public static final String FOLDER_CODE = "验证码箱";
    public static final String FOLDER_GREY = "灰箱";

    public static final String[] PANELS = {"code", "white", "grey", "junk"};
    public static final String[] PANEL_NAMES = {"码箱", "白箱", "灰箱", "查看垃圾箱"};

    private final File dir;
    private JSONObject accounts;
    private JSONObject lists;
    private JSONObject uids;
    private JSONObject settings;
    private final Object lock = new Object();

    public Store(Context ctx) {
        dir = new File(ctx.getFilesDir(), "mailguard");
        dir.mkdirs();
        accounts = read("accounts.json", "{\"items\":[]}");
        lists = read("lists.json", "{\"rules\":{}}");
        uids = read("processed_uids.json", "{\"processed\":{}}");
        settings = read("settings.json", "{\"timeout\":12,\"retries\":2,\"interval_sec\":60}");
    }

    private JSONObject read(String name, String def) {
        try {
            File f = new File(dir, name);
            if (f.exists()) {
                String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                return new JSONObject(text);
            }
        } catch (Exception ignored) {
        }
        try {
            return new JSONObject(def);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void write(String name, JSONObject obj) {
        try {
            File f = new File(dir, name);
            File tmp = new File(dir, name + ".tmp");
            Files.write(tmp.toPath(), obj.toString(2).getBytes(StandardCharsets.UTF_8));
            tmp.renameTo(f);
        } catch (Exception ignored) {
        }
    }

    public String dataDir() {
        return dir.getAbsolutePath();
    }

    // ---------- 账号 ----------
    public List<JSONObject> getAccounts() {
        List<JSONObject> out = new ArrayList<>();
        synchronized (lock) {
            JSONArray arr = accounts.optJSONArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    out.add(arr.optJSONObject(i));
                }
            }
        }
        return out;
    }

    public JSONObject getAccount(String id) {
        for (JSONObject a : getAccounts()) {
            if (id.equals(a.optString("id"))) return a;
        }
        return null;
    }

    public JSONObject addAccount(String provider, String alias, String username, String authCode, boolean enabled) {
        JSONObject acc = new JSONObject();
        try {
            String[] preset = preset(provider);
            acc.put("id", "acc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
            acc.put("provider", provider);
            acc.put("alias", alias.trim().isEmpty() ? preset[1] + "-账号" + (countProvider(provider) + 1) : alias.trim());
            acc.put("host", preset[0]);
            acc.put("port", 993);
            acc.put("username", username.trim());
            acc.put("auth_code", authCode.trim());
            acc.put("enabled", enabled);
            synchronized (lock) {
                accounts.getJSONArray("items").put(acc);
                write("accounts.json", accounts);
            }
        } catch (Exception e) {
        }
        return acc;
    }

    private int countProvider(String provider) {
        int n = 0;
        for (JSONObject a : getAccounts()) if (provider.equals(a.optString("provider"))) n++;
        return n;
    }

    public static String[] preset(String provider) {
        if ("Gmail".equals(provider)) return new String[]{"imap.gmail.com", "Gmail"};
        if ("YahooJP".equals(provider)) return new String[]{"imap.mail.yahoo.co.jp", "YahooJP"};
        if ("HotmailJP".equals(provider)) return new String[]{"imap-mail.outlook.com", "Hotmail"};
        return new String[]{"imap.qq.com", "QQ"};
    }

    public static String label(JSONObject acc) {
        String alias = acc.optString("alias");
        return alias.isEmpty() ? "[" + preset(acc.optString("provider"))[1] + "]" : "[" + alias + "]";
    }

    public static int shadeIndex(List<JSONObject> accounts, String id) {
        Map<String, Integer> counters = new HashMap<>();
        int idx = 0;
        for (JSONObject a : accounts) {
            String p = a.optString("provider");
            int c = counters.getOrDefault(p, 0);
            counters.put(p, c + 1);
            if (id.equals(a.optString("id"))) idx = c;
        }
        return idx % 3;
    }

    public void updateAccount(String id, JSONObject update) {
        synchronized (lock) {
            JSONArray arr = accounts.optJSONArray("items");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (id.equals(a.optString("id"))) {
                    Iterator<String> keys = update.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        try {
                            a.put(k, update.get(k));
                        } catch (Exception ignored) {
                        }
                    }
                    break;
                }
            }
            write("accounts.json", accounts);
        }
    }

    public void deleteAccount(String id) {
        synchronized (lock) {
            JSONArray arr = accounts.optJSONArray("items");
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (!id.equals(a.optString("id"))) next.put(a);
            }
            try {
                accounts.put("items", next);
                write("accounts.json", accounts);
                uids.getJSONObject("processed").remove(id);
                write("processed_uids.json", uids);
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 全局发件人名单 ----------
    public Map<String, String> getRules() {
        Map<String, String> out = new HashMap<>();
        synchronized (lock) {
            JSONObject r = lists.optJSONObject("rules");
            if (r != null) {
                Iterator<String> it = r.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    out.put(k, r.optString(k));
                }
            }
        }
        return out;
    }

    public String getRule(String sender) {
        return getRules().get(norm(sender));
    }

    public String setRule(String sender, String category) {
        String key = norm(sender);
        String old = getRule(key);
        synchronized (lock) {
            try {
                lists.getJSONObject("rules").put(key, category);
                write("lists.json", lists);
            } catch (Exception ignored) {
            }
        }
        return old;
    }

    public boolean removeRule(String sender) {
        synchronized (lock) {
            try {
                boolean had = lists.getJSONObject("rules").has(norm(sender));
                lists.getJSONObject("rules").remove(norm(sender));
                write("lists.json", lists);
                return had;
            } catch (Exception e) {
                return false;
            }
        }
    }

    public static String norm(String sender) {
        return sender == null ? "" : sender.trim().toLowerCase();
    }

    public String exportLists() {
        try {
            return lists.toString(2);
        } catch (Exception e) {
            return "{\"rules\":{}}";
        }
    }

    public int importLists(String json, boolean replace) {
        try {
            JSONObject obj = new JSONObject(json);
            JSONObject rules = obj.optJSONObject("rules");
            if (rules == null) return 0;
            synchronized (lock) {
                if (replace) {
                    try {
                        lists.put("rules", rules);
                    } catch (Exception ignored) {
                    }
                } else {
                    JSONObject cur = lists.getJSONObject("rules");
                    Iterator<String> it = rules.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        cur.put(norm(k), rules.optString(k));
                    }
                }
                write("lists.json", lists);
            }
            return rules.length();
        } catch (Exception e) {
            return -1;
        }
    }

    // ---------- 已处理 UID ----------
    private String uidKey(String accountId, String folder) {
        return accountId + "|" + folder;
    }

    public boolean isUidProcessed(String accountId, String folder, String uid) {
        synchronized (lock) {
            JSONObject p = uids.optJSONObject("processed");
            JSONArray arr = p != null ? p.optJSONArray(uidKey(accountId, folder)) : null;
            if (arr == null) return false;
            for (int i = 0; i < arr.length(); i++) if (uid.equals(arr.optString(i))) return true;
            return false;
        }
    }

    public void markUidProcessed(String accountId, String folder, String uid) {
        synchronized (lock) {
            try {
                JSONObject p = uids.getJSONObject("processed");
                String key = uidKey(accountId, folder);
                JSONArray arr = p.optJSONArray(key);
                if (arr == null) {
                    arr = new JSONArray();
                    p.put(key, arr);
                }
                for (int i = 0; i < arr.length(); i++) if (uid.equals(arr.optString(i))) return;
                arr.put(uid);
                if (arr.length() > 20000) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = arr.length() - 20000; i < arr.length(); i++) trimmed.put(arr.get(i));
                    p.put(key, trimmed);
                }
                write("processed_uids.json", uids);
            } catch (Exception ignored) {
            }
        }
    }

    public void unmarkUidProcessed(String accountId, String folder, String uid) {
        synchronized (lock) {
            try {
                JSONObject p = uids.getJSONObject("processed");
                String key = uidKey(accountId, folder);
                JSONArray arr = p.optJSONArray(key);
                if (arr == null) return;
                JSONArray next = new JSONArray();
                for (int i = 0; i < arr.length(); i++) if (!uid.equals(arr.optString(i))) next.put(arr.get(i));
                p.put(key, next);
                write("processed_uids.json", uids);
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 设置 ----------
    public int getInt(String key, int def) {
        synchronized (lock) {
            return settings.optInt(key, def);
        }
    }

    public void setInt(String key, int value) {
        synchronized (lock) {
            try {
                settings.put(key, value);
                write("settings.json", settings);
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 新邮件去重指纹与最近新邮件记录 ----------
    private JSONObject seenSigsObj = null;
    private final Map<String, java.util.LinkedHashSet<String>> seenSigCache = new HashMap<>();

    private void ensureSeenSigsLoaded() {
        if (seenSigsObj != null) return;
        seenSigsObj = read("seen_sigs.json", "{\"accounts\":{}}");
        try {
            JSONObject accs = seenSigsObj.optJSONObject("accounts");
            if (accs != null) {
                Iterator<String> it = accs.keys();
                while (it.hasNext()) {
                    String accId = it.next();
                    JSONArray arr = accs.optJSONArray(accId);
                    java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
                    if (arr != null) for (int i = 0; i < arr.length(); i++) set.add(arr.optString(i));
                    seenSigCache.put(accId, set);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 批量筛选出首次出现的邮件指纹并落盘；已见过的不会重复返回。 */
    public java.util.Set<String> filterNewSigs(String accountId, java.util.Collection<String> sigs) {
        java.util.Set<String> fresh = new java.util.LinkedHashSet<>();
        synchronized (lock) {
            ensureSeenSigsLoaded();
            java.util.LinkedHashSet<String> set = seenSigCache.get(accountId);
            if (set == null) { set = new java.util.LinkedHashSet<>(); seenSigCache.put(accountId, set); }
            for (String sig : sigs) {
                if (sig != null && !sig.isEmpty() && set.add(sig)) fresh.add(sig);
            }
            while (set.size() > 2000) {
                Iterator<String> it = set.iterator();
                it.next();
                it.remove();
            }
            if (!fresh.isEmpty()) {
                try {
                    JSONObject accObj = new JSONObject();
                    for (Map.Entry<String, java.util.LinkedHashSet<String>> e : seenSigCache.entrySet()) {
                        accObj.put(e.getKey(), new JSONArray(new ArrayList<>(e.getValue())));
                    }
                    seenSigsObj = new JSONObject().put("accounts", accObj);
                    write("seen_sigs.json", seenSigsObj);
                } catch (Exception ignored) {
                }
            }
        }
        return fresh;
    }

    public JSONArray getRecentNewItems() {
        synchronized (lock) {
            return read("recent_new.json", "{\"items\":[]}").optJSONArray("items");
        }
    }

    public void saveRecentNewItems(JSONArray items) {
        synchronized (lock) {
            try {
                write("recent_new.json", new JSONObject().put("items", items));
            } catch (Exception ignored) {
            }
        }
    }
}
