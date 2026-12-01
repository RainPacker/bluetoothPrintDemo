package com.weifu.app.ui.home;

import android.app.Activity;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

public class AndroidBug5497Workaround {

    public static void assistActivity (Activity activity) {
        new AndroidBug5497Workaround(activity);
    }

    private View mChildOfContent;
    private int usableHeightPrevious;
    private FrameLayout.LayoutParams frameLayoutParams;

    private AndroidBug5497Workaround(Activity activity) {
        FrameLayout content = (FrameLayout) activity.findViewById(android.R.id.content);
        mChildOfContent = content.getChildAt(0);
        mChildOfContent.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            public void onGlobalLayout() {
                possiblyResizeChildOfContent();
            }
        });
        frameLayoutParams = (FrameLayout.LayoutParams) mChildOfContent.getLayoutParams();
    }

    private void possiblyResizeChildOfContent() {
        int usableHeightNow = computeUsableHeight();
        if (usableHeightNow != usableHeightPrevious) {
            // 修复底部被虚拟按键遮挡：content 高度统一按可视高度（getWindowVisibleDisplayFrame，
            // 已避开状态栏与导航栏）。原版在"无键盘"分支取 rootView 全屏高——沉浸式全屏下
            // rootView 铺满整屏（含导航栏区域），会把 content 拉到导航栏后面，
            // 导致 WebView 内 H5 页面 fixed 底部的 tab 菜单被系统导航栏遮住。
            // 键盘弹出分支（rootHeight - heightDifference）的计算结果本就等于 usableHeightNow，
            // 两个分支统一，不再需要 1/4 屏阈值判断。
            frameLayoutParams.height = usableHeightNow;
            mChildOfContent.requestLayout();
            usableHeightPrevious = usableHeightNow;
        }
    }

    private int computeUsableHeight() {
        Rect r = new Rect();
        mChildOfContent.getWindowVisibleDisplayFrame(r);
        return (r.bottom - r.top);
    }

}