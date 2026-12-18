package app.morphe.extension.shared.localproxy;

import android.util.Log;

/** 设置页侧日志。实际代理在 microG 里跑，它的日志 tag 同样是 MPProxy。 */
public final class ProxyLog {
    private static final String TAG = "MPProxy";

    public static void i(final String message) {
        Log.i(TAG, message);
    }

    public static void w(final String message) {
        Log.w(TAG, message);
    }

    private ProxyLog() {
    }
}
