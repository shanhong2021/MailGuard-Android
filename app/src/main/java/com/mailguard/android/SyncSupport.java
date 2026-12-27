package com.mailguard.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 电脑 → 手机账号与名单同步（纯 Java + org.json，无第三方依赖）。
 * 加密格式与 mail_guard/sync_share.py 完全一致：nonce(16) + 密文 + HMAC-SHA256(32)。
 */
public class SyncSupport {
    public static final String BUNDLE_KIND = "mailguard-sync";
    public static final String FILE_KEY_SEED = "MailGuard-Sync-File-v1-7f3a9c2e";
    public static final String ZIP_ENTRY_NAME = "sync.dat";
    public static final byte[] DISCOVER_MAGIC = "MG_DISCOVER_V1".getBytes(StandardCharsets.US_ASCII);
    public static final String HERE_PREFIX = "MG_HERE_V1|";
    public static final int[] DISCOVERY_PORTS = {49227, 49228, 49229, 49230};

    private static final SecureRandom RANDOM = new SecureRandom();

    public static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    public static byte[] fileKey() throws Exception {
        return sha256(FILE_KEY_SEED.getBytes(StandardCharsets.UTF_8));
    }

    public static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) sb.append(String.format(java.util.Locale.ROOT, "%02x", v & 0xFF));
        return sb.toString();
    }

    public static byte[] fromHex(String s) throws Exception {
        if (s == null || (s.length() % 2) != 0) throw new Exception("密钥格式错误");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new Exception("密钥格式错误");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static byte[] xorStream(byte[] data, byte[] key, byte[] nonce) throws Exception {
        byte[] out = new byte[data.length];
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (int offset = 0; offset < data.length; offset += 32) {
            int counter = offset / 32;
            md.update(key);
            md.update(nonce);
            md.update((byte) ((counter >>> 24) & 0xFF));
            md.update((byte) ((counter >>> 16) & 0xFF));
            md.update((byte) ((counter >>> 8) & 0xFF));
            md.update((byte) (counter & 0xFF));
            byte[] block = md.digest();
            int n = Math.min(32, data.length - offset);
            for (int j = 0; j < n; j++) out[offset + j] = (byte) (data[offset + j] ^ block[j]);
        }
        return out;
    }

    public static byte[] encryptBlob(byte[] data, byte[] key) throws Exception {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        byte[] ct = xorStream(data, key, nonce);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update(nonce);
        byte[] tag = mac.doFinal(ct);
        byte[] out = new byte[16 + ct.length + tag.length];
        System.arraycopy(nonce, 0, out, 0, 16);
        System.arraycopy(ct, 0, out, 16, ct.length);
        System.arraycopy(tag, 0, out, 16 + ct.length, tag.length);
        return out;
    }

    public static byte[] decryptBlob(byte[] blob, byte[] key) throws Exception {
        if (blob == null || blob.length < 48) throw new Exception("同步数据不完整");
        byte[] nonce = new byte[16];
        byte[] ct = new byte[blob.length - 16 - 32];
        byte[] tag = new byte[32];
        System.arraycopy(blob, 0, nonce, 0, 16);
        System.arraycopy(blob, 16, ct, 0, ct.length);
        System.arraycopy(blob, blob.length - 32, tag, 0, 32);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update(nonce);
        byte[] expect = mac.doFinal(ct);
        if (!MessageDigest.isEqual(expect, tag)) {
            throw new Exception("同步数据校验失败（文件可能损坏或不属于本软件）");
        }
        return xorStream(ct, key, nonce);
    }

    private static String cleanLower(String s) {
        return s == null ? "" : s.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** 解析同步包字节（支持 zip 包、裸 sync.dat 加密文件），返回 bundle JSON。 */
    public static JSONObject parseSyncPackage(byte[] fileBytes) throws Exception {
        if (fileBytes == null || fileBytes.length < 4) throw new Exception("同步包为空或太小");
        byte[] enc;
        if (fileBytes[0] == 'P' && fileBytes[1] == 'K') {
            enc = null;
            try (ZipInputStream zin = new ZipInputStream(new java.io.ByteArrayInputStream(fileBytes))) {
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    if (ZIP_ENTRY_NAME.equals(e.getName())) {
                        enc = readAll(zin);
                        break;
                    }
                }
            }
            if (enc == null) throw new Exception("压缩包里没有找到同步数据（sync.dat）");
        } else if (fileBytes[0] == '{') {
            return validateBundle(new JSONObject(new String(fileBytes, StandardCharsets.UTF_8)));
        } else {
            enc = fileBytes;
        }
        byte[] raw = decryptBlob(enc, fileKey());
        return validateBundle(new JSONObject(new String(raw, StandardCharsets.UTF_8)));
    }

    private static JSONObject validateBundle(JSONObject obj) throws Exception {
        if (!BUNDLE_KIND.equals(obj.optString("kind")) || obj.optJSONArray("accounts") == null) {
            throw new Exception("这不是邮件四分类管家的同步包");
        }
        return obj;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    public static class ApplyResult {
        public int added;
        public int updated;
        public int skipped;
        public int rules;

        public String summary() {
            return "新增 " + added + " 个账号、更新 " + updated + " 个已有账号"
                    + (skipped > 0 ? "、跳过 " + skipped + " 个无效项" : "")
                    + "，合并名单 " + rules + " 条";
        }
    }

    /** 将同步包合并进本机 Store：同 username 更新授权码等配置，不重复添加；名单合并覆盖同名发件人。 */
    public static ApplyResult applyBundle(Store store, JSONObject bundle) throws Exception {
        ApplyResult r = new ApplyResult();
        Map<String, JSONObject> byUser = new LinkedHashMap<>();
        for (JSONObject a : store.getAccounts()) {
            byUser.put(cleanLower(a.optString("username")), a);
        }
        JSONArray arr = bundle.optJSONArray("accounts");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) { r.skipped++; continue; }
                String username = item.optString("username", "").trim();
                String authCode = item.optString("auth_code", "").trim();
                if (username.isEmpty() || authCode.isEmpty()) { r.skipped++; continue; }
                String provider = item.optString("provider", "QQ").trim();
                String alias = item.optString("alias", "").trim();
                boolean enabled = item.optBoolean("enabled", true);
                String host = item.optString("host", "").trim();
                int port = item.optInt("port", 993);

                JSONObject existing = byUser.get(cleanLower(username));
                JSONObject upd = new JSONObject();
                upd.put("auth_code", authCode);
                upd.put("alias", alias.isEmpty() ? username.split("@")[0] : alias);
                upd.put("enabled", enabled);
                if (!host.isEmpty()) upd.put("host", host);
                if (port > 0 && port < 65536) upd.put("port", port);

                if (existing != null) {
                    store.updateAccount(existing.optString("id"), upd);
                    r.updated++;
                } else {
                    upd.put("provider", provider);
                    upd.put("username", username);
                    upd.put("host", host.isEmpty() ? Store.preset(provider)[0] : host);
                    JSONObject created = store.addAccount(provider, alias, username, authCode, enabled);
                    String newId = created != null ? created.optString("id") : "";
                    if (!newId.isEmpty()) store.updateAccount(newId, upd);
                    byUser.put(cleanLower(username), created);
                    r.added++;
                }
            }
        }

        JSONObject rulesObj = bundle.optJSONObject("rules");
        if (rulesObj != null && rulesObj.length() > 0) {
            JSONObject clean = new JSONObject();
            java.util.Iterator<String> keys = rulesObj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String v = rulesObj.optString(k, "");
                if (Store.CAT_CODE.equals(v) || Store.CAT_WHITE.equals(v)
                        || Store.CAT_BLACK.equals(v) || Store.CAT_GREY.equals(v)) {
                    clean.put(cleanLower(k), v);
                }
            }
            if (clean.length() > 0) {
                r.rules = store.importLists(new JSONObject().put("rules", clean).toString(), false);
                if (r.rules < 0) r.rules = 0;
            }
        }
        int interval = bundle.optInt("scan_interval_sec", store.getInt("interval_sec", 60));
        if (interval >= 15) store.setInt("interval_sec", interval);
        return r;
    }

    // ---------- 局域网 UDP 广播发现 ----------

    public static class PcTarget {
        public final InetAddress addr;
        public final int httpPort;
        public final String name;

        public PcTarget(InetAddress addr, int httpPort, String name) {
            this.addr = addr;
            this.httpPort = httpPort;
            this.name = name;
        }

        public String key() {
            return addr.getHostAddress() + ":" + httpPort;
        }
    }

    public interface DiscoveryListener {
        void onFound(PcTarget target);
        void onStatus(String text);
    }

    public static class DiscoverySession {
        private volatile boolean cancelled = false;
        private DatagramSocket socket;
        private final Map<String, PcTarget> found = new LinkedHashMap<>();
        private final DiscoveryListener listener;

        public DiscoverySession(DiscoveryListener l) {
            this.listener = l;
        }

        public void cancel() {
            cancelled = true;
            try {
                if (socket != null) socket.close();
            } catch (Exception ignored) {
            }
        }

        public void run(long durationMs) {
            try {
                socket = new DatagramSocket();
                socket.setBroadcast(true);
                socket.setSoTimeout(350);
                long start = System.currentTimeMillis();
                int round = 0;
                while (!cancelled && System.currentTimeMillis() - start < durationMs) {
                    round++;
                    List<InetAddress> targets = broadcastAddresses();
                    for (InetAddress ip : targets) {
                        for (int port : DISCOVERY_PORTS) {
                            if (cancelled) break;
                            try {
                                byte[] buf = DISCOVER_MAGIC;
                                socket.send(new DatagramPacket(buf, buf.length, ip, port));
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    final int r = round;
                    listener.onStatus("正在搜索同一 Wi-Fi 下的电脑…（第 " + r + " 轮，已找到 " + found.size() + " 台）");
                    long batchEnd = System.currentTimeMillis() + 1100;
                    while (!cancelled && System.currentTimeMillis() < batchEnd) {
                        try {
                            byte[] buf = new byte[2048];
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            socket.receive(p);
                            String text = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8).trim();
                            if (text.startsWith(HERE_PREFIX)) {
                                String[] parts = text.split("\\|", 3);
                                if (parts.length >= 3) {
                                    int hp = Integer.parseInt(parts[1].trim());
                                    String name = parts[2].trim();
                                    if (hp > 0 && hp < 65536 && p.getAddress() != null) {
                                        PcTarget t = new PcTarget(p.getAddress(), hp, name.isEmpty() ? "电脑" : name);
                                        synchronized (found) {
                                            boolean isNew = !found.containsKey(t.key());
                                            found.put(t.key(), t);
                                            if (isNew) listener.onFound(t);
                                        }
                                    }
                                }
                            }
                        } catch (java.net.SocketTimeoutException ignored) {
                            // 继续收
                        } catch (Exception e) {
                            if (cancelled) return;
                        }
                    }
                }
                listener.onStatus(found.isEmpty()
                        ? "没搜到电脑：请确认电脑已打开【同步手机】窗口、手机与电脑在同一个 Wi-Fi，也可改用「同步包文件导入」。"
                        : "搜索完成，共找到 " + found.size() + " 台电脑（点击上方电脑名即可同步）");
            } catch (Exception e) {
                if (!cancelled) listener.onStatus("搜索失败：" + e.getMessage() + "（可改用「同步包文件导入」）");
            }
        }
    }

    private static List<InetAddress> broadcastAddresses() {
        List<InetAddress> list = new ArrayList<>();
        try {
            list.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                } catch (Exception ignored) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b instanceof Inet4Address) list.add(b);
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    /** 向电脑发起同步请求；电脑弹窗允许后返回解密校验过的 bundle。 */
    public static JSONObject requestBundleFromPc(PcTarget target, String phoneName) throws Exception {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + target.addr.getHostAddress() + ":" + target.httpPort + "/sync");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(130000);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] body = new JSONObject().put("secret", toHex(key)).put("device", phoneName)
                    .toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
            int code = conn.getResponseCode();
            if (code == 200) {
                byte[] enc = readAll(conn.getInputStream());
                byte[] raw = decryptBlob(enc, key);
                return validateBundle(new JSONObject(new String(raw, StandardCharsets.UTF_8)));
            } else if (code == 403) {
                throw new Exception("电脑端拒绝了同步请求，或电脑上 2 分钟内没点「是（允许）」");
            } else {
                throw new Exception("电脑返回错误码 " + code + "，请确认电脑端同步窗口正常");
            }
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception("等待电脑响应超时：请在电脑弹出的确认框里及时点击「是」，或检查电脑同步窗口是否已关闭");
        } catch (java.io.IOException e) {
            String m = e.getMessage();
            if (m != null && (m.contains("refused") || m.contains("Failed to connect") || m.contains("timeout"))) {
                throw new Exception("连不上电脑：请确认电脑端【同步到手机】窗口处于打开状态，且手机与电脑连接同一个 Wi-Fi");
            }
            throw e;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---------- 手机 → 电脑：名单主动推送（避免两端名单不一致互相搬回灰箱） ----------

    public static void pushRulesAsync(final Store store, final Engine.Listener listener) {
        new Thread(() -> {
            try {
                String msg = pushRulesToPc(store, 4500L);
                if (listener != null) listener.onLog("info", "名单同步", msg);
            } catch (Exception e) {
                if (listener != null) listener.onLog("warn", "名单同步", "名单推送电脑未完成：" + e.getMessage()
                        + "（可在「名单」里手动点「同步名单到电脑」重试）");
            }
        }, "MG-RulesPush").start();
    }

    public static String pushRulesToPc(Store store, long discoverMs) throws Exception {
        Map<String, String> rules = store.getRules();
        PcTarget target = discoverFirst(discoverMs);
        if (target == null) throw new Exception("同一 Wi-Fi 下没搜到电脑（电脑端需开着软件且已放行防火墙）");
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        byte[] raw = new JSONObject(rules).toString().getBytes(StandardCharsets.UTF_8);
        byte[] enc = encryptBlob(raw, key);
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + target.addr.getHostAddress() + ":" + target.httpPort + "/push_rules");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(120000);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setRequestProperty("X-MG-Secret", toHex(key));
            conn.setFixedLengthStreamingMode(enc.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(enc);
            }
            int code = conn.getResponseCode();
            if (code == 200) {
                String resp = new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8);
                return "已请求电脑同步名单（" + rules.size() + " 条）：" + resp;
            } else if (code == 403) {
                throw new Exception("电脑端点了「不允许」或 2 分钟内未确认");
            } else {
                throw new Exception("电脑返回错误码 " + code + "，请确认电脑已是 v1.4.4 或更新版本");
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static PcTarget discoverFirst(long durationMs) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(350);
            long start = System.currentTimeMillis();
            while (System.currentTimeMillis() - start < durationMs) {
                for (InetAddress ip : broadcastAddresses()) {
                    for (int port : DISCOVERY_PORTS) {
                        try {
                            socket.send(new DatagramPacket(DISCOVER_MAGIC, DISCOVER_MAGIC.length, ip, port));
                        } catch (Exception ignored) {
                        }
                    }
                }
                long batchEnd = System.currentTimeMillis() + 900;
                while (System.currentTimeMillis() < batchEnd) {
                    try {
                        byte[] buf = new byte[2048];
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        socket.receive(p);
                        String text = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8).trim();
                        if (text.startsWith(HERE_PREFIX)) {
                            String[] parts = text.split("\\|", 3);
                            if (parts.length >= 3 && p.getAddress() != null) {
                                int hp = Integer.parseInt(parts[1].trim());
                                if (hp > 0 && hp < 65536) {
                                    return new PcTarget(p.getAddress(), hp, parts[2].trim());
                                }
                            }
                        }
                    } catch (java.net.SocketTimeoutException ignored) {
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        }
        return null;
    }
}
