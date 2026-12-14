package app.morphe.extension.music.patches.localproxy;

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

    static String decodeBase64(String s) {
        String clean = s.replaceAll("\\s", "");
        byte[] raw = null;
        try {
            raw = Base64.decode(clean, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        } catch (Exception ignored) {
        }
        if (raw == null) {
            try {
                raw = Base64.decode(clean, Base64.DEFAULT);
            } catch (Exception ignored) {
            }
        }
        if (raw == null) return "";
        return new String(raw);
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
            n.name = frag == null || frag.isEmpty() ? server : dec(frag);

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

    private static int parseInt(String s, int fallback) {
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 && v < 65536 ? v : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }
}