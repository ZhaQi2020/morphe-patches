package app.morphe.extension.music.patches.localproxy;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import javax.net.ssl.SNIHostName;

public class Latency {

    private static volatile SSLSocketFactory SHARED;

    static TrustManager[] permissiveTrust() {
        return new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {
            }

            public void checkServerTrusted(X509Certificate[] c, String a) {
            }

            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
    }

    static SSLSocketFactory permissive() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, permissiveTrust(), new java.security.SecureRandom());
            return ctx.getSocketFactory();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 全进程共用的 TLS 工厂，并打开会话缓存。
     *
     * 每建一条隧道都新建 SSLContext 的话，TLS session 复用永远是空的，每次都要完整握手
     * （一次 1~2 个 RTT，跨境线路更久）。共用一个带缓存的 context 能省掉大部分重复握手，
     * 这是"连接特别慢"里最容易被忽略的一块。
     */
    static SSLSocketFactory sharedFactory() {
        SSLSocketFactory f = SHARED;
        if (f != null) return f;
        synchronized (Latency.class) {
            if (SHARED == null) {
                try {
                    SSLContext ctx = SSLContext.getInstance("TLS");
                    ctx.init(null, permissiveTrust(), new java.security.SecureRandom());
                    javax.net.ssl.SSLSessionContext sc = ctx.getClientSessionContext();
                    if (sc != null) {
                        sc.setSessionCacheSize(64);
                        sc.setSessionTimeout(3600);
                    }
                    SHARED = ctx.getSocketFactory();
                } catch (Exception e) {
                    SHARED = (SSLSocketFactory) SSLSocketFactory.getDefault();
                }
            }
            return SHARED;
        }
    }

    /** TCP + TLS handshake RTT, best of 2 samples. -1 on failure. */
    public static int probe(Node n) {
        long best = -1;
        for (int i = 0; i < 2; i++) {
            long t0 = System.nanoTime();
            Socket plain = new Socket();
            SSLSocket ssl = null;
            try {
                plain.connect(new InetSocketAddress(n.server, n.port), 5000);
                plain.setTcpNoDelay(true);
                SSLSocketFactory f = permissive();
                if (f == null) f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                ssl = (SSLSocket) f.createSocket(plain, n.sni, n.port, true);
                SSLParameters p = ssl.getSSLParameters();
                p.setServerNames(Collections.singletonList(new SNIHostName(n.sni)));
                p.setApplicationProtocols(new String[]{"http/1.1"});
                ssl.setSSLParameters(p);
                ssl.setSoTimeout(6000);
                ssl.startHandshake();
                long ms = (System.nanoTime() - t0) / 1000000L;
                if (best < 0 || ms < best) best = ms;
            } catch (Exception e) {
                // keep best as is
            } finally {
                try {
                    if (ssl != null) ssl.close(); else plain.close();
                } catch (Exception ignored) {
                }
            }
        }
        return (int) best;
    }

    /**
     * 只做 TCP 握手，用来快速排序。比 TCP+TLS 快一个数量级，17 个节点也能在几秒内排完。
     */
    public static int probeTcp(Node n) {
        long best = -1;
        for (int i = 0; i < 2; i++) {
            Socket plain = new Socket();
            try {
                long t0 = System.nanoTime();
                plain.connect(new InetSocketAddress(n.server, n.port), 3000);
                long ms = (System.nanoTime() - t0) / 1000000L;
                if (best < 0 || ms < best) best = ms;
            } catch (Exception e) {
                // 这次失败，保留已有最优值
            } finally {
                try {
                    plain.close();
                } catch (Exception ignored) {
                }
            }
        }
        return (int) best;
    }

    /**
     * 真连一次：TCP + TLS + WebSocket 升级。用来把"端口开着但握手坏掉"的节点剔掉。
     */
    public static boolean probeTlsWs(Node n) {
        Socket plain = new Socket();
        SSLSocket ssl = null;
        try {
            plain.connect(new InetSocketAddress(n.server, n.port), 4000);
            plain.setTcpNoDelay(true);
            SSLSocketFactory f = permissive();
            if (f == null) f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            ssl = (SSLSocket) f.createSocket(plain, n.sni, n.port, true);
            SSLParameters p = ssl.getSSLParameters();
            p.setServerNames(Collections.singletonList(new SNIHostName(n.sni)));
            p.setApplicationProtocols(new String[]{"http/1.1"});
            ssl.setSSLParameters(p);
            ssl.setSoTimeout(6000);
            ssl.startHandshake();
            if (!n.ws) return true;

            byte[] key = new byte[16];
            new java.security.SecureRandom().nextBytes(key);
            String req = "GET " + n.path + " HTTP/1.1\r\n"
                    + "Host: " + n.host + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + java.util.Base64.getEncoder().encodeToString(key) + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            ssl.getOutputStream().write(req.getBytes("ISO-8859-1"));
            ssl.getOutputStream().flush();

            java.io.InputStream in = ssl.getInputStream();
            String status = readLine(in);
            return status != null && status.contains(" 101");
        } catch (Exception e) {
            return false;
        } finally {
            try {
                if (ssl != null) ssl.close(); else plain.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String readLine(java.io.InputStream in) {
        StringBuilder sb = new StringBuilder();
        try {
            int c;
            while ((c = in.read()) > 0) {
                if (c == '\n') break;
                if (c != '\r') sb.append((char) c);
            }
        } catch (Exception e) {
            return null;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    public static List<Node> probeAll(List<Node> nodes) {
        if (nodes.isEmpty()) return nodes;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(8, nodes.size()));
        List<Future<?>> fs = new ArrayList<>();
        for (final Node n : nodes) {
            fs.add(pool.submit(new Callable<Void>() {
                public Void call() {
                    n.latency = probeTcp(n);
                    return null;
                }
            }));
        }
        for (Future<?> f : fs) {
            try {
                f.get();
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
        return nodes;
    }

    /**
     * 对已经 TCP 可达的节点做真实探测（经隧道请求 gstatic），通过的才留下。
     * 返回按真实耗时升序排好的子集。
     */
    public static List<Node> probeThrough(List<Node> nodes) {
        if (nodes.isEmpty()) return nodes;

        List<Node> pool = new ArrayList<>();
        for (Node n : nodes) {
            if (n.latency > 0 && !VlessProbe.blacklisted(n)) pool.add(n);
        }
        if (pool.isEmpty()) return pool;

        List<Node> verified = new ArrayList<>();
        int tried = 0;
        // 先测 TCP 最快的一批；全挂了再拿剩下的补一轮，避免"最快的那批恰好都是坏节点"。
        while (tried < pool.size() && verified.isEmpty()) {
            int end = Math.min(tried + ProxyConfig.PROBE_HTTP_CANDIDATES, pool.size());
            List<Node> batch = new ArrayList<>(pool.subList(tried, end));
            tried = end;
            List<Node> passed = probeBatch(batch);
            verified.addAll(passed);
        }
        sortByLatency(verified);
        return verified;
    }

    private static List<Node> probeBatch(List<Node> batch) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, batch.size()));
        List<Future<?>> fs = new ArrayList<>();
        for (final Node n : batch) {
            fs.add(pool.submit(new Callable<Void>() {
                public Void call() {
                    int ms = VlessProbe.probeDefault(n);
                    n.latency = ms > 0 ? ms : -1;
                    return null;
                }
            }));
        }
        for (Future<?> f : fs) {
            try {
                f.get();
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();

        List<Node> passed = new ArrayList<>();
        for (Node n : batch) {
            if (n.latency > 0) passed.add(n);
        }
        return passed;
    }

    private static void sortByLatency(List<Node> nodes) {
        Collections.sort(nodes, new java.util.Comparator<Node>() {
            public int compare(Node a, Node b) {
                int x = a.latency <= 0 ? Integer.MAX_VALUE : a.latency;
                int y = b.latency <= 0 ? Integer.MAX_VALUE : b.latency;
                return Integer.compare(x, y);
            }
        });
    }

    public static int bestIndex(List<Node> nodes) {
        int best = -1, bestMs = Integer.MAX_VALUE;
        for (int i = 0; i < nodes.size(); i++) {
            int ms = nodes.get(i).latency;
            if (ms > 0 && ms < bestMs) {
                bestMs = ms;
                best = i;
            }
        }
        return best;
    }
}
