package app.morphe.extension.shared.localproxy;

import android.app.Application;
import android.content.Context;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 进程内本地代理：
 *   1) 先把 127.0.0.1:PORT 监听起来（此时还没节点，请求返回 503）；
 *   2) 用上次缓存的最优节点立刻接管；
 *   3) 之后拉订阅 -> 快速测速 -> 握手校验 -> 热切换节点，定期刷新，失败自动重来。
 *
 * 关键点：监听永远早于任何网络操作。旧版本是先拉订阅、再对 17 个节点做 TCP+TLS 探测，
 * 最坏要一分多钟才 bind，这段窗口里 Cronet 连上去就是 ERR_PROXY_CONNECTION_FAILED。
 *
 * YouTube 是典型的「一个 App 好几个进程」：主进程之外还有 :push、:background 之类，
 * 每个进程都会执行 Application 初始化、都跑到这里。谁先抢到端口谁 listening，主进程
 * 抢不到就会一直显示「还未监听端口」，设置页怎么点都没反应 —— 所以这里只让主进程干活，
 * 并且把绑定失败做成可重试、可自愈。
 */
public final class ProxyHost {
    private static final String TAG = "MPProxy";

    private static volatile VlessServer server;
    private static volatile Node current;
    private static volatile boolean refreshRequested;
    private static volatile int boundPort = -1;
    private static volatile Thread worker;
    private static volatile String bindError = "";

    public static void start() {
        Thread alive = worker;
        if (alive != null && alive.isAlive()) return;

        synchronized (ProxyHost.class) {
            alive = worker;
            if (alive != null && alive.isAlive()) return;

            runHttpsFixer();
            ProxyLog.i("start() 注入生效，进程 " + processNameOrUnknown() + "，准备监听 127.0.0.1:" + port());
            Thread t = new Thread(new Runnable() {
                public void run() {
                    loop();
                }
            }, "mp-proxy-host");
            t.setDaemon(true);
            worker = t;
            t.start();
        }
    }

    /** 设置页点状态行时调用：下一次循环立刻重新拉订阅并选节点。 */
    public static void refreshNow() {
        refreshRequested = true;
        // 线程已经退出（异常、或上一次绑定彻底失败）时把它拉起来，不能让状态页点了没反应。
        start();
    }

    /** 给设置页显示的一行状态。 */
    public static String status() {
        if (!isMainProcess()) {
            return "由主进程负责监听（当前进程 " + processNameOrUnknown() + " 不重复监听）";
        }
        if (!enabled()) return "内置代理已关闭";

        if (boundPort <= 0) {
            String error = bindError;
            if (!error.isEmpty()) {
                return "端口 " + port() + " 监听失败：" + error + "（点此重试）";
            }
            Thread alive = worker;
            if (alive == null || !alive.isAlive()) return "代理线程未运行（点此启动）";
            return "还未监听端口（点此重试）";
        }

        Node n = current;
        if (n == null) return "监听 127.0.0.1:" + boundPort + "，正在拉节点…（点此重试）";
        return "127.0.0.1:" + boundPort + " · " + n.server + ":" + n.port
                + (n.latency > 0 ? " · " + n.latency + "ms" : "")
                + "（点此重新测速）";
    }

    private static boolean enabled() {
        try {
            return LocalProxySettings.ENABLED.get();
        } catch (Throwable t) {
            return true;
        }
    }

    private static String subUrl() {
        try {
            String v = LocalProxySettings.SUB_URL.get();
            if (v != null && !v.trim().isEmpty()) return v.trim();
        } catch (Throwable ignored) {
        }
        return ProxyConfig.SUB_URL == null ? "" : ProxyConfig.SUB_URL.trim();
    }

    private static int port() {
        try {
            int p = LocalProxySettings.PORT.get();
            if (p > 1024 && p < 65536) return p;
        } catch (Throwable ignored) {
        }
        return ProxyConfig.PORT;
    }

