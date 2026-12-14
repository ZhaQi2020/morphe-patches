package app.morphe.extension.shared.localproxy;

import android.app.Application;
import android.content.Context;
import android.os.Build;

import app.morphe.extension.shared.Utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 进程内本地代理。
 *
 * 选节点策略（自 2.6.14 起）：
 *   1) 只测速一次，选最快的节点并**锁定**，之后不再自行更换 —— 出口 IP 频繁变化会被
 *      YouTube / YT Music 判成"多人在用同一账号"，风控提示就是这么来的；
 *   2) 用户可以在设置里打开节点列表手动指定节点；
 *   3) 只有当前节点在 2 分钟内连续失败 8 次，才自动换到探测通过的备用节点；
 *   4) 「自动重选」开关默认关闭，打开后才恢复旧的"定时拉订阅 + 重选"行为。
 *
 * 拉订阅与测速是两个独立动作：拉订阅负责从订阅地址解析节点，测速只测当前列表。
 * 两者都不会在后台偷偷发生，唯一例外是冷启动且本地没有任何缓存时自动跑一次。
 *
 * 进程约束：YouTube 有 :push / :background 等多个进程，每个进程都会执行 Application
 * 初始化。只有主进程（进程名 == 包名）监听端口，否则主进程抢不到端口，设置页永远显示未监听。
 */
public final class ProxyHost {
    private static final String TAG = "MPProxy";

    /** 判定节点失效：窗口内累计的隧道失败次数。 */
    private static final int FAIL_COUNT = 8;
    private static final long FAIL_WINDOW_MS = 2L * 60L * 1000L;

    /** 备用节点一次探测的候选数。 */
    private static final int FAILOVER_CANDIDATES = ProxyConfig.PROBE_HTTP_CANDIDATES;

    private static final Object LOCK = new Object();

    private static volatile VlessServer server;
    private static volatile Node current;
    private static volatile List<Node> nodeList = new ArrayList<>();
    private static volatile String lockedKey = "";
    private static volatile int boundPort = -1;
    private static volatile Thread worker;
    private static volatile String bindError = "";
    private static volatile boolean probing;
    private static volatile String lastAction = "";

    // ---------------------------------------------------------------- 启动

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

    /** 订阅刚保存时调用：后台拉订阅 + 测速一次。 */
    public static void refreshNow() {
        fetchSubscriptionAsync(null);
    }

    // ---------------------------------------------------------------- 给 UI 用的只读快照

    public static List<Node> snapshotNodes() {
        return new ArrayList<>(nodeList);
    }

    public static String lockedNodeKey() {
        return lockedKey;
    }

    public static boolean isBusy() {
        return probing;
    }

    public static String lastAction() {
        return lastAction;
    }

    /** 设置页状态行。纯展示，点它不再触发任何网络动作。 */
    public static String status() {
        if (!isMainProcess()) {
            return "由主进程负责监听（当前进程 " + processNameOrUnknown() + " 不重复监听）";
        }
        if (!enabled()) return "内置代理已关闭";
        if (boundPort <= 0) {
            String error = bindError;
            if (!error.isEmpty()) return "端口 " + port() + " 监听失败：" + error;
            Thread alive = worker;
            if (alive == null || !alive.isAlive()) return "代理线程未运行，重新打开 App 试试";
            return "还未监听端口";
        }

        Node n = current;
        String base;
        if (n == null) {
            base = "监听 127.0.0.1:" + boundPort + "，还没有节点";
        } else {
            base = "127.0.0.1:" + boundPort + " · " + n.server + ":" + n.port
                    + (n.latency > 0 ? " · " + n.latency + "ms" : "");
        }
        String action = lastAction;
        return action.isEmpty() ? base : base + "\n" + action;
    }

    // ---------------------------------------------------------------- UI 动作

    /** 手动选定节点：立即切换、锁定，并写入设置。 */
    public static void selectNode(Node n) {
        if (n == null || n.server.isEmpty()) return;
        VlessServer s = server;
        synchronized (LOCK) {
            current = n;
            lockedKey = key(n);
            saveLocked(lockedKey);
            if (s != null) s.setNode(n);
        }
        if (s != null) s.tunnelFailures = 0;
        lastAction = "已锁定 " + n.label();
        ProxyLog.i("手动选择节点 " + hostOf(n));
        NodeStore.save(snapshotNodes(), n);
    }

