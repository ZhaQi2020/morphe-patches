package app.morphe.extension.shared.localproxy;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLSocket;

/**
 * 真实可用性探测：不只测 TCP 端口通不通，而是经节点真的发一个 HTTP 请求出去。
 *
 * 只看 TCP 延迟会踩到两种坑，日志里都出现过：
 *   - 端口开着，但 TLS 握手直接超时（"tcp 可达但 tls connect failed"）
 *   - 握手能成，但 VLESS/WS 转发不通，YouTube 依旧连不上
 * 所以这里把整条链路跑一遍：TCP -> TLS -> WS 升级 -> VLESS 头 -> HTTP 请求 -> 读状态行。
 */
public final class VlessProbe {

    private VlessProbe() {
    }

    static String key(Node n) {
        return n.server + ":" + n.port;
    }

    /**
     * 经节点请求 http://host/path，返回从建连到收到响应状态行的毫秒数，失败返回 -1。
     */
    public static int probeHttp(Node n, String host, String path, int timeoutMs) {
        SSLSocket ssl = null;
        long t0 = System.nanoTime();
        try {
            ssl = VlessServer.openTls(n, timeoutMs);
            if (ssl == null) return -1;

            InputStream in;
            java.io.OutputStream out;
            if (n.ws) {
                VlessServer.wsHandshake(ssl, n);
                VlessServer.WsOut wsOut = new VlessServer.WsOut(ssl.getOutputStream(), new java.security.SecureRandom());
                VlessServer.WsIn raw = new VlessServer.WsIn(new BufferedInputStream(ssl.getInputStream()), wsOut);
                wsOut.write(VlessServer.vlessHeader(n, host, 80));
                wsOut.flush();
                out = wsOut;
                in = raw;
            } else {
                out = ssl.getOutputStream();
                in = new BufferedInputStream(ssl.getInputStream());
                out.write(VlessServer.vlessHeader(n, host, 80));
                out.flush();
            }

            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + "\r\n"
                    + "User-Agent: MorpheProbe/1.0\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(req.getBytes("ISO-8859-1"));
            out.flush();

            ssl.setSoTimeout(timeoutMs);
            InputStream body = new VlessServer.HeaderSkip(in);
            String status = VlessServer.readLine(body);
            if (status == null) return -1;
            boolean ok = status.contains(" 200") || status.contains(" 204");
            if (!ok) {
                ProxyLog.w("探测 " + key(n) + " 返回 " + status.trim());
                return -1;
            }
            return (int) ((System.nanoTime() - t0) / 1000000L);
        } catch (Exception e) {
            ProxyLog.i("探测 " + key(n) + " 失败: " + e);
            return -1;
        } finally {
            try {
                if (ssl != null) ssl.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 用配置里的默认探测目标跑一次。 */
    public static int probeDefault(Node n) {
        return probeHttp(n, ProxyConfig.PROBE_HTTP_HOST, ProxyConfig.PROBE_HTTP_PATH,
                ProxyConfig.PROBE_HTTP_TIMEOUT_MS);
    }
}