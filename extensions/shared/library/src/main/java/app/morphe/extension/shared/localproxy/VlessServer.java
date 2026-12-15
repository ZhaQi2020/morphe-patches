package app.morphe.extension.shared.localproxy;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * VLESS (over WS/TLS) client with a local HTTP proxy frontend.
 * Listens on 127.0.0.1:port and serves CONNECT / absolute-form requests.
 */
public class VlessServer {
    private static final String TAG = "VlessCore";
    private static final Charset ASCII = Charset.forName("ISO-8859-1");

    /** 允许为 null：监听先起来，节点就绪后再挂上去，避免启动期端口无人监听。 */
    private volatile Node node;
    private final int localPort;
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean running;
    private ServerSocket server;
    private ExecutorService pool;
    private volatile Thread acceptThread;

    /** 已建立的隧道，用于空闲回收和 stop() 时统一关闭（否则名额会被僵死连接永久占住）。 */
    private final java.util.Set<Tunnel> tunnels =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Tunnel, Boolean>());

    public volatile long bytesUp, bytesDown;
    public volatile int connections;
    public volatile int tunnelFailures;

    public VlessServer(Node node, int localPort) {
        this.node = node;
        this.localPort = localPort;
    }

    /** 热切换节点，不重建监听，避免出现端口空窗。 */
    public void setNode(Node n) {
        this.node = n;
    }

    public Node node() {
        return node;
    }

    public int port() {
        return localPort;
    }

    public void start() throws IOException {
        ServerSocket ss = new ServerSocket();
        try {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), localPort), 256);
        } catch (IOException e) {
            // bind 失败也要把半开的 socket 收掉，否则每次重试都会漏一个 fd
            try {
                ss.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
        server = ss;
        running = true;

        // 有上限的线程池：线程数封顶 MAX_LOCAL_CONNECTIONS，空闲 30s 回收（省电）。
        // 原来用 newCachedThreadPool()，没有上限：YouTube 首屏 / SABR 一次开几十上百条连接，
        // 线程数瞬间冲顶，创建线程失败时 execute() 抛 RejectedExecutionException 或
        // OutOfMemoryError；而 accept 线程原来只 catch IOException，会被这个异常直接带走，
        // ServerSocket 却还挂着 LISTEN —— 表现就是"端口在监听、内核把连接收下来、没人 accept、
        // 所有请求挂到超时"，即代理假死。
        pool = new java.util.concurrent.ThreadPoolExecutor(
                0, ProxyConfig.MAX_LOCAL_CONNECTIONS, 30L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<Runnable>());

        Thread t = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    try {
                        final Socket client = server.accept();
                        try {
                            pool.execute(new Runnable() {
                                public void run() {
                                    serve(client);
                                }
                            });
                        } catch (java.util.concurrent.RejectedExecutionException full) {
                            // 并发到顶：当场给出结果并关掉，不能让它挂在半空
                            logEvery("pool-full", 30000L, "本地连接数已达上限，拒绝新连接");
                            closeQuietly(client);
                        }
                    } catch (Throwable e) {
                        // 必须是 Throwable：线程池拒绝、OOM 或任何 RuntimeException 都不能
                        // 把 accept 线程打死，否则端口还在监听却永远不再 accept，只能重启 App。
                        if (!running) break;
                        logEvery("accept-" + e.getClass().getSimpleName(), 30000L, "accept 异常: " + e);
                        sleepQuietly(100L);   // fd 耗尽时空转会烧 CPU 和电量
                    }
                }
            }
        }, "accept");
        t.setDaemon(true);
        acceptThread = t;
        t.start();
    }

    /** accept 线程是否还活着。ProxyHost 靠它发现"假死"并重建监听。 */
    boolean isHealthy() {
        Thread t = acceptThread;
        return running && t != null && t.isAlive();
    }

    /** 关掉长时间没有任何字节读写的隧道，把它们占的名额还回来。 */
    void closeIdle(long idleMs) {
        long now = System.currentTimeMillis();
        for (Tunnel t : tunnels) {
            if (now - t.lastActive > idleMs) t.closeQuietly();
        }
    }

    int tunnelCount() {
        return tunnels.size();
    }

    public void stop() {
        running = false;
        for (Tunnel t : tunnels) t.closeQuietly();
        tunnels.clear();
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        if (pool != null) pool.shutdownNow();
    }

    // ---------------- http proxy frontend ----------------

    private void serve(Socket client) {
        try {
            client.setTcpNoDelay(true);
            InputStream cin = new BufferedInputStream(client.getInputStream());
            OutputStream cout = client.getOutputStream();

            // 有的客户端会直接用 TLS 连代理端口（Cronet 的 SCHEME_HTTPS）。这不是 HTTP，
            // 硬读会得到一串二进制，报 no protocol 的假错误。这里先识别并给出可执行结论。
            cin.mark(4);
            int firstByte = cin.read();
            cin.reset();
            if (firstByte == 0x16) {
                logOnce("detect-tls", "检测到对代理端口的 TLS 握手：请关掉 Network proxy 里的「使用 HTTPS」开关（内置代理是明文 HTTP）");
                client.close();
                return;
            }

            String reqLine = readLine(cin);
            if (reqLine == null) {
                client.close();
                return;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(cin)) != null && !line.isEmpty()) {
                int i = line.indexOf(':');
                if (i > 0) headers.put(line.substring(0, i).trim().toLowerCase(Locale.ROOT), line.substring(i + 1).trim());
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 3 || !isHttpMethod(parts[0])) {
                logOnce("bad-line-" + parts[0], "收到非 HTTP 请求行（可能是加密流量或非代理协议），已丢弃: "
                        + new String(reqLine.getBytes(ASCII), Charset.forName("UTF-8")).substring(0, Math.min(24, reqLine.length())));
                client.close();
                return;
            }
            String method = parts[0], target = parts[1];

            Node n = node;
            if (n == null) {
                // 节点还没选好：先给出明确响应，避免上层连上来直接 RST
                cout.write("HTTP/1.1 503 Service Unavailable\r\n"
                        .concat("Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(ASCII));
                cout.flush();
                client.close();
                return;
            }

            if (method.equalsIgnoreCase("CONNECT")) {
                int i = target.lastIndexOf(':');
                String host = target.substring(0, i);
                int dport = Integer.parseInt(target.substring(i + 1));

                // 先把 200 回掉再建链：客户端收到后立刻把 ClientHello 塞过来，我们并行去
                // TLS + WS 握手，省掉一整段"客户端干等我们握手"的时间。建链失败就断开，
                // 客户端会自己重试——这比让它等满排队超时再失败要快得多。
                cout.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(ASCII));
                cout.flush();

                Tunnel t = openTunnel(host, dport);
                try {
                    connections++;
                    pump(t, cin, cout, client);
                } finally {
                    t.closeQuietly();   // pump 正常结束时也会关，这里是兜底，防止名额漏掉
                }
            } else {
                URL u = new URL(target);
                String host = u.getHost();
                int dport = u.getPort() > 0 ? u.getPort() : ("https".equals(u.getProtocol()) ? 443 : 80);
                StringBuilder sb = new StringBuilder();
                sb.append(method).append(' ').append(u.getFile().isEmpty() ? "/" : u.getFile()).append(" HTTP/1.1\r\n");
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey().equals("proxy-connection") || e.getKey().equals("proxy-authorization")) continue;
                    sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
                sb.append("\r\n");
                Tunnel t = openTunnel(host, dport);
                try {
                    connections++;
                    t.out.write(sb.toString().getBytes(ASCII));
                    t.out.flush();
                    pump(t, cin, cout, client);
                } finally {
                    t.closeQuietly();
                }
            }
        } catch (Exception e) {
            if (allowLog("serve-" + e.getClass().getSimpleName(), 30000L)) {
                ProxyLog.w("serve: " + e);
            }
        } finally {
            // 无论走哪条路径都要把 client 收掉，否则 socket 停在 CLOSE_WAIT，fd 只增不减
            closeQuietly(client);
        }
    }

    private static boolean isHttpMethod(String m) {
        return "CONNECT".equalsIgnoreCase(m) || "GET".equalsIgnoreCase(m) || "POST".equalsIgnoreCase(m)
                || "HEAD".equalsIgnoreCase(m) || "PUT".equalsIgnoreCase(m) || "OPTIONS".equalsIgnoreCase(m)
                || "DELETE".equalsIgnoreCase(m) || "PATCH".equalsIgnoreCase(m) || "TRACE".equalsIgnoreCase(m);
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> LOGGED =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final java.util.concurrent.ConcurrentHashMap<String, Long> LOG_GATE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 同一类消息在窗口内只打一条：连不上节点时每条连接都会失败，逐条打印纯属浪费。 */
    static boolean allowLog(String key, long windowMs) {
        long now = System.currentTimeMillis();
        Long last = LOG_GATE.get(key);
        if (last != null && now - last < windowMs) return false;
        LOG_GATE.put(key, now);
        return true;
    }

    private static void logEvery(String key, long windowMs, String message) {
        if (allowLog(key, windowMs)) ProxyLog.w(message);
    }

    private static void logOnce(String key, String message) {
        if (LOGGED.putIfAbsent(key, Boolean.TRUE) == null) ProxyLog.w(message);
    }

    private void pump(final Tunnel t, InputStream cin, OutputStream cout, Socket client) {
        t.client = client;   // 隧道持有 client，任何路径回收时一并关闭，避免 CLOSE_WAIT 堆积
        Thread up = new Thread(new Runnable() {
            public void run() {
                byte[] buf = new byte[16384];
                try {
                    int n;
                    while ((n = cin.read(buf)) > 0) {
                        t.out.write(buf, 0, n);
                        t.out.flush();
                        t.lastActive = System.currentTimeMillis();
                        bytesUp += n;
                    }
                } catch (IOException ignored) {
                }
                t.closeQuietly();
            }
        });
        up.setDaemon(true);
        up.start();
        byte[] buf = new byte[16384];
        try {
            int n;
            while ((n = t.in.read(buf, 0, buf.length)) > 0) {
                cout.write(buf, 0, n);
                cout.flush();
                t.lastActive = System.currentTimeMillis();
                bytesDown += n;
            }
        } catch (java.net.SocketTimeoutException ste) {
            // 读超时 = 节点侧已经静默断链（连 FIN 都没有）。以前 soTimeout=0 会永久阻塞，
            // 一条死连接就能把线程、名额和 fd 全扣住，越用越卡，最后整站假死。
            logEvery("tunnel-timeout", 60000L, "隧道长时间无数据，回收");
        } catch (IOException ignored) {
        }
        t.closeQuietly();
        try {
            client.close();
        } catch (IOException ignored) {
        }
    }

    // ---------------- vless tunnel ----------------

    class Tunnel {
        SSLSocket ssl;
        Socket client;
        InputStream in;
        OutputStream out;
        volatile long lastActive = System.currentTimeMillis();
        private boolean holdsSlot = true;

        void closeQuietly() {
            synchronized (this) {
                if (holdsSlot) {
                    holdsSlot = false;
                    TUNNEL_SLOTS.release();
                }
            }
            tunnels.remove(this);
            try {
                ssl.close();
            } catch (Exception ignored) {
            }
            // 以前这里只关 ssl，client 交给 pump 关；pump 一旦卡住，client 就永远停在
            // CLOSE_WAIT 占着 fd。现在回收隧道必须连带关掉客户端连接。
            VlessServer.closeQuietly(client);
        }
    }

    /**
     * 同时在跑的隧道数上限。Cronet 一次会开几十上百条连接，全都压到同一个机场节点上，
     * 节点侧直接限速甚至丢包，表现就是满屏 connecting timeout。超出的请求在这里排队。
     */
    private static final java.util.concurrent.Semaphore TUNNEL_SLOTS =
            new java.util.concurrent.Semaphore(ProxyConfig.MAX_TUNNELS, false);

    private SSLSocket connectTls() throws IOException {
        SSLSocket ssl = openTls(node, 15000);
        if (ssl == null) throw new IOException("tls connect failed");
        return ssl;
    }

    /**
     * 建一条到节点的 TLS 连接，只握一次手。
     *
     * 旧实现先拿系统工厂校验证书、失败再换宽松工厂重握：机场节点的证书基本都和 SNI 对不上，
     * 等于每条隧道白做一次 15s 的握手，日志里那一串 "verified handshake failed, will retry
     * permissive" 就是它。现在统一用带会话缓存的宽松工厂，一次到位。
     */
    static SSLSocket openTls(Node n, int timeoutMs) {
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(n.server, n.port), timeoutMs);
            plain.setTcpNoDelay(true);
            plain.setKeepAlive(true);
            SSLSocket ssl = (SSLSocket) Latency.sharedFactory().createSocket(plain, n.sni, n.port, true);
            SSLParameters p = ssl.getSSLParameters();
            p.setServerNames(Collections.singletonList(new SNIHostName(n.sni)));
            p.setApplicationProtocols(new String[]{"http/1.1"});
            ssl.setSSLParameters(p);
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            return ssl;
        } catch (Exception e) {
            try {
                plain.close();
            } catch (IOException ignored) {
            }
            if (allowLog("tls-" + n.server + ":" + n.port, 30000L)) {
                ProxyLog.w("tls handshake failed: " + e);
            }
            return null;
        }
    }

    /** 名额已满，属于本地限流，不代表节点有问题。 */
    static class SlotBusyException extends IOException {
        SlotBusyException(String m) { super(m); }
    }

    private Tunnel openTunnel(String host, int dport) throws Exception {
        try {
            Tunnel t = openTunnel0(host, dport);
            tunnelFailures = 0;
            return t;
        } catch (SlotBusyException e) {
            throw e;                      // 本地排队超时，不能算节点失效
        } catch (Exception e) {
            tunnelFailures++;
            // 连续失败到阈值就把这个节点临时拉黑，让 ProxyHost 换一个，
            // 而不是在"两个都不会通"的节点之间反复撞墙。
            throw e;
        }
    }

    private Tunnel openTunnel0(String host, int dport) throws Exception {
        if (!TUNNEL_SLOTS.tryAcquire(ProxyConfig.SLOT_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            throw new SlotBusyException("隧道并发已满，等待超时");
        }
        Tunnel t = null;
        try {
            t = openTunnel1(host, dport);
            return t;
        } finally {
            if (t == null) TUNNEL_SLOTS.release();
        }
    }

    private Tunnel openTunnel1(String host, int dport) throws Exception {
        SSLSocket ssl = connectTls();
        ssl.setSoTimeout(ProxyConfig.TUNNEL_READ_TIMEOUT_MS);
        try {
            if (node.ws) {
                wsHandshake(ssl);
                WsOut out = new WsOut(ssl.getOutputStream(), rnd);
                WsIn raw = new WsIn(new BufferedInputStream(ssl.getInputStream()), out);
                out.write(vlessHeader(host, dport));
                out.flush();
                Tunnel t = new Tunnel();
                t.ssl = ssl;
                t.out = out;
                t.in = new HeaderSkip(raw);
                tunnels.add(t);
                return t;
            } else {
                OutputStream out = new BufferedOutputStream(ssl.getOutputStream(), 16384);
                InputStream in = new BufferedInputStream(ssl.getInputStream(), 16384);
                out.write(vlessHeader(host, dport));
                out.flush();
                Tunnel t = new Tunnel();
                t.ssl = ssl;
                t.out = out;
                t.in = new HeaderSkip(in);
                tunnels.add(t);
                return t;
            }
        } catch (Exception e) {
            // 握手/升级失败要把连接和并发名额都还回去，否则名额会被慢慢漏光
            try {
                ssl.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    private void wsHandshake(SSLSocket ssl) throws IOException {
        wsHandshake(ssl, node);
    }

    /** 全局共用一个 SecureRandom：每次握手 new 一个会重复初始化 DRBG，白白吃 CPU。 */
    private static final SecureRandom RNG = new SecureRandom();

    static void wsHandshake(SSLSocket ssl, Node n) throws IOException {
        byte[] key = new byte[16];
        RNG.nextBytes(key);
        String req = "GET " + n.path + " HTTP/1.1\r\n"
                + "Host: " + n.host + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + Base64.encodeToString(key, Base64.NO_WRAP) + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        OutputStream o = ssl.getOutputStream();
        o.write(req.getBytes(ASCII));
        o.flush();
        InputStream in = new BufferedInputStream(ssl.getInputStream());
        String status = readLine(in);
        if (status == null || !status.contains("101")) throw new IOException("ws handshake: " + status);
        String h;
        while ((h = readLine(in)) != null && !h.isEmpty()) {
            // drain
        }
    }

    private byte[] vlessHeader(String host, int port) {
        return vlessHeader(node, host, port);
    }

    static byte[] vlessHeader(Node n, String host, int port) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0);
        byte[] id = uuidBytes(n.uuid);
        b.write(id, 0, id.length);
        b.write(0);
        b.write(1);
        b.write((port >> 8) & 0xff);
        b.write(port & 0xff);
        if (isIpv4(host)) {
            b.write(1);
            for (String seg : host.split("\\.")) b.write(Integer.parseInt(seg));
        } else if (host.contains(":")) {
            try {
                for (byte x : InetAddress.getByName(host).getAddress()) b.write(x);
            } catch (Exception e) {
                byte[] d = host.getBytes(Charset.forName("UTF-8"));
                b.write(2);
                b.write(d.length);
                b.write(d, 0, d.length);
                return b.toByteArray();
            }
            b.write(3);
        } else {
            byte[] d = host.getBytes(Charset.forName("UTF-8"));
            b.write(2);
            b.write(d.length);
            b.write(d, 0, d.length);
        }
        return b.toByteArray();
    }

    /** 手写判断，避免每条隧道都编译一次正则。 */
    private static boolean isIpv4(String h) {
        int dots = 0, n = 0, val = 0;
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c == '.') {
                if (n == 0 || n > 3 || val > 255) return false;
                dots++;
                n = 0;
                val = 0;
            } else if (c >= '0' && c <= '9') {
                val = val * 10 + (c - '0');
                n++;
            } else {
                return false;
            }
        }
        return dots == 3 && n > 0 && n <= 3 && val <= 255;
    }

    private static byte[] uuidBytes(String uuid) {
        String s = uuid.replace("-", "");
        byte[] out = new byte[16];
        for (int i = 0; i < 16 && i * 2 + 1 < s.length(); i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // ---------------- websocket framing ----------------

    static class WsOut extends OutputStream {
        private static final int BUF = 16384;

        private final OutputStream out;
        private final SecureRandom rnd;
        private final byte[] hdr = new byte[14];
        private final byte[] buf = new byte[BUF];

        WsOut(OutputStream out, SecureRandom rnd) {
            this.out = out;
            this.rnd = rnd;
        }

        public synchronized void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        /**
         * 一次构造帧头，数据边掩码边写，不再像以前那样先整体拷贝到临时数组、
         * 再拷贝到掩码数组——大流量下这是成倍的 GC 和内存带宽。
         */
        public synchronized void write(byte[] p, int off, int len) throws IOException {
            if (len <= 0) return;
            int h = 0;
            hdr[h++] = (byte) 0x82;
            if (len < 126) {
                hdr[h++] = (byte) (0x80 | len);
            } else if (len < 65536) {
                hdr[h++] = (byte) (0x80 | 126);
                hdr[h++] = (byte) (len >> 8);
                hdr[h++] = (byte) len;
            } else {
                hdr[h++] = (byte) (0x80 | 127);
                for (int i = 7; i >= 0; i--) hdr[h++] = (byte) (((long) len >> (8 * i)) & 0xff);
            }
            byte[] mask = new byte[4];
            rnd.nextBytes(mask);
            hdr[h++] = mask[0];
            hdr[h++] = mask[1];
            hdr[h++] = mask[2];
            hdr[h++] = mask[3];
            out.write(hdr, 0, h);

            for (int i = 0; i < len; ) {
                int n = Math.min(len - i, BUF);
                for (int j = 0; j < n; j++) {
                    buf[j] = (byte) (p[off + i + j] ^ mask[(i + j) & 3]);
                }
                out.write(buf, 0, n);
                i += n;
            }
        }

        /** 控制帧（pong/close），payload 很小，直接掩码后写出。 */
        synchronized void writeFrame(int opcode, byte[] p) throws IOException {
            int len = p.length;
            int h = 0;
            hdr[h++] = (byte) (0x80 | opcode);
            if (len < 126) {
                hdr[h++] = (byte) (0x80 | len);
            } else if (len < 65536) {
                hdr[h++] = (byte) (0x80 | 126);
                hdr[h++] = (byte) (len >> 8);
                hdr[h++] = (byte) len;
            } else {
                hdr[h++] = (byte) (0x80 | 127);
                for (int i = 7; i >= 0; i--) hdr[h++] = (byte) (((long) len >> (8 * i)) & 0xff);
            }
            byte[] mask = new byte[4];
            rnd.nextBytes(mask);
            hdr[h++] = mask[0];
            hdr[h++] = mask[1];
            hdr[h++] = mask[2];
            hdr[h++] = mask[3];
            out.write(hdr, 0, h);
            byte[] t = new byte[len];
            for (int i = 0; i < len; i++) t[i] = (byte) (p[i] ^ mask[i & 3]);
            out.write(t);
        }

        public synchronized void flush() throws IOException {
            out.flush();
        }
    }

    static class WsIn extends InputStream {
        private final InputStream in;
        private final WsOut out;
        private byte[] buf = new byte[0];
        private int pos = 0;

        WsIn(InputStream in, WsOut out) {
            this.in = in;
            this.out = out;
        }

        private void fill() throws IOException {
            while (pos >= buf.length) {
                pos = 0;
                int b0 = in.read();
                if (b0 < 0) throw new EOFException();
                int b1 = in.read();
                if (b1 < 0) throw new EOFException();
                int opcode = b0 & 0x0f;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = ((in.read() & 0xff) << 8) | (in.read() & 0xff);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xff);
                }
                byte[] mask = null;
                if ((b1 & 0x80) != 0) {
                    mask = new byte[4];
                    readFully(mask);
                }
                byte[] payload = new byte[(int) len];
                readFully(payload);
                if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];

                if (opcode == 8) throw new EOFException("ws close");
                if (opcode == 9) {
                    out.writeFrame(0x8a, payload);
                    out.flush();
                    continue;
                }
                if (opcode == 10) continue;
                buf = payload;
            }
        }

        private void readFully(byte[] b) throws IOException {
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) throw new EOFException();
                off += n;
            }
        }

        public int read() throws IOException {
            if (pos >= buf.length) fill();
            return buf[pos++] & 0xff;
        }

        public int read(byte[] b, int off, int len) throws IOException {
            if (pos >= buf.length) fill();
            int n = Math.min(len, buf.length - pos);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            return n;
        }
    }

    /** Drops the 2 byte vless response header (version + addon length) lazily. */
    static class HeaderSkip extends InputStream {
        private final InputStream in;
        private boolean done;

        HeaderSkip(InputStream in) {
            this.in = in;
        }

        private void ensure() throws IOException {
            if (done) return;
            in.read();
            int addon = in.read();
            for (int i = 0; i < addon; i++) in.read();
            done = true;
        }

        public int read() throws IOException {
            ensure();
            return in.read();
        }

        public int read(byte[] b, int off, int len) throws IOException {
            ensure();
            return in.read(b, off, len);
        }
    }

    static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') return new String(b.toByteArray(), ASCII).replace("\r", "");
            b.write(c);
            if (b.size() > 8192) break;
        }
        return b.size() == 0 ? null : new String(b.toByteArray(), ASCII);
    }
}
