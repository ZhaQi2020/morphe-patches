package app.morphe.extension.shared.localproxy;

import static app.morphe.extension.shared.settings.Setting.parent;

import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.Setting.Availability;
import app.morphe.extension.shared.settings.StringSetting;

/**
 * 设置页用到的配置项。值不存在 App 里，而是通过 LocalProxyClient 读写 microG 中的内置代理配置，
 * 所以设置页的开关/输入框控件保持原样即可工作。
 */
public final class LocalProxySettings {

    /** 总开关（microG 内置代理）。 */
    public static final BooleanSetting ENABLED =
            new RemoteBoolean("morphe_local_proxy_enabled", true);

    /** 订阅地址，保存后 microG 会立刻拉取并测速。 */
    public static final StringSetting SUB_URL =
            new RemoteString("morphe_local_proxy_sub_url");

    /** 每 24 小时自动拉取一次订阅。 */
    public static final BooleanSetting AUTO_REFRESH_24H =
            new RemoteBoolean("morphe_local_proxy_auto_refresh_24h", true, parent(ENABLED));

    private LocalProxySettings() {
    }

    /** 本地 key → microG 配置 key。 */
    private static String remoteKey(String key) {
        switch (key) {
            case "morphe_local_proxy_enabled":
                return "enabled";
            case "morphe_local_proxy_sub_url":
                return "sub_url";
            case "morphe_local_proxy_auto_refresh_24h":
                return "auto_refresh_24h";
            default:
                return key;
        }
    }

    private static final class RemoteBoolean extends BooleanSetting {
        RemoteBoolean(String key, boolean def) {
            super(key, def, false);
        }

        RemoteBoolean(String key, boolean def, Availability availability) {
            super(key, def, false, availability);
        }

        @Override
        protected void load() {
            Boolean v = LocalProxyClient.getBoolean(remoteKey(key));
            if (v != null) value = v;
        }

        @Override
        public Boolean get() {
            Boolean v = LocalProxyClient.getBoolean(remoteKey(key));
            if (v != null) {
                value = v;
                return v;
            }
            Boolean cached = value;
            return cached != null ? cached : defaultValue;
        }

        @Override
        protected void setValueFromString(String value) {
            this.value = Boolean.parseBoolean(value);
        }

        @Override
        public void saveToPreferences() {
            LocalProxyClient.setBoolean(remoteKey(key), Boolean.TRUE.equals(value));
        }
    }

    private static final class RemoteString extends StringSetting {
        RemoteString(String key) {
            super(key, "", false);
        }

        @Override
        protected void load() {
            String v = LocalProxyClient.getString(remoteKey(key));
            if (v != null) value = v;
        }

        @Override
        public String get() {
            String v = LocalProxyClient.getString(remoteKey(key));
            if (v != null) {
                value = v;
                return v;
            }
            String cached = value;
            return cached != null ? cached : defaultValue;
        }

        @Override
        protected void setValueFromString(String value) {
            this.value = value == null ? "" : value;
        }

        @Override
        public void saveToPreferences() {
            LocalProxyClient.setString(remoteKey(key), value == null ? "" : value);
        }
    }
}