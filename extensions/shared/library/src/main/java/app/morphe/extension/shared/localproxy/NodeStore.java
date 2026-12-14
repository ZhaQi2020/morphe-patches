package app.morphe.extension.shared.localproxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * 把上次成功的节点列表落到 SharedPreferences。
 * 作用：冷启动时不用等订阅拉取 + 测速，端口一起来就能立刻用上次的节点服务，
 * 订阅临时拉不动（DNS 被墙、面板挂了）时也不会整个瘫掉。
 */
public final class NodeStore {
    private static final String TAG = "MPProxy";
    private static final String PREFS = "morphe_local_proxy";
    private static final String KEY_NODES = "nodes_v1";
    private static final String KEY_BEST = "best_v1";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static SharedPreferences prefs() {
        Context c = app.morphe.extension.shared.Utils.getContext();
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void save(List<Node> nodes, Node best) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Node n : nodes) {
                if (n.server.isEmpty() || n.uuid.isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(b64(n.name)).append('|')
                        .append(n.server).append('|')
                        .append(n.port).append('|')
                        .append(b64(n.uuid)).append('|')
                        .append(n.ws ? '1' : '0').append('|')
                        .append(b64(n.path)).append('|')
                        .append(b64(n.host)).append('|')
                        .append(b64(n.sni)).append('|')
                        .append(n.latency).append('|')
                        .append(n.passed ? '1' : '0');
            }
            SharedPreferences.Editor e = prefs().edit();
            e.putString(KEY_NODES, sb.toString());
            e.putString(KEY_BEST, best == null ? "" : best.server + ":" + best.port + ":" + best.uuid);
            e.apply();
        } catch (Throwable t) {
            ProxyLog.w("缓存写入失败: " + t);
        }
    }

    public static List<Node> load() {
        List<Node> out = new ArrayList<>();
        try {
            String raw = prefs().getString(KEY_NODES, "");
            if (raw == null || raw.isEmpty()) return out;
            for (String line : raw.split("\n")) {
                String[] f = line.split("\\|", -1);
                if (f.length != 9 && f.length != 10) continue;
                Node n = new Node();
                n.name = unb64(f[0]);
                n.server = f[1];
                n.port = parseInt(f[2], 443);
                n.uuid = unb64(f[3]);
                n.ws = "1".equals(f[4]);
                n.path = unb64(f[5]);
                n.host = unb64(f[6]);
                n.sni = unb64(f[7]);
                n.latency = parseInt(f[8], -1);
                // 旧版本只有 9 个字段，那时能留下来的节点都是探测通过的，按延迟判断即可
                n.passed = f.length >= 10 ? "1".equals(f[9]) : n.latency > 0;
                if (!n.server.isEmpty() && !n.uuid.isEmpty()) out.add(n);
            }
        } catch (Throwable t) {
            ProxyLog.w("缓存读取失败: " + t);
        }
        return out;
    }

    /** 上次选中的节点，缓存命中就优先沿用它。 */
    public static Node lastBest(List<Node> nodes) {
        try {
            String key = prefs().getString(KEY_BEST, "");
            if (key == null || key.isEmpty()) return null;
            for (Node n : nodes) {
                if (key.equals(n.server + ":" + n.port + ":" + n.uuid)) return n;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String b64(String s) {
        if (s == null) s = "";
        return Base64.encodeToString(s.getBytes(UTF8), Base64.NO_WRAP);
    }

    private static String unb64(String s) {
        try {
            return new String(Base64.decode(s, Base64.NO_WRAP), UTF8);
        } catch (Exception e) {
            return "";
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private NodeStore() {
    }
}
