package com.mailguard.android;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 邮件回复与文件附件的 MIME 构建 / 原邮件上下文解析（纯 Java，不依赖 Android SDK，便于 JVM 单元测试）。
 * 规则与电脑版保持一致：Reply-To 优先、Re: 主题去重、In-Reply-To / References 会话头、附件总大小 ≤ 18MB。
 */
public final class ReplySupport {
    public static final long MAX_ATTACHMENT_BYTES = 18L * 1024 * 1024;
    private static final Pattern ADDR_PATTERN = Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    private static final String CRLF = "\r\n";

    private ReplySupport() {
    }

    public static class ReplyContext {
        public String to = "";
        public String subject = "";
        public String messageId = "";
        public String references = "";
        public String origFrom = "";
        public String origDate = "";
        public String origSubject = "";
        public String body = "";
        public String deliveredTo = "";
        public String toHeader = "";
        public String loginUser = "";
    }

    public static class Attachment {
        public final String fileName;
        public final String mimeType;
        public final byte[] data;

        public Attachment(String fileName, String mimeType, byte[] data) {
            this.fileName = (fileName == null || fileName.trim().isEmpty()) ? "file" : fileName;
            this.mimeType = sanitizeMime(mimeType);
            this.data = data == null ? new byte[0] : data;
        }
    }

