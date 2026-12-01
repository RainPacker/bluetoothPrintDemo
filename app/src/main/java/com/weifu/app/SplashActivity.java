package com.weifu.app;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Bundle;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.ImageView;

import androidx.appcompat.app.AppCompatActivity;

import com.weifu.action.PermissionsResultAction;
import com.weifu.app.ui.custom.HighlightingLogoView;
import com.weifu.app.ui.custom.PaintLogoView;
import com.weifu.utils.PermissionsManager;

import java.util.Objects;


public class SplashActivity extends AppCompatActivity {
 
    private static final String TAG = SplashActivity.class.getSimpleName();
 
    Handler handler =new Handler();
 
    boolean isStartMainActivity = false;
    ObjectAnimator revealAnimator;
 
    @Override
    protected void onCreate(Bundle savedInstanceState) {
//        if ((getIntent().getFlags() & Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT) != 0) {
//            finish();
//            return;
//        }
        WindowManager windowManager = (WindowManager) this.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics displayMetrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getMetrics(displayMetrics);

        int width = displayMetrics.widthPixels;
        int height = displayMetrics.heightPixels;
        TelephonyManager telephonyManager = (TelephonyManager) this.getSystemService(Context.TELEPHONY_SERVICE);
      //  setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        // 智能方向判定：与 MainActivity 保持一致——平板（sw>=600dp 或 XLARGE）目标
        // 横屏，手机目标竖屏。已在目标族时 LOCKED 冻结当前精确旋转（家族常量在部分
        // 平台/大屏模拟器仍按传感器族内二选一，启动→主页跳转瞬间可能 180° 翻转）；
        // 不在族则家族常量拉回。应用打开后方向即固定，全程不可变动
        android.content.res.Configuration appConfig = getResources().getConfiguration();
        boolean isTablet = appConfig.smallestScreenWidthDp >= 600
                || (appConfig.screenLayout & android.content.res.Configuration.SCREENLAYOUT_SIZE_MASK)
                        >= android.content.res.Configuration.SCREENLAYOUT_SIZE_XLARGE;
        boolean curLandscape = appConfig.orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        if (curLandscape == isTablet) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LOCKED);
        } else {
            setRequestedOrientation(isTablet
                    ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        }
//        if (telephonyManager.getPhoneType() == TelephonyManager.PHONE_TYPE_NONE) {
//            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
//        } else {
//            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
//        }


        Log.w(TAG, "onCreate: "+ width+"::"+height);


        super.onCreate(savedInstanceState);
        this.requestWindowFeature(Window.FEATURE_NO_TITLE);
        // 沉浸式透明系统栏（与 MainActivity 同开关同款）：true=两栏透明+广告延伸至
        // 状态栏后（时间/电量浮于广告上，与主屏视觉连续无跳变）；false=恢复传统
        // FLAG_FULLSCREEN（广告屏期间整体隐藏状态栏）
        Window window = getWindow();
        if (MainActivity.IMMERSIVE_BARS) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            window.getDecorView().setSystemUiVisibility(
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } else {
            window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }
        Objects.requireNonNull(getSupportActionBar()).hide();
        setContentView(R.layout.act_spread_layout);
        // 加载动画由 PaintLogoView 自管理（附着即刷、脱离即停）。
        // 单轮模式：2s 停留期恰好刷完一轮全彩（level 停在 10000），
        // 跳转瞬间油漆到位，不会闪回重头
        ((PaintLogoView) findViewById(R.id.imageView2)).setOneShot(true);
   /*     // 获取ImageView
        ImageView loadingLogo = findViewById(R.id.imageView2);

        // 获取图片的实际宽度
        final Drawable drawable = loadingLogo.getDrawable();
        final int targetWidth = drawable.getIntrinsicWidth();*/

// 创建属性动画
  /*      ValueAnimator animator = ValueAnimator.ofInt(0, targetWidth);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                // 获取当前动画的值并设置到ImageView的宽度上
                int currentValue = (int) animation.getAnimatedValue();
                ViewGroup.LayoutParams layoutParams = loadingLogo.getLayoutParams();
                layoutParams.width = currentValue;
                loadingLogo.setLayoutParams(layoutParams);
            }
        });*/

// 设置动画的时长和其他属性
      /*  animator.setDuration(1000);
        animator.setInterpolator(new LinearInterpolator())*/; // 线性插值器，也可以换成其他你喜欢的插值器

// 开始动画
     //   animator.start();


 
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                startMainActivity();
                Log.d(TAG, "run: 当前线程为："+Thread.currentThread().getName());
            }


        },2000);
    }

    /**
     * 跳转主界面
     */
    private void startMainActivity() {
        if (isStartMainActivity == false){
 
            isStartMainActivity = true;
            Intent intent = new Intent(this,MainActivity.class);
            startActivity(intent);
 
            finish();
        }
 
 
    }
 
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // 点击跳动主界面
        Log.i(TAG, "onTouchEvent: Action "+ event.getAction());
        startMainActivity();
        
        return super.onTouchEvent(event);
        
    }
 
    @Override
    protected void onDestroy() {

        // 移除延迟函数
        handler.removeCallbacks(null);
        // 加载动画由 PaintLogoView 自管理（脱离窗口自动取消），无需处理

        super.onDestroy();
    }
}
 
