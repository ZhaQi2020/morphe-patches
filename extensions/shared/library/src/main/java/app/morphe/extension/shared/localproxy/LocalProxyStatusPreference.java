package app.morphe.extension.shared.localproxy;

import android.content.Context;
import android.preference.Preference;
import android.preference.PreferenceManager;
import android.util.AttributeSet;

import java.util.Objects;

import app.morphe.extension.shared.ui.CustomDialog;

/**
 * 只读的状态行。
 *
 * 2.6.14 起它不再承担「点一下重新拉订阅 + 重测 + 换节点」的职责：出口 IP 因为误触而
 * 变化，正是 YT Music 报「六台以上设备」的诱因。要看节点、要换节点，走上面的「选择节点」。
 */
@SuppressWarnings({"unused", "deprecation"})
public class LocalProxyStatusPreference extends Preference {

    public LocalProxyStatusPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        updateSummary();
    }

    public LocalProxyStatusPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        updateSummary();
    }

    @Override
    protected void onAttachedToHierarchy(PreferenceManager preferenceManager) {
        super.onAttachedToHierarchy(preferenceManager);
        updateSummary();
    }

    @Override
    protected void onClick() {
        // 纯展示，不再触发任何网络动作。
        updateSummary();
        try {
            new CustomDialog.Builder(getContext())
                    .setTitle("内置代理状态")
                    .setMessage(Objects.toString(ProxyHost.status(), "")
                            + "\n\n要更换节点，请点上面的「选择节点」。")
                    .setCancelButton("知道了", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private void updateSummary() {
        try {
            setSummary(Objects.toString(ProxyHost.status(), ""));
        } catch (Throwable ignored) {
        }
    }
}