    private static void loop() {
        sleep(500L); // 让 App 自身初始化先完成

        if (!isMainProcess()) {
            ProxyLog.i("当前是子进程 " + processNameOrUnknown() + "，代理只在主进程运行");
            return;
        }

        while (true) {
            try {
                if (!enabled()) {
                    ProxyLog.i("内置代理已在设置里关闭，等待重新开启");
                    idleSleep(15000L);
                    continue;
                }

                VlessServer s = server;
                if (s == null) {
                    if (boundPort > 0) boundPort = -1;
                    s = bindWithRetry(3);
                    if (s == null) {
                        ProxyLog.w("端口 " + port() + " 连续 3 次绑定失败"
                                + (bindError.isEmpty() ? "" : "：" + bindError) + "，30s 后重试");
                        idleSleep(30000L);
                        continue;
                    }
                    server = s;
                }

                pump(s);
            } catch (Throwable t) {
                // 任何异常都不能让线程静默死掉，否则用户只能反复杀进程重开
                ProxyLog.w("代理运行异常，5s 后重启: " + t);
                closeServer();
                sleep(5000L);
            }
        }
    }

    /** 缓存节点 -> 立即接管 -> 刷新循环。异常交给外层 loop() 重启。 */
    private static void pump(VlessServer s) {
        List<Node> cached = Collections.emptyList();
        try {
            cached = NodeStore.load();
        } catch (Throwable t) {
            ProxyLog.w("读取节点缓存失败: " + t);
        }

        if (!cached.isEmpty()) {
            Node b = NodeStore.lastBest(cached);
            if (b == null || b.server.isEmpty()) b = fastest(cached);
            if (b != null) {
                s.setNode(b);
                current = b;
                ProxyLog.i("沿用缓存节点 " + hostOf(b) + (b.latency > 0 ? " " + b.latency + "ms" : ""));
            }
        }

        long lastRefresh = 0L;
        int failStreak = 0;
        while (true) {
            boolean due = current == null
                    || System.currentTimeMillis() - lastRefresh >= ProxyConfig.REFRESH_MS
                    || s.tunnelFailures >= 5
                    || refreshRequested;

            if (due) {
                refreshRequested = false;
                int before = s.tunnelFailures;
                List<Node> nodes = refresh();
                if (nodes.isEmpty()) {
                    failStreak++;
                    long wait = Math.min(60000L * failStreak, 300000L);
                    ProxyLog.w("本轮未取到可用节点（连续第 " + failStreak + " 次），" + (wait / 1000) + "s 后重试"
                            + (current != null ? "；继续用 " + hostOf(current) : "；当前无节点"));
                    idleSleep(wait);
                    continue;
                }
                failStreak = 0;
                lastRefresh = System.currentTimeMillis();
                s.tunnelFailures = 0;

                Node best = nodes.get(0);
                Node keep = find(nodes, current);
                // 迟滞：现用节点还在、且不比最优慢一倍，就不切，避免播放中断
                if (keep != null && keep.latency > 0 && keep.latency <= best.latency * 2L) {
                    best = keep;
                }
                if (current != null && sameNode(current, best) && s.node() != null) {
                    current.latency = best.latency;
                } else {
                    s.setNode(best);
                    current = best;
                    ProxyLog.i("已切换节点 " + hostOf(best) + " " + best.latency + "ms"
                            + (before >= 5 ? "（上一节点连续失败 " + before + " 次）" : ""));
                }
                NodeStore.save(nodes, best);
            }
            idleSleep(20000L);
        }
    }

    /**
     * Network proxy 的「使用 HTTPS」不是"目标站是 HTTPS"，而是让 Cronet 用 TLS 去连代理本身。
     * 我们的监听是明文 HTTP，TLS 打到 7890 只会得到一串二进制垃圾，所以这里直接纠正掉。
     */
    /** 「使用 HTTPS」开关属于各 App 自己的设置类，由 app 侧入口注册进来。 */
    private static volatile Runnable httpsFixer;