    /** 拉取订阅 + 测速一轮（后台）。完成后回调在主线程。 */
    public static void fetchSubscriptionAsync(final Runnable onDone) {
        if (probing) {
            if (onDone != null) Utils.runOnMainThread(onDone);
            return;
        }
        probing = true;
        lastAction = "正在拉取订阅并测速…";
        new Thread(new Runnable() {
            public void run() {
                try {
                    if (fetchAndProbe()) applyAfterProbe(false);
                } catch (Throwable t) {
                    lastAction = "拉取订阅失败：" + t;
                    ProxyLog.w("拉取订阅失败: " + t);
                } finally {
                    probing = false;
                    notifyDone(onDone);
                }
            }
        }, "mp-proxy-fetch").start();
    }

    /** 只对当前列表测速（后台），不碰订阅地址。 */
    public static void probeAsync(final Runnable onDone) {
        if (probing) {
            if (onDone != null) Utils.runOnMainThread(onDone);
            return;
        }
        List<Node> base = new ArrayList<>(nodeList);
        if (base.isEmpty()) base = NodeStore.load();
        if (base.isEmpty()) {
            lastAction = "还没有节点，先点「拉取订阅」";
            if (onDone != null) Utils.runOnMainThread(onDone);
            return;
        }

        probing = true;
        lastAction = "正在测速…";
        final List<Node> target = base;
        new Thread(new Runnable() {
            public void run() {
                try {
                    probeList(target);
                    synchronized (LOCK) {
                        nodeList = target;
                        NodeStore.save(target, findByKey(target, lockedKey));
                    }
                    lastAction = "测速完成，可用 " + countPassed(target) + " 个";
                    applyAfterProbe(false);
                } catch (Throwable t) {
                    lastAction = "测速失败：" + t;
                    ProxyLog.w("测速失败: " + t);
                } finally {
                    probing = false;
                    notifyDone(onDone);
                }
            }
        }, "mp-proxy-probe").start();
    }

