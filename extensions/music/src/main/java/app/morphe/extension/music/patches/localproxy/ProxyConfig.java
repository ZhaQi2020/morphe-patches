package app.morphe.extension.music.patches.localproxy;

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

    /** 重新拉取订阅并测速的间隔。 */
    public static final long REFRESH_MS = 30L * 60L * 1000L;

    /** 单个节点测速超时。 */
    public static final int PROBE_TIMEOUT_MS = 6000;

    /**
     * 直连拉订阅失败时，依次尝试通过这些本地端口拉，用来借 NekoBox 等已有工具的混合端口。
     * 2080 是 NekoBox / sing-box 的常见默认混合端口，其余为常见 HTTP 代理端口。
     */
    public static final int[] BOOTSTRAP_PORTS = {2080, 7891, 10808, 1080, 10809, 7897};

    private ProxyConfig() {
    }
}
