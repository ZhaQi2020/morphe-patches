package app.morphe.extension.shared.localproxy;

import android.content.Context;
import android.preference.Preference;
import android.util.AttributeSet;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

import app.morphe.extension.shared.ui.CustomDialog;

/**
 * 「选择节点」：列出测速结果，点一行就锁定该节点。
 *
 * 底部两个动作刻意分开：
 *   拉取订阅 = 从订阅地址重新解析节点（会顺带测速，否则列表全是"未测"没法选）
 *   测速     = 只对现有列表重新测，不碰订阅地址
 *
 * 这里所有网络动作都在后台线程跑，UI 只轮询 ProxyHost.isBusy() 刷新文字，避免卡住设置页。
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
                ProxyHost.fetchSubscriptionAsync(new Runnable() {
                    public void run() {
                        render();
                    }
                });
                poll();
            }
        });

        probeButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                ProxyHost.probeAsync(new Runnable() {
                    public void run() {
                        render();
                    }
                });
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
        if (statusView == null) return;
        if (!open) return;
        if (statusView.getWindowToken() == null) { // 对话框已被返回键或点外部关掉
            open = false;
            return;
        }

        String action = ProxyHost.lastAction();
        statusView.setText(action == null || action.isEmpty() ? "正在处理…" : action);

        boolean busy = ProxyHost.isBusy();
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

        String action = ProxyHost.lastAction();
        statusView.setText(action == null || action.isEmpty()
                ? "点一行即锁定该节点；锁定后不会再自动更换"
                : action);

        boolean busy = ProxyHost.isBusy();
        fetchButton.setEnabled(!busy);
        probeButton.setEnabled(!busy);

        listView.removeAllViews();
        List<Node> nodes = ProxyHost.snapshotNodes();
        String locked = ProxyHost.lockedNodeKey();

        if (nodes.isEmpty()) {
            TextView empty = new TextView(getContext());
            empty.setTextSize(13f);
            empty.setPadding(0, dp(6), 0, dp(6));
            empty.setText("还没有节点。点上面的「拉取订阅」拉一次。");
            listView.addView(empty);
            return;
        }

        for (int i = 0; i < nodes.size(); i++) {
            final Node n = nodes.get(i);
            TextView row = new TextView(getContext());
            row.setTextSize(14f);
            row.setPadding(0, dp(10), 0, dp(10));
            row.setText(describe(n) + (ProxyHost.key(n).equals(locked) ? "   ✓ 当前" : ""));
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    ProxyHost.selectNode(n);
                    render();
                }
            });
            listView.addView(row);
        }
    }

    private String describe(Node n) {
        StringBuilder sb = new StringBuilder();
        sb.append(n.label());
        if (!n.server.isEmpty()) sb.append("  ").append(n.server).append(':').append(n.port);
        if (n.latency > 0) {
            sb.append("  ").append(n.latency).append("ms");
            if (!n.passed) sb.append(" · 隧道未通过");
        } else if (n.latency < 0) {
            sb.append("  TCP 不通");
        } else {
            sb.append("  未测");
        }
        return sb.toString();
    }
}