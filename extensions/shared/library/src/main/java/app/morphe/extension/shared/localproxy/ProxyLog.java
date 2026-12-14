package app.morphe.extension.shared.localproxy;

import app.morphe.extension.shared.Logger;

/**
 * 走 Morphe 自己的 Logger，消息会进入设置里的“调试日志”导出；
 * 直接用 android.util.Log 的话，只能在 adb logcat 里看到，用户导出的日志会一行都没有。
 */
public final class ProxyLog {
    private static final String PREFIX = "MPProxy: ";

    public static void i(final String message) {
        Logger.printInfo(() -> PREFIX + message);
    }

    /** 注意：不要用 Logger.printException，它会弹 toast，代理重试时会把屏幕刷满。 */
    public static void w(final String message) {
        Logger.printInfo(() -> PREFIX + message);
    }

    private ProxyLog() {
    }
}
