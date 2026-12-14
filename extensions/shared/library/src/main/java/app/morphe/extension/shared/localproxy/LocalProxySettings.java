package app.morphe.extension.shared.localproxy;

import static app.morphe.extension.shared.settings.Setting.parent;

import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.IntegerSetting;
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

    /** 打开后恢复旧行为：定时拉订阅并重选最快节点。默认关闭，避免出口 IP 频繁变化。 */
    public static final BooleanSetting AUTO_RESELECT =
            new BooleanSetting("morphe_local_proxy_auto_reselect", Boolean.FALSE, true, parent(ENABLED));

    /** 锁定节点的身份 `server:port:uuid`。空表示尚未锁定，由测速结果决定。 */
    public static final StringSetting LOCKED_NODE =
            new StringSetting("morphe_local_proxy_locked_node", "", true, parent(ENABLED));

    private LocalProxySettings() {
    }
}
