package app.morphe.extension.youtube.patches.localproxy;

import app.morphe.extension.shared.localproxy.LocalProxyClient;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * YouTube 启动入口：
 *   1) 关闭 Network proxy 的「代理使用 HTTPS」（内置代理是明文 HTTP）；
 *   2) 唤醒 microG 里的内置代理（127.0.0.1:12310），确保首屏请求发出前端口已在监听。
 * 代理本体已完全移到 microG，App 内不再监听任何端口。
 */
public final class YouTubeProxyBridge {

    private YouTubeProxyBridge() {
    }

    public static void start() {
        try {
            if (SharedYouTubeSettings.PROXY_HTTPS.get()) {
                SharedYouTubeSettings.PROXY_HTTPS.save(false);
            }
        } catch (Throwable ignored) {
        }
        LocalProxyClient.warmUp();
    }
}
