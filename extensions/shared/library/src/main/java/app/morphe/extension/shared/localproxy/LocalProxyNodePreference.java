package app.morphe.extension.shared.localproxy;

import android.content.Context;
import android.os.Bundle;
import android.preference.Preference;
import android.util.AttributeSet;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;

import app.morphe.extension.shared.ui.CustomDialog;

/**
 * 「选择节点」：列出 microG 内置代理测速得到的节点，点一行就锁定该节点。
 *
 * 两个动作分开：
 *   拉取订阅 = 从订阅地址重新解析节点（会顺带测速）
 *   测速     = 只对现有列表重新测，不碰订阅地址
 *
 * 实际工作在 microG 进程里跑，这里只通过 ContentProvider 读状态、轮询忙碌标记。
 */
@SuppressWarnings({"unused", "deprecation"})
public class LocalProxyNodePreference extends Preference {

    private TextView statusView;
    private LinearLayout listView;
    private TextView fetchButton;
    private TextView probeButton;
    private boolean open;

    public LocalProxyNodePreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public LocalProxyNodePreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onClick() {
        showDialog();
    }

    private int dp(int value) {
        return Math.round(getContext().getResources().getDisplayMetrics().density * value);
    }

    private void showDialog() {
        final Context ctx = getContext();

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);

        statusView = new TextView(ctx);
        statusView.setTextSize(13f);
        statusView.setPadding(0, 0, 0, dp(10));
        root.addView(statusView);

        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        fetchButton = actionButton(ctx, "拉取订阅");
        probeButton = actionButton(ctx, "测速");
        actions.addView(fetchButton);
        actions.addView(probeButton);
        root.addView(actions);

        listView = new LinearLayout(ctx);
        listView.setOrientation(LinearLayout.VERTICAL);
        listView.setPadding(0, dp(6), 0, 0);
        root.addView(listView);

        fetchButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                LocalProxyClient.refresh();
                render();
                poll();
            }
        });

        probeButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                LocalProxyClient.probe();
                render();
                poll();
            }
        });

        open = true;
        render();

        new CustomDialog.Builder(ctx)
                .setTitle("选择节点")
                .addScrollableContent(root)
                .setCancelButton("关闭", new Runnable() {
                    public void run() {
                        open = false;
                    }
                })
                .show();
    }

    private TextView actionButton(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(14f);
        tv.setPadding(dp(14), dp(8), dp(14), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(10), dp(6));
        tv.setLayoutParams(lp);
        return tv;
    }

    /** 只刷新顶部状态文字；操作还在跑就继续轮询。 */
    private void poll() {
        if (statusView == null || !open) return;
        if (statusView.getWindowToken() == null) { // 对话框已被返回键或点外部关掉
            open = false;
            return;
        }

        Bundle st = LocalProxyClient.state();
        if (st == null) {
            statusView.setText("无法连接 microG 内置代理，请确认已安装 LP 版 microG");
            fetchButton.setEnabled(true);
            probeButton.setEnabled(true);
            return;
        }
        statusView.setText(st.getString("status", ""));
        boolean busy = st.getBoolean("busy", false);
        fetchButton.setEnabled(!busy);
        probeButton.setEnabled(!busy);

        if (busy) {
            statusView.postDelayed(new Runnable() {
                public void run() {
                    poll();
                }
            }, 800L);
        }
    }

    private void render() {
        if (listView == null) return;

        Bundle st = LocalProxyClient.state();
        listView.removeAllViews();
        if (st == null) {
            statusView.setText("无法连接 microG 内置代理，请确认已安装 LP 版 microG");
            return;
        }

        statusView.setText(st.getString("status", ""));
        boolean busy = st.getBoolean("busy", false);
        fetchButton.setEnabled(!busy);
        probeButton.setEnabled(!busy);

        ArrayList<String> keys = st.getStringArrayList("node_keys");
        ArrayList<String> labels = st.getStringArrayList("node_labels");
        ArrayList<String> infos = st.getStringArrayList("node_infos");
        String locked = st.getString("locked_key", "");

        if (keys == null || keys.isEmpty()) {
            TextView empty = new TextView(getContext());
            empty.setTextSize(13f);
            empty.setPadding(0, dp(6), 0, dp(6));
            empty.setText("还没有节点。点上面的「拉取订阅」拉一次。");
            listView.addView(empty);
            return;
        }

        for (int i = 0; i < keys.size(); i++) {
            final String key = keys.get(i);
            String label = labels != null && i < labels.size() ? labels.get(i) : "";
            String info = infos != null && i < infos.size() ? infos.get(i) : "";
            TextView row = new TextView(getContext());
            row.setTextSize(14f);
            row.setPadding(0, dp(10), 0, dp(10));
            row.setText(label + "  " + info + (key.equals(locked) ? "   ✓ 当前" : ""));
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    LocalProxyClient.select(key);
                    render();
                }
            });
            listView.addView(row);
        }
    }
}