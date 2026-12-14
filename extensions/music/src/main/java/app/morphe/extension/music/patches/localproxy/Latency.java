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

    static SSLSocketFactory permissive() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) {
                }

                public void checkServerTrusted(X509Certificate[] c, String a) {
                }

                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, new java.security.SecureRandom());
            return ctx.getSocketFactory();
        } catch (Exception e) {
            return null;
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