    private static void notifyDone(Runnable onDone) {
        if (onDone == null) return;
        try {
            Utils.runOnMainThread(onDone);
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 主循环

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
                    restoreNode(s);
                }

                monitor(s);
            } catch (Throwable t) {
                // 任何异常都不能让线程静默死掉，否则用户只能反复杀进程重开
                ProxyLog.w("代理运行异常，5s 后重启: " + t);
                closeServer();
                sleep(5000L);
            }
        }
    }

    /** 冷启动接管：沿用上次锁定的节点，没有缓存才自动拉一次订阅。 */
    private static void restoreNode(VlessServer s) {
        List<Node> cached = NodeStore.load();
        Node pick = null;
        synchronized (LOCK) {
            if (nodeList.isEmpty()) nodeList = cached;
            lockedKey = lockedKeyFromSettings();

            if (current != null) {
                pick = current;
            } else if (!lockedKey.isEmpty()) {
                pick = findByKey(cached, lockedKey);
            }
            if (pick == null) pick = NodeStore.lastBest(cached);
            if (pick == null && !cached.isEmpty()) pick = fastest(cached);

            if (pick != null) {
                s.setNode(pick);
                current = pick;
                if (lockedKey.isEmpty()) {
                    lockedKey = key(pick);
                    saveLocked(lockedKey);
                }
                ProxyLog.i("冷启动沿用节点 " + hostOf(pick));
            }
        }

        if (cached.isEmpty()) {
            lastAction = "首次启动，正在拉取订阅…";
            ProxyLog.i("没有节点缓存，自动拉取订阅并测速一次");
            if (fetchAndProbe()) applyAfterProbe(false);
        }
    }

    private static void monitor(VlessServer s) {
        long lastAuto = System.currentTimeMillis();
        int lastSeen = s.tunnelFailures;
        int windowBase = -1;
        long windowStart = 0L;

        while (true) {
            sleep(5000L);

            if (!enabled()) {
                ProxyLog.i("内置代理已关闭，停止监听");
                closeServer();
                return;
            }

            int now = s.tunnelFailures;
            if (now != lastSeen) {
                if (windowBase < 0) {
                    windowBase = lastSeen;
                    windowStart = System.currentTimeMillis();
                }
                lastSeen = now;
            }
            if (windowBase >= 0) {
                if (System.currentTimeMillis() - windowStart > FAIL_WINDOW_MS) {
                    windowBase = -1;
                } else if (lastSeen - windowBase >= FAIL_COUNT) {
                    windowBase = -1;
                    failover(s);
                }
            }

            if (autoReselect() && System.currentTimeMillis() - lastAuto >= ProxyConfig.REFRESH_MS) {
                lastAuto = System.currentTimeMillis();
                ProxyLog.i("「自动重选」已开启，重新拉订阅并测速");
                if (fetchAndProbe()) applyAfterProbe(true);
            }
        }
    }

    /** 当前节点连续失败：真探测一批备用节点，通过才切。 */
    private static void failover(VlessServer s) {
        ProxyLog.w("当前节点连续失败 " + FAIL_COUNT + " 次，开始寻找备用节点");
        List<Node> candidates = new ArrayList<>();
        String locked;
        synchronized (LOCK) {
            locked = lockedKey;
            for (Node n : nodeList) {
                if (n.server.isEmpty()) continue;
                if (key(n).equals(locked)) continue;
                if (n.latency <= 0) continue;
                candidates.add(n);
            }
        }
        if (candidates.isEmpty()) {
            lastAction = "当前节点连不上，列表里没有备用节点，请手动选择";
            ProxyLog.w(lastAction);
            return;
        }

        sortByLatency(candidates);
        if (candidates.size() > FAILOVER_CANDIDATES) {
            candidates = new ArrayList<>(candidates.subList(0, FAILOVER_CANDIDATES));
        }

        List<Node> ok = Latency.probeThrough(candidates);
        if (ok.isEmpty()) {
            lastAction = "备用节点探测均未通过，继续用当前节点";
            ProxyLog.w(lastAction);
            return;
        }

        Node best = ok.get(0);
        synchronized (LOCK) {
            s.setNode(best);
            current = best;
            lockedKey = key(best);
            saveLocked(lockedKey);
        }
        s.tunnelFailures = 0;
        lastAction = "原节点失效，已切到 " + best.label();
        ProxyLog.i(lastAction);
    }

    /**
     * 测速完成后的节点归属决策。
     *
     * @param autoMode 自动重选模式：直接切最快；否则只在「锁定节点已不在列表」时才切。
     */
    private static void applyAfterProbe(boolean autoMode) {
        VlessServer s = server;
        if (s == null) return;

        List<Node> usable = new ArrayList<>();
        synchronized (LOCK) {
            for (Node n : nodeList) if (n.passed) usable.add(n);
        }
        if (usable.isEmpty()) {
            lastAction = "本次测速没有可用节点，继续使用当前节点";
            ProxyLog.w(lastAction);
            return;
        }
        sortByLatency(usable);

        if (autoMode) {
            Node best = usable.get(0);
            synchronized (LOCK) {
                s.setNode(best);
                current = best;
                lockedKey = key(best);
                saveLocked(lockedKey);
            }
            s.tunnelFailures = 0;
            lastAction = "自动重选到 " + best.label();
            ProxyLog.i(lastAction);
            return;
        }

        Node lockedNow;
        synchronized (LOCK) {
            lockedNow = findByKey(nodeList, lockedKey);
        }
        if (lockedNow != null) return; // 当前节点还在列表里，保持不变

        Node best = usable.get(0);
        synchronized (LOCK) {
            s.setNode(best);
            current = best;
            lockedKey = key(best);
            saveLocked(lockedKey);
        }
        s.tunnelFailures = 0;
        lastAction = "原节点已不在订阅中，已切到 " + best.label();
        ProxyLog.i(lastAction);
    }

    // ---------------------------------------------------------------- 拉订阅 / 测速

    /** 拉订阅 + 测速（同步，供后台线程调用）。返回是否有节点通过探测。 */
    private static boolean fetchAndProbe() {
        String url = subUrl();
        if (url.isEmpty()) {
            lastAction = "订阅地址为空，请先填写";
            ProxyLog.w(lastAction);
            return false;
        }

        List<Node> fetched = fetchSubscription(url);
        if (fetched.isEmpty()) {
            lastAction = "拉取订阅失败，保留原有节点";
            return false;
        }

        probeList(fetched);
        synchronized (LOCK) {
            nodeList = fetched;
            NodeStore.save(fetched, findByKey(fetched, lockedKey));
        }

        int passed = countPassed(fetched);
        lastAction = passed == 0
                ? ("拉到 " + fetched.size() + " 个节点，但没有一个通过探测")
                : ("已更新节点列表，可用 " + passed + "/" + fetched.size());
        ProxyLog.i(lastAction);
        return passed > 0;
    }

    /** TCP 测速 + 真实探测，结果写回同一批 Node（含 passed 标记），并按可用优先排序。 */
    private static void probeList(List<Node> nodes) {
        Latency.probeAll(nodes);
        sortByLatency(nodes);

        int reachable = 0;
        for (Node n : nodes) if (n.latency > 0) reachable++;
        ProxyLog.i("订阅共 " + nodes.size() + " 个节点，TCP 可达 " + reachable
                + "，开始真实探测");

        List<Node> verified = Latency.probeThrough(nodes);
        Set<String> ok = new HashSet<>();
        for (Node n : verified) ok.add(key(n));
        for (Node n : nodes) {
            if (ok.contains(key(n))) {
                n.passed = true;
            } else if (n.latency > 0) {
                n.passed = false;
            }
        }

        Collections.sort(nodes, new Comparator<Node>() {
            public int compare(Node a, Node b) {
                if (a.passed != b.passed) return a.passed ? -1 : 1;
                int x = a.latency <= 0 ? Integer.MAX_VALUE : a.latency;
                int y = b.latency <= 0 ? Integer.MAX_VALUE : b.latency;
                return Integer.compare(x, y);
            }
        });

        ProxyLog.i("真实探测通过 " + verified.size() + " 个"
                + (verified.isEmpty() ? "" : "，最快 " + hostOf(verified.get(0)) + " " + verified.get(0).latency + "ms"));
    }

    private static List<Node> fetchSubscription(String url) {
        List<Node> nodes = Collections.emptyList();
        Reason why = new Reason();
        for (int attempt = 1; attempt <= 3 && nodes.isEmpty(); attempt++) {
            nodes = fetchWithFallback(url, why);
            if (nodes.isEmpty()) {
                ProxyLog.w("第 " + attempt + " 次拉订阅失败: " + why.text);
                lastAction = "拉取订阅失败：" + why.text;
                if (attempt < 3) sleep(8000L * attempt);
            }
        }
        if (!nodes.isEmpty()) ProxyLog.i("订阅解析出 " + nodes.size() + " 个节点");
        return nodes;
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

    // ---------------------------------------------------------------- 监听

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

    /**
     * Network proxy 的「使用 HTTPS」不是"目标站是 HTTPS"，而是让 Cronet 用 TLS 去连代理本身。
     * 我们的监听是明文 HTTP，TLS 打过来只会得到一串二进制垃圾，所以这里直接纠正掉。
     * 该开关属于各 App 自己的设置类，由 app 侧入口注册进来。
     */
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

    // ---------------------------------------------------------------- 工具

    private static boolean enabled() {
        try {
            return LocalProxySettings.ENABLED.get();
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean autoReselect() {
        try {
            return LocalProxySettings.AUTO_RESELECT.get();
        } catch (Throwable t) {
            return false;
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

    private static String lockedKeyFromSettings() {
        try {
            String v = LocalProxySettings.LOCKED_NODE.get();
            return v == null ? "" : v.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void saveLocked(String key) {
        try {
            LocalProxySettings.LOCKED_NODE.save(key == null ? "" : key);
        } catch (Throwable t) {
            ProxyLog.w("保存锁定节点失败: " + t);
        }
    }

    public static String key(Node n) {
        return n == null ? "" : n.server + ":" + n.port + ":" + n.uuid;
    }

    private static Node findByKey(List<Node> nodes, String key) {
        if (key == null || key.isEmpty()) return null;
        for (Node n : nodes) if (key.equals(key(n))) return n;
        return null;
    }

    private static int countPassed(List<Node> nodes) {
        int c = 0;
        for (Node n : nodes) if (n.passed) c++;
        return c;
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

    private static String hostOf(Node n) {
        return n.server + ":" + n.port;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static void idleSleep(long totalMs) {
        long end = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < end) {
            long left = end - System.currentTimeMillis();
            sleep(Math.min(250L, Math.max(50L, left)));
        }
    }

    // ---------------------------------------------------------------- 进程判定

    private static boolean isMainProcess() {
        try {
            Context c = Utils.getContext();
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
            String p = processName(Utils.getContext());
            return p == null ? "?" : p;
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

    private static final class Reason {
        String text = "";
    }

    private ProxyHost() {
    }
}