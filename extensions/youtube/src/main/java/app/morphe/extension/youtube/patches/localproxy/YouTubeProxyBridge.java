package app.morphe.extension.youtube.patches.localproxy;

import app.morphe.extension.shared.localproxy.ProxyHost;
import app.morphe.extension.shared.localproxy.ProxyLog;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * YouTube 侧的入口：注册 App 自己的「代理使用 HTTPS」开关纠正器，再启动本地代理。
 * 与 YouTube Music 完全共用 app.morphe.extension.shared.localproxy 下的实现。
 */
public final class YouTubeProxyBridge {

    private YouTubeProxyBridge() {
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