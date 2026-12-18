package app.morphe.extension.shared.localproxy;

import static app.morphe.extension.shared.settings.Setting.parent;

import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.IntegerSetting;
import app.morphe.extension.shared.settings.LongSetting;
import app.morphe.extension.shared.settings.StringSetting;

/**
 * B 路线：把内置代理做成可在设置里配置，而不是只有源码常量。
 * 老版本用的是 ProxyConfig 里的编译期常量，这里作为默认值/兜底保留。
 */
public final class LocalProxySettings {

    /** 总开关。关掉后补丁仍会注入 start()，但不会监听端口。 */
    public static final BooleanSetting ENABLED =
            new BooleanSetting("morphe_local_proxy_enabled", Boolean.TRUE, true);

    /** 订阅地址。留空则退回 ProxyConfig.SUB_URL 里的内置地址。 */
    public static final StringSetting SUB_URL =
            new StringSetting("morphe_local_proxy_sub_url", "", true);

    /** 本地监听端口，需与 Network proxy 里填的端口一致。改动需重启 App 生效。 */
    public static final IntegerSetting PORT =
            new IntegerSetting("morphe_local_proxy_port", 7890, true, parent(ENABLED));

    /** 锁定节点的身份 `server:port:uuid`。空表示尚未锁定，由测速结果决定。 */
    public static final StringSetting LOCKED_NODE =
            new StringSetting("morphe_local_proxy_locked_node", "", true, parent(ENABLED));

    /**
     * 每 24 小时自动拉取一次订阅并测速。只更新节点列表：已锁定的节点仍在订阅里时
     * 不会换节点（applyAfterProbe 只会在锁定节点从订阅里消失时才切换）。
     */
    public static final BooleanSetting AUTO_REFRESH_24H =
            new BooleanSetting("morphe_local_proxy_auto_refresh_24h", Boolean.TRUE, false, parent(ENABLED));

    /** 上次拉取订阅的时间（epoch ms），用于计算 24 小时周期。0 表示还没记录过。 */
    public static final LongSetting LAST_REFRESH_TIME =
            new LongSetting("morphe_local_proxy_last_refresh_time", 0L, false);

    private LocalProxySettings() {
    }
}
