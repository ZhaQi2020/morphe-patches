package app.morphe.extension.music.settings;

import android.content.Context;
import android.preference.Preference;
import android.preference.PreferenceManager;
import android.util.AttributeSet;

import java.util.Objects;

import app.morphe.extension.music.patches.localproxy.ProxyHost;

/**
 * 只读的状态行，点一下会让内置代理立刻重新拉订阅、测速、切节点。
 * 平时显示当前端口与在用节点，方便直接在设置里确认代理到底有没有跑起来。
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
        ProxyHost.refreshNow();
        updateSummary();
    }

    private void updateSummary() {
        try {
            setSummary(Objects.toString(ProxyHost.status(), ""));
        } catch (Throwable ignored) {
        }
    }
}
