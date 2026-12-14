package app.morphe.extension.music.patches.localproxy;

import app.morphe.extension.shared.localproxy.ProxyHost;
import app.morphe.extension.shared.localproxy.ProxyLog;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * YouTube Music 侧的入口：把 App 自己的「代理使用 HTTPS」开关交给共享的 ProxyHost，
 * 然后再启动本地代理。共享模块里没有 App 专属的 Settings 类，所以用回调注入。
 */
public final class MusicProxyBridge {

    private MusicProxyBridge() {
    }

    public static void start() {
        ProxyHost.setHttpsFixer(new Runnable() {
            @Override
            public void run() {
                try {
                    if (SharedYouTubeSettings.PROXY_HTTPS.get()) {
                        SharedYouTubeSettings.PROXY_HTTPS.save(false);
                        ProxyLog.i("已关闭「代理使用 HTTPS」（内置代理是明文 HTTP）。若本次仍连不上，重启一次 App 生效。");
                    }
                } catch (Throwable t) {
                    ProxyLog.w("读取代理 HTTPS 开关失败: " + t);
                }
            }
        });
        ProxyHost.start();
    }
}