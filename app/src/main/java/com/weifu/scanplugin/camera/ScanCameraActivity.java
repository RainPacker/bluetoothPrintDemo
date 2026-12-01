package com.weifu.scanplugin.camera;

import android.Manifest;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.Size;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.zxing.Result;
import com.weifu.app.R;
import com.weifu.scanplugin.ScanPluginConfig;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * CameraX 相机扫码页（F-06 / F-07 / F-09 ~ F-15 / F-19 / F-22）
 * <p>
 * 核心改进（相对旧 MyScan）：
 * 1. 方向继承：onCreate 时锁定与宿主页面一致的方向，跳转全程无旋转动画（解决 P-03）；
 * 2. CameraX PreviewView 自动处理预览旋转，横竖屏取景框动态适配；
 * 3. DPM 增强解码管线（多帧 + 自适应二值化 + 反色 + 旋转 + ROI 放大）；
 * 4. 连续扫码 / 补光灯 / 相册识别 / 超时取消 / 提示音。
 * <p>
 * 结果通过静态监听器回传 ScanPlugin（插件内部闭环，不依赖宿主 onActivityResult）。
 */
public class ScanCameraActivity extends AppCompatActivity {

    private static final String TAG = "ScanCameraActivity";

    // ---- Intent extras ----
    public static final String EXTRA_ORIENTATION = "extra_orientation";
    public static final String EXTRA_DPM = "extra_dpm";
    public static final String EXTRA_CONTINUOUS = "extra_continuous";
    public static final String EXTRA_TIMEOUT = "extra_timeout";
    public static final String EXTRA_TORCH = "extra_torch";
    public static final String EXTRA_ALBUM = "extra_album";
    public static final String EXTRA_BEEP = "extra_beep";
    public static final String EXTRA_FRONT = "extra_front";
    public static final String EXTRA_FORMATS = "extra_formats";

    /**
     * 相机扫码结果监听（静态持有，由 ScanPlugin 在启动前设置）
     */
    public interface CameraResultListener {
        void onCameraResult(String text, String format);

        void onCameraCancel();

        void onCameraError(String message);
    }

    private static volatile CameraResultListener pendingListener;

    public static void setPendingListener(CameraResultListener listener) {
        pendingListener = listener;
    }

    /**
     * 当前活跃实例（供 ScanPlugin.stop() 远程关闭）
     */
    private static volatile ScanCameraActivity activeInstance;

    /**
     * 关闭当前活跃的相机扫码页（F-14 取消）
     */
    public static void finishIfActive() {
        ScanCameraActivity instance = activeInstance;
        if (instance != null) {
            instance.runOnUiThread(instance::finishWithCancel);
        }
    }

    private PreviewView previewView;
    private ScanOverlayView overlayView;
    // 多码定格层（微信式多选画面静止）
    private ImageView freezeView;
    private View torchButton;
    private View albumButton;
    private View flipButton;
    private ImageView torchIcon;
    private TextView dpmBadge;
    // 相机 use case 字段化：多码定格需解绑（preview+analysis 同时停帧=传感器
    // 停止输出，真省电），重绑（翻转/选择完成/相册恢复）复用 bindCamera
    private Preview previewUseCase;
    private ImageAnalysis analysisUseCase;
    // 多码定格中（微信交互：画面静止等待用户点击绿点选择）
    private boolean frozenMulti = false;

    // 解码线程（自动变焦回调）与主线程（bindCamera）跨线程访问，volatile 保证可见性
    private volatile Camera camera;
    private ProcessCameraProvider cameraProvider;
    private DpmImageAnalyzer analyzer;
    private DecodeEngine decodeEngine;
    private ExecutorService cameraExecutor;
    private ToneGenerator toneGenerator;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // 相册识别中的进度对话框（期间相机扫码暂停，省电且避免双路识别竞争）
    private android.app.Dialog albumProgressDialog;
    // 相册识别进行中：期间丢弃相机解码回调（双保险），防止暂停前排队的帧误触发
    private boolean albumRecognizing = false;
    // 相册识别兜底超时：DPM 大图全管线（ROI 三档放大 + 多尺度）在中端机上可达
    // 数秒~数十秒，解码线程异常/极端卡顿时进度框也不允许永久滞留
    private static final long ALBUM_DECODE_TIMEOUT_MS = 20_000;
    private final Runnable albumTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!albumRecognizing || finished) {
                return;
            }
            albumRecognizing = false;
            dismissAlbumProgress();
            Toast.makeText(ScanCameraActivity.this, "识别超时，请重试", Toast.LENGTH_SHORT).show();
            resumeAfterAlbum();
        }
    };

    /**
     * 微信式周期自动对焦：连续对焦（CONTINUOUS_PICTURE）在金属刻印等低对比度表面
     * 会"对焦失败后静默放弃"，表现为长时间不清晰、识别极慢。
     * 周期性对画面中心触发 AF/AE 测光强制重新搜寻对焦（微信同款策略）。
     */
    private static final long AUTO_FOCUS_INTERVAL_MS = 1800;

    private final Runnable autoFocusRunnable = new Runnable() {
        @Override
        public void run() {
            if (finished || camera == null || previewView.getWidth() <= 0) {
                return;
            }
            try {
                MeteringPoint center = previewView.getMeteringPointFactory().createPoint(
                        previewView.getWidth() / 2f, previewView.getHeight() / 2f);
                FocusMeteringAction action = new FocusMeteringAction.Builder(center,
                        FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                        .setAutoCancelDuration(1, java.util.concurrent.TimeUnit.SECONDS)
                        .build();
                camera.getCameraControl().startFocusAndMetering(action);
            } catch (Exception ignored) {
            }
            mainHandler.postDelayed(this, AUTO_FOCUS_INTERVAL_MS);
        }
    };

    private void startAutoFocus() {
        mainHandler.removeCallbacks(autoFocusRunnable);
        mainHandler.postDelayed(autoFocusRunnable, AUTO_FOCUS_INTERVAL_MS);
    }

    private void stopAutoFocus() {
        mainHandler.removeCallbacks(autoFocusRunnable);
    }

    private boolean dpmMode;
    private boolean continuous;
    private volatile boolean torchOn;
    // 用户手动操作过补光：自动补光不再干预（用户最后操作优先）
    private volatile boolean torchTouched = false;
    private boolean frontCamera;
    private boolean albumEnabled;
    private boolean beepEnabled;
    private long timeoutMillis;
    private boolean finished = false;
    private long lastResultTime;

    private final Runnable timeoutRunnable = this::finishWithCancel;
    private final ActivityResultLauncher<Intent> albumLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    handleAlbumImage(result.getData().getData());
                }
            });

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // F-19：方向锁定（必须在 super.onCreate 之后调用才能可靠覆盖 Manifest 值）
        // 无条件锁定：EXTRA_ORIENTATION 缺失时按当前实际显示方向兜底，
        // 杜绝 unspecified/fullSensor 状态下扫码页跟随传感器旋转
        applyOrientationLock();
        // 沉浸式全面屏：隐藏状态栏（扫码全屏取景，微信扫码同款视觉）。
        // 虚拟导航键不隐藏——按键区常亮提供返回退出路径（微信扫码页导航键同样可见），
        // 且避免全面屏手势条误触划出；content 不嵌入系统栏（fitsSystemWindows 语义由
        // 布局层各自处理：相机预览本就全屏铺满，控件按钮区已避开底部导航区）
        hideStatusBar();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        activeInstance = this;
        setContentView(R.layout.activity_scan_camera);

        parseConfig();
        bindViews();
        if (checkCameraPermission()) {
            startCamera();
        }
        // F-14：超时自动取消
        if (timeoutMillis > 0) {
            mainHandler.postDelayed(timeoutRunnable, timeoutMillis);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        // 防御性重锁：系统配置变化重建（如权限对话框、相册返回）后确保方向仍被锁定
        applyOrientationLock();
    }

    /**
     * 方向锁定策略（F-19 修订版）：
     * 1. ScanPlugin 传入宿主方向请求（常态 LOCKED——扫码页冻结同一精确旋转，
     *    进出扫码零方向切换）；外部直启带 landscape/portrait 常量时按常量锁死；
     *    onStart 重申（系统配置变化重建后仍生效）。
     * 2. EXTRA 缺失 → SCREEN_ORIENTATION_LOCKED：锁定当前实际显示方向，
     *    之后忽略一切传感器变化。
     *    不可用 SENSOR_LANDSCAPE/SENSOR_PORTRAIT 兜底——它们响应传感器族内翻转，
     *    模拟器虚拟传感器延迟初始化/抖动时，扫码页会在几秒后突然 180° 旋转。
     */
    private void applyOrientationLock() {
        int orientation = getIntent().getIntExtra(EXTRA_ORIENTATION,
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (orientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            // auto 兜底：LOCKED 锁定当前方向（已继承宿主），忽略传感器后续变化
            orientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED;
        }
        setRequestedOrientation(orientation);
    }

    private void parseConfig() {
        Intent intent = getIntent();
        dpmMode = intent.getBooleanExtra(EXTRA_DPM, true);
        continuous = intent.getBooleanExtra(EXTRA_CONTINUOUS, false);
        torchOn = intent.getBooleanExtra(EXTRA_TORCH, false);
        frontCamera = intent.getBooleanExtra(EXTRA_FRONT, false);
        albumEnabled = intent.getBooleanExtra(EXTRA_ALBUM, true);
        beepEnabled = intent.getBooleanExtra(EXTRA_BEEP, true);
        timeoutMillis = intent.getIntExtra(EXTRA_TIMEOUT, 30) * 1000L;
        pendingConfig = new ScanPluginConfig();
        // EXTRA_FORMATS 为 JSON 数组字符串（如 ["DATA_MATRIX","QR_CODE"]）
        String formats = intent.getStringExtra(EXTRA_FORMATS);
        if (formats != null && !formats.isEmpty()) {
            try {
                com.google.gson.JsonArray arr = com.google.gson.JsonParser.parseString(formats).getAsJsonArray();
                java.util.Set<String> set = new java.util.HashSet<>();
                for (com.google.gson.JsonElement el : arr) {
                    set.add(el.getAsString());
                }
                pendingConfig.setFormats(set);
            } catch (Exception e) {
                Log.w(TAG, "invalid formats extra: " + formats, e);
            }
        }
    }

    private ScanPluginConfig pendingConfig;

    private void bindViews() {
        previewView = findViewById(R.id.preview_view);
        overlayView = findViewById(R.id.overlay_view);
        freezeView = findViewById(R.id.freeze_view);
        torchButton = findViewById(R.id.btn_torch);
        albumButton = findViewById(R.id.btn_album);
        flipButton = findViewById(R.id.btn_flip);
        torchIcon = findViewById(R.id.iv_torch);
        dpmBadge = findViewById(R.id.tv_dpm);
        ImageView backButton = findViewById(R.id.btn_back);
        initScaleDetector();

        if (dpmMode) {
            dpmBadge.setVisibility(View.VISIBLE);
        }
        if (!albumEnabled) {
            albumButton.setVisibility(View.GONE);
        }
        updateTorchIcon();
        torchButton.setOnClickListener(v -> toggleTorch());
        albumButton.setOnClickListener(v -> pickFromAlbum());
        // 多码绿点点击选择（微信交互）：decodeEngine 点击时已就绪（延迟读取，
        // 注册时只绑定 overlay 引用）
        overlayView.setOnMarkerClickListener(this::onMarkerClicked);
        // 前后摄切换（微信风格翻转相机）
        flipButton.setOnClickListener(v -> {
            frontCamera = !frontCamera;
            if (cameraProvider != null) {
                bindCamera();
            }
        });
        backButton.setOnClickListener(v -> finishWithCancel());

        // 横屏时隐藏提示文字：横屏高度小，屏幕居中的取景框会延伸到低处，
        // 底部提示文字区与取景框下沿重叠（遮挡扫描画面），竖屏保留
        TextView hintView = findViewById(R.id.tv_hint);
        if (getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            hintView.setVisibility(View.GONE);
        }

        // 点击对焦 + 双指缩放变焦（F-30 + 缩放扫码）
        previewView.setOnTouchListener((v, event) -> {
            scaleDetector.onTouchEvent(event);
            if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                tapToFocus(event.getX(), event.getY());
            }
            return true;
        });
    }

    /**
     * 双指缩放变焦：拉近远处的码（缩放扫码）。
     * 必须在 bindViews()（attach 之后）初始化——字段初始化器中 this 未完成 attach，
     * ScaleGestureDetector 构造内部调 getResources() 会 NPE 导致 Activity 无法实例化闪退。
     */
    private android.view.ScaleGestureDetector scaleDetector;

    private void initScaleDetector() {
        scaleDetector = new android.view.ScaleGestureDetector(this, new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(android.view.ScaleGestureDetector detector) {
                if (camera == null) {
                    return false;
                }
                androidx.lifecycle.LiveData<androidx.camera.core.ZoomState> live =
                        camera.getCameraInfo().getZoomState();
                androidx.camera.core.ZoomState state = live.getValue();
                if (state == null) {
                    return false;
                }
                float newRatio = state.getZoomRatio() * detector.getScaleFactor();
                newRatio = Math.max(state.getMinZoomRatio(),
                        Math.min(state.getMaxZoomRatio(), newRatio));
                camera.getCameraControl().setZoomRatio(newRatio);
                // 用户接管变焦：通知引擎重置未识别计时，捏合后至少观察
                // 1.2s 再考虑自动升档（手动值优先，不与自动变焦打架）
                if (decodeEngine != null) {
                    decodeEngine.notifyUserZoom();
                }
                return true;
            }
        });
    }

    private boolean checkCameraPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        requestPermissions(new String[]{Manifest.permission.CAMERA}, 200);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 200) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera();
            } else {
                finishWithError("未授予相机权限");
            }
        }
    }

    @androidx.camera.camera2.interop.ExperimentalCamera2Interop
    private void startCamera() {
        // executor / analyzer 只创建一次（切换摄像头重复调用时复用，避免线程泄漏）
        if (cameraExecutor == null) {
            cameraExecutor = Executors.newSingleThreadExecutor();
            final ScanPluginConfig config = pendingConfig != null ? pendingConfig : new ScanPluginConfig();
            decodeEngine = new DecodeEngine(dpmMode, config.getFormats());
            // 自动变焦（微信式）：
            // - DPM：解码器检测到小点距（码远/小）→ 光学放大推高点距进甜蜜区；
            // - QR：持续未识别 → 渐进升档放大试扫远处小码（handleQrAutoZoom）。
            // CameraControl 线程安全，回调直接在解码线程调用。
            // 与双指缩放共用 camera 状态，手动缩放覆盖自动值（用户最后操作优先）
            decodeEngine.setZoomListener(target -> {
                Camera cam = camera;
                if (cam == null) {
                    return;
                }
                // 目标与当前倍率一致（含手动缩放先到位）时跳过，避免无谓的
                // 对焦重建（回退 1.0 建议若用户已手动调回也在此拦截）
                androidx.camera.core.ZoomState st =
                        cam.getCameraInfo().getZoomState().getValue();
                if (st != null && Math.abs(st.getZoomRatio() - target) < 0.05f) {
                    return;
                }
                cam.getCameraControl().setZoomRatio(target);
                ScanFileLog.log("zoom applied " + target);
            });
            // 暗底自动补光（DPM 黑环氧压痕等负片场景）：解码器检测到持续 ≥1.2s
            // 暗底时开灯 + 撤掉金属高光负曝光补偿（bind 时 torch off 会设
            // -3EV，黑底弱反光点被其压暗）。用户手动操作过补光后不再干预。
            // 回调在解码线程：UI 更新经 mainHandler.post
            decodeEngine.setLightListener(on -> {
                if (!on || torchOn || torchTouched) {
                    return;
                }
                Camera cam = camera;
                // 无闪光单元（前摄典型）：开灯无效，直接拦下避免假状态
                if (cam == null || !cam.getCameraInfo().hasFlashUnit()) {
                    return;
                }
                torchOn = true;
                cam.getCameraControl().enableTorch(true);
                try {
                    androidx.camera.core.ExposureState es =
                            cam.getCameraInfo().getExposureState();
                    if (es.isExposureCompensationSupported()) {
                        cam.getCameraControl().setExposureCompensationIndex(0);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "reset exposure compensation failed", e);
                }
                mainHandler.post(this::updateTorchIcon);
                ScanFileLog.log("auto torch applied");
            });
            // 多码绿点选择（微信交互）：稳定多码出现 → 定格画面 + 停相机流等待
            // 用户点击绿点；回调在解码线程，UI 更新统一 post 主线程
            decodeEngine.setMultiCodeListener(new DecodeEngine.MultiCodeListener() {
                @Override
                public void onMultiCodeReady(java.util.List<DecodeEngine.CodeHit> hits, float frameAR) {
                    mainHandler.post(() -> {
                        showMultiMarkers(hits, frameAR, true);
                        freezeScan();
                    });
                }

                @Override
                public void onMultiCodeUpdate(java.util.List<DecodeEngine.CodeHit> hits, float frameAR) {
                    mainHandler.post(() -> {
                        if (!frozenMulti) {
                            showMultiMarkers(hits, frameAR, false);
                        }
                    });
                }

                @Override
                public void onMultiCodeGone() {
                    mainHandler.post(() -> {
                        if (!frozenMulti && overlayView != null) {
                            overlayView.clearCodeMarkers();
                        }
                    });
                }
            });
            // DPM 模式提高帧处理率：刻印码识别依赖多帧概率累积，200ms 节流（5fps）不足；
            // 文本级跨帧确认需 2 次命中，节流间隔直接决定确认延迟下限
            int intervalMs = dpmMode ? Math.min(80, config.getFrameIntervalMs()) : config.getFrameIntervalMs();
            analyzer = new DpmImageAnalyzer(decodeEngine, intervalMs,
                    result -> mainHandler.post(() -> onDecodeResult(result)));
        }

        ProcessCameraProvider.getInstance(this).addListener(() -> {
            try {
                cameraProvider = ProcessCameraProvider.getInstance(this).get();
                bindCamera();
            } catch (Exception e) {
                Log.e(TAG, "camera init failed", e);
                finishWithError("相机初始化失败: " + e.getMessage());
            }
        }, ContextCompat.getMainExecutor(this));
    }

    /**
     * 绑定相机（首次启动与翻转相机共用）：按 frontCamera 选择前后摄
     */
    @androidx.camera.camera2.interop.ExperimentalCamera2Interop
    private void bindCamera() {
        // 定格残留清理（翻转/相册恢复/选择后重绑共用路径）：
        // 重绑即恢复 live 扫描，定格层与多码等待状态一并清除
        frozenMulti = false;
        if (freezeView != null) {
            freezeView.setVisibility(View.GONE);
            freezeView.setImageDrawable(null);
        }
        if (decodeEngine != null) {
            decodeEngine.clearMultiMode();
        }
        if (overlayView != null) {
            overlayView.clearCodeMarkers();
            overlayView.setScanLineEnabled(true);
        }
        try {
            // 连续自动对焦（F-06 识别率关键）：Preview+ImageAnalysis 组合下 CameraX 默认
            // 不启用连续对焦，近距离条码模糊导致识别率低。
            // 通过 Camera2Interop 对预览与分析流均开启 CONTINUOUS_PICTURE（扫码枪标准做法）
            Preview.Builder previewBuilder = new Preview.Builder();
            new androidx.camera.camera2.interop.Camera2Interop.Extender<>(previewBuilder)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE,
                            android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            Preview preview = previewBuilder.build();
            preview.setSurfaceProvider(previewView.getSurfaceProvider());

            // 分析流分辨率：
            // - DPM 模式 4:3 1600x1200：传感器视场完整（16:9 会裁切上下视野）、
            //   单位像素进光更多，小点距刻印码模块像素更大；
            // - 普通 QR 用 16:9 1080p：视野更宽（微信同款），/2 降采样后检测足够
            ImageAnalysis.Builder analysisBuilder = new ImageAnalysis.Builder()
                    .setResolutionSelector(new androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                            .setResolutionStrategy(new androidx.camera.core.resolutionselector.ResolutionStrategy(
                                    dpmMode ? new Size(1600, 1200) : new Size(1920, 1080),
                                    androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                            .build())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST);
            new androidx.camera.camera2.interop.Camera2Interop.Extender<>(analysisBuilder)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE,
                            android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            ImageAnalysis imageAnalysis = analysisBuilder.build();
            imageAnalysis.setAnalyzer(cameraExecutor, analyzer);
            previewUseCase = preview;
            analysisUseCase = imageAnalysis;

            CameraSelector selector = frontCamera
                    ? CameraSelector.DEFAULT_FRONT_CAMERA
                    : CameraSelector.DEFAULT_BACK_CAMERA;

            cameraProvider.unbindAll();
            camera = cameraProvider.bindToLifecycle(this, selector, preview, imageAnalysis);
            // 无闪光单元的相机（前摄典型）：enableTorch 无效但状态位仍会置真，
            // 出现"图标显示灯开、实际无灯"的假状态（后摄开灯后翻转 / H5 传
            // front+torch / 前摄 DPM 暗底自动补光三条路径均会触发）。
            // 有灯才恢复/保持 torchOn；无灯强制归零并隐藏灯按钮
            boolean hasFlash = camera.getCameraInfo().hasFlashUnit();
            if (!hasFlash) {
                torchOn = false;
            }
            camera.getCameraControl().enableTorch(torchOn);
            torchButton.setVisibility(hasFlash ? View.VISIBLE : View.GONE);
            updateTorchIcon();
            // QR 智能变焦记忆（微信同款）：上次成功识别时的倍率直接生效——
            // 上次扫远处小码放大的倍率，这次打开即到位，无需再等逐级升档。
            // 下次若扫大码（1.0x 即成功）记忆自然回落。DPM 保持 1.0（点距估算自决策）
            if (!dpmMode && decodeEngine != null) {
                float memory = getPreferences(MODE_PRIVATE)
                        .getFloat("qr_zoom_memory", 1.0f);
                androidx.camera.core.ZoomState zs =
                        camera.getCameraInfo().getZoomState().getValue();
                if (memory > 1.05f && zs != null) {
                    memory = Math.min(memory, Math.min(zs.getMaxZoomRatio(), 4.0f));
                    camera.getCameraControl().setZoomRatio(memory);
                    decodeEngine.initQrZoom(memory);
                    ScanFileLog.log("qr zoom memory " + memory);
                }
            }
            // DPM 刻印码金属高光抑制：AE 在金属高光场景易过曝，
            // 凹坑"黑环+白心"结构被冲成白斑后图像信息不可恢复（fillHoles 也救不回）。
            // 轻微负曝光补偿压高光（约 -0.5EV），无补光灯时才启用（开灯时曝光已足够低）。
            // 部分平板 HAL 不支持曝光补偿（isExposureCompensationSupported=false），跳过即可
            if (dpmMode && !torchOn) {
                try {
                    androidx.camera.core.ExposureState es = camera.getCameraInfo().getExposureState();
                    if (es.isExposureCompensationSupported()) {
                        int idx = es.getExposureCompensationRange().clamp(-3);
                        camera.getCameraControl().setExposureCompensationIndex(idx);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "set exposure compensation failed", e);
                }
            }
            startAutoFocus();
            // 取景框 ROI：只识别框内区域。取景框就绪（onSizeChanged）或摄像头
            // 重新绑定时推送给分析器；布局可能已完成，立即补推一次
            overlayView.setFrameReadyListener(rect -> {
                if (analyzer != null) {
                    analyzer.setRoiViewRect(rect.left, rect.top, rect.right, rect.bottom,
                            overlayView.getWidth(), overlayView.getHeight());
                }
            });
            RectF readyFrame = overlayView.getFrameRect();
            if (!readyFrame.isEmpty() && analyzer != null) {
                analyzer.setRoiViewRect(readyFrame.left, readyFrame.top,
                        readyFrame.right, readyFrame.bottom,
                        overlayView.getWidth(), overlayView.getHeight());
            }
        } catch (Exception e) {
            Log.e(TAG, "bindCamera failed", e);
            // 翻转到不支持的摄像头时回退后摄，首次绑定失败才报错退出
            if (frontCamera) {
                frontCamera = false;
                bindCamera();
            } else {
                finishWithError("相机初始化失败: " + e.getMessage());
            }
        }
    }

    private void tapToFocus(float x, float y) {
        if (camera == null) {
            return;
        }
        try {
            MeteringPoint meteringPoint = previewView.getMeteringPointFactory()
                    .createPoint(x, y);
            // autoCancel：2s 后释放测光区域，周期对焦恢复正常工作
            FocusMeteringAction action = new FocusMeteringAction.Builder(
                    meteringPoint, FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(2, java.util.concurrent.TimeUnit.SECONDS)
                    .build();
            camera.getCameraControl().startFocusAndMetering(action);
            // 点击对焦后重置周期计时，避免立即与点击测光冲突
            startAutoFocus();
        } catch (Exception e) {
            Log.w(TAG, "focus failed", e);
        }
    }

    private void toggleTorch() {
        torchOn = !torchOn;
        torchTouched = true; // 手动操作后，暗底自动补光不再干预
        if (camera != null) {
            camera.getCameraControl().enableTorch(torchOn);
        }
        updateTorchIcon();
    }

    /**
     * 闪光灯状态切换（开=亮黄闪电+放射光线图标，标签同步高亮；
     * 关=白色闪电）。文案恒为"闪光灯"不变：此前开/关切换文案
     * （"闪光灯"↔"关闭闪光灯"）导致标签宽度 3↔5 字跳变，视觉抖动
     */
    private void updateTorchIcon() {
        if (torchIcon != null) {
            torchIcon.setImageResource(torchOn
                    ? R.drawable.ic_scan_torch_on
                    : R.drawable.ic_scan_torch);
        }
        TextView torchLabel = findViewById(R.id.tv_torch_label);
        if (torchLabel != null) {
            torchLabel.setTextColor(torchOn ? 0xFFFFD60A : 0xCCFFFFFF);
        }
    }

    private void pickFromAlbum() {
        Intent intent = new Intent(Intent.ACTION_PICK);
        intent.setType("image/*");
        albumLauncher.launch(intent);
    }

    private void handleAlbumImage(Uri uri) {
        if (uri == null) {
            return;
        }
        try {
            // 两段式采样解码：先读尺寸算 inSampleSize 再载入，
            // 避免 Media.getBitmap 整图载入内存（大图可达上百 MB，PDA 堆有限易 OOM）
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            java.io.InputStream bis = getContentResolver().openInputStream(uri);
            if (bis != null) {
                android.graphics.BitmapFactory.decodeStream(bis, null, bounds);
                bis.close();
            }
            int maxSide = 1600;
            int inSample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (inSample * 2) >= maxSide) {
                inSample *= 2;
            }
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            opts.inSampleSize = inSample;
            Bitmap bitmap = null;
            java.io.InputStream lis = getContentResolver().openInputStream(uri);
            if (lis != null) {
                bitmap = android.graphics.BitmapFactory.decodeStream(lis, null, opts);
                lis.close();
            }
            if (bitmap == null) {
                Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show();
                return;
            }
            // EXIF 方向矫正（相机竖拍照片常见 90° 旋转，解码器不读取 EXIF）
            bitmap = applyExifRotation(uri, bitmap);
            // 兜底尺寸限制（inSampleSize 粒度为 2 的幂，可能仍未到目标）
            float scale = Math.min(1f, (float) maxSide / Math.max(bitmap.getWidth(), bitmap.getHeight()));
            if (scale < 1f) {
                bitmap = Bitmap.createScaledBitmap(bitmap,
                        (int) (bitmap.getWidth() * scale), (int) (bitmap.getHeight() * scale), false);
            }
            final Bitmap finalBitmap = bitmap;
            if (analyzer != null) {
                // 彻底关闭相机：解绑全部用例（传感器断电，比 setActive(false) 仅丢帧更省电），
                // 同时避免相机识别与相册识别在解码线程上竞争
                albumRecognizing = true;
                analyzer.setActive(false);
                if (cameraProvider != null) {
                    try {
                        cameraProvider.unbindAll();
                    } catch (Exception e) {
                        Log.e(TAG, "unbindAll failed", e);
                    }
                }
                // 暂停超时计时，避免识别中被超时关页；识别失败后重新计时
                mainHandler.removeCallbacks(timeoutRunnable);
                showAlbumProgress();
                // 兜底超时与正常回调互斥收尾（谁先到谁处理，晚到方直接丢弃）
                mainHandler.removeCallbacks(albumTimeoutRunnable);
                mainHandler.postDelayed(albumTimeoutRunnable, ALBUM_DECODE_TIMEOUT_MS);
                analyzer.decodeBitmap(finalBitmap, result ->
                        mainHandler.post(() -> {
                            mainHandler.removeCallbacks(albumTimeoutRunnable);
                            if (!albumRecognizing) {
                                return; // 已超时收尾，晚到的解码结果丢弃
                            }
                            dismissAlbumProgress();
                            albumRecognizing = false;
                            if (result == null) {
                                Toast.makeText(this, "未识别到条码", Toast.LENGTH_SHORT).show();
                                resumeAfterAlbum();
                            } else if (!finished) {
                                deliverResult(result);
                            }
                        }));
            }
        } catch (Exception e) {
            Log.e(TAG, "album decode failed", e);
            Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 相册识别进度对话框（居中圆角卡片：转圈 + 提示文字，模态直到完成/失败）
     */
    private void showAlbumProgress() {
        dismissAlbumProgress();
        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.setContentView(R.layout.dialog_album_progress);
        // 窗口透明：只显示卡片本身，四周无系统对话框白底；背景默认变暗聚焦
        dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        dialog.setCancelable(false);
        dialog.show();
        albumProgressDialog = dialog;
    }

    private void dismissAlbumProgress() {
        if (albumProgressDialog != null && albumProgressDialog.isShowing()) {
            albumProgressDialog.dismiss();
        }
        albumProgressDialog = null;
    }

    /**
     * 相册识别失败后恢复：重新绑定摄像头（补光灯/自动对焦随 bindCamera 重挂）、
     * 重启扫码分析并重新挂载超时计时
     */
    private void resumeAfterAlbum() {
        if (!finished) {
            if (cameraProvider != null) {
                try {
                    bindCamera();
                } catch (Exception e) {
                    Log.e(TAG, "rebind camera failed", e);
                }
            }
            if (analyzer != null) {
                analyzer.setActive(true);
            }
        }
        if (timeoutMillis > 0) {
            mainHandler.removeCallbacks(timeoutRunnable);
            mainHandler.postDelayed(timeoutRunnable, timeoutMillis);
        }
    }

    /**
     * 按 EXIF 方向旋转相册图片（竖拍照片 Orientation=90/180/270）
     */
    private Bitmap applyExifRotation(Uri uri, Bitmap bitmap) {
        try {
            java.io.InputStream eis = getContentResolver().openInputStream(uri);
            if (eis == null) {
                return bitmap;
            }
            android.media.ExifInterface exif = new android.media.ExifInterface(eis);
            int orientation = exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL);
            eis.close();
            int degrees = 0;
            if (orientation == android.media.ExifInterface.ORIENTATION_ROTATE_90) {
                degrees = 90;
            } else if (orientation == android.media.ExifInterface.ORIENTATION_ROTATE_180) {
                degrees = 180;
            } else if (orientation == android.media.ExifInterface.ORIENTATION_ROTATE_270) {
                degrees = 270;
            }
            if (degrees != 0) {
                android.graphics.Matrix m = new android.graphics.Matrix();
                m.postRotate(degrees);
                return Bitmap.createBitmap(bitmap, 0, 0,
                        bitmap.getWidth(), bitmap.getHeight(), m, true);
            }
        } catch (Exception ignored) {
        }
        return bitmap;
    }

    /**
     * 解码结果处理（F-09 连续模式 / F-15 提示音）
     * <p>
     * 帧间一致性验证（F-34，工业读码器标准做法）：
     * 低质量 DM 帧（反光/网格错位/部分模块误判）可能被 ECC 纠错出各不相同的错误内容，
     * 而真值在多帧中重复出现——同文本跨帧 ≥2 次才确认输出，单帧误读被自然稀释，
     * 解决"同一码每次扫描结果不一样"的问题。代价是确认延迟约 1~2 帧（100~200ms）。
     */
    /**
     * 多码绿点显示/位置刷新（微信交互）：
     * 码中心归一化帧坐标 → 视口像素坐标（PreviewView FILL_CENTER 的逆映射，
     * 与 DpmImageAnalyzer.resolveRoi 正映射对偶）。
     * 首次出现（announce）Toast 提示 + 震动；被裁剪区域外的码用哨兵占位保序
     * （绿点列表与 hits 的 index 严格对齐，点击选择才不会错位）。
     */
    /**
     * 多码定格（微信式）：预览最后一帧截图铺满定格层，随后解绑 preview +
     * analysis 两个 use case —— 相机停止向 surface 送帧、分析流停止出帧，
     * 传感器不再为扫码流工作（真正省电，而非只丢帧）。
     * 解码/绿点/补光检测全部停摆：定格即"等用户选择"的终态
     * （微信语义：多码不自动出码、不自动退出，back 键退出）。
     * SurfaceView 模式 getBitmap 返回 null 时降级为只停流不定格（预览黑屏
     * 风险换画面静止，此处选保画面：TextureView 设备全功能）。
     */
    private void freezeScan() {
        if (frozenMulti || finished || cameraProvider == null) {
            return;
        }
        frozenMulti = true;
        // 扫描线同步消失（画面已定格，动画扫描线语义不成立）
        if (overlayView != null) {
            overlayView.setScanLineEnabled(false);
        }
        try {
            android.graphics.Bitmap snapshot = previewView.getBitmap();
            if (snapshot != null && freezeView != null) {
                freezeView.setImageBitmap(snapshot);
                freezeView.setVisibility(View.VISIBLE);
            }
        } catch (Throwable t) {
            Log.w(TAG, "freeze snapshot failed", t);
        }
        try {
            cameraProvider.unbind(previewUseCase, analysisUseCase);
            previewUseCase = null;
            analysisUseCase = null;
            ScanFileLog.log("multiCode frozen (camera streams unbound)");
        } catch (Throwable t) {
            Log.w(TAG, "unbind on freeze failed", t);
        }
        // 停周期对焦（相机已解绑，对焦请求只会报错）
        stopAutoFocus();
    }

    /**
     * 解除定格（连续模式选择后恢复扫描 / 翻转 / 相册恢复）：
     * 清定格层与多码状态后重绑相机流。
     * 必须在主线程调用（bindCamera 主线程）
     */
    private void unfreezeScan() {
        if (!frozenMulti) {
            return;
        }
        frozenMulti = false;
        if (freezeView != null) {
            freezeView.setVisibility(View.GONE);
            freezeView.setImageDrawable(null);
        }
        if (decodeEngine != null) {
            decodeEngine.clearMultiMode();
        }
        if (overlayView != null) {
            overlayView.clearCodeMarkers();
            // 恢复扫描线动画（定格结束）
            overlayView.setScanLineEnabled(true);
        }
        if (cameraProvider != null && !finished) {
            bindCamera();
        }
    }

    /** 沉浸式：隐藏状态栏（导航键保留，见 onCreate 注释） */
    private void hideStatusBar() {
        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 部分机型（定制 ROM）交互后会把状态栏拉回来，重申沉浸式
        if (hasFocus) {
            hideStatusBar();
        }
    }

    private void showMultiMarkers(java.util.List<DecodeEngine.CodeHit> hits, float frameAR,
                                  boolean announce) {
        if (finished || overlayView == null || hits == null || hits.size() < 2) {
            return;
        }
        int vw = overlayView.getWidth(), vh = overlayView.getHeight();
        if (vw <= 0 || vh <= 0 || frameAR <= 0) {
            return;
        }
        float viewAR = vw / (float) vh;
        float visW = Math.min(1f, viewAR / frameAR);
        float visH = Math.min(1f, frameAR / viewAR);
        java.util.List<float[]> pts = new java.util.ArrayList<>(hits.size());
        for (DecodeEngine.CodeHit h : hits) {
            // 帧归一化 → 视口归一化：FILL_CENTER 等比缩放 + 居中裁剪的逆变换
            float vx = (h.nx - 0.5f) / visW + 0.5f;
            float vy = (h.ny - 0.5f) / visH + 0.5f;
            if (vx < 0 || vx > 1 || vy < 0 || vy > 1) {
                // FILL_CENTER 裁剪区域外：屏幕不可见，哨兵占位（保 index 对齐）
                pts.add(new float[]{-999f, -999f});
            } else {
                pts.add(new float[]{vx * vw, vy * vh});
            }
        }
        overlayView.setCodeMarkers(pts);
        if (announce) {
            Toast.makeText(this, "发现 " + hits.size() + " 个码，点击绿点选择",
                    Toast.LENGTH_SHORT).show();
            vibrate();
        }
    }

    /**
     * 用户点击绿点选择第 index 个码（微信交互）：
     * 用户主动选择 = 最高确认等级，直接构造结果走输出通路
     */
    private void onMarkerClicked(int index) {
        java.util.List<DecodeEngine.CodeHit> hits =
                decodeEngine != null ? decodeEngine.getMultiHits() : null;
        if (hits == null || index < 0 || index >= hits.size()) {
            return;
        }
        DecodeEngine.CodeHit hit = hits.get(index);
        if (hit == null || hit.text == null || hit.text.isEmpty()) {
            return;
        }
        overlayView.clearCodeMarkers();
        decodeEngine.clearMultiMode();
        com.google.zxing.Result r = new com.google.zxing.Result(
                hit.text, null, new com.google.zxing.ResultPoint[0],
                hit.format == null ? com.google.zxing.BarcodeFormat.QR_CODE : hit.format,
                System.currentTimeMillis());
        onDecodeResult(r);
    }

    private void onDecodeResult(Result result) {
        if (finished || result == null) {
            return;
        }
        // 相册识别期间丢弃相机帧结果：防暂停前已入队解码任务的时序竞争
        if (albumRecognizing) {
            Log.d(TAG, "camera result dropped during album recognition");
            return;
        }
        String text = result.getText();
        if (text == null || text.isEmpty()) {
            return;
        }
        // 引擎已按格式分级确认（DecodeEngine）：
        // - QR/PDF417/一维码：ECC 强、误读率极低，单帧直出；
        // - DATA_MATRIX：尺度锁定跨帧确认（同文本须在同一降采样尺度下命中 2 次，
        //   不同尺度上的系统性误读互不累积，杜绝"重复扫描结果不一样"）。
        // 相册单次识别走 deliverResult，不经此路径
        deliverResult(result);
    }

    /**
     * 结果输出（连续模式防抖 + 成功反馈 + 回调 + 页面关闭/连续暂停）：
     * 相机识别（引擎确认通过后）与相册识别（单次直接调用）共用
     */
    private void deliverResult(Result result) {
        String text = result.getText();
        if (text == null || text.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (continuous && now - lastResultTime < 800) {
            return;
        }
        lastResultTime = now;
        Log.i(TAG, "decode success: " + (result.getBarcodeFormat() == null ? "?" : result.getBarcodeFormat().name())
                + " text=" + text);
        // QR 智能变焦记忆：记录本次成功识别时的实际倍率（含用户捏合值），
        // 下次扫码直接生效——扫大码时倍率自然回落到 1.0
        if (!dpmMode && camera != null) {
            androidx.camera.core.ZoomState zs =
                    camera.getCameraInfo().getZoomState().getValue();
            if (zs != null) {
                getPreferences(MODE_PRIVATE).edit()
                        .putFloat("qr_zoom_memory", zs.getZoomRatio()).apply();
            }
        }
        // 成功反馈：震动 + 提示音（结果展示在测试页/H5 回调，不用 Toast 打扰）
        vibrate();
        if (beepEnabled) {
            playBeep();
        }
        CameraResultListener listener = pendingListener;
        if (listener != null) {
            listener.onCameraResult(text,
                    result.getBarcodeFormat() == null ? null : result.getBarcodeFormat().name());
        }
        if (!continuous) {
            finishWithSuccess();
        } else if (frozenMulti) {
            // 多码定格状态下选择出码（连续模式）：解除定格重绑相机流，
            // 定格层清除 + 多码状态复位由 unfreezeScan 内部完成
            mainHandler.postDelayed(this::unfreezeScan, 1200);
        } else {
            // 连续模式：短暂暂停分析后继续
            if (analyzer != null) {
                analyzer.setActive(false);
                mainHandler.postDelayed(() -> {
                    if (analyzer != null && !finished) {
                        analyzer.setActive(true);
                    }
                }, 1200);
            }
        }
    }

    private void playBeep() {
        try {
            if (toneGenerator == null) {
                // STREAM_MUSIC：通知流（STREAM_NOTIFICATION）音量小且常被用户关闭，
                // 音乐流音量饱满可靠，扫码提示音业界均用此流
                toneGenerator = new ToneGenerator(AudioManager.STREAM_MUSIC, 100);
            }
            toneGenerator.startTone(ToneGenerator.TONE_PROP_BEEP, 150);
        } catch (Exception ignored) {
        }
    }

    /**
     * 成功震动反馈（~120ms），与提示音互补
     */
    private void vibrate() {
        try {
            android.os.Vibrator vibrator = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                vibrator.vibrate(android.os.VibrationEffect.createOneShot(120,
                        android.os.VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(120);
            }
        } catch (Exception ignored) {
        }
    }

    private void finishWithSuccess() {
        finished = true;
        mainHandler.removeCallbacks(timeoutRunnable);
        finish();
    }

    private void finishWithCancel() {
        finished = true;
        mainHandler.removeCallbacks(timeoutRunnable);
        CameraResultListener listener = pendingListener;
        if (listener != null) {
            listener.onCameraCancel();
        }
        finish();
    }

    private void finishWithError(String message) {
        finished = true;
        mainHandler.removeCallbacks(timeoutRunnable);
        CameraResultListener listener = pendingListener;
        if (listener != null) {
            listener.onCameraError(message);
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        finished = true;
        stopAutoFocus();
        dismissAlbumProgress();
        mainHandler.removeCallbacks(timeoutRunnable);
        mainHandler.removeCallbacks(albumTimeoutRunnable);
        if (activeInstance == this) {
            activeInstance = null;
        }
        if (analyzer != null) {
            analyzer.release();
        }
        if (cameraExecutor != null) {
            cameraExecutor.shutdown();
        }
        if (toneGenerator != null) {
            toneGenerator.release();
        }
        pendingListener = null;
        super.onDestroy();
    }
}
