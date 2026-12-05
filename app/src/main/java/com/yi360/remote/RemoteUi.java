package com.yi360.remote;

import android.app.Activity;
import android.content.Context;
import android.view.View;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.R;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.color.MaterialColors;

final class RemoteUi {
    private RemoteUi() {}

    static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    static int color(Context context, int attr) {
        return MaterialColors.getColor(context, attr, "YI 360 Remote");
    }

    static MaterialToolbar toolbar(Activity activity, CharSequence title, boolean back) {
        MaterialToolbar toolbar = new MaterialToolbar(activity);
        toolbar.setMinimumHeight(dp(activity, 64));
        toolbar.setTitle(title);
        toolbar.setTitleTextColor(color(activity, R.attr.colorOnSurface));
        if (back) {
            toolbar.setNavigationIcon(com.yi360.remote.R.drawable.ic_remote_back);
            toolbar.setNavigationIconTint(color(activity, R.attr.colorOnSurface));
            toolbar.setNavigationContentDescription("Navigate up");
            toolbar.setNavigationOnClickListener(view -> activity.finish());
        }
        return toolbar;
    }

    static void insets(Activity activity, View root) {
        WindowCompat.setDecorFitsSystemWindows(activity.getWindow(), false);
        boolean light = MaterialColors.isColorLight(color(activity, R.attr.colorSurface));
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(activity.getWindow(), root);
        bars.setAppearanceLightStatusBars(light);
        bars.setAppearanceLightNavigationBars(light);
        int left = root.getPaddingLeft();
        int top = root.getPaddingTop();
        int right = root.getPaddingRight();
        int bottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets padding = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            view.setPadding(left + padding.left, top + padding.top, right + padding.right, bottom + padding.bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }
}
