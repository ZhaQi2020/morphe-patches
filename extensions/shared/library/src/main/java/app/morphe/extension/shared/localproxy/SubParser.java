package app.morphe.extension.shared.localproxy;

import android.util.Base64;

import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;

/**
 * 解析 vless:// 订阅。
 *
 * 不用 java.net.URI：机场给的节点名经常带空格、emoji、竖线，URI 构造会直接抛
 * URISyntaxException，整行被丢掉。之前"20 个节点只解析出 2 个"就是这么来的，
 * 候选只剩两个、其中一个还是坏的，于是满屏 timeout。这里改成手工切分。
 */
public class SubParser {

    static class ParseResult {
        final List<Node> nodes = new ArrayList<>();
        int total, dropped;
        String firstDropReason = "";
    }

    /** Subscription body may be raw vless:// lines or base64 of them. */
    public static List<Node> parse(String body) {
        return parseDetailed(body).nodes;
    }

    public static ParseResult parseDetailed(String body) {
        ParseResult result = new ParseResult();
        if (body == null) return result;
        String text = body.trim();
        if (!text.contains("vless://") && !text.contains("://")) {
            text = decodeBase64(text);
        }
        for (String line : text.split("\\r?\\n")) {
            line = line.trim();
            if (!line.startsWith("vless://")) continue;
            result.total++;
            Node n = parseNode(line);
            if (n != null) {
                result.nodes.add(n);
            } else {
                result.dropped++;
                if (result.firstDropReason.isEmpty()) {
                    result.firstDropReason = line.length() > 90 ? line.substring(0, 90) : line;
                }
            }
        }
        return result;
    }

    /**
     * 订阅体可能是 vless:// 明文，也可能是整段 base64。
     *
     * 坑：Android 的 Base64 遇到字母表外的字符是**静默丢弃**而不是抛异常。机场输出的
     * 是标准 base64（含 '/'），若先按 URL_SAFE 解，'/' 被吃掉，字节流从第一个 '/' 起
     * 整体错位——19 个节点只能解出 7 个，剩下的 IP 和中文节点名全是乱码。
     * 所以必须先按标准字母表解，并且校验结果里真的有 "://" 才认。
     */
    static String decodeBase64(String s) {
        String clean = s.replaceAll("\\s", "");
        if (clean.isEmpty()) return "";
        int pad = (4 - clean.length() % 4) % 4;
        StringBuilder sb = new StringBuilder(clean);
        for (int i = 0; i < pad; i++) sb.append('=');
        String padded = sb.toString();

        int[] flags = {Base64.NO_WRAP, Base64.NO_WRAP | Base64.URL_SAFE};
        for (int f : flags) {
            try {
                String out = new String(Base64.decode(padded, f), "UTF-8");
                if (out.contains("://")) return out;
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static String dec(String v) {
        try {
            return URLDecoder.decode(v, "UTF-8");
        } catch (Exception e) {
            return v;
        }
    }

    static Node parseNode(String line) {
        try {
            String s = line.substring("vless://".length());

            String frag = null;
            int hash = s.indexOf('#');
            if (hash >= 0) {
                frag = s.substring(hash + 1);
                s = s.substring(0, hash);
            }

            String query = null;
            int q = s.indexOf('?');
            if (q >= 0) {
                query = s.substring(q + 1);
                s = s.substring(0, q);
            }

            int at = s.lastIndexOf('@');
            if (at <= 0) return null;
            String uuid = s.substring(0, at);
            String hostPort = s.substring(at + 1);
            if (uuid.isEmpty() || hostPort.isEmpty()) return null;

            String server;
            int port = 443;
            if (hostPort.startsWith("[")) {           // [IPv6]:port
                int rb = hostPort.indexOf(']');
                if (rb < 0) return null;
                server = hostPort.substring(1, rb);
                int c = hostPort.indexOf(':', rb);
                if (c > 0) port = parseInt(hostPort.substring(c + 1), 443);
            } else {
                int c = hostPort.lastIndexOf(':');
                if (c > 0) {
                    server = hostPort.substring(0, c);
                    port = parseInt(hostPort.substring(c + 1), 443);
                } else {
                    server = hostPort;
                }
            }
            if (server.isEmpty()) return null;

            Node n = new Node();
            n.uuid = uuid;
            n.server = server;
            n.port = port;
            n.name = frag == null || frag.isEmpty() ? server : tidy(dec(frag));
            if (n.name.isEmpty()) n.name = server;

            String net = "tcp", sec = "none", path = "/", host = "", sni = "";
            if (query != null) {
                for (String kv : query.split("&")) {
                    int i = kv.indexOf('=');
                    if (i <= 0) continue;
                    String k = kv.substring(0, i);
                    String v = dec(kv.substring(i + 1));
                    if (k.equals("type")) net = v;
                    else if (k.equals("security")) sec = v;
                    else if (k.equals("path")) path = v;
                    else if (k.equals("host")) host = v;
                    else if (k.equals("sni")) sni = v;
                }
            }

            if (!sec.equalsIgnoreCase("tls")) return null;                      // 只支持 TLS
            if (!net.equalsIgnoreCase("ws") && !net.equalsIgnoreCase("tcp")) return null;
            n.ws = net.equalsIgnoreCase("ws");
            n.path = path.isEmpty() ? "/" : path;
            n.host = host.isEmpty() ? (sni.isEmpty() ? n.server : sni) : host;
            n.sni = sni.isEmpty() ? n.host : sni;
            return n;
        } catch (Exception e) {
            return null;
        }
    }

    /** 去掉 U+200B..U+200F、U+2060、U+FEFF、U+00AD 这类不可见字符，机场常拿它们给节点名"打码"。 */
    static String tidy(String v) {
        if (v == null) return "";
        StringBuilder b = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\u200E' || c == '\u200F'
                    || c == '\u2060' || c == '\uFEFF' || c == '\u00AD') continue;
            b.append(c);
        }
        return b.toString().trim();
    }

    private static int parseInt(String s, int fallback) {
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 && v < 65536 ? v : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }
}