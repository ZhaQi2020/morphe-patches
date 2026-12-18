package app.morphe.extension.shared.localproxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;

import app.morphe.extension.shared.Utils;

/**
 * 与 microG 里的内置代理通信（microG 的 LocalProxyProvider，127.0.0.1:12310）。
 * App 自身不再监听端口，只负责展示设置页并把配置/动作转给 microG。
 */
public final class LocalProxyClient {
    private static final String AUTHORITY = "app.revanced.android.gms.localproxy";
    private static final Uri URI = Uri.parse("content://" + AUTHORITY);

    private static volatile boolean migrated;

    private LocalProxyClient() {
    }

    public static Bundle state() {
        Context c = Utils.getContext();
        if (c == null) return null;
        migrateLegacyIfNeeded(c);
        try {
            return c.getContentResolver().call(URI, "state", null, null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 应用启动时调用一次：逼 microG 在此之前把 127.0.0.1:12310 监听起来。 */
    public static void warmUp() {
        state();
    }

    public static String status() {
        Bundle b = state();
        if (b == null) return "无法连接 microG 内置代理，请确认已安装 LP 版 microG";
        String s = b.getString("status", "");
        return s == null ? "" : s;
    }

    public static boolean isBusy() {
        Bundle b = state();
        return b != null && b.getBoolean("busy", false);
    }

    public static Boolean getBoolean(String key) {
        Bundle b = state();
        if (b == null || !b.containsKey(key)) return null;
        return b.getBoolean(key);
    }

    public static String getString(String key) {
        Bundle b = state();
        return b == null ? null : b.getString(key);
    }

    public static void setBoolean(String key, boolean value) {
        Bundle e = new Bundle();
        e.putBoolean(key, value);
        call("set", e);
    }

    public static void setString(String key, String value) {
        Bundle e = new Bundle();
        e.putString(key, value == null ? "" : value);
        call("set", e);
    }

    public static void refresh() {
        call("refresh", null);
    }

    public static void probe() {
        call("probe", null);
    }

    public static void select(String key) {
        Bundle e = new Bundle();
        e.putString("key", key);
        call("select", e);
    }

    private static Bundle call(String method, Bundle extras) {
        Context c = Utils.getContext();
        if (c == null) return null;
        try {
            return c.getContentResolver().call(URI, method, null, extras);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 旧版本把订阅地址等配置存在本 App 的 morphe_prefs 里，升级后首次运行把订阅地址和锁定节点搬到 microG，
     * 免得用户重新填一遍。只在 microG 里还空着的时候搬一次。
     */
    private static void migrateLegacyIfNeeded(Context c) {
        if (migrated) return;
        migrated = true;
        try {
            SharedPreferences p = c.getSharedPreferences("morphe_prefs", Context.MODE_PRIVATE);
            if (p.getBoolean("localproxy_migrated", false)) return;
            String sub = p.getString("morphe_local_proxy_sub_url", "");
            if (sub != null) sub = sub.trim();
            if (sub != null && !sub.isEmpty()) {
                Bundle st = c.getContentResolver().call(URI, "state", null, null);
                String remote = st == null ? null : st.getString("sub_url");
                if (remote == null || remote.trim().isEmpty()) {
                    Bundle e = new Bundle();
                    e.putString("sub_url", sub);
                    e.putString("locked_node", p.getString("morphe_local_proxy_locked_node", ""));
                    e.putBoolean("auto_refresh_24h",
                            !"false".equals(p.getString("morphe_local_proxy_auto_refresh_24h", "true")));
                    e.putBoolean("enabled",
                            !"false".equals(p.getString("morphe_local_proxy_enabled", "true")));
                    c.getContentResolver().call(URI, "set", null, e);
                }
            }
            p.edit().putBoolean("localproxy_migrated", true).apply();
        } catch (Throwable ignored) {
        }
    }
}