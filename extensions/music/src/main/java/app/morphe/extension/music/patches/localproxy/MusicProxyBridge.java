package app.morphe.extension.music.patches.localproxy;

import app.morphe.extension.shared.localproxy.LocalProxyClient;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * YouTube Music 启动入口：关闭「代理使用 HTTPS」开关并唤醒 microG 里的内置代理。
 * 代理本体已完全移到 microG，App 内不再监听任何端口。
 */
public final class MusicProxyBridge {

    private MusicProxyBridge() {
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
