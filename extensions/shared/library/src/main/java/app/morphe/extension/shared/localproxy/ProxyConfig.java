package app.morphe.extension.shared.localproxy;

/**
 * 内置代理的配置。改完这里重新构建补丁包即可，无需重新设计补丁。
 */
public final class ProxyConfig {

    /**
     * 订阅链接的编译期兜底值，默认留空。
     *
     * 正常情况下这里永远是空字符串：订阅由用户在首次打开 App 的弹框里填写，
     * 存在 LocalProxySettings.SUB_URL 里，ProxyHost 优先读设置、读不到才回落到这里。
     * 之所以保留这个常量，是为了方便你在自己机器上临时写死一个地址做调试。
     */
    public static final String SUB_URL = "";

    /** 本地 HTTP 代理端口，需与 Network proxy 补丁里填的端口一致。 */
    public static final int PORT = 7890;

    /** 单个节点测速超时。 */
    public static final int PROBE_TIMEOUT_MS = 6000;

    /**
     * 同时在跑的隧道数上限。Cronet 一次会开几十上百条连接，全压到一个机场节点上会被限速，
     * 表现为满屏 connecting timeout。超出的连接排队等待，而不是直接被拒。
     */
    public static final int MAX_TUNNELS = 128;

    /** 隧道名额已满时，单条连接最多排队多久。 */
    public static final long SLOT_WAIT_MS = 2500L;

    /**
     * 本地同时处理的连接数上限。每条连接要占两条线程（上行转发 + 下行转发），
     * 所以这个值直接决定线程峰值；超过就当场回 503 掉，绝不允许无限制 new 线程。
     */
    public static final int MAX_LOCAL_CONNECTIONS = 120;

    /**
     * 隧道读超时。超过这么久收不到任何字节，就认定节点侧已经静默断链，
     * 主动关掉回收名额、线程和 fd。正常播放时 SABR 每 200ms 就有数据，不会误杀。
     */
    public static final int TUNNEL_READ_TIMEOUT_MS = 90000;

    /**
     * 真实可用性探测：经候选节点发一个 HTTP 请求，能拿到 200/204 才算真的能用。
     * 只看 TCP 延迟会被"端口开着但转发烂掉"的节点骗到。
     */
    public static final String PROBE_HTTP_HOST = "www.gstatic.com";

    public static final String PROBE_HTTP_PATH = "/generate_204";

    /** 真实探测的超时，比 TCP 探测宽一些，因为要等整条链路跑通。 */
    public static final int PROBE_HTTP_TIMEOUT_MS = 9000;

    /** 只有真实探测通过的节点才会被拿去排序；这个数量决定要不要再做一次深度校验。 */
    public static final int PROBE_HTTP_CANDIDATES = 8;

    /**
     * 隧道空闲多久就回收。SABR 播放期间几乎每 200ms 就有字节流动，三分钟没动静的
     * 连接基本是客户端已经放弃、但没发 FIN 的僵死连接，留着只会白占名额。
     */
    public static final long TUNNEL_IDLE_MS = 180L * 1000L;

    /**
     * 直连拉订阅失败时，依次尝试通过这些本地端口拉，用来借 NekoBox 等已有工具的混合端口。
     * 2080 是 NekoBox / sing-box 的常见默认混合端口，其余为常见 HTTP 代理端口。
     */
    public static final int[] BOOTSTRAP_PORTS = {2080, 7891, 10808, 1080, 10809, 7897};

    private ProxyConfig() {
    }
}
