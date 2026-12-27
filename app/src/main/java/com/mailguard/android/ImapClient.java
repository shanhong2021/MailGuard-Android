package com.mailguard.android;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** 纯 SSLSocket 实现的 IMAP 客户端（modified UTF-7、有限重试友好的异常传播）。 */
public class ImapClient implements AutoCloseable {
    private static final Pattern LITERAL = Pattern.compile("\\{(\\d+)\\+?\\}$");
    private final Map<String, String> folders = new LinkedHashMap<>();
    private SSLSocket socket;
    private InputStream in;
    private OutputStream out;
    private int seq = 0;

    public static class Resp {
        public final String line;
        public final byte[] literal;
        Resp(String line, byte[] literal) {
            this.line = line;
            this.literal = literal;
        }
    }

    public static class Mail {
        public String uid;
        public String sender = "";
        public String senderName = "";
        public String subject = "(无主题)";
        public String date = "";
        public String snippet = "";
        public String body = "";
    }

    // ---------- modified UTF-7 ----------
    public static String encodeMutf7(String text) {
        StringBuilder out = new StringBuilder();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x20 && ch <= 0x7e && ch != '&') {
                flushUtf7(buf, out);
                out.append(ch);
            } else if (ch == '&') {
                flushUtf7(buf, out);
                out.append("&-");
            } else {
                String s = String.valueOf(ch);
                try {
                    buf.write(s.getBytes("UTF-16BE"));
                } catch (Exception ignored) {
                }
            }
        }
        flushUtf7(buf, out);
        return out.toString();
    }

    private static void flushUtf7(ByteArrayOutputStream buf, StringBuilder out) {
        if (buf.size() == 0) return;
        String b64 = Base64.getEncoder().encodeToString(buf.toByteArray()).replace("=", "").replace(",", "/");
        out.append('&').append(b64).append('-');
        buf.reset();
    }

    public static String decodeMutf7(String text) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int amp = text.indexOf('&', i);
            if (amp < 0) {
                out.append(text.substring(i));
                break;
            }
            out.append(text, i, amp);
            int dash = text.indexOf('-', amp + 1);
            if (dash < 0) {
                out.append(text.substring(amp));
                break;
            }
            String part = text.substring(amp + 1, dash);
            if (part.isEmpty()) {
                out.append('&');
            } else {
                try {
                    String b64 = part.replace(",", "+");
                    while (b64.length() % 4 != 0) b64 += "=";
                    out.append(new String(Base64.getDecoder().decode(b64), "UTF-16BE"));
                } catch (Exception e) {
                    out.append(text, amp, dash + 1);
                }
            }
            i = dash + 1;
        }
        return out.toString();
    }

    // ---------- 连接与命令 ----------
    public void connect(String host, int port, String user, String authCode, int timeoutSec) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) factory.createSocket(host, port);
        socket.setSoTimeout(timeoutSec * 1000);
        in = new BufferedInputStream(socket.getInputStream(), 32768);
        out = socket.getOutputStream();
        readLine(); // greeting
        try {
            command("LOGIN " + quote(user) + " " + quote(authCode));
            loginUserUsed = user;
        } catch (IOException firstErr) {
            // Yahoo! JAPAN 部分账号要求仅用 ID（@ 前半段）登录，失败时自动回退一次
            if ("YahooJP".equals(currentProvider) && user != null && user.contains("@")) {
                command("LOGIN " + quote(user.substring(0, user.indexOf('@'))) + " " + quote(authCode));
                loginUserUsed = user.substring(0, user.indexOf('@'));
            } else {
                throw firstErr;
            }
        }
        if ("QQ".equals(currentProvider)) {
            try {
                command("ID (\"name\" \"MailGuard\" \"version\" \"1.0\")");
            } catch (Exception ignored) {
            }
        }
        refreshFolders();
    }

    public String currentProvider = "QQ";
    public String loginUserUsed = "";

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private byte[] readLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') continue;
            if (b == '\n') break;
            buf.write(b);
        }
        if (b == -1 && buf.size() == 0) throw new IOException("连接已关闭");
        return buf.toByteArray();
    }

    private List<Resp> command(String cmd) throws IOException {
        String tag = "A" + (++seq);
        out.write((tag + " " + cmd + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        List<Resp> data = new ArrayList<>();
        while (true) {
            byte[] lineBytes = readLine();
            String line = new String(lineBytes, StandardCharsets.US_ASCII).trim();
            Matcher m = LITERAL.matcher(line);
            byte[] literal = null;
            if (m.find()) {
                int size = Integer.parseInt(m.group(1));
                literal = new byte[size];
                int read = 0;
                while (read < size) {
                    int n = in.read(literal, read, size - read);
                    if (n < 0) throw new IOException("读取邮件数据不完整");
                    read += n;
                }
                readLine(); // 字面量之后的剩余行（通常为 ")"）
            }
            if (line.startsWith(tag + " ")) {
                if (!line.startsWith(tag + " OK")) {
                    throw new IOException("IMAP " + cmd.substring(0, Math.min(24, cmd.length())) + " 失败：" + line);
                }
                return data;
            }
            data.add(new Resp(line, literal));
        }
    }

    public void refreshFolders() throws IOException {
        folders.clear();
        List<Resp> res = command("LIST \"\" \"*\"");
        for (Resp r : res) {
            String[] parts = parseListLine(r.line);
            if (parts != null && !parts[1].toUpperCase(Locale.ROOT).contains("\\NOSELECT")) {
                folders.put(decodeMutf7(parts[0]), parts[0]);
            }
        }
    }

    /** 返回 [mailboxName, flags]。 */
    private static String[] parseListLine(String line) {
        int p = line.indexOf('(');
        int q = line.indexOf(')', p);
        if (p < 0 || q < 0) return null;
        String flags = line.substring(p + 1, q);
        String rest = line.substring(q + 1).trim();
        // 跳过分隔符 token（引号或 NIL）
        if (rest.isEmpty()) return null;
        String delim;
        if (rest.startsWith("\"")) {
            int end = rest.indexOf('"', 1);
            if (end < 0) return null;
            delim = rest.substring(0, end + 1);
            rest = rest.substring(end + 1).trim();
        } else {
            int sp = rest.indexOf(' ');
            if (sp < 0) return null;
            delim = rest.substring(0, sp);
            rest = rest.substring(sp + 1).trim();
        }
        String name;
        if (rest.startsWith("\"")) {
            int end = rest.lastIndexOf('"');
            name = end > 0 ? rest.substring(1, end) : rest.substring(1);
        } else {
            name = rest;
        }
        return new String[]{name, flags};
    }

    public void ensureFolder(String name) throws IOException {
        if (folders.containsKey(name)) return;
        String raw = encodeMutf7(name);
        try {
            command("CREATE " + quote(raw));
        } catch (IOException ignored) {
        }
        refreshFolders();
        if (!folders.containsKey(name)) {
            try {
                command("CREATE " + quote(raw));
            } catch (IOException e) {
                throw new IOException("创建文件夹【" + name + "】失败：" + e.getMessage());
            }
            refreshFolders();
        }
        if (!folders.containsKey(name)) throw new IOException("无法创建文件夹【" + name + "】");
    }

    public String findJunk(String provider) {
        String[] candidates;
        if ("Gmail".equals(provider)) {
            candidates = new String[]{"[Gmail]/Spam", "Spam", "Junk"};
        } else if ("YahooJP".equals(provider)) {
            candidates = new String[]{"Bulk Mail", "迷惑メール", "Junk", "Spam", "Bulk"};
        } else {
            candidates = new String[]{"垃圾邮件", "Junk", "Junk Email", "Spam"};
        }
        String[] generic = new String[]{"Junk", "Spam", "Junk Email", "Bulk Mail", "垃圾邮件", "垃圾箱", "迷惑メール", "Bulk"};
        for (String[] list : new String[][]{candidates, generic}) {
            for (String cand : list) {
                for (Map.Entry<String, String> e : folders.entrySet()) {
                    if (e.getKey().toLowerCase(Locale.ROOT).equals(cand.toLowerCase(Locale.ROOT))) {
                        return e.getValue();
                    }
                }
            }
        }
        return null;
    }

    public String junkDisplayName(String raw) {
        for (Map.Entry<String, String> e : folders.entrySet()) {
            if (e.getValue().equals(raw)) return e.getKey();
        }
        return "原生垃圾箱";
    }

    public void select(String folderName) throws IOException {
        String raw = "INBOX".equals(folderName) ? "INBOX" : folders.get(folderName);
        if (raw == null) raw = encodeMutf7(folderName);
        command("SELECT " + quote(raw));
    }

    public List<String> searchUids() throws IOException {
        List<Resp> res = command("UID SEARCH ALL");
        List<String> uids = new ArrayList<>();
        for (Resp r : res) {
            if (r.line.startsWith("* SEARCH")) {
                String[] parts = r.line.substring(8).trim().split("\\s+");
                for (String p : parts) if (p.matches("\\d+")) uids.add(p);
            }
        }
        return uids;
    }

    /** 按发件人搜索当前文件夹的 UID（IMAP FROM 为子串匹配，调用方需按真实 From 再精确核对）。 */
    public List<String> searchFrom(String sender) throws IOException {
        String safe = sender == null ? "" : sender.replace("\\", "").replace("\"", "").trim();
        List<Resp> res = command("UID SEARCH FROM \"" + safe + "\"");
        List<String> uids = new ArrayList<>();
        for (Resp r : res) {
            if (r.line.startsWith("* SEARCH")) {
                String[] parts = r.line.substring(8).trim().split("\\s+");
                for (String p : parts) if (p.matches("\\d+")) uids.add(p);
            }
        }
        return uids;
    }

    /** 只读拉取完整原邮件字节（BODY.PEEK 不改变已读标记），用于回复引用与 Reply-To/Message-ID。 */
    public byte[] fetchRaw(String uid) throws IOException {
        List<Resp> res = command("UID FETCH " + uid + " (BODY.PEEK[])");
        for (Resp r : res) {
            if (r.literal != null && r.literal.length > 0) return r.literal;
        }
        return null;
    }

    public Mail fetchMail(String uid) throws IOException {
        List<Resp> res = command("UID FETCH " + uid + " (BODY.PEEK[] FLAGS)");
        for (Resp r : res) {
            if (r.literal != null && r.literal.length > 0) {
                return ImapClient.parse(r.literal, uid);
            }
        }
        return null;
    }

    public Mail fetchSummary(String uid) throws IOException {
        List<Resp> res = command("UID FETCH " + uid + " (BODY.PEEK[HEADER] FLAGS)");
        for (Resp r : res) {
            if (r.literal != null && r.literal.length > 0) {
                return ImapClient.parse(r.literal, uid);
            }
        }
        return null;
    }

    public void moveUid(String uid, String destRaw) throws IOException {
        try {
            command("UID MOVE " + uid + " " + quote(destRaw));
            return;
        } catch (IOException ignored) {
            // 服务器不支持 MOVE，回退 COPY + \Deleted + EXPUNGE
        }
        command("UID COPY " + uid + " " + quote(destRaw));
        deleteUid(uid);
    }

    public void deleteUid(String uid) throws IOException {
        command("UID STORE " + uid + " +FLAGS (\\Deleted)");
        command("EXPUNGE");
    }

    @Override
    public void close() {
        try {
            if (out != null) out.write("A9999 LOGOUT\r\n".getBytes(StandardCharsets.US_ASCII));
            if (out != null) out.flush();
        } catch (Exception ignored) {
        }
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
    }

    // ---------- RFC822 / RFC2047 解析 ----------
    private static final Pattern RFC2047 = Pattern.compile("=\\?([^?]+)\\?([BbQq])\\?([^?]*)\\?=");

    public static String decodeHeader(String raw) {
        if (raw == null) return "";
        Matcher m = RFC2047.matcher(raw);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            sb.append(raw, last, m.start());
            String charset = m.group(1);
            String enc = m.group(2).toUpperCase(Locale.ROOT);
            String text = m.group(3);
            byte[] bytes;
            try {
                if ("B".equals(enc)) {
                    bytes = Base64.getDecoder().decode(text);
                } else {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    for (int i = 0; i < text.length(); i++) {
                        char c = text.charAt(i);
                        if (c == '_') bo.write(' ');
                        else if (c == '=' && i + 2 < text.length()) {
                            int v = Integer.parseInt(text.substring(i + 1, i + 3), 16);
                            bo.write(v);
                            i += 2;
                        } else bo.write(c);
                    }
                    bytes = bo.toByteArray();
                }
                try {
                    sb.append(new String(bytes, Charset.forName(charset)));
                } catch (Exception e) {
                    sb.append(new String(bytes, StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                sb.append(text);
            }
            last = m.end();
        }
        sb.append(raw.substring(last));
        return sb.toString().trim();
    }

    public static String headerValue(String headerText, String name) {
        String[] lines = headerText.split("\\r?\\n");
        StringBuilder val = new StringBuilder();
        boolean found = false;
        for (String line : lines) {
            if (!found && line.toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT) + ":")) {
                val.append(line.substring(name.length() + 1).trim());
                found = true;
            } else if (found && (line.startsWith(" ") || line.startsWith("\t"))) {
                val.append(' ').append(line.trim());
            } else if (found) {
                break;
            }
        }
        return found ? val.toString() : "";
    }

    public static Mail parse(byte[] raw, String uid) {
        Mail mail = new Mail();
        mail.uid = uid;
        String latin = new String(raw, StandardCharsets.ISO_8859_1);
        int sep = latin.indexOf("\r\n\r\n");
        int sepLen = 4;
        if (sep < 0) {
            sep = latin.indexOf("\n\n");
            sepLen = 2;
        }
        String headers = sep >= 0 ? latin.substring(0, sep) : latin;
        String bodyLatin = sep >= 0 ? latin.substring(sep + sepLen) : "";

        String from = decodeHeader(headerValue(headers, "From"));
        String subject = decodeHeader(headerValue(headers, "Subject"));
        String date = headerValue(headers, "Date");
        String ctype = headerValue(headers, "Content-Type");

        String name = "";
        String addr = "";
        int lt = from.indexOf('<');
        int gt = from.indexOf('>', lt + 1);
        if (lt >= 0 && gt > lt) {
            name = from.substring(0, lt).replace("\"", "").trim();
            addr = from.substring(lt + 1, gt).trim().toLowerCase(Locale.ROOT);
        } else {
            addr = from.trim().toLowerCase(Locale.ROOT);
        }
        mail.senderName = name;
        mail.sender = addr.isEmpty() ? "(未知发件人)" : addr;
        mail.subject = subject.isEmpty() ? "(无主题)" : subject;
        mail.date = date.length() > 40 ? date.substring(0, 40) : date;

        // 提取正文：优先用 ReplySupport 的完整 MIME 解码（正确处理 quoted-printable / base64 / 多部分边界）
        String decoded = ReplySupport.extractPlainBody(raw);
        if (decoded.isEmpty()) {
            // 纯 HTML 邮件兜底：取 text/html 段（或直接正文）按 CTE 解码并去标签
            String partHtml = bodyLatin;
            String htmlHeaders = headers;
            if (ctype.toLowerCase(Locale.ROOT).contains("multipart")) {
                Matcher hm = Pattern.compile("(?i)Content-Type:\\s*text/html").matcher(bodyLatin);
                if (hm.find()) {
                    int hs = bodyLatin.lastIndexOf("\n", hm.start());
                    hs = hs < 0 ? 0 : hs + 1;
                    int pSep = bodyLatin.indexOf("\r\n\r\n", hm.end());
                    int pLen = 4;
                    if (pSep < 0 || pSep - hm.end() > 800) {
                        pSep = bodyLatin.indexOf("\n\n", hm.end());
                        pLen = 2;
                    }
                    if (pSep > 0) {
                        htmlHeaders = bodyLatin.substring(hs, pSep);
                        int cut = bodyLatin.length();
                        Matcher boundary = Pattern.compile("(?m)^--[^\\r\\n]{1,80}$").matcher(bodyLatin);
                        while (boundary.find()) {
                            if (boundary.start() > pSep) {
                                cut = boundary.start();
                                break;
                            }
                        }
                        partHtml = bodyLatin.substring(pSep + pLen, cut);
                    }
                }
            }
            String cte = headerValue(htmlHeaders, "Content-Transfer-Encoding");
            String cs = ReplySupport.charsetOf(headerValue(htmlHeaders, "Content-Type"));
            decoded = ReplySupport.htmlToText(ReplySupport.decodeBody(partHtml, cte, cs));
        }
        mail.body = decoded == null ? "" : ReplySupport.cleanBodyText(decoded.trim());
        if (mail.body.length() > 8000) mail.body = mail.body.substring(0, 8000);
        String clean = mail.body.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        mail.snippet = clean.length() > 400 ? clean.substring(0, 400) : clean;
        return mail;
    }

    public Map<String, String> getFolders() {
        return folders;
    }
}