    public static void setHttpsFixer(Runnable fixer) {
        httpsFixer = fixer;
    }

    private static void runHttpsFixer() {
        Runnable fixer = httpsFixer;
        if (fixer == null) return;
        try {
            fixer.run();
        } catch (Throwable t) {
            ProxyLog.w("纠正代理 HTTPS 开关失败: " + t);
        }
    }

    private static VlessServer bindWithRetry(int attempts) {
        int p = port();
        for (int i = 0; i < attempts; i++) {
            try {
                VlessServer s = new VlessServer(null, p);
                s.start();
                boundPort = p;
                bindError = "";
                ProxyLog.i("监听就绪 127.0.0.1:" + p);
                return s;
            } catch (Throwable e) {
                bindError = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                ProxyLog.w("端口 " + p + " 绑定失败（第 " + (i + 1) + " 次）: " + e);
                if (i + 1 < attempts) sleep(2000L);
            }
        }
        return null;
    }

    private static void closeServer() {
        VlessServer s = server;
        server = null;
        boundPort = -1;
        if (s != null) {
            try {
                s.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 拉订阅 + 测速 + 校验，返回按延迟排好序且已校验可用的节点。 */
    private static List<Node> refresh() {
        String url = subUrl();
        if (url.isEmpty()) {
            ProxyLog.w("订阅链接为空，请在 设置 → 内置代理 里填订阅地址");
            return Collections.emptyList();
        }

        List<Node> nodes = Collections.emptyList();
        Reason why = new Reason();
        for (int attempt = 1; attempt <= 3 && nodes.isEmpty(); attempt++) {
            nodes = fetchWithFallback(url, why);
            if (nodes.isEmpty()) {
                ProxyLog.w("第 " + attempt + " 次拉订阅失败: " + why.text);
                if (attempt < 3) sleep(8000L * attempt);
            }
        }
        if (nodes.isEmpty()) return nodes;

        ProxyLog.i("订阅解析出 " + nodes.size() + " 个节点，开始测速");

        Latency.probeAll(nodes);
        sortByLatency(nodes);

        int reachable = 0;
        for (Node n : nodes) if (n.latency > 0) reachable++;
        if (reachable == 0) {
            ProxyLog.w("全部 " + nodes.size() + " 个节点 TCP 不可达（检查网络 / 域名是否被拦）");
            return Collections.emptyList();
        }
        ProxyLog.i("TCP 可达 " + reachable + "/" + nodes.size()
                + "，最优 " + hostOf(nodes.get(0)) + " " + nodes.get(0).latency + "ms");

        // 真正跑一遍链路：TCP 通不算数，必须经该节点发出一 HTTP 请求并拿到 200/204。
        // 旧版只做到 WS 101 就认，日志里"握手校验通过 1 个"之后立刻全是 tls connect failed。
        List<Node> verified = Latency.probeThrough(nodes);
        if (verified.isEmpty()) {
            // 一个都没跑通：说明订阅本身或当前网络有问题，别把坏节点塞给上层
            ProxyLog.w("没有节点通过真实探测（共 " + nodes.size() + " 个候选）");
            return Collections.emptyList();
        }
        ProxyLog.i("真实探测通过 " + verified.size() + " 个，首选 "
                + hostOf(verified.get(0)) + " " + verified.get(0).latency + "ms");
        return verified;
    }

    private static List<Node> fetchWithFallback(String url, Reason why) {
        // 1) 直连
        try {
            why.text = "直连";
            SubParser.ParseResult r = SubParser.parseDetailed(httpGet(url, Proxy.NO_PROXY));
            List<Node> n = r.nodes;
            if (!n.isEmpty()) {
                logParse(r, "直连");
                return n;
            }
            why.text = "直连成功但解析出 0 个节点（原始 " + r.total + " 条）";
        } catch (Throwable t) {
            why.text = "直连 " + t;
        }

        // 2) 借本地已有代理（NekoBox 的混合端口等）把订阅先拉下来
        for (int port : ProxyConfig.BOOTSTRAP_PORTS) {
            try {
                Proxy p = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", port));
                SubParser.ParseResult r = SubParser.parseDetailed(httpGet(url, p));
                List<Node> n = r.nodes;
                if (!n.isEmpty()) {
                    logParse(r, "经本地代理 127.0.0.1:" + port);
                    return n;
                }
            } catch (Throwable ignored) {
                // 该端口不可用，试下一个
            }
        }
        return Collections.emptyList();
    }

    /** 把"拉到几条、丢掉几条"打进日志：节点数不对时能一眼看出是订阅问题还是解析问题。 */
    private static void logParse(SubParser.ParseResult r, String via) {
        if (r.dropped > 0) {
            ProxyLog.w(via + " 拉到 " + r.total + " 条，解析出 " + r.nodes.size()
                    + " 个节点，丢弃 " + r.dropped + " 条；首个丢弃样例: " + r.firstDropReason);
        } else {
            ProxyLog.i(via + " 拉到 " + r.nodes.size() + " 个节点");
        }
    }

    private static String httpGet(String url, Proxy proxy) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection(proxy);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "Morphe/1.0 (Android) LocalProxy");
            c.setRequestProperty("Accept", "*/*");
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void sortByLatency(List<Node> nodes) {
        Collections.sort(nodes, new Comparator<Node>() {
            public int compare(Node a, Node b) {
                int x = a.latency <= 0 ? Integer.MAX_VALUE : a.latency;
                int y = b.latency <= 0 ? Integer.MAX_VALUE : b.latency;
                return Integer.compare(x, y);
            }
        });
    }

    private static Node fastest(List<Node> nodes) {
        sortByLatency(nodes);
        return nodes.isEmpty() ? null : nodes.get(0);
    }

    private static Node find(List<Node> nodes, Node target) {
        if (target == null) return null;
        for (Node n : nodes) if (sameNode(n, target)) return n;
        return null;
    }

    private static boolean sameNode(Node a, Node b) {
        return a != null && b != null && a.server.equals(b.server) && a.port == b.port && a.uuid.equals(b.uuid);
    }

    private static String hostOf(Node n) {
        return n.server + ":" + n.port;
    }

    // ---- 进程判定 ----
    // YouTube 会起 :push / :background 等多个进程，每个进程都会跑 Application 初始化。
    // 只有主进程（进程名 == 包名）监听端口，否则主进程抢不到端口，设置页永远显示未监听。

    private static boolean isMainProcess() {
        try {
            Context c = app.morphe.extension.shared.Utils.getContext();
            if (c == null) return true; // 拿不到就按主进程处理，别把人挡死
            String pkg = c.getPackageName();
            String proc = processName(c);
            if (proc == null || proc.isEmpty()) return true;
            return pkg.equals(proc);
        } catch (Throwable t) {
            return true;
        }
    }

    private static String processNameOrUnknown() {
        try {
            return processName(app.morphe.extension.shared.Utils.getContext());
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String processName(Context c) {
        if (c == null) return null;
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                Context app = c.getApplicationContext();
                if (app instanceof Application) {
                    return ((Application) app).getProcessName();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method m = activityThread.getDeclaredMethod("currentProcessName");
            m.setAccessible(true);
            Object v = m.invoke(null);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /**
     * 可被 refreshNow() 打断的等待：分段睡，每 250ms 看一眼有没有人点了「重新拉取」。
     * 否则用户在弹框里填完订阅后，最坏要等 20s 才生效。
     */
    private static void idleSleep(long totalMs) {
        long end = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < end && !refreshRequested) {
            long left = end - System.currentTimeMillis();
            sleep(Math.min(250L, Math.max(50L, left)));
        }
    }

    private static final class Reason {
        String text = "";
    }

    private ProxyHost() {
    }
}