package app.morphe.extension.music.patches.localproxy;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.widget.EditText;

import app.morphe.extension.music.settings.LocalProxySettings;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.ui.CustomDialog;

/**
 * 首次启动引导：订阅地址不再写死在补丁里，第一次打开 App 时弹框让用户自己填。
 *
 * 触发点由 LocalProxyHostPatch 注入到 MusicActivity.onCreate 最前面，
 * 但真正的弹窗动作延后到主线程、且等 Activity 就绪后再做，避免 onCreate 里拿不到 Activity。
 */
public final class ProxySetupPrompt {
    private static final String PREFS = "morphe_local_proxy_prompt";
    private static final String KEY_LAST = "last_prompt_ms";

    /** 还没填订阅时，两次提示之间至少隔这么久，免得每次冷启动都弹。 */
    private static final long REPROMPT_MS = 12L * 60L * 60L * 1000L;

    /** 等 splash / 首屏稳定一点再弹。 */
    private static final long FIRST_DELAY_MS = 2500L;

    private static final int MAX_ACTIVITY_RETRY = 6;

    private static volatile boolean scheduled;
    private static volatile boolean shown;

    private ProxySetupPrompt() {
    }

    /** Activity.onCreate 注入点调用，本进程只会走一次。 */
    public static void promptIfNeeded() {
        if (scheduled) return;
        scheduled = true;
        try {
            Utils.runOnMainThreadDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        maybeShow(0);
                    } catch (Throwable t) {
                        ProxyLog.w("订阅引导弹窗失败: " + t);
                    }
                }
            }, FIRST_DELAY_MS);
        } catch (Throwable t) {
            ProxyLog.w("调度订阅引导失败: " + t);
        }
    }

    private static void maybeShow(final int retry) {
        if (shown) return;

        if (!enabled()) {
            shown = true;
            return;
        }

        // 已经填过就不再打扰。
        if (!currentSubUrl().isEmpty()) {
            shown = true;
            return;
        }

        Activity activity = null;
        try {
            activity = Utils.getActivity();
        } catch (Throwable ignored) {
        }

        if (activity == null || activity.isFinishing()) {
            if (retry < MAX_ACTIVITY_RETRY) {
                try {
                    Utils.runOnMainThreadDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                maybeShow(retry + 1);
                            } catch (Throwable t) {
                                ProxyLog.w("订阅引导弹窗失败: " + t);
                            }
                        }
                    }, 1500L);
                } catch (Throwable ignored) {
                }
            }
            return;
        }

        if (!shouldPromptNow(activity)) {
            shown = true;
            return;
        }

        shown = true;
        show(activity);
    }

    private static void show(final Activity activity) {
        final EditText input = CustomDialog.createEditText(activity);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(false);
        input.setMinLines(1);
        input.setMaxLines(4);
        input.setHint("https://…/sub?token=…  或  vless://…");

        new CustomDialog.Builder(activity)
                .setTitle("填写订阅链接")
                .setMessage("内置代理需要一个机场订阅才能工作。\n\n"
                        + "粘贴订阅地址后保存，App 会立刻拉取节点、测速并选最快的那个。"
                        + "之后可以在 设置 → Morphe → 内置代理 里随时修改。")
                .setEditText(input)
                .setOkButton("保存", new Runnable() {
                    @Override
                    public void run() {
                        String value = input.getText() == null ? "" : input.getText().toString().trim();
                        markPrompted(activity);
                        if (value.isEmpty()) {
                            ProxyLog.w("订阅留空，内置代理暂时没有节点可用");
                            return;
                        }
                        LocalProxySettings.SUB_URL.save(value);
                        ProxyLog.i("订阅已保存（长度 " + value.length() + "），开始拉取节点");
                        ProxyHost.refreshNow();
                    }
                })
                .setCancelButton(new Runnable() {
                    @Override
                    public void run() {
                        markPrompted(activity);
                        ProxyLog.i("用户暂未填写订阅，可在 设置 → 内置代理 里补填");
                    }
                })
                .show();
    }

    private static boolean enabled() {
        try {
            return LocalProxySettings.ENABLED.get();
        } catch (Throwable t) {
            return true;
        }
    }

    private static String currentSubUrl() {
        try {
            String v = LocalProxySettings.SUB_URL.get();
            return v == null ? "" : v.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean shouldPromptNow(Context context) {
        try {
            long last = prefs(context).getLong(KEY_LAST, 0L);
            return System.currentTimeMillis() - last >= REPROMPT_MS;
        } catch (Throwable t) {
            return true;
        }
    }

    private static void markPrompted(Context context) {
        try {
            prefs(context).edit().putLong(KEY_LAST, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {
        }
    }
}