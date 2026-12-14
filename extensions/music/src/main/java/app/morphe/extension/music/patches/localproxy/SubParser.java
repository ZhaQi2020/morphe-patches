package app.morphe.extension.music.patches.localproxy;

import android.util.Base64;

import java.net.URI;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;

public class SubParser {

    /** Subscription body may be raw vless:// lines or base64 of them. */
    public static List<Node> parse(String body) {
        if (body == null) return new ArrayList<>();
        String text = body.trim();
        if (!text.contains("vless://") && !text.contains("://")) {
            text = decodeBase64(text);
        }
        List<Node> nodes = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            line = line.trim();
            if (!line.startsWith("vless://")) continue;
            Node n = parseNode(line);
            if (n != null) nodes.add(n);
        }
        return nodes;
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

    static Node parseNode(String line) {
        try {
            URI u = new URI(line);
            Node n = new Node();
            n.uuid = u.getUserInfo() == null ? "" : u.getUserInfo();
            n.server = u.getHost() == null ? "" : u.getHost();
            n.port = u.getPort() > 0 ? u.getPort() : 443;
            if (n.server.isEmpty() || n.uuid.isEmpty()) return null;

            String frag = u.getFragment();
            n.name = frag == null ? n.server : URLDecoder.decode(frag, "UTF-8");

            String net = "tcp", sec = "none", path = "/", host = "", sni = "";
            String q = u.getRawQuery();
            if (q != null) {
                for (String kv : q.split("&")) {
                    int i = kv.indexOf('=');
                    if (i <= 0) continue;
                    String k = kv.substring(0, i);
                    String v = URLDecoder.decode(kv.substring(i + 1), "UTF-8");
                    if (k.equals("type")) net = v;
                    else if (k.equals("security")) sec = v;
                    else if (k.equals("path")) path = v;
                    else if (k.equals("host")) host = v;
                    else if (k.equals("sni")) sni = v;
                }
            }
            if (!sec.equalsIgnoreCase("tls")) return null;          // 仅支持 TLS 节点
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
}