    private static String sanitizeMime(String mime) {
        if (mime == null || !mime.matches("(?i)[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) {
            return "application/octet-stream";
        }
        return mime.toLowerCase(Locale.ROOT);
    }

    public static String stripCrlf(String s) {
        return s == null ? "" : s.replace("\r", " ").replace("\n", " ").trim();
    }

    public static String replySubject(String subject) {
        String s = stripCrlf(subject);
        if (s.isEmpty()) s = "(无主题)";
        return s.toLowerCase(Locale.ROOT).startsWith("re:") ? s : "Re: " + s;
    }

    public static List<String> parseRecipients(String toText) {
        List<String> out = new ArrayList<>();
        if (toText == null) return out;
        Matcher m = ADDR_PATTERN.matcher(toText);
        while (m.find()) {
            String addr = m.group(0);
            boolean dup = false;
            for (String s : out) {
                if (s.equalsIgnoreCase(addr)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) out.add(addr);
        }
        return out;
    }

    /** 推导 SMTP 发件人地址：非雅虎优先完整 username；Yahoo 日本兼容只填 ID 或地址笔误。 */
    public static String fromAddressFor(String provider, String username, String loginUser,
                                       String deliveredTo, String toHeader) {
        String u = username == null ? "" : username.trim();
        String lu = loginUser == null ? "" : loginUser.trim();
        if (!"YahooJP".equals(provider)) {
            if (u.contains("@")) return u;
            if (lu.contains("@")) return lu;
            return u;
        }
        String local = (lu.isEmpty() ? u.split("@")[0] : lu.split("@")[0]).toLowerCase(Locale.ROOT);
        String[] candidates = {deliveredTo, toHeader, u};
        for (String c : candidates) {
            if (c == null) continue;
            String a = c.trim();
            int at = a.lastIndexOf('@');
            if (at <= 0) continue;
            String aLocal = a.substring(0, at).toLowerCase(Locale.ROOT);
            String aDom = a.substring(at + 1).toLowerCase(Locale.ROOT);
            if (aLocal.equals(local) && (aDom.equals("yahoo.co.jp") || aDom.equals("ymail.ne.jp"))) {
                return aLocal + "@" + aDom;
            }
        }
        return local + "@yahoo.co.jp";
    }

    public static List<String> smtpLoginCandidates(String provider, String username, String fromAddr, String loginUser) {
        List<String> out = new ArrayList<>();
        String u = username == null ? "" : username.trim();
        String uLocal = u.contains("@") ? u.substring(0, u.indexOf('@')) : u;
        String[] ordered = "YahooJP".equals(provider)
                ? new String[]{fromAddr, loginUser, uLocal, u}
                : new String[]{u, fromAddr, loginUser};
        for (String s : ordered) {
            String t = s == null ? "" : s.trim();
            if (t.isEmpty()) continue;
            boolean dup = false;
            for (String existing : out) if (existing.equals(t)) dup = true;
            if (!dup) out.add(t);
        }
        return out;
    }

    public static String formatQuote(String origFrom, String origDate, String origSubject, String body) {
        StringBuilder sb = new StringBuilder();
        sb.append(CRLF).append(CRLF)
                .append("---------------- 原始邮件 ----------------").append(CRLF)
                .append("发件人：").append(origFrom == null || origFrom.isEmpty() ? "(未知发件人)" : origFrom).append(CRLF)
                .append("时间：").append(origDate == null ? "" : origDate).append(CRLF)
                .append("主题：").append(origSubject == null ? "" : origSubject).append(CRLF)
                .append(CRLF);
        String b = body == null ? "" : body;
        if (b.length() > 60000) b = b.substring(0, 60000);
        for (String line : b.split("\\r?\\n", -1)) {
            String t = line.trim().isEmpty() ? ">" : "> " + line;
            sb.append(t).append(CRLF);
        }
        return sb.toString();
    }

    public static ReplyContext parseReplyContext(byte[] raw, String fallbackSender, String fallbackBody,
                                                 String fallbackSubject, String fallbackDate, String fallbackSenderName) {
        ReplyContext ctx = new ReplyContext();
        String latin = new String(raw, StandardCharsets.ISO_8859_1);
        int sep = latin.indexOf("\r\n\r\n");
        if (sep < 0) sep = latin.indexOf("\n\n");
        String headers = sep >= 0 ? latin.substring(0, sep) : latin;

        String replyTo = firstAddress(ImapClient.decodeHeader(ImapClient.headerValue(headers, "Reply-To")));
        String fromDecoded = ImapClient.decodeHeader(ImapClient.headerValue(headers, "From"));
        String fromAddr = firstAddress(fromDecoded);
        if (fromAddr.isEmpty()) fromAddr = fallbackSender == null ? "" : fallbackSender;
        ctx.to = replyTo.isEmpty() ? fromAddr : replyTo;

        String subj = ImapClient.decodeHeader(ImapClient.headerValue(headers, "Subject"));
        ctx.origSubject = subj.isEmpty() ? (fallbackSubject == null ? "(无主题)" : fallbackSubject) : subj;
        ctx.subject = replySubject(ctx.origSubject);
        String date = ImapClient.headerValue(headers, "Date");
        ctx.origDate = date.isEmpty() ? (fallbackDate == null ? "" : fallbackDate) : date;
        String dispName = fromDecoded.contains("<") ? fromDecoded.substring(0, fromDecoded.indexOf('<')).replace("\"", "").trim() : "";
        if (dispName.isEmpty()) dispName = fallbackSenderName == null ? "" : fallbackSenderName;
        ctx.origFrom = dispName.isEmpty() ? fromAddr : dispName + " <" + fromAddr + ">";

        ctx.messageId = stripCrlf(ImapClient.headerValue(headers, "Message-ID"));
        ctx.references = stripCrlf(ImapClient.headerValue(headers, "References"));
        ctx.toHeader = firstAddress(ImapClient.decodeHeader(ImapClient.headerValue(headers, "To")));
        ctx.deliveredTo = stripCrlf(ImapClient.headerValue(headers, "Delivered-To"));

        String body = extractPlainBody(raw);
        ctx.body = body.isEmpty() ? (fallbackBody == null ? "" : fallbackBody) : body;
        return ctx;
    }

    private static String firstAddress(String text) {
        if (text == null) return "";
        Matcher m = ADDR_PATTERN.matcher(text);
        return m.find() ? m.group(0) : "";
    }

    static String extractPlainBody(byte[] raw) {
        try {
            String latin = new String(raw, StandardCharsets.ISO_8859_1);
            int sep = latin.indexOf("\r\n\r\n");
            int sepLen = 4;
            if (sep < 0) {
                sep = latin.indexOf("\n\n");
                sepLen = 2;
            }
            if (sep < 0) return "";
            String headers = latin.substring(0, sep);
            String body = latin.substring(sep + sepLen);
            String ctype = ImapClient.headerValue(headers, "Content-Type").toLowerCase(Locale.ROOT);
            if (ctype.contains("multipart/")) {
                Matcher bm = Pattern.compile("(?i)boundary\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))").matcher(
                        ImapClient.headerValue(headers, "Content-Type"));
                if (!bm.find()) return "";
                String boundary = bm.group(1) != null ? bm.group(1) : bm.group(2);
                String[] parts = body.split(Pattern.quote("--" + boundary));
                for (String part : parts) {
                    int pSep = part.indexOf("\r\n\r\n");
                    int pLen = 4;
                    if (pSep < 0) {
                        pSep = part.indexOf("\n\n");
                        pLen = 2;
                    }
                    if (pSep < 0) continue;
                    String pHead = part.substring(0, pSep).toLowerCase(Locale.ROOT);
                    if (pHead.contains("content-type:") && pHead.contains("text/plain")) {
                        String partCte = ImapClient.headerValue(part.substring(0, pSep), "Content-Transfer-Encoding");
                        String partCs = charsetOf(ImapClient.headerValue(part.substring(0, pSep), "Content-Type"));
                        return decodeBody(part.substring(pSep + pLen), partCte, partCs).trim();
                    }
                }
                return "";
            }
            String cte = ImapClient.headerValue(headers, "Content-Transfer-Encoding");
            String decoded = decodeBody(body, cte, charsetOf(ImapClient.headerValue(headers, "Content-Type")));
            return ctype.contains("text/html") ? htmlToText(decoded) : decoded.trim();
        } catch (Exception e) {
            return "";
        }
    }

    static String htmlToText(String s) {
        if (s == null) return "";
        String t = s.replaceAll("(?is)<(script|style)[^>]*>.*?(?:</\\1>|</head>|$)", " ")
                .replaceAll("(?i)<br\\s*/?>|</p>|</div>|</tr>|</li>", "\n")
                .replaceAll("<[^>]+>", " ")
                .replace("&nbsp;", " ").replace("&amp;", "&")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace('\r', ' ').replaceAll("\\n[ \\t]+", "\n");
        return cleanBodyText(t);
    }

    /** 剥掉邮件正文里残留的 CSS 样式规则（部分邮件把 HTML/CSS 源码直接当纯文本发）。 */
    static String cleanBodyText(String s) {
        if (s == null || s.isEmpty()) return "";
        String[] lines = s.replace('\r', ' ').split("\n");
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            if (isCssNoise(line.trim())) continue;
            out.append(line).append('\n');
        }
        return out.toString().replaceAll("\\n{3,}", "\n\n").trim();
    }

    private static boolean isCssNoise(String line) {
        if (line.isEmpty() || line.length() > 400) return false;
        if (!(line.contains("{") && line.contains("}"))) return false;
        if (!Pattern.compile("(?i)(?:font-size|font-family|margin|padding|color|text-decoration|background|border|line-height|display|width|height)\\s*:")
                .matcher(line).find()) return false;
        int cjk = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) cjk++;
        }
        return cjk <= 2;
    }

    static String charsetOf(String contentType) {
        Matcher cm = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([a-zA-Z0-9_\\-]+)").matcher(contentType == null ? "" : contentType);
        return cm.find() ? cm.group(1) : "UTF-8";
    }

    static String decodeBody(String bodyIso, String cte, String charsetName) {
        try {
            String c = cte == null ? "" : cte.toLowerCase(Locale.ROOT).trim();
            byte[] bytes;
            if (c.contains("base64")) {
                String clean = bodyIso.replaceAll("\\s+", "");
                if (clean.isEmpty()) return "";
                bytes = Base64.getDecoder().decode(clean);
            } else if (c.contains("quoted-printable")) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                for (int i = 0; i < bodyIso.length(); i++) {
                    char ch = bodyIso.charAt(i);
                    if (ch == '=' && i + 1 < bodyIso.length()) {
                        if (bodyIso.charAt(i + 1) == '\r' && i + 2 < bodyIso.length() && bodyIso.charAt(i + 2) == '\n') {
                            i += 2;
                            continue;
                        }
                        if (bodyIso.charAt(i + 1) == '\n') {
                            i += 1;
                            continue;
                        }
                        if (i + 2 < bodyIso.length()) {
                            try {
                                bo.write(Integer.parseInt(bodyIso.substring(i + 1, i + 3), 16));
                                i += 2;
                                continue;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                    bo.write(ch);
                }
                bytes = bo.toByteArray();
            } else {
                bytes = bodyIso.getBytes(StandardCharsets.ISO_8859_1);
            }
            try {
                return new String(bytes, Charset.forName(charsetName));
            } catch (Exception e) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return "";
        }
    }

    /** RFC2047 B 编码（非 ASCII 头字段），按 UTF-8 字符边界切块，避免中文断码。 */
    public static String encodeHeaderValue(String text) {
        String clean = stripCrlf(text);
        boolean ascii = true;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c < 32 || c > 126) {
                ascii = false;
                break;
            }
        }
        if (ascii) return clean;
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < clean.length()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            while (i < clean.length()) {
                int cp = clean.codePointAt(i);
                String s = new String(Character.toChars(cp));
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                if (buf.size() + b.length > 36) break;
                buf.write(b, 0, b.length);
                i += Character.charCount(cp);
            }
            if (sb.length() > 0) sb.append(CRLF).append(' ');
            sb.append("=?UTF-8?B?").append(Base64.getEncoder().encodeToString(buf.toByteArray())).append("?=");
        }
        return sb.toString();
    }

    private static String encodeParamValue(String name) {
        String clean = stripCrlf(name).replace("\"", "'").replace("\\", "_");
        boolean ascii = true;
        for (int i = 0; i < clean.length(); i++) {
            if (clean.charAt(i) > 126) ascii = false;
        }
        if (ascii) return clean;
        // 非 ASCII 文件名使用 RFC2231 filename* / name* 百分号编码，邮箱客户端普遍支持
        return null;
    }

    private static String rfc2231(String name) {
        byte[] bytes = stripCrlf(name).getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder("utf-8''");
        for (byte b : bytes) {
            int v = b & 0xff;
            char c = (char) v;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_') {
                sb.append(c);
            } else {
                sb.append('%').append(String.format(Locale.US, "%02X", v));
            }
        }
        return sb.toString();
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) throws java.io.IOException {
        out.write(s.getBytes(StandardCharsets.US_ASCII));
    }

    private static void writeBase64Wrapped(ByteArrayOutputStream out, byte[] data) throws java.io.IOException {
        String b64 = Base64.getEncoder().encodeToString(data);
        for (int i = 0; i < b64.length(); i += 76) {
            writeAscii(out, b64.substring(i, Math.min(b64.length(), i + 76)) + CRLF);
        }
    }

    public static byte[] buildMimeMessage(String fromAddr, String toText, String subject, String fullBody,
                                          ReplyContext orig, List<Attachment> attachments) throws java.io.IOException {
        List<String> recips = parseRecipients(toText);
        if (recips.isEmpty()) throw new java.io.IOException("收件人邮箱地址格式不正确");
        validateAttachmentSizes(attachments);
        List<Attachment> atts = attachments == null ? new ArrayList<>() : attachments;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String subj = subject == null || stripCrlf(subject).isEmpty()
                ? replySubject(orig != null ? orig.origSubject : "") : stripCrlf(subject);
        writeAscii(out, "From: " + stripCrlf(fromAddr) + CRLF);
        writeAscii(out, "To: " + String.join(", ", recips) + CRLF);
        writeAscii(out, "Subject: " + encodeHeaderValue(subj) + CRLF);
        writeAscii(out, "Date: " + new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).format(new Date()) + CRLF);
        writeAscii(out, "Message-ID: <" + UUID.randomUUID().toString().replace("-", "") + "@mailguard>" + CRLF);
        writeAscii(out, "MIME-Version: 1.0" + CRLF);
        if (orig != null && orig.messageId != null && !orig.messageId.trim().isEmpty()) {
            String mid = stripCrlf(orig.messageId);
            writeAscii(out, "In-Reply-To: " + mid + CRLF);
            String refs = orig.references == null ? "" : stripCrlf(orig.references);
            writeAscii(out, "References: " + (refs.isEmpty() ? mid : refs + " " + mid) + CRLF);
        }

        String plainBody = fullBody == null ? "" : fullBody.replace("\r\n", "\n").replace('\r', '\n').replace("\n", CRLF);
        if (atts.isEmpty()) {
            writeAscii(out, "Content-Type: text/plain; charset=\"utf-8\"" + CRLF);
            writeAscii(out, "Content-Transfer-Encoding: base64" + CRLF + CRLF);
            writeBase64Wrapped(out, plainBody.getBytes(StandardCharsets.UTF_8));
        } else {
            String boundary = "----=_MailGuardPart_" + UUID.randomUUID().toString().replace("-", "");
            writeAscii(out, "Content-Type: multipart/mixed; boundary=\"" + boundary + "\"" + CRLF + CRLF);
            writeAscii(out, "This is a multi-part message in MIME format." + CRLF + CRLF);
            writeAscii(out, "--" + boundary + CRLF);
            writeAscii(out, "Content-Type: text/plain; charset=\"utf-8\"" + CRLF);
            writeAscii(out, "Content-Transfer-Encoding: base64" + CRLF + CRLF);
            writeBase64Wrapped(out, plainBody.getBytes(StandardCharsets.UTF_8));
            for (Attachment a : atts) {
                String enc = encodeParamValue(a.fileName);
                String nameParam = enc != null ? "filename=\"" + enc + "\"" : "filename*=" + rfc2231(a.fileName);
                String nameParam2 = enc != null ? "name=\"" + enc + "\"" : "name*=" + rfc2231(a.fileName);
                writeAscii(out, "--" + boundary + CRLF);
                writeAscii(out, "Content-Type: " + a.mimeType + "; " + nameParam2 + CRLF);
                writeAscii(out, "Content-Transfer-Encoding: base64" + CRLF);
                writeAscii(out, "Content-Disposition: attachment; " + nameParam + CRLF + CRLF);
                writeBase64Wrapped(out, a.data);
            }
            writeAscii(out, "--" + boundary + "--" + CRLF);
        }
        return out.toByteArray();
    }

    public static void validateAttachmentSizes(List<Attachment> atts) throws java.io.IOException {
        long total = 0;
        for (Attachment a : atts == null ? new ArrayList<Attachment>() : atts) {
            total += a.data.length;
        }
        if (total > MAX_ATTACHMENT_BYTES) {
            throw new java.io.IOException(String.format(Locale.US,
                    "附件总大小 %.1fMB 超过 18MB 上限，请分批发送或先压缩。", total / (1024.0 * 1024.0)));
        }
    }
}
