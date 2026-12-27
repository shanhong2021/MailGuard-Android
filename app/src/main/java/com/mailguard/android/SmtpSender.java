package com.mailguard.android;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** 纯 SSLSocket 实现的 SMTP 客户端（支持多登录候选重试、Dot-stuffing 和中文报错提示）。 */
public final class SmtpSender {

    /** 测试时可注入本地明文 Socket 工厂，正式运行默认使用 SSL 465 直连。 */
    public interface SocketProvider {
        Socket open(String host, int port, int timeoutMs) throws IOException;
    }

    private static final SocketProvider DEFAULT_PROVIDER = new SocketProvider() {
        @Override
        public Socket open(String host, int port, int timeoutMs) throws IOException {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket s = (SSLSocket) factory.createSocket(host, port);
            s.setSoTimeout(timeoutMs);
            s.startHandshake();
            return s;
        }
    };

    private SmtpSender() {
    }

    private static class Reply {
        int code;
        String text;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') continue;
            if (b == '\n') break;
            buf.write(b);
        }
        if (b == -1 && buf.size() == 0) throw new IOException("SMTP 连接已关闭");
        return new String(buf.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static Reply readReply(InputStream in) throws IOException {
        String first = readLine(in);
        if (first.length() < 3 || !Character.isDigit(first.charAt(0))) {
            throw new IOException("SMTP 响应格式异常：" + first);
        }
        int code = Integer.parseInt(first.substring(0, 3));
        String last = first;
        if (first.length() > 3 && first.charAt(3) == '-') {
            String prefix = code + " ";
            while (true) {
                String line = readLine(in);
                last = line;
                if (line.startsWith(prefix)) break;
            }
        }
        Reply r = new Reply();
        r.code = code;
        r.text = last;
        return r;
    }

    private static void writeLine(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void writeDotStuffed(OutputStream out, byte[] msg) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(msg.length + 1024);
        boolean atLineStart = true;
        boolean endedWithCrlf = false;
        for (int i = 0; i < msg.length; i++) {
            int b = msg[i] & 0xff;
            if (b == '\r') {
                body.write('\r');
                body.write('\n');
                if (i + 1 < msg.length && (msg[i + 1] & 0xff) == '\n') i++;
                atLineStart = true;
                endedWithCrlf = true;
            } else if (b == '\n') {
                body.write('\r');
                body.write('\n');
                atLineStart = true;
                endedWithCrlf = true;
            } else {
                if (atLineStart && b == '.') body.write('.');
                body.write(b);
                atLineStart = false;
                endedWithCrlf = false;
            }
        }
        if (!endedWithCrlf) {
            body.write('\r');
            body.write('\n');
        }
        out.write(body.toByteArray());
        out.write(".\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    public static void send(String host, int port, String password, List<String> loginCandidates,
                            String fromAddr, List<String> recipients, byte[] message, int timeoutSec) throws IOException {
        send(host, port, password, loginCandidates, fromAddr, recipients, message, timeoutSec, DEFAULT_PROVIDER);
    }

    public static void send(String host, int port, String password, List<String> loginCandidates,
                            String fromAddr, List<String> recipients, byte[] message, int timeoutSec,
                            SocketProvider provider) throws IOException {
        int timeoutMs = Math.max(timeoutSec, 15) * 1000;
        Socket socket = provider.open(host, port, timeoutMs);
        try {
            socket.setSoTimeout(timeoutMs);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 32768);
            OutputStream out = socket.getOutputStream();

            Reply r = readReply(in);
            if (r.code != 220) throw new IOException("SMTP 服务器拒绝连接：" + r.text);

            writeLine(out, "EHLO mailguard.local");
            r = readReply(in);
            if (r.code != 250) {
                writeLine(out, "HELO mailguard.local");
                r = readReply(in);
                if (r.code != 250) throw new IOException("SMTP EHLO 失败：" + r.text);
            }

            boolean loggedIn = false;
            String lastAuthErr = "";
            for (String user : loginCandidates) {
                writeLine(out, "AUTH LOGIN");
                r = readReply(in);
                if (r.code == 334) {
                    writeLine(out, Base64.getEncoder().encodeToString(user.getBytes(StandardCharsets.UTF_8)));
                    r = readReply(in);
                    if (r.code == 334) {
                        writeLine(out, Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
                        r = readReply(in);
                        if (r.code == 235) {
                            loggedIn = true;
                            break;
                        }
                    }
                    lastAuthErr = r.text;
                    continue;
                }
                // 服务器不支持 AUTH LOGIN 时尝试 AUTH PLAIN
                String plainToken = Base64.getEncoder().encodeToString(
                        ("\0" + user + "\0" + password).getBytes(StandardCharsets.UTF_8));
                writeLine(out, "AUTH PLAIN " + plainToken);
                r = readReply(in);
                if (r.code == 235) {
                    loggedIn = true;
                    break;
                }
                lastAuthErr = r.text;
            }
            if (!loggedIn) {
                throw new IOException(
                        "SMTP 登录被邮箱服务器拒绝。请确认：1) 授权码/应用密码与 IMAP 相同且 SMTP 服务已开启；"
                                + "2) Yahoo 日本网页版 設定→IMAP/POP/SMTPアクセス 中已允许 SMTP「利用する」。"
                                + "服务器返回：" + lastAuthErr);
            }

            writeLine(out, "MAIL FROM:<" + fromAddr + ">");
            r = readReply(in);
            if (r.code != 250 && r.code != 251) {
                throw new IOException("发件人地址被服务器拒绝（" + fromAddr + "）：" + r.text);
            }

            int accepted = 0;
            String lastRcptErr = "";
            for (String rcpt : recipients) {
                writeLine(out, "RCPT TO:<" + rcpt + ">");
                r = readReply(in);
                if (r.code == 250 || r.code == 251) accepted++;
                else lastRcptErr = r.text;
            }
            if (accepted == 0) {
                throw new IOException("收件人地址被服务器拒收：" + lastRcptErr);
            }

            writeLine(out, "DATA");
            r = readReply(in);
            if (r.code != 354) throw new IOException("SMTP DATA 指令被拒绝：" + r.text);

            writeDotStuffed(out, message);
            r = readReply(in);
            if (r.code != 250) throw new IOException("邮件提交失败：" + r.text);

            try {
                writeLine(out, "QUIT");
            } catch (Exception ignored) {
            }
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }
}
