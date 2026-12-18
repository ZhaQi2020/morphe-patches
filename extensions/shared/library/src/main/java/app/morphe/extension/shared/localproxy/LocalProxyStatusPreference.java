package app.morphe.extension.shared.localproxy;

import android.content.Context;
import android.preference.Preference;
import android.preference.PreferenceManager;
import android.util.AttributeSet;

import java.util.Objects;

import app.morphe.extension.shared.ui.CustomDialog;

/**
 * 只读的状态行，显示 microG 里内置代理的当前状态。
 * 纯展示，不触发任何网络动作；要换节点请用上面的「选择节点」。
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
        updateSummary();
        try {
            new CustomDialog.Builder(getContext())
                    .setTitle("内置代理状态")
                    .setMessage(Objects.toString(LocalProxyClient.status(), "")
                            + "\n\n代理由 microG 提供，监听 127.0.0.1:12310。要更换节点，请点上面的「选择节点」。")
                    .setCancelButton("知道了", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private void updateSummary() {
        try {
            setSummary(Objects.toString(LocalProxyClient.status(), ""));
        } catch (Throwable ignored) {
        }
    }
}