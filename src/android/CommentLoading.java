package local.bilicomments;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class CommentLoading {
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static CommentLoading current;
    private static volatile Method topActivityMethod;

    private final Supplier<String> mode;
    private final BooleanSupplier active;
    private final Runnable tick = this::render;
    private Activity activity;
    private LinearLayout status;
    private ProgressBar spinner;
    private TextView message;
    private volatile int count;
    private long failureUntil;

    private CommentLoading(Activity activity, Supplier<String> mode, BooleanSupplier active) {
        this.activity = activity;
        this.mode = mode;
        this.active = active;
    }

    static Activity topActivity() {
        try {
            Method method = topActivityMethod;
            if (method == null) {
                method = Class.forName("com.bilibili.base.BiliContext").getMethod("topActivity");
                topActivityMethod = method;
            }
            Object value = method.invoke(null);
            return value instanceof Activity ? (Activity) value : null;
        } catch (ReflectiveOperationException | RuntimeException incompatible) {
            return null;
        }
    }

    static CommentLoading start(Activity activity, Supplier<String> mode, BooleanSupplier active) {
        CommentLoading load = new CommentLoading(activity, mode, active);
        UI.post(() -> {
            if (!load.active.getAsBoolean()) return;
            if (current != null) current.remove();
            current = load;
            load.render();
        });
        return load;
    }

    void loaded(int count) {
        this.count = count;
    }

    void finish(boolean failed) {
        UI.post(() -> {
            if (current != this) return;
            if (failed) {
                failureUntil = SystemClock.elapsedRealtime() + 3500L;
                render();
            } else {
                remove();
            }
        });
    }

    private void render() {
        UI.removeCallbacks(tick);
        if (current != this) return;
        boolean failed = failureUntil > SystemClock.elapsedRealtime();
        if (!active.getAsBoolean() || (failureUntil != 0 && !failed)) {
            remove();
            return;
        }
        if (activity == null) activity = topActivity();
        if (activity != null && (activity.isDestroyed() || activity.isFinishing())) {
            remove();
            return;
        }
        View content = activity == null ? null : activity.findViewById(android.R.id.content);
        if (content instanceof FrameLayout && content.hasWindowFocus()) {
            FrameLayout root = (FrameLayout) content;
            View anchor = commentAnchor(root);
            Rect rect = new Rect();
            if (anchor != null && anchor.getGlobalVisibleRect(rect)) {
                attach(root, rect.bottom, failed);
            } else if (status != null) {
                status.setVisibility(View.GONE);
            }
        } else if (status != null) {
            status.setVisibility(View.GONE);
        }
        UI.postDelayed(tick, 1300L);
    }

    private void attach(FrameLayout root, int anchorBottom, boolean failed) {
        if (status == null) {
            boolean night = (root.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
            status = new LinearLayout(activity);
            status.setGravity(Gravity.CENTER_VERTICAL);
            status.setPadding(dp(10), dp(5), dp(10), dp(5));
            status.setElevation(dp(4));
            GradientDrawable fill = new GradientDrawable();
            fill.setColor(night ? 0xff28282b : 0xfffff7fa);
            fill.setCornerRadius(dp(8));
            status.setBackground(fill);
            spinner = new ProgressBar(activity, null, android.R.attr.progressBarStyleSmall);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(night ? 0xffff9fba : 0xffd03b72));
            spinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(14), dp(14));
            size.setMarginEnd(dp(7));
            status.addView(spinner, size);
            message = new TextView(activity);
            message.setTextColor(night ? 0xfff5e7ed : 0xff733049);
            message.setTextSize(12);
            status.addView(message);
            FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            placement.setMarginEnd(dp(12));
            root.addView(status, placement);
        }
        int[] origin = new int[2];
        root.getLocationOnScreen(origin);
        FrameLayout.LayoutParams placement = (FrameLayout.LayoutParams) status.getLayoutParams();
        int top = Math.max(0, anchorBottom - origin[1] + dp(6));
        if (placement.topMargin != top) {
            placement.topMargin = top;
            status.setLayoutParams(placement);
        }
        String text = failed ? "评论加载失败，请重试" : mode.get() + " · 正在加载评论"
            + (count > 0 ? "，已读 " + count + " 条" : "…");
        if (!text.contentEquals(message.getText())) message.setText(text);
        spinner.setVisibility(failed ? View.GONE : View.VISIBLE);
        status.setVisibility(View.VISIBLE);
    }

    private static View commentAnchor(View view) {
        if (!view.isShown()) return null;
        if (view instanceof TextView && "评论".contentEquals(((TextView) view).getText())) {
            View current = view;
            boolean selected = false;
            for (int level = 0; level < 5; level++) {
                selected |= current.isSelected();
                if ("tabs".equals(resourceName(current))) return selected ? current : null;
                if (!(current.getParent() instanceof View)) break;
                current = (View) current.getParent();
            }
            if (selected && "tab_title".equals(resourceName(view))) return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                View match = commentAnchor(group.getChildAt(index));
                if (match != null) return match;
            }
        }
        return null;
    }

    private static String resourceName(View view) {
        if (view.getId() == View.NO_ID) return "";
        try {
            return view.getResources().getResourceEntryName(view.getId());
        } catch (Resources.NotFoundException ignored) {
            return "";
        }
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private void remove() {
        UI.removeCallbacks(tick);
        if (status != null && status.getParent() instanceof ViewGroup) {
            ((ViewGroup) status.getParent()).removeView(status);
        }
        if (current == this) current = null;
    }
}
