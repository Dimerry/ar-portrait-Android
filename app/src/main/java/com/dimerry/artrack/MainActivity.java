package com.dimerry.artrack;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraControl;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.exifinterface.media.ExifInterface;

import com.google.common.util.concurrent.ListenableFuture;

import org.opencv.android.OpenCVLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

public class MainActivity extends ComponentActivity {

    private static final String TAG = "ARTrackDemo";
    private static final String PREFS = "artrack";
    private static final String KEY_CUR_FILE = "cur_target_file";
    /**
     * 掉帧后位姿保持时长。原来 800ms：手一快或捂一下镜头，叠加视频会在原地"锁"将近一秒，
     * 看起来就是卡住。改成 260ms——只够跨过一两帧的抖动，真跟丢了立刻收掉。
     */
    private static final long HOLD_MS = 260;
    private static final long ZOOM_BADGE_MS = 1400;

    // ---- 视图 ----
    private GlPreviewView previewView;
    private OverlayView overlayView;
    private LinearLayout metricRow;
    private View viewfinder;
    private TextView statusText;
    private TextView metricText;
    private TextView zoomBadge;
    private IconView flashBtn;
    private IconView settingsBtn;
    private IconView flipBtn;
    private IconView galleryBtn;
    private ShutterButton shutter;
    private LinearLayout zoomRow;
    private LinearLayout toolRow;
    private View focusRing;
    private FrameLayout viewFrame;
    /** 取景盒：尺寸按拍摄比例，预览按 FILL 填满它 —— 盒子里看到的就等于成片会裁下的范围 */
    private FrameLayout previewBox;
    /** 布局容器：横屏时把顶栏/控制台改为浮在取景框上，竖屏恢复上下占位 */
    private FrameLayout rootFrame;
    private FrameLayout headBarUi;
    private LinearLayout consoleUi;
    private FrameLayout mainRowUi;
    /** 手机实际是否横着拿（由重力方向传感器判定，和 UI 方向无关） */
    private boolean deviceLandscape = false;
    private int deviceRotationDeg = 0;
    private int pendingRotDeg = -1;
    private long pendingRotSince;
    private android.view.OrientationEventListener orientationListener;
    private int insetTop = 0;
    private int insetBottom = 0;
    private final List<TextView> zoomChips = new ArrayList<>();

    // ---- 专业模式 ----
    /** 专业模式：显示焦距弧条 + WB/ISO/快门/EV 四项手动参数 */
    private boolean proMode;
    private TextView proBtn;
    private FocusArcView focusArc;
    private LinearLayout proColumn;
    /** 展开后的无级滑杆（在参数列下方，横向） */
    private LinearLayout proBar;
    /** 白平衡的第二根条（红绿微调），只有 WB 展开时才出现 */
    private LinearLayout proBar2;
    /** 竖排参数里正在展开的那一项：wb / iso / shutter / ev，null = 收起 */
    private String proExpanded;
    private final ProCamera proCamera = new ProCamera();
    private Integer proIso;
    private Long proShutterNs;
    private Integer proWbKelvin;
    /** 白平衡红绿微调：正 = 品红，负 = 绿 */
    private int proTint;
    private float proEv;
    private static final int PRO_BLUE = Color.parseColor("#2F6BFF");

    // ---- 状态 ----
    private TargetStore store;
    private int currentIdx = -1;
    private boolean paused = false;
    /** 是否处于前台：切后台或打开设置页时置 false，期间不允许起播，防止只剩声音 */
    private volatile boolean foreground = true;
    private volatile boolean destroyed = false;
    private boolean torchOn = false;
    private boolean frontCam = false;
    /** 闪光灯档位：0 自动 / 1 打开 / 2 关闭 / 3 常亮 */
    private int flashMode = 0;
    private static final String[] FLASH_LABELS = {"自动", "打开", "关闭", "常亮"};
    /** 闪光灯选中态黄色（未选中为白色） */
    private static final int FLASH_YELLOW = Color.parseColor("#FFD60A");
    /** 扫描模式手电筒开启后的蓝色 */
    private static final int SCAN_TORCH_BLUE = Color.parseColor("#4C8DFF");
    /** 目标框对焦重申间隔：太密会打断正在进行的对焦扫描，太疏会飘回背景 */
    private static final long FOCUS_RENUDGE_MS = 1200;
    private boolean metricsOpen = false;
    private boolean tracking = false;
    private float zoomRatio = 1f;
    private float minZoom = 1f;
    private float maxZoom = 5f;
    /** 35mm 等效焦距（mm），zoomRatio==1.0 时；<=0 表示未知 */
    private float baseFocalMm = 0f;

    private ExecutorService analysisExecutor;
    /** 单线程串行处理连拍收尾：解码/EXIF/压缩/入库不并发，避免多张 12MP 同时解码 OOM。 */
    private final ExecutorService shotFinishExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shot-finish");
        t.setDaemon(true);
        return t;
    });
    private ProcessCameraProvider cameraProvider;
    private TrackerAnalyzer analyzer;
    private FeatureMatcher matcher;
    /** 目标库正在预热：状态栏显示进度，同时阻止重复发起（否则会 clearTargets 重来） */
    private volatile boolean matcherLoading = false;
    private volatile int matcherLoadDone = 0;
    private volatile int matcherLoadTotal = 0;
    /** 重建代次：只有最新一代的线程允许改状态/收尾 */
    private int matcherGen = 0;
    /** 已装进 matcher 的目标库版本；数量相同但内容变了也要重建 */
    private long matcherStoreVersion = -1;
    private CameraControl cameraControl;
    private Camera camera;
    private ImageCapture imageCapture;
    /** 保留预览/分析用例引用：横竖屏切换时要同步 targetRotation，画面和识别框才不会歪 */
    private Preview previewUseCase;
    private ImageAnalysis analysisUseCase;
    private ScaleGestureDetector scaleDetector;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final QuadSmoother smoother = new QuadSmoother();
    /** 拍摄比例：照片 / 视频 / 动态照片统一按它裁 */
    private CaptureRatio captureRatio = CaptureRatio.R3_4;
    private FilterStore filterStore;
    private FilterStore.Item currentFilter;
    private HorizontalScrollView filterScroll;
    private LinearLayout filterRow;
    private final List<ImageView> filterThumbs = new ArrayList<>();
    private final List<TextView> filterLabels = new ArrayList<>();
    private ActivityResultLauncher<Intent> xmpPickLauncher;
    private LinearLayout collapsedBar;
    private TextView filterBtn, ratioBtn, zoomBtn;
    private String expandedSection;
    private int consolePx;
    private int quadTrace;
    /** 目标框区域对焦的节流时间戳 */
    private long lastTargetFocusMs;
    /**
     * 扫描模式：全屏相机 + 只绑 预览/分析 两路输出。
     * 拍照模式不扫描、不绑分析流，管线更浅、快门延迟更低；两者互斥。
     */
    private boolean scanMode = false;
    private static final String K_FILTER = "capture_filter";
    private LinearLayout ratioRow;
    private final List<TextView> ratioChips = new ArrayList<>();
    private static final String K_RATIO = "capture_ratio";
    private static final String K_PREDICT = "gyro_predict";
    /** 追踪内核（跟踪/扫描分相、空闲降频、多目标匹配） */
    private TrackerEngine engine;
    /** 陀螺仪姿态预测：把位姿补到上屏时刻 */
    private GyroPredictor gyro;
    private double[] kUnrot;
    private float[] predBase;
    private long predTsNs;
    private float predS = 1f, predDx, predDy;
    private int predRawW, predRawH, predRot;
    private boolean renderLoop = false;
    private float[] lastPredQuad;
    /** 陀螺仪预测开关（设置里切换，默认关） */
    private volatile boolean gyroPredict = false;
    /**
     * 预览末帧相对"当前时刻"的滞后估计。预测必须补到"用户眼前那一帧"，
     * 补到 now 会多推一帧，就是之前"视频比手快"的超调来源。
     */
    /** 预测补量，单位毫秒；设置里可选 0/20/40/60 */
    private int predSpanMs = 40;
    /**
     * 追踪框显示方式：0=已关闭，1=已开启，2=仅追踪框（不叠视频，调试用）。
     * 与设置页共用同一套取值（{@link SettingsActivity#K_BORDER_MODE}）。
     */
    private int borderMode = SettingsActivity.BORDER_OFF;
    private static final String K_PRED_SPAN = "predict_span_ms";
    private static final String K_BORDER_VIDEO = "border_with_video";
    /** 陀螺预测方向自检：预测位移与实际观测位移同向/反向的累计次数 */
    private int dirSame;
    private int dirOpposite;
    /** 按主导轴分开统计：p=俯仰为主，y=偏航为主。分开才能分别判断两轴的符号 */
    private int dirSameP, dirTotalP, dirSameY, dirTotalY;
    /** 诊断：上一次预测把框中心推了多少（view px），以及本帧实际观测到的位移 */
    private float predCx, predCy, obsDx, obsDy;
    /** 本次预测相对其基准的位移（自检用，锚定后不受新基准影响） */
    private float dirPredX, dirPredY;
    /** 预测那一瞬间的角速度（rad/s），和 pd 同步记录 */
    private final float[] predGyro = new float[3];
    /** 上一帧观测到的框中心（自检用） */
    private float lastObsCx, lastObsCy;
    private boolean hasObsCenter;
    /** 预测位移死区（px）：低于它说明基本静止，保持基准不抖 */
    private static final float PRED_DEAD_PX = 1.6f;
    /** 预测位移的一阶低通：每帧重算的陀螺噪声不该逐帧全量放出 */
    private static final float PRED_SMOOTH = 0.55f;
    private final float[] predDelta = new float[8];
    private float[] predBaseRef;
    private final Choreographer.FrameCallback renderCallback = this::onRenderFrame;
    /** 分析线程待交付的最新一帧结果 */
    private volatile FeatureMatcher.ScanResult pendingFrame;
    private final java.util.concurrent.atomic.AtomicBoolean applyScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private volatile boolean opencvReady = false;
    private float fps = 0f;
    private long lastOkTs = 0;
    /** 上一次强制松开对焦区域的时间（扫描模式丢目标后要主动叫相机重新对焦） */
    private long lastFocusKickMs = 0;
    private long lastFrameTs = 0;
    private long lastHudTs = 0;
    /** 连续未命中帧数：超阈值即释放锁定，回到全库扫描 */
    private int missFrames = 0;
    private static final int LOST_FRAMES = 20;

    // ---- 云端素材库 / 视频叠加 ----
    private Backend backend;
    /**
     * 远端视频解析线程：Backend.videoNameOf 在缓存未命中时会翻页拉全库（50 页 × 100 条、
     * 每页超时 12s），放主线程必然 ANR。这里单线程串行解析，只把结果回投主线程。
     */
    private final java.util.concurrent.ExecutorService videoLookup =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "video-lookup");
                t.setDaemon(true);
                return t;
            });
    /** 解析结果代际：目标切换/停止播放后旧结果直接丢弃 */
    private final java.util.concurrent.atomic.AtomicInteger videoLookupSeq =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 正在解析的目标下标；-1 表示空转。避免每帧重复排队 */
    private int videoLookupIdx = -1;
    private final VideoOverlay videoOverlay = new VideoOverlay();
    /** 视频叠加层：解码器直接出帧到 SurfaceTexture，GPU 透视贴图（不再抽帧） */
    private VideoGlView videoGlView;
    /** 拍摄队列：拍完只存相册与本地，上传由设置界面手动触发 */
    private CaptureQueue captureQueue;
    /** 拍摄：是否同时录一段短视频并合成为动态照片（默认开，可在设置里改） */
    private boolean captureMotion = false;
    /** 拍摄中标志，防重复触发 */
    private boolean capturing = false;
    /** 录制短视频用（拍摄时同时留下视频，随 HEIC 一起上传） */
    private Recorder recorder;
    private VideoCapture<Recorder> videoCapture;
    private volatile boolean videoReady = false;
    /** 叠加视频下载进度：-1 表示未在下载，0~100 为百分比 */
    private volatile int videoProgress = -1;
    /** 叠加视频异常提示（解码失败等），空串表示正常 */
    private volatile String videoMsg = "";
    /** 已确认「没有叠加视频」的目标下标，避免每帧重复探测 */
    private int videoNoneIdx = -1;
    /** 拍摄录像状态 */
    private volatile File recordFile = null;
    private volatile long recordStartTs = 0;
    /** 兜底路径（预录没起来时按下才开始录）的短片时长 */
    private static final long RECORD_MS = 2600;

    // ---- 动态照片预录：按下快门之前就先录着，成片往前截 PREROLL_MS ----
    /** 快门之前的回看时长 */
    private static final long PREROLL_MS = 1500;
    /** 快门之后的拍摄时长 */
    private static final long POSTROLL_MS = 1500;
    /** 单段预录最长时长：到点自动收尾再起一段，避免临时文件无限长 */
    private static final long RING_MAX_MS = 40_000;
    /** 预录是否在跑（录制句柄复用 activeRecording） */
    private volatile boolean ringMode = false;
    /** 预录开始时刻（墙钟）：算「快门在这段视频里的偏移」用 */
    private volatile long ringStartWall = 0;
    /** 本次动态照片要裁掉的头部长度（快门之前那部分） */
    private volatile long clipTrimStartMs = 0;
    /** 静态帧在裁剪后短片里的位置 */
    private volatile long clipStillMs = 0;
    /** 本次动态照片是否来自预录段 */
    private volatile boolean clipFromRing = false;
    /** 预录让位给长按录像时，Finalize 后要接着执行的动作 */
    private volatile Runnable ringYield;

    // ---- 长按快门录像（与上面的动态照片短片是两条独立流程） ----
    /** 录像最长 20 秒 */
    private static final long VIDEO_MAX_MS = 20_000;
    /** 计时/进度刷新间隔 */
    private static final long VIDEO_TICK_MS = 100;
    /** 是否正在（含已请求停止、等待 CameraX Finalize）录像 */
    private volatile boolean videoRecording = false;
    /** 已调用 stop、正在等 Finalize；此时不允许再起一次录像或拍照 */
    private boolean videoStopping = false;
    /** CameraX 录像句柄 */
    private Recording videoRecordingHandle;
    /** 本次录像文件；Finalize 前可能被清空 */
    private File videoRecordFile;
    /** 开录时正在用的滤镜，收尾转码时烘焙进视频（转码在后台线程读，故用 volatile） */
    private volatile LutFilter videoLut;
    private long videoRecordStartTs = 0;
    /** 按下快门那一刻的比例/方向，后台收尾不能读之后被改动的全局状态 */
    private CaptureRatio shotRatio = CaptureRatio.R3_4;
    private boolean shotLandscape = false;
    private CaptureRatio videoRatio = CaptureRatio.R3_4;
    private boolean videoLandscape = false;
    /** 松手/到达上限时的实际录制时长 */
    private long videoRecordedMs = 0;
    /** 是否因 20 秒上限自动停止 */
    private boolean videoAutoStopped = false;
    /** Finalize 只处理一次，防止超时兜底重复保存 */
    private boolean videoSaveHandled = false;

    /** 播放失败后的重试冷却时间戳，避免每帧反复重建解码器 */
    private volatile boolean videoStreaming = false;
    private long videoRetryAt = 0;
    /** 当前已启动/正在播放的源标识（视频路径或 URL），避免每帧重复重建解码器 */
    private String videoKey = "";
    /** 当前叠加视频对应的目标下标，-1 表示无 */
    private int videoIdx = -1;
    /** 最近一次快门的拍摄时间戳：后处理完成时只允许它自己收尾，别去动更新的一张 */
    private volatile long lastShotTs;
    private Bitmap placeholderTex;
    /** 快门黑闪层：GLSurfaceView 是 SurfaceView，setAlpha 无效，只能盖一层黑 */
    private View shotFlash;
    /** 快门反馈时长：取景框黑 + 快门变暗同时开始/结束 */
    private static final long SHOT_FLASH_MS = 100;
    /** 叠加视频的亮度系数（跟实景亮度走，平滑过渡） */
    private float sceneGain = 1f;
    /** 左下角相册键：系统照片选择器优先，退回本机相册两步选择（照片 + 可选视频） */
    private ActivityResultLauncher<PickVisualMediaRequest> multiUploadLauncher;
    private ActivityResultLauncher<Intent> photoPickLauncher;
    private ActivityResultLauncher<Intent> videoPickLauncher;
    private Uri pendingPhotoUri;
    private ActivityResultLauncher<String[]> permissionLauncher;
    /** 录像需要环境音：单独申请麦克风权限 */
    private ActivityResultLauncher<String> audioPermissionLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        store = TargetStore.get(this);
        backend = new Backend(this);
        captureQueue = new CaptureQueue(this);
        SharedPreferences saved = getSharedPreferences(PREFS, MODE_PRIVATE);
        captureMotion = saved.getBoolean(SettingsActivity.K_HEIF, false);

        // 优先系统照片选择器（原生相册，照片/视频/动态照片都有系统标识）；
        // 系统不支持时退回 ACTION_PICK 打开本机相册，分两步选「照片 + 可选视频」，
        // 不再用打开文件管理器的 OpenMultipleDocuments。
        multiUploadLauncher = registerForActivityResult(
                new ActivityResultContracts.PickMultipleVisualMedia(20),
                uris -> {
                    if (uris != null && !uris.isEmpty()) startCloudUpload(uris);
                });
        xmpPickLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), result -> {
                    if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                    Uri uri = result.getData().getData();
                    if (uri == null) return;
                    try {
                        getContentResolver().takePersistableUriPermission(uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignore) {
                    }
                    toast("正在导入预设…");
                    new Thread(() -> {
                        FilterStore.Item item = filterStore == null ? null : filterStore.importXmp(uri);
                        main.post(() -> {
                            if (item == null) {
                                toastLong("这个预设没解析出可用的参数（可能只含蒙版/清晰度等不支持项）");
                                return;
                            }
                            currentFilter = item;
                            saveFilterChoice();
                            buildFilterChips();
                            refreshFilterThumbs();
                            toast("已导入「" + item.name + "」");
                        });
                    }, "xmp-import").start();
                });
        photoPickLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), result -> {
                    if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                    Uri photo = result.getData().getData();
                    if (photo == null) return;
                    pendingPhotoUri = photo;
                    toast("已选择照片，接着可选一段视频；不需要就返回");
                    launchVideoPick();
                });
        videoPickLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), result -> {
                    Uri photo = pendingPhotoUri;
                    pendingPhotoUri = null;
                    if (photo == null) return;
                    Uri video = result.getResultCode() == RESULT_OK && result.getData() != null
                            ? result.getData().getData() : null;
                    List<Uri> uris = new ArrayList<>();
                    uris.add(photo);
                    if (video != null) uris.add(video);
                    startCloudUpload(uris);
                });
        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(), res -> {
                    // 摄像头可能早就授权过（这次只申请了麦克风），不能只看 res 里有没有 CAMERA
                    boolean cameraOk = ContextCompat.checkSelfPermission(this,
                            Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
                    if (cameraOk) {
                        startCamera();
                    } else {
                        toast("需要相机权限才能识别");
                    }
                });
        audioPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (granted) {
                        toast("麦克风已授权，长按快门可录制环境音");
                    } else {
                        toast("未获得麦克风权限，无法录像");
                    }
                });

        buildUi();
        refreshGuide();

        new Thread(() -> {
            boolean initOk;
            try {
                initOk = OpenCVLoader.initLocal();
                if (!initOk) initOk = OpenCVLoader.initDebug();
            } catch (Throwable t) {
                Log.e(TAG, "OpenCV init failed", t);
                initOk = false;
            }
            final boolean ok = initOk;
            opencvReady = ok;
            main.post(() -> {
                if (!ok) {
                    statusText.setText("OpenCV 初始化失败");
                    toast("OpenCV 初始化失败，无法运行");
                    return;
                }
                Diag.setSink((tag, msg) -> Log.d(tag, msg));
                TrackParams tp = new TrackParams();
                // 扫描是用户主动端着的动作，不做"长时间没命中就降频"：那会把分析流压到 10fps，
                // 目标一进画面要等半秒才开始认。省电交给退出扫描模式。
                tp.idleAfterMs = 0;
                matcher = new FeatureMatcher(tp);
                engine = new TrackerEngine(matcher.params(), matcher);
                gyro = new GyroPredictor();
                // 初始化是异步的：onResume 可能已经跑过，此时 gyro 还是 null，
                // 之后就再没人 start()。创建时若仍在前台就立刻启动。
                if (foreground) gyro.start(this);
                restoreLibrary();
                ensurePermissionThenCamera();
            });
        }, "opencv-init").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        if (orientationListener != null) orientationListener.enable();
        // 设置页「同步云端目标库」/别处入库后索引会过期。reload 里要等 fsync 落盘，
        // 不能在主线程做（最多 3s）；放后台线程，完成后再重建 matcher。
        if (store != null) {
            new Thread(() -> {
                store.reload();
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    refreshAfterStoreReload();
                });
            }, "target-reload").start();
        } else {
            refreshAfterStoreReload();
        }
        if (gyro != null) gyro.start(this);
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        captureRatio = CaptureRatio.fromName(sp.getString(K_RATIO, null), CaptureRatio.R3_4);
        // 双击开关的状态跨启动保留，省得每次重进都要重新拨
        predSpanMs = sp.getInt(K_PRED_SPAN, 40);
        borderMode = readBorderMode(sp);
        applyBorderOnly();          // 从设置页切到「仅追踪框」：立刻停掉正在播的视频
        boolean predPref = sp.getBoolean(K_PREDICT, true);   // 默认开：扫视时框跟手
        if (predPref != gyroPredict) {
            gyroPredict = predPref;
            if (gyroPredict) startRenderLoop();
        }
        if (filterStore == null) {
            try {
                filterStore = new FilterStore(this);
            } catch (Throwable t) {
                Log.w(TAG, "filter store init failed", t);
                filterStore = null;
            }
        }
        currentFilter = filterStore.byId(sp.getString(K_FILTER, FilterStore.ID_NONE));
        if (proBtn != null) applyProModeUi();
        captureMotion = sp.getBoolean(SettingsActivity.K_HEIF, false);
        // 设置里关掉动态照片：正在跑的预录要立刻停，别白白录着占资源
        if (!captureMotion) stopRingDiscard();
        else main.postDelayed(this::startRingRecord, 600);
        // 设置按钮保持白色，不随登录态变蓝（用户要求）；matcher 刷新由 reload 回调统一做。
        refreshGuide();
        if (ratioRow != null) buildRatioChips();
        buildFilterChips();
        updatePreviewBox();
        applyFilterMode();
    }

    /** store.reload() 完成后的主线程收尾：按新库大小重建 matcher / 刷新空态。 */
    private void refreshAfterStoreReload() {
        if (store == null) return;
        Trace.log("Main", "onResume targets=" + store.size());
        // 预热期间 count 必然小于库大小，不能再起一轮（新线程会 clearTargets 把进度清零）。
        // 只比数量不够：删一张再传一张（数量不变）时索引已变，matcher 会命中错目标。
        long version = store.version();
        boolean countChanged = matcher != null && matcher.targetCount() != store.size();
        boolean contentChanged = matcher != null && store.size() > 0
                && matcherStoreVersion != version;
        if (matcher != null && !matcherLoading && (countChanged || contentChanged)) {
            rebuildMatcher();
        } else {
            if (matcher != null && !matcherLoading) matcherStoreVersion = version;
            refreshLibraryState();
        }
        refreshGuide();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 正在长按录像时退到后台：立刻收尾，已录部分照常保存
        if (videoRecording) stopVideoRecording(false);
        // 退到后台就没必要继续预录（相机也随之解绑）
        stopRingDiscard();
        // 切后台 / 打开设置页：Surface 随窗口不可见，但 MediaPlayer 音轨仍在跑，
        // 必须在这里显式停掉，否则只有声音没有画面
        foreground = false;
        if (orientationListener != null) orientationListener.disable();
        if (gyro != null) gyro.stop();
        stopRenderLoop();
        Trace.log("Main", "onPause stop video");
        if (videoOverlay != null && (videoIdx != -1 || videoOverlay.isPlaying())) {
            stopVideo();
        }
        // 回到前台重新走一次识别，避免沿用旧位姿直接续播
        if (analyzer != null) analyzer.setPreferred(-1);
        currentIdx = -1;
        missFrames = 0;
        setStoredCurrent("");
        if (smoother != null) smoother.reset();
    }

    // ======================= UI =======================

    private void buildUi() {
        rootFrame = new FrameLayout(this);
        FrameLayout root = rootFrame;
        root.setBackgroundColor(Color.parseColor("#0A0B0D"));
        setContentView(root);

        // ===================== 顶栏：状态 + 工具 =====================
        // 取景框先加进根布局铺满，顶栏/控制台最后叠在它上面；
        // 竖屏时用 viewFrame 的 padding 给它们留出位置，横屏则真正浮在画面上。
        headBarUi = new FrameLayout(this);
        final FrameLayout headBar = headBarUi;

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dpH(16), 0, dpH(10), 0);
        headBar.addView(head, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 左边：闪光灯（点击横向展开档位）
        flashBtn = new IconView(this, IconView.FLASH);
        flashBtn.setSize(dpH(34));
        flashBtn.setSolid(false);
        flashBtn.setActiveColor(FLASH_YELLOW);
        flashBtn.setOnClickListener(v -> {
            if (scanMode) {
                // 扫描模式没有拍照流，闪光灯只有"关 / 常亮"两态，直接切
                setScanTorch(!torchOn);
                return;
            }
            showFlashPanel();
        });
        head.addView(flashBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 中间：扫描模式按钮（拍照模式不扫描，点它进全屏扫描；长按看性能指标）
        LinearLayout midSlot = new LinearLayout(this);
        midSlot.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        midLp.leftMargin = dpH(10);
        midLp.rightMargin = dpH(10);
        head.addView(midSlot, midLp);

        statusText = new TextView(this);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        statusText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        statusText.setSingleLine(true);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(dpH(14), dpH(6), dpH(14), dpH(6));
        statusText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        statusText.setBackground(chipBackground());
        midSlot.addView(statusText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        statusText.setOnClickListener(v -> {
            // 扫描模式下轻点状态条 = 打开/收起指标面板（命中、内点、本帧扫了几个、候选目标）
            if (scanMode) toggleMetrics();
            else enterScanMode();
        });
        statusText.setOnLongClickListener(v -> {
            if (scanMode) {
                exitScanMode();
            } else {
                toggleMetrics();
            }
            return true;
        });
        refreshScanChip();

        // 扫描模式下用系统返回手势/返回键退出（全屏相机没有别的出口）
        getOnBackPressedDispatcher().addCallback(this,
                new androidx.activity.OnBackPressedCallback(true) {
                    @Override
                    public void handleOnBackPressed() {
                        if (scanMode) {
                            exitScanMode();
                        } else {
                            setEnabled(false);
                            getOnBackPressedDispatcher().onBackPressed();
                            setEnabled(true);
                        }
                    }
                });

        // 右边：设置
        toolRow = new LinearLayout(this);
        toolRow.setOrientation(LinearLayout.HORIZONTAL);
        toolRow.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(toolRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        settingsBtn = new IconView(this, IconView.GEAR);
        settingsBtn.setSize(dpH(34));
        settingsBtn.setSolid(false);
        settingsBtn.setActiveColor(Color.WHITE);   // 固定白色图标
        settingsBtn.setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        toolRow.addView(settingsBtn, toolLp(0));

        // ===================== 取景框（4:3 成片 · 满屏无黑边） =====================
        // 成片走 4:3（相机 UseCase 已固定 4:3），预览框则铺满顶栏与控制台之间的全部空间，
        // 预览画面按 FILL 等比放大裁切填空，上下左右都不会再出现黑边。
        viewFrame = new FrameLayout(this);
        viewFrame.setBackgroundColor(Color.parseColor("#000000"));
        root.addView(viewFrame, match());

        // 取景框已占满顶栏与控制台之间的全部空间，PreviewView 用 FILL_CENTER 铺满无黑边
        previewBox = new FrameLayout(this);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setShape(GradientDrawable.RECTANGLE);
        boxBg.setCornerRadius(dpH(18));
        boxBg.setColor(Color.BLACK);
        previewBox.setBackground(boxBg);
        previewBox.setClipToOutline(true);
        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        boxLp.gravity = Gravity.CENTER;
        viewFrame.addView(previewBox, boxLp);
        viewFrame.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updatePreviewBox());

        previewView = new GlPreviewView(this);
        previewBox.addView(previewView, match());

        scaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        if (cameraControl == null) return false;
                        zoomRatio = Math.max(minZoom, Math.min(maxZoom, zoomRatio * d.getScaleFactor()));
                        try {
                            cameraControl.setZoomRatio(zoomRatio);
                        } catch (Throwable ignore) {
                        }
                        refreshChips();
                        showZoomBadge();
                        return true;
                    }
                });

        previewView.setOnTouchListener((v, e) -> {
            scaleDetector.onTouchEvent(e);
            if (e.getPointerCount() > 1) return true;   // 双指交给缩放
            if (e.getAction() == MotionEvent.ACTION_UP && expandedSection != null) {
                setExpanded(null);
            }
            if (e.getAction() == MotionEvent.ACTION_UP && cameraControl != null) {
                if (proMode) {
                    if (focusArc != null) focusArc.resetToAuto();
                    proCamera.setFocus(null);
                }
                try {
                    cameraControl.startFocusAndMetering(new FocusMeteringAction.Builder(
                            previewView.getMeteringPointFactory().createPoint(e.getX(), e.getY()),
                            FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                            .setAutoCancelDuration(3, TimeUnit.SECONDS)
                            .build());
                    showFocusRing(e.getX(), e.getY());
                } catch (Throwable ignore) {
                }
            }
            return true;
        });

        // 视频叠加层：解码器出帧到 SurfaceTexture，GPU 按四边形透视贴图（替代旧的抽帧方案）
        videoGlView = new VideoGlView(this);


        previewBox.addView(videoGlView, match());
        videoGlView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                videoGlView.setViewSize(Math.max(1, r - l), Math.max(1, b - t)));
        videoOverlay.attach(videoGlView);

        overlayView = new OverlayView(this);
        placeholderTex = buildPlaceholderTexture();
        overlayView.setTexture(placeholderTex);
        previewBox.addView(overlayView, match());

        shotFlash = new View(this);
        shotFlash.setBackgroundColor(Color.BLACK);
        shotFlash.setVisibility(View.GONE);
        previewBox.addView(shotFlash, match());

        // 对焦框
        focusRing = new View(this);
        GradientDrawable fr = new GradientDrawable();
        fr.setShape(GradientDrawable.RECTANGLE);
        fr.setCornerRadius(dpH(5));
        fr.setStroke(dpH(1.5f), UiKit.ACCENT);
        fr.setColor(Color.parseColor("#1FFFFFFF"));
        focusRing.setBackground(fr);
        focusRing.setVisibility(View.GONE);
        FrameLayout.LayoutParams frLp = new FrameLayout.LayoutParams(dpH(64), dpH(64));
        previewBox.addView(focusRing, frLp);

        viewfinder = new ViewfinderCorners(this);
        previewBox.addView(viewfinder, match());

        // 缩放倍率徽标
        zoomBadge = new TextView(this);
        zoomBadge.setText("1.0×");
        zoomBadge.setTextColor(Color.WHITE);
        zoomBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        zoomBadge.setTypeface(Typeface.MONOSPACE);
        zoomBadge.setPadding(dpH(9), dpH(4), dpH(9), dpH(4));
        zoomBadge.setBackground(UiKit.glass(this, 12f));
        zoomBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams zLp = wrap();
        zLp.gravity = Gravity.END | Gravity.BOTTOM;
        zLp.rightMargin = dpH(12);
        zLp.bottomMargin = dpH(12);
        previewBox.addView(zoomBadge, zLp);

        // 专业模式：取景框右侧竖排参数，贴着画面右边自上而下，字体统一顺时针转 90°
        proColumn = new LinearLayout(this);
        proColumn.setOrientation(LinearLayout.VERTICAL);
        proColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        proColumn.setVisibility(View.GONE);
        FrameLayout.LayoutParams pcolLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pcolLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        pcolLp.rightMargin = dpH(10);
        previewBox.addView(proColumn, pcolLp);
        previewBox.setClipChildren(false);

        // 滑杆沿着「横持视角的下方」摆：屏幕上是参数列左侧的一条竖条
        proBar = new LinearLayout(this);
        proBar.setOrientation(LinearLayout.VERTICAL);
        proBar.setGravity(Gravity.CENTER_HORIZONTAL);
        proBar.setVisibility(View.GONE);
        FrameLayout.LayoutParams pbarLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbarLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        pbarLp.rightMargin = dpH(48);
        previewBox.addView(proBar, pbarLp);

        proBar2 = new LinearLayout(this);
        proBar2.setOrientation(LinearLayout.VERTICAL);
        proBar2.setGravity(Gravity.CENTER_HORIZONTAL);
        proBar2.setVisibility(View.GONE);
        FrameLayout.LayoutParams pbar2Lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbar2Lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        pbar2Lp.rightMargin = dpH(88);
        previewBox.addView(proBar2, pbar2Lp);

        // 调试面板（浮在取景框顶部）
        metricRow = new LinearLayout(this);
        metricRow.setOrientation(LinearLayout.VERTICAL);
        metricRow.setPadding(dpH(12), dpH(8), dpH(12), dpH(8));
        metricRow.setBackground(UiKit.glass(this, 10f));
        metricRow.setVisibility(View.GONE);
        metricText = new TextView(this);
        metricText.setText("—");
        metricText.setTextColor(Color.parseColor("#B3FFFFFF"));
        metricText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        metricText.setTypeface(Typeface.MONOSPACE);
        metricText.setLineSpacing(dpH(3), 1f);
        metricRow.addView(metricText);
        // 顶栏本身只有 56dp 高，塞进去会被裁掉（候选目标那几行就是这么"消失"的）。
        // 改成直接浮在取景框上方的独立卡片，行数想加多少加多少。
        FrameLayout.LayoutParams metricLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metricLp.gravity = Gravity.TOP;
        metricLp.leftMargin = dpH(10);
        metricLp.rightMargin = dpH(10);
        metricLp.topMargin = dpH(58);
        root.addView(metricRow, metricLp);

        // ===================== 控制台 =====================
        consoleUi = new LinearLayout(this);
        final LinearLayout console = consoleUi;
        console.setOrientation(LinearLayout.VERTICAL);
        console.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setShape(GradientDrawable.RECTANGLE);
        cbg.setColor(Color.parseColor("#0E1014"));
        cbg.setCornerRadii(new float[]{dpH(24), dpH(24), dpH(24), dpH(24), 0, 0, 0, 0});
        console.setBackground(cbg);

        // 变焦
        zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams zrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dpH(32));
        zrLp.topMargin = dpH(12);
        // 滤镜
        filterScroll = new HorizontalScrollView(this);
        filterScroll.setHorizontalScrollBarEnabled(false);
        filterScroll.setClipToPadding(false);
        filterScroll.setPadding(dpH(8), 0, dpH(8), 0);
        filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
        filterScroll.addView(filterRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 宽度仍占满（横向滚动需要边界），但控制台展开时整体透明，不会再有一条黑底横贯
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dpH(66));
        fsLp.topMargin = dpH(8);
        console.addView(filterScroll, fsLp);

        // 拍摄比例
        ratioRow = new LinearLayout(this);
        ratioRow.setOrientation(LinearLayout.HORIZONTAL);
        ratioRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rrLp.topMargin = dpH(6);
        console.addView(ratioRow, rrLp);
        buildRatioChips();

        console.addView(zoomRow, zrLp);
        buildZoomChips();

        // 折叠条：常驻，点谁展开谁（拍照界面本来就该让画面占最大面积）
        collapsedBar = new LinearLayout(this);
        collapsedBar.setOrientation(LinearLayout.HORIZONTAL);
        collapsedBar.setGravity(Gravity.CENTER);
        filterBtn = makeConsoleChip("滤镜 · 原图", v -> toggleExpand("filter"));
        ratioBtn = makeConsoleChip("3:4", v -> toggleExpand("ratio"));
        zoomBtn = makeConsoleChip("1×", v -> toggleExpand("zoom"));
        LinearLayout.LayoutParams clp1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dpH(32));
        clp1.leftMargin = dpH(10);
        clp1.rightMargin = dpH(10);
        collapsedBar.addView(filterBtn, clp1);
        collapsedBar.addView(ratioBtn, new LinearLayout.LayoutParams(clp1));
        collapsedBar.addView(zoomBtn, new LinearLayout.LayoutParams(clp1));
        // 专业模式开关：紧挨在放大倍率右边，折叠态也常驻可见
        proBtn = new TextView(this);
        proBtn.setText("专业");
        proBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        proBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        proBtn.setGravity(Gravity.CENTER);
        proBtn.setSingleLine(true);
        proBtn.setPadding(dpH(12), 0, dpH(12), 0);
        proBtn.setOnClickListener(v -> setProMode(!proMode));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dpH(32));
        plp.leftMargin = dpH(4);
        plp.rightMargin = dpH(10);
        collapsedBar.addView(proBtn, plp);
        styleProButton();
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cblp.topMargin = dpH(12);
        console.addView(collapsedBar, cblp);
        setExpanded(null);

        // 控制台高度变化时重算取景框留白，折叠后不留一块黑
        console.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int hh = b - t;
            // 只按折叠态的高度留白：展开时控制台向上盖住取景框底部，
            // 而不是把取景框整体压小
            if (hh > 0 && expandedSection == null && hh != consolePx) {
                consolePx = hh;
                applyInsetsToCurrentLayout();
            }
        });

        // 焦距环要占掉快门上方一圈，这里留出空档，免得压住上面那排按钮
        View ringGap = new View(this);
        console.addView(ringGap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dpH(36)));

        // 主操作行
        mainRowUi = new FrameLayout(this);
        final FrameLayout mainRow = mainRowUi;
        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dpH(92));
        mrLp.topMargin = dpH(14);
        console.addView(mainRow, mrLp);

        galleryBtn = new IconView(this, IconView.GALLERY);
        galleryBtn.setSize(dpH(44));
        galleryBtn.setOnClickListener(v -> openCloudUpload());
        // 长按相册进入目标库管理
        galleryBtn.setOnLongClickListener(v -> {
            showLibrary();
            return true;
        });
        FrameLayout.LayoutParams galLp = new FrameLayout.LayoutParams(dpH(44), dpH(44));
        galLp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        galLp.leftMargin = dpH(30);
        mainRow.addView(galleryBtn, galLp);

        shutter = new ShutterButton(this);
        shutter.setOnClickListener(v -> takePhotoAsTarget());
        shutter.setOnRecordListener(new ShutterButton.OnRecordListener() {
            @Override
            public boolean onRecordStart() {
                return startVideoRecording();
            }

            @Override
            public void onRecordStop() {
                stopVideoRecording(false);
            }

            @Override
            public void onRecordCancel() {
                stopVideoRecording(false);
            }
        });
        FrameLayout.LayoutParams shLp = new FrameLayout.LayoutParams(dpH(88), dpH(88));
        shLp.gravity = Gravity.CENTER;
        mainRow.addView(shutter, shLp);


        flipBtn = new IconView(this, IconView.FLIP_CAM);
        flipBtn.setSize(dpH(44));
        flipBtn.setOnClickListener(v -> switchCamera());
        FrameLayout.LayoutParams flLp = new FrameLayout.LayoutParams(dpH(44), dpH(44));
        flLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        flLp.rightMargin = dpH(30);
        mainRow.addView(flipBtn, flLp);

        // 顶栏/控制台叠在取景框上：竖屏由 viewFrame padding 留位，横屏直接浮层
        FrameLayout.LayoutParams hbLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dpH(56));
        hbLp.gravity = Gravity.TOP;
        root.addView(headBarUi, hbLp);

        FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.gravity = Gravity.BOTTOM;
        root.addView(consoleUi, cLp);

        // 焦距环叠在根布局上，按快门的实际圆心定位：不参与排版，切模式时别的东西不会挪
        focusArc = new FocusArcView(this);
        focusArc.setVisibility(View.GONE);
        focusArc.setListener((p, auto) -> {
            if (!proMode) return;
            if (auto) {
                proCamera.setFocus(null);
            } else if (proCamera.manualFocusSupported()) {
                proCamera.setFocus(proCamera.maxFocusDiopters * (1f - p));
            }
        });
        FrameLayout.LayoutParams faLp = new FrameLayout.LayoutParams(dpRing(), dpRing());
        faLp.gravity = Gravity.TOP | Gravity.START;
        root.addView(focusArc, faLp);
        consoleUi.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                positionFocusArc());

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            insetTop = bars.top;
            insetBottom = bars.bottom;
            applyInsetsToCurrentLayout();
            return insets;
        });
        applyOrientationLayout();
        setupOrientationListener();
        updateModeChrome();
    }

    /**
     * 手机实际朝向（和锁死的 UI 无关）：重力方向 0/90/180/270
     * → 决定成片是横还是竖，以及取景盒横向还是纵向布局。
     */
    private void setupOrientationListener() {
        if (orientationListener != null) return;
        orientationListener = new android.view.OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int deg) {
                if (deg == ORIENTATION_UNKNOWN) return;
                int snapped = ((deg + 45) / 90 * 90) % 360;
                if (snapped == deviceRotationDeg) {
                    pendingRotDeg = -1;
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (snapped != pendingRotDeg) {
                    pendingRotDeg = snapped;
                    pendingRotSince = now;
                    return;
                }
                // 斜着拿手机时角度会在 45° 附近来回跳，必须稳定一段时间再认，
                // 否则照片会一会儿横一会儿竖
                if (now - pendingRotSince < 350) return;
                deviceRotationDeg = snapped;
                boolean land = snapped == 90 || snapped == 270;
                syncCaptureRotation();
                if (land != deviceLandscape) {
                    deviceLandscape = land;
                    updatePreviewBox();
                    if (proMode) buildProColumn();
                }
            }
        };
    }

    /**
     * 横竖屏布局。
     * 竖屏保持原来的「顶栏 + 取景框 + 控制台」三段式：用 viewFrame 的 padding
     * 在上下留出同样高度的空位，顶栏/控制台仍叠在根布局上；
     * 横屏可用高度太矮，不再留位，取景框铺满全屏，顶栏/控制台浮在画面上，
     * 同时压缩主操作行和快门，避免取景框被压成一条缝。
     */
    private void applyOrientationLayout() {
        if (viewFrame == null || headBarUi == null || consoleUi == null) return;
        // UI 固定竖屏：不管手机怎么拿，顶栏/控制台/取景盒的位置都不变
        headBarUi.setBackgroundColor(Color.TRANSPARENT);
        setExpanded(expandedSection);      // 保持折叠状态，别把三行又摊开
        if (mainRowUi != null) {
            LinearLayout.LayoutParams mrlp =
                    (LinearLayout.LayoutParams) mainRowUi.getLayoutParams();
            if (mrlp != null) {
                mrlp.height = dpH(92);
                mrlp.topMargin = dpH(14);
                mainRowUi.setLayoutParams(mrlp);
                mainRowUi.setClipChildren(false);
            }
        }
        if (shutter != null) {
            ViewGroup.LayoutParams slp = shutter.getLayoutParams();
            if (slp != null) {
                slp.width = dpH(88);
                slp.height = dpH(88);
                shutter.setLayoutParams(slp);
            }
        }
        if (viewfinder != null) viewfinder.setVisibility(store.size() == 0 ? View.VISIBLE : View.GONE);
        applyInsetsToCurrentLayout();
        refreshGuide();
        updatePreviewBox();
    }

    /**
     * 取景盒按拍摄比例布局：盒子多大，就拍到多大。
     * 预览在盒子里 FILL，所以盒内看到的就是画面中心按该比例裁下来的部分。
     */
    private void updatePreviewBox() {
        if (previewBox == null || viewFrame == null) return;
        int vw = viewFrame.getWidth() - viewFrame.getPaddingLeft() - viewFrame.getPaddingRight();
        int vh = viewFrame.getHeight() - viewFrame.getPaddingTop() - viewFrame.getPaddingBottom();
        if (vw <= 0 || vh <= 0) return;
        // 预览不跟手机姿态转（见 syncCaptureRotation），所以盒子始终用竖屏比例，
        // 这样盒内看到的就是分析帧/预览的真实取景范围
        // 扫描模式固定 3:4 竖屏框（不再全屏），差出来的部分留黑边
        float r = scanMode ? (3f / 4f) : captureRatio.widthOverHeight(false);
        float w = vw, h = w / r;
        if (h > vh) {
            h = vh;
            w = h * r;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) previewBox.getLayoutParams();
        if (lp == null) return;
        int W = Math.round(w), H = Math.round(h);
        if (lp.width == W && lp.height == H) return;
        lp.width = W;
        lp.height = H;
        lp.gravity = Gravity.CENTER;
        previewBox.setLayoutParams(lp);
    }

    /**
     * 竖屏：viewFrame 上下留出顶栏/控制台高度，和原来的三段式完全一致；
     * 横屏：viewFrame 铺满，顶栏/控制台浮层。
     */
    private void applyInsetsToCurrentLayout() {
        if (viewFrame == null || headBarUi == null || consoleUi == null) return;
        if (headBarUi.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams hlp =
                    (FrameLayout.LayoutParams) headBarUi.getLayoutParams();
            hlp.topMargin = insetTop;
            headBarUi.setLayoutParams(hlp);
        }
        int bottom = consolePx > 0 ? consolePx : insetBottom + dpH(190);
        // 扫描模式与拍照模式共用同一套内边距：3:4 取景框才能落在同一个位置
        // （控制台虽然收起，但仍按它的高度留位，否则盒子会整体下移）
        viewFrame.setPadding(0, insetTop + dpH(56), 0, bottom);
        if (metricRow != null && metricRow.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams mlp = (FrameLayout.LayoutParams) metricRow.getLayoutParams();
            if (mlp.topMargin != insetTop + dpH(58)) {
                mlp.topMargin = insetTop + dpH(58);
                metricRow.setLayoutParams(mlp);
            }
        }
        consoleUi.setPadding(0, 0, 0, insetBottom + dpH(10));
        if (focusArc != null) focusArc.post(this::positionFocusArc);
    }

    private LinearLayout.LayoutParams toolLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dpH(38), dpH(38));
        lp.leftMargin = dpH(leftMargin);
        return lp;
    }

    private void showFocusRing(float x, float y) {
        if (focusRing == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) focusRing.getLayoutParams();
        lp.leftMargin = (int) (x - dpH(32));
        lp.topMargin = (int) (y - dpH(32));
        focusRing.setLayoutParams(lp);
        focusRing.setVisibility(View.VISIBLE);
        focusRing.setScaleX(1.35f);
        focusRing.setScaleY(1.35f);
        focusRing.setAlpha(1f);
        focusRing.animate().scaleX(1f).scaleY(1f).alpha(0f)
                .setDuration(520).setStartDelay(180).start();
    }

    // ======================= 变焦胶囊 =======================

    private TextView makeConsoleChip(String text, View.OnClickListener click) {
        TextView chip = new TextView(this);
        chip.setText(text);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setPadding(dpH(12), 0, dpH(12), 0);
        chip.setOnClickListener(click);
        return chip;
    }

    private void toggleExpand(String which) {
        setExpanded(which.equals(expandedSection) ? null : which);
    }

    private void setExpanded(String which) {
        expandedSection = which;
        if (consoleUi != null) {
            // 展开时整块控制台透明，让画面透出来；折叠时恢复原来的圆角深色底
            if (which == null) {
                GradientDrawable cbg = new GradientDrawable();
                cbg.setShape(GradientDrawable.RECTANGLE);
                cbg.setColor(Color.parseColor("#0E1014"));
                cbg.setCornerRadii(new float[]{dpH(24), dpH(24), dpH(24), dpH(24), 0, 0, 0, 0});
                consoleUi.setBackground(cbg);
            } else {
                consoleUi.setBackgroundColor(Color.TRANSPARENT);
            }
        }
        if (filterScroll != null) {
            filterScroll.setVisibility("filter".equals(which) ? View.VISIBLE : View.GONE);
        }
        if (ratioRow != null) {
            ratioRow.setVisibility("ratio".equals(which) ? View.VISIBLE : View.GONE);
        }
        if (zoomRow != null) {
            zoomRow.setVisibility("zoom".equals(which) ? View.VISIBLE : View.GONE);
        }
        refreshCollapsedBar();
    }

    private void refreshCollapsedBar() {
        if (filterBtn == null) return;
        filterBtn.setText("滤镜 · " + (currentFilter == null ? "原图" : currentFilter.name));
        ratioBtn.setText(captureRatio.label);
        zoomBtn.setText(formatZoomLabel(zoomRatio));
        styleConsoleChip(filterBtn, "filter".equals(expandedSection));
        styleConsoleChip(ratioBtn, "ratio".equals(expandedSection));
        styleConsoleChip(zoomBtn, "zoom".equals(expandedSection));
    }

    private void styleConsoleChip(TextView chip, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dpH(15));
        bg.setColor(on ? UiKit.ACCENT : Color.parseColor("#22FFFFFF"));
        if (!on) bg.setStroke(Math.max(1, dpH(1)), Color.parseColor("#33FFFFFF"));
        chip.setBackground(bg);
        chip.setTextColor(on ? Color.parseColor("#0A0B0D") : Color.parseColor("#E6FFFFFF"));
    }

    /** 取景框要不要走滤镜覆盖层：有滤镜或手动白平衡都算 */
    private boolean colorActive() {
        return filterActive() || wbManual();
    }

    private boolean filterActive() {
        // 扫描模式不渲染滤镜：识别和滤镜预览本来就互斥，扫描优先（退出后自动恢复）
        if (scanMode) return false;
        return currentFilter != null && !FilterStore.ID_NONE.equals(currentFilter.id);
    }

    /** 切换滤镜：只换 LUT 和覆盖层，不动相机。识别与拍摄早已是独立链路，滤镜不该牵连它 */
    private void applyFilterMode() {
        boolean on = colorActive();
        LutFilter lut = on ? currentLut() : null;
        on = on && lut != null;      // 表没加载出来就当没开：否则覆盖层没有帧可画，画面会全黑
        if (previewView != null) previewView.setLut(on ? lut : null);
        if (on) {
            if (overlayView != null) overlayView.clear();
            tracking = false;          // 状态栏保持「进入扫描模式」，不再改成滤镜名
        } else {
            if (statusText != null) statusText.setTextColor(Color.parseColor("#D9FFFFFF"));
            refreshLibraryState();
        }
        refreshCollapsedBar();
    }

    // ======================= 滤镜条 =======================

    private final List<View> filterCells = new ArrayList<>();
    private final List<Bitmap> filterThumbBitmaps = new ArrayList<>();

    private void saveFilterChoice() {
        String id = currentFilter == null ? FilterStore.ID_NONE : currentFilter.id;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(K_FILTER, id).apply();
    }

    private void buildFilterChips() {
        if (filterRow == null || filterStore == null) return;
        filterRow.removeAllViews();
        filterThumbs.clear();
        filterLabels.clear();
        filterCells.clear();
        for (Bitmap b : filterThumbBitmaps) if (b != null && !b.isRecycled()) b.recycle();
        filterThumbBitmaps.clear();

        for (final FilterStore.Item item : filterStore.items()) {
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);

            FrameLayout frame = new FrameLayout(this);
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            GradientDrawable round = new GradientDrawable();
            round.setShape(GradientDrawable.RECTANGLE);
            round.setCornerRadius(dpH(10));
            round.setColor(Color.parseColor("#1AFFFFFF"));
            iv.setBackground(round);
            iv.setClipToOutline(true);
            frame.addView(iv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            cell.addView(frame, new LinearLayout.LayoutParams(dpH(48), dpH(48)));

            TextView label = new TextView(this);
            label.setText(item.name);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            label.setGravity(Gravity.CENTER);
            label.setSingleLine(true);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            label.setMaxWidth(dpH(58));
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llp.topMargin = dpH(3);
            cell.addView(label, llp);

            cell.setOnClickListener(v -> {
                currentFilter = item;
                saveFilterChoice();
                refreshFilterSelection();
                applyFilterMode();          // 只换 LUT：绝不重建相机管线，否则会黑屏一下
                setExpanded(null);          // 选完自动收起
            });
            cell.setOnLongClickListener(v -> {
                if (item.builtin) return true;
                new AlertDialog.Builder(this)
                        .setTitle("删除滤镜")
                        .setMessage("移除「" + item.name + "」？")
                        .setPositiveButton("删除", (d, w) -> {
                            filterStore.delete(item.id);
                            if (currentFilter != null && currentFilter.id.equals(item.id)) {
                                currentFilter = filterStore.byId(FilterStore.ID_NONE);
                                saveFilterChoice();
                            }
                            buildFilterChips();
                            applyFilterMode();
                        })
                        .setNegativeButton("取消", null)
                        .show();
                return true;
            });

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.leftMargin = dpH(6);
            clp.rightMargin = dpH(6);
            filterCells.add(cell);
            filterThumbs.add(iv);
            filterLabels.add(label);
            filterThumbBitmaps.add(null);
            filterRow.addView(cell, clp);
        }

        // ＋ 导入 .xmp
        TextView add = new TextView(this);
        add.setText("＋");
        add.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        add.setTextColor(Color.parseColor("#B3FFFFFF"));
        add.setGravity(Gravity.CENTER);
        GradientDrawable addBg = new GradientDrawable();
        addBg.setShape(GradientDrawable.RECTANGLE);
        addBg.setCornerRadius(dpH(10));
        addBg.setColor(Color.parseColor("#14FFFFFF"));
        addBg.setStroke(Math.max(1, dpH(1)), Color.parseColor("#33FFFFFF"));
        add.setBackground(addBg);
        add.setOnClickListener(v -> openXmpPicker());
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dpH(48), dpH(48));
        alp.leftMargin = dpH(6);
        alp.rightMargin = dpH(14);
        alp.gravity = Gravity.CENTER_VERTICAL;
        filterRow.addView(add, alp);

        refreshFilterSelection();
        main.post(this::refreshFilterThumbs);
    }

    private void refreshFilterSelection() {
        if (filterStore == null) return;
        List<FilterStore.Item> items = filterStore.items();
        for (int i = 0; i < filterCells.size() && i < items.size(); i++) {
            boolean on = items.get(i) == currentFilter;
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dpH(12));
            bg.setColor(on ? Color.parseColor("#22FFFFFF") : Color.TRANSPARENT);
            filterCells.get(i).setBackground(bg);
            filterLabels.get(i).setTextColor(on
                    ? UiKit.ACCENT : Color.parseColor("#B3FFFFFF"));
        }
    }

    private void openXmpPicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            xmpPickLauncher.launch(i);
        } catch (Throwable t) {
            toastLong("没有可用的文件选择器");
        }
    }

    /** 用固定的风景示例图渲染每个滤镜的小图（不再抽实时画面，省掉每 2.5 秒一轮的开销） */
    private void refreshFilterThumbs() {
        if (filterStore == null || filterThumbs.isEmpty()) return;
        Bitmap swatch = FilterSwatch.get(this, 132, 132);
        if (swatch == null) return;
        List<FilterStore.Item> items = filterStore.items();
        for (int i = 0; i < items.size() && i < filterThumbs.size(); i++) {
            LutFilter lut = items.get(i).lut();
            // 原图那个也复制一份：列表重建时会统一回收，不能把共享的示例图带走
            Bitmap t = lut == null ? swatch.copy(Bitmap.Config.ARGB_8888, false) : lut.apply(swatch);
            if (t == null) continue;
            Bitmap old = i < filterThumbBitmaps.size() ? filterThumbBitmaps.get(i) : null;
            filterThumbs.get(i).setImageBitmap(t);
            filterThumbBitmaps.set(i, t);
            if (old != null && old != t && !old.isRecycled()) old.recycle();
        }
    }

    /** 拍摄比例 chips：1:1 / 2:3 / 3:4 / 16:9 */
    private void buildRatioChips() {
        if (ratioRow == null) return;
        ratioRow.removeAllViews();
        ratioChips.clear();
        for (final CaptureRatio r : CaptureRatio.values()) {
            TextView chip = new TextView(this);
            chip.setText(r.label);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dpH(12), 0, dpH(12), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dpH(28));
            lp.leftMargin = dpH(4);
            lp.rightMargin = dpH(4);
            chip.setOnClickListener(v -> {
                if (captureRatio == r) return;
                captureRatio = r;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(K_RATIO, r.name()).apply();
                refreshRatioChips();
                updatePreviewBox();
                refreshCollapsedBar();
                setExpanded(null);          // 选完自动收起
            });
            ratioChips.add(chip);
            ratioRow.addView(chip, lp);
        }
        refreshRatioChips();
    }

    private void refreshRatioChips() {
        int i = 0;
        for (CaptureRatio r : CaptureRatio.values()) {
            if (i >= ratioChips.size()) break;
            boolean on = r == captureRatio;
            TextView chip = ratioChips.get(i++);
            chip.setTextColor(on ? Color.parseColor("#0A0B0D") : Color.parseColor("#CCFFFFFF"));
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dpH(14));
            bg.setColor(on ? UiKit.ACCENT : Color.parseColor("#1FFFFFFF"));
            chip.setBackground(bg);
        }
    }

    private void buildZoomChips() {
        zoomRow.removeAllViews();
        zoomChips.clear();

        // 生成档位：优先按 35mm 等效焦距展示（像 16mm/24mm/50mm）；拿不到焦距则退回 ×。
        java.util.List<Float> ratios = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        if (baseFocalMm > 0.01f) {
            // 超广角（若设备支持缩到 1x 以下）
            if (minZoom < 0.95f) {
                float uwRatio = minZoom;
                ratios.add(uwRatio);
                labels.add(Math.round(baseFocalMm * uwRatio) + "mm");
            }
            float[] muls = new float[]{1f, 2f, 3f, 5f};
            for (float m : muls) {
                float r = m;
                if (r < minZoom - 0.01f || r > maxZoom + 0.01f) continue;
                // 避免和超广角太近
                if (!ratios.isEmpty() && Math.abs(r - ratios.get(ratios.size() - 1)) < 0.15f) continue;
                ratios.add(r);
                labels.add(Math.round(baseFocalMm * r) + "mm");
            }
            // 如果只有一个档位（少见），至少补一个最大档
            if (ratios.size() == 1 && maxZoom > ratios.get(0) + 0.2f) {
                ratios.add(maxZoom);
                labels.add(Math.round(baseFocalMm * maxZoom) + "mm");
            }
        } else {
            float[] steps = new float[]{minZoom < 0.95f ? minZoom : 1f, 1f, 2f, 5f};
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            for (float step : steps) {
                if (step < minZoom - 0.01f || step > maxZoom + 0.01f) continue;
                String label = formatZoomLabel(step);
                if (!seen.add(label)) continue;
                ratios.add(step);
                labels.add(label);
            }
        }

        for (int i = 0; i < ratios.size(); i++) {
            final float step = ratios.get(i);
            final String label = labels.get(i);
            TextView chip = new TextView(this);
            chip.setText(label);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dpH(11), 0, dpH(11), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dpH(28));
            lp.leftMargin = dpH(4);
            lp.rightMargin = dpH(4);
            chip.setOnClickListener(v -> {
                zoomRatio = Math.max(minZoom, Math.min(maxZoom, step));
                if (cameraControl != null) {
                    try {
                        cameraControl.setZoomRatio(zoomRatio);
                    } catch (Throwable ignore) {
                    }
                }
                refreshChips();
                showZoomBadge();
                setExpanded(null);          // 选完自动收起
            });
            zoomChips.add(chip);
            zoomRow.addView(chip, lp);
        }
        refreshChips();
        refreshCollapsedBar();
    }

    private String formatZoomLabel(float ratio) {
        if (baseFocalMm > 0.01f) {
            return Math.round(baseFocalMm * ratio) + "mm";
        }
        if (Math.abs(ratio - Math.round(ratio)) < 0.05f) {
            return ((int) Math.round(ratio)) + "×";
        }
        return String.format(java.util.Locale.US, "%.1f×", ratio);
    }

    // ======================= 专业模式 =======================

    /** 焦距环视图边长：内半径 65dp + 刻度 + 余量 */
    private int dpRing() {
        return dpH(200);
    }

    /** 把焦距环摆到快门圆心上；环不参与排版，切模式时其它控件不会挪 */
    private void positionFocusArc() {
        if (focusArc == null || shutter == null) return;
        View parent = (View) focusArc.getParent();
        if (parent == null) return;
        int[] sLoc = new int[2];
        int[] rLoc = new int[2];
        try {
            shutter.getLocationInWindow(sLoc);
            parent.getLocationInWindow(rLoc);
        } catch (Throwable t) {
            return;
        }
        float cx = sLoc[0] - rLoc[0] + shutter.getWidth() / 2f;
        float cy = sLoc[1] - rLoc[1] + shutter.getHeight() / 2f;
        int size = dpRing();
        ViewGroup.LayoutParams lp = focusArc.getLayoutParams();
        if (!(lp instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams f = (FrameLayout.LayoutParams) lp;
        int left = Math.round(cx - size / 2f);
        int top = Math.round(cy - size / 2f);
        if (f.leftMargin == left && f.topMargin == top && f.width == size) return;
        f.width = size;
        f.height = size;
        f.leftMargin = left;
        f.topMargin = top;
        focusArc.setLayoutParams(f);
    }

    private void styleProButton() {
        if (proBtn == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dpH(14));
        bg.setColor(proMode ? PRO_BLUE : Color.parseColor("#22FFFFFF"));
        if (!proMode) bg.setStroke(Math.max(1, dpH(1)), Color.parseColor("#33FFFFFF"));
        proBtn.setBackground(bg);
        proBtn.setTextColor(proMode ? Color.WHITE : Color.parseColor("#CCFFFFFF"));
    }

    private TextView makeProChip(String text, Runnable click) {
        TextView chip = new TextView(this);
        chip.setText(text);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setPadding(dpH(6), 0, dpH(6), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dpH(13));
        bg.setColor(Color.parseColor("#22FFFFFF"));
        bg.setStroke(Math.max(1, dpH(1)), Color.parseColor("#33FFFFFF"));
        chip.setBackground(bg);
        chip.setTextColor(Color.parseColor("#E6FFFFFF"));
        chip.setOnClickListener(v -> click.run());
        return chip;
    }

    /** 右侧竖排参数：四颗竖胶囊常驻，点开在下方拉出该参数的无级滑杆 */
    private void buildProColumn() {
        if (proColumn == null) return;
        proColumn.removeAllViews();
        proColumn.addView(proSlot(wbLabel(), "wb", () -> expandPro("wb")));
        proColumn.addView(proSlot("ISO " + (proIso == null ? "自动" : String.valueOf(proIso)),
                "iso", () -> expandPro("iso")));
        proColumn.addView(proSlot("S " + (proShutterNs == null ? "自动"
                : shutterLabel(proShutterNs)), "shutter", () -> expandPro("shutter")));
        proColumn.addView(proSlot(String.format(java.util.Locale.US, "EV %+.1f", proEv),
                "ev", () -> expandPro("ev")));
    }

    /** 一颗竖排参数：槽位固定，胶囊顺时针转 90°，整列自上而下 */
    private FrameLayout proSlot(String text, String key, Runnable click) {
        FrameLayout slot = new FrameLayout(this);
        TextView chip = makeProChip(text, click);
        if (key.equals(proExpanded)) {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dpH(13));
            bg.setColor(Color.parseColor("#E6FFFFFF"));
            chip.setBackground(bg);
            chip.setTextColor(Color.parseColor("#0A0B0D"));
        }
        chip.setRotation(90f);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dpH(74), dpH(24));
        clp.gravity = Gravity.CENTER;
        slot.addView(chip, clp);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dpH(30), dpH(78));
        slp.bottomMargin = dpH(4);
        slot.setLayoutParams(slp);
        return slot;
    }

    private void expandPro(String which) {
        proExpanded = which.equals(proExpanded) ? null : which;
        buildProColumn();
        if (proExpanded == null) {
            if (proBar != null) proBar.setVisibility(View.GONE);
            if (proBar2 != null) proBar2.setVisibility(View.GONE);
        } else {
            buildProBar(proExpanded);
        }
    }

    /** 展开后的无级滑杆：横持时看到的是参数下方的一条横条，屏幕坐标里是竖的 */
    private void buildProBar(String which) {
        if (proBar == null || proBar2 == null) return;
        proBar.removeAllViews();
        proBar2.removeAllViews();
        proBar2.setVisibility(View.GONE);

        if ("wb".equals(which)) {
            final TextView[] tempVal = new TextView[1];
            addRotSeek(proBar, tempProgress(), p -> {
                proWbKelvin = 2800 + Math.round(p * 52f);
                applyFilterMode();
                if (tempVal[0] != null) tempVal[0].setText(proWbKelvin + "K");
            });
            tempVal[0] = addRotValue(proBar,
                    proWbKelvin == null ? "自动" : proWbKelvin + "K");

            final TextView[] tintVal = new TextView[1];
            addRotSeek(proBar2, tintProgress(), p -> {
                proTint = Math.round((p - 50) * 1.2f);
                if (proWbKelvin == null) proWbKelvin = 5500;
                applyFilterMode();
                if (tintVal[0] != null) tintVal[0].setText(tintText());
            });
            addRotAuto(proBar, () -> applyAuto("wb"));
            tintVal[0] = addRotValue(proBar2, tintText());
            // 红绿条不放自动，但用等高空位补齐，两根条的滑杆才会对齐
            proBar2.addView(new View(this), new LinearLayout.LayoutParams(dpH(34), dpH(44)));
            proBar2.setVisibility(View.VISIBLE);
        } else {
            final TextView[] val = new TextView[1];
            addRotSeek(proBar, proProgressOf(which), p -> {
                applyProgress(which, p, false);
                if (val[0] != null) val[0].setText(proValueText(which, p));
            });
            val[0] = addRotValue(proBar, proValueText(which, proProgressOf(which)));
            addRotAuto(proBar, () -> applyAuto(which));
        }
        proBar.setVisibility(View.VISIBLE);
    }

    private String wbLabel() {
        if (proWbKelvin == null) return "WB 自动";
        return proTint == 0 ? "WB " + proWbKelvin + "K"
                : "WB " + proWbKelvin + "K" + (proTint > 0 ? "+" : "") + proTint;
    }

    private String tintText() {
        return (proTint > 0 ? "+" : "") + proTint;
    }

    private int tempProgress() {
        int k = proWbKelvin == null ? 5500 : proWbKelvin;
        return Math.max(0, Math.min(100, Math.round((k - 2800) * 100f / 5200f)));
    }

    private int tintProgress() {
        return Math.max(0, Math.min(100, Math.round(proTint / 1.2f + 50)));
    }

    /** 一根顺时针转 90° 的滑杆：屏幕上是竖的，横持看就是横向 */
    private void addRotSeek(LinearLayout bar, int progress,
                            java.util.function.IntConsumer onProgress) {
        addRotSeek(bar, 100, progress, onProgress);
    }

    private void addRotSeek(LinearLayout bar, int max, int progress,
                            java.util.function.IntConsumer onProgress) {
        android.widget.SeekBar seek = new android.widget.SeekBar(this);
        seek.setMax(Math.max(1, max));
        seek.setProgress(Math.max(0, Math.min(max, progress)));
        seek.setRotation(90f);
        FrameLayout slot = new FrameLayout(this);
        FrameLayout.LayoutParams skp = new FrameLayout.LayoutParams(dpH(180), dpH(34));
        skp.gravity = Gravity.CENTER;
        slot.addView(seek, skp);
        bar.addView(slot, new LinearLayout.LayoutParams(dpH(40), dpH(184)));
        seek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                if (!fromUser) return;
                onProgress.accept(p);
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar sb) {
                onProgress.accept(sb.getProgress());
                buildProColumn();
            }
        });
    }

    private TextView addRotValue(LinearLayout bar, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tv.setTextColor(Color.parseColor("#E6FFFFFF"));
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setRotation(90f);
        FrameLayout slot = new FrameLayout(this);
        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(dpH(60), dpH(24));
        vlp.gravity = Gravity.CENTER;
        slot.addView(tv, vlp);
        bar.addView(slot, new LinearLayout.LayoutParams(dpH(30), dpH(64)));
        return tv;
    }

    private void addRotAuto(LinearLayout bar, Runnable action) {
        TextView chip = makeProChip("自动", action);
        chip.setRotation(90f);
        FrameLayout slot = new FrameLayout(this);
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(dpH(40), dpH(22));
        alp.gravity = Gravity.CENTER;
        slot.addView(chip, alp);
        bar.addView(slot, new LinearLayout.LayoutParams(dpH(34), dpH(44)));
    }

    private int proProgressOf(String which) {
        switch (which) {
            case "wb": {
                int k = proWbKelvin == null ? 5500 : proWbKelvin;
                return Math.max(0, Math.min(100, Math.round((k - 2800) * 100f / 5200f)));
            }
            case "iso": {
                int lo = Math.max(50, proCamera.isoRange.getLower());
                int hi = Math.min(6400, proCamera.isoRange.getUpper());
                int iso = proIso == null ? Math.max(lo, Math.min(hi, 400)) : proIso;
                return progressLog(iso, lo, hi);
            }
            case "shutter": {
                long lo = Math.max(300_000L, proCamera.shutterRange.getLower());
                long hi = Math.min(1_000_000_000L, proCamera.shutterRange.getUpper());
                long ns = proShutterNs == null ? 8_000_000L : proShutterNs;
                // 方向对调：0 = 最慢（1s），100 = 最快
                return 100 - progressLog(ns, lo, hi);
            }
            default:
                return Math.max(0, Math.min(100, Math.round((proEv + 2f) * 100f / 4f)));
        }
    }

    private static int progressLog(double v, double lo, double hi) {
        if (lo <= 0 || hi <= lo) return 50;
        double t = Math.log(v / lo) / Math.log(hi / lo);
        return Math.max(0, Math.min(100, (int) Math.round(t * 100)));
    }

    private String proValueText(String which, int p) {
        switch (which) {
            case "wb":
                return (2800 + Math.round(p * 52f)) + "K";
            case "iso": {
                int lo = Math.max(50, proCamera.isoRange.getLower());
                int hi = Math.min(6400, proCamera.isoRange.getUpper());
                return "ISO " + Math.round(Math.exp(Math.log(lo) + (Math.log(hi) - Math.log(lo)) * p / 100.0));
            }
            case "shutter": {
                long lo = Math.max(300_000L, proCamera.shutterRange.getLower());
                long hi = Math.min(1_000_000_000L, proCamera.shutterRange.getUpper());
                double t = (100 - p) / 100.0;
                long ns = (long) Math.exp(Math.log(lo) + (Math.log(hi) - Math.log(lo)) * t);
                return shutterLabel(ns);
            }
            default:
                return String.format(java.util.Locale.US, "%+.1f", -2f + p * 4f / 100f);
        }
    }

    private long lastProApplyMs;

    /** 实时下发：拖动过程中每 50ms 至少推一次，松手时强制推一次 */
    private void applyProgress(String which, int p, boolean force) {
        long now = SystemClock.uptimeMillis();
        if (!force && now - lastProApplyMs < 50) return;
        lastProApplyMs = now;
        switch (which) {
            case "wb": {
                int k = 2800 + Math.round(p * 52f);
                proWbKelvin = k;
                proCamera.setWhiteBalance(k, proTint);
                break;
            }
            case "iso": {
                int lo = Math.max(50, proCamera.isoRange.getLower());
                int hi = Math.min(6400, proCamera.isoRange.getUpper());
                int iso = (int) Math.round(Math.exp(Math.log(lo)
                        + (Math.log(hi) - Math.log(lo)) * p / 100.0));
                proIso = iso;
                proCamera.setIso(iso);
                break;
            }
            case "shutter": {
                long lo = Math.max(300_000L, proCamera.shutterRange.getLower());
                long hi = Math.min(1_000_000_000L, proCamera.shutterRange.getUpper());
                double t = (100 - p) / 100.0;
                long ns = (long) Math.exp(Math.log(lo) + (Math.log(hi) - Math.log(lo)) * t);
                proShutterNs = ns;
                proCamera.setShutter(ns);
                break;
            }
            default: {
                float ev = -2f + p * 4f / 100f;
                proEv = ev;
                applyEv(ev);
                break;
            }
        }
    }

    private void applyAuto(String which) {
        switch (which) {
            case "wb":
                proWbKelvin = null;
                proTint = 0;
                applyFilterMode();
                break;
            case "iso":
                proIso = null;
                proCamera.setIso(null);
                break;
            case "shutter":
                proShutterNs = null;
                proCamera.setShutter(null);
                break;
            default:
                proEv = 0f;
                applyEv(0f);
                break;
        }
        buildProColumn();
        if (proExpanded != null) buildProBar(proExpanded);
    }

    private void setProMode(boolean on) {
        if (on && scanMode) {
            toast("扫描模式下不能进专业模式");
            return;
        }
        if (on && !proCamera.ready()) {
            toast("相机还没就绪，稍后再试");
            return;
        }
        proMode = on;
        if (on) setExpanded(null);
        applyProModeUi();
        if (on) {
            reapplyPro();
        } else {
            proCamera.reset();
            proEv = 0f;
            proWbKelvin = null;
            proTint = 0;
            applyEv(0f);
            applyFilterMode();
            if (focusArc != null) focusArc.resetToAuto();
            buildProColumn();
        }
    }

    /** 只切界面：焦距环/参数列只在专业模式出现，其余控制台元素让位 */
    private void applyProModeUi() {
        styleProButton();
        if (focusArc != null) {
            focusArc.setVisibility(proMode ? View.VISIBLE : View.GONE);
            if (proMode) {
                focusArc.resetToAuto();
                focusArc.post(this::positionFocusArc);
            }
        }
        if (proColumn != null) {
            proColumn.setVisibility(proMode ? View.VISIBLE : View.GONE);
            if (proMode) {
                buildProColumn();
            } else {
                proExpanded = null;
                if (proBar != null) proBar.setVisibility(View.GONE);
                if (proBar2 != null) proBar2.setVisibility(View.GONE);
            }
        }
        if (filterScroll != null) {
            filterScroll.setVisibility(proMode || !"filter".equals(expandedSection)
                    ? View.GONE : View.VISIBLE);
        }
        if (ratioRow != null) {
            ratioRow.setVisibility(proMode || !"ratio".equals(expandedSection)
                    ? View.GONE : View.VISIBLE);
        }
        // 专业模式把快门行加高，焦距环才能完整包住快门并接收触摸
        if (mainRowUi != null
                && mainRowUi.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) mainRowUi.getLayoutParams();
            int h = dpH(92);
            if (lp.height != h) {
                lp.height = h;
                mainRowUi.setLayoutParams(lp);
            }
        }
    }

    /** 相机重绑后把手动参数重新下发一遍（重复请求参数会随会话重建丢失） */
    private void reapplyPro() {
        proCamera.setFocus(null);
        if (focusArc != null) focusArc.resetToAuto();
        proCamera.setIso(proIso);
        proCamera.setShutter(proShutterNs);
        applyEv(proEv);
        applyFilterMode();
    }

    private static String shutterLabel(long ns) {
        if (ns >= 1_000_000_000L) return Math.round(ns / 1_000_000_000f) + "s";
        long d = Math.max(1, Math.round(1_000_000_000.0 / ns));
        return "1/" + d;
    }

    private void applyEv(float ev) {
        if (camera == null || cameraControl == null) return;
        try {
            androidx.camera.core.ExposureState st = camera.getCameraInfo().getExposureState();
            android.util.Range<Integer> range = st.getExposureCompensationRange();
            float step = st.getExposureCompensationStep().floatValue();
            if (step <= 0f) return;
            int idx = Math.round(ev / step);
            idx = Math.max(range.getLower(), Math.min(range.getUpper(), idx));
            cameraControl.setExposureCompensationIndex(idx);
        } catch (Throwable t) {
            Log.w(TAG, "set ev failed", t);
        }
    }

    private void refreshChips() {
        for (TextView chip : zoomChips) {
            boolean on = Math.abs(zoomRatio - parseChip(chip.getText().toString())) < 0.05f;
            chip.setTextColor(on ? Color.parseColor("#0A0B0D") : Color.parseColor("#CCFFFFFF"));
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dpH(14));
            bg.setColor(on ? UiKit.ACCENT : Color.parseColor("#1FFFFFFF"));
            chip.setBackground(bg);
        }
    }

    private float parseChip(String s) {
        try {
            String t = s.trim().replace("mm", "").replace("×", "").trim();
            float v = Float.parseFloat(t);
            // mm 标签：换算回 zoomRatio
            if (s.contains("mm") && baseFocalMm > 0.01f) {
                return v / baseFocalMm;
            }
            return v;
        } catch (Throwable t) {
            return 1f;
        }
    }

    /** 计算 zoomRatio==1.0 时的 35mm 等效焦距（mm）；拿不到则返回 0。 */
    private float computeBaseFocalMm(Camera camera) {
        if (camera == null) return 0f;
        try {
            androidx.camera.camera2.interop.Camera2CameraInfo info2 =
                    androidx.camera.camera2.interop.Camera2CameraInfo.from(camera.getCameraInfo());
            float[] focals = info2.getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            android.util.SizeF sensor = info2.getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            android.graphics.Rect active = info2.getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            android.util.Size pixelArray = info2.getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            if (focals == null || focals.length == 0 || focals[0] <= 0f || sensor == null) return 0f;
            float focal = focals[0];
            float sensorW = sensor.getWidth();
            float sensorH = sensor.getHeight();
            // active array 可能裁切了有效区域，按比例修正传感器尺寸
            if (active != null && pixelArray != null && pixelArray.getWidth() > 0 && pixelArray.getHeight() > 0) {
                sensorW = sensorW * ((float) active.width() / (float) pixelArray.getWidth());
                sensorH = sensorH * ((float) active.height() / (float) pixelArray.getHeight());
            }
            if (sensorW <= 0f || sensorH <= 0f) return 0f;
            // 35mm 全画幅对角线 43.27mm
            double diag = Math.sqrt(sensorW * sensorW + sensorH * sensorH);
            if (diag <= 0d) return 0f;
            float eq = (float) (focal * 43.27d / diag);
            // 常见机型给出的等效焦距通常是 13/24/26/28mm 这类值；太离谱就丢弃
            if (eq < 8f || eq > 200f) return 0f;
            return Math.round(eq);
        } catch (Throwable t) {
            return 0f;
        }
    }

    private FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private FrameLayout.LayoutParams wrap() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dpH(float v) {
        return (int) UiKit.dp(this, v);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void toastLong(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    /** 视频叠加占位纹理，后续替换为解码帧 */
    private Bitmap buildPlaceholderTexture() {
        int size = 256;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, size, size,
                new int[]{0xCC0EA5E9, 0xCC6366F1, 0xCC8B5CF6},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, size, size, p);
        return bmp;
    }

    private void toggleMetrics() {
        if (videoRecording) return;      // 录像时顶栏显示时间，不响应指标面板
        metricsOpen = !metricsOpen;
        metricRow.setVisibility(metricsOpen ? View.VISIBLE : View.GONE);
    }

    private void showZoomBadge() {
        zoomBadge.setText(formatZoomLabel(zoomRatio));
        zoomBadge.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideZoom);
        stopRenderLoop();
        // 缩放只是暂停预测循环，不能停传感器；gyro.start 只在 onResume 调，停了就再也回不来。
        main.postDelayed(hideZoom, ZOOM_BADGE_MS);
    }

    private final Runnable hideZoom = () -> zoomBadge.setVisibility(View.GONE);

    // ======================= 目标库 =======================

    private void refreshGuide() {
        // 目标库为空时没有任何可对准的目标，不显示取景角标
        refreshViewfinder();
        refreshLibraryState();
    }

    /** 顶栏按钮的胶囊背景 */
    private GradientDrawable chipBackground() {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dpH(999));
        g.setColor(Color.parseColor("#22FFFFFF"));
        g.setStroke(dpH(1), Color.parseColor("#40FFFFFF"));
        return g;
    }

    /** 拍照模式按钮固定显示「扫描模式」；扫描模式下由状态文案接管 */
    private void refreshScanChip() {
        if (statusText == null) return;
        if (!scanMode) {
            // 拍照模式状态栏固定显示拍摄/扫描入口，滤镜开着也不改写
            statusText.setText("进入扫描模式");
            statusText.setTextColor(Color.WHITE);
        } else if (statusText.getText() == null
                || statusText.getText().toString().equals("扫描模式")) {
            statusText.setText("扫描中");
            statusText.setTextColor(Color.parseColor("#D9FFFFFF"));
        }
    }

    private void enterScanMode() {
        if (scanMode) return;
        if (capturing || videoRecording || videoStopping) {
            toast("正在拍摄/录像，请稍候再切扫描模式");
            return;
        }
        setScanTorch(false);           // 扫描模式默认灯是关的
        scanMode = true;
        onModeChanged();
    }

    private void exitScanMode() {
        if (!scanMode) return;
        setScanTorch(false);           // 关掉手电筒再回拍照模式
        scanMode = false;
        onModeChanged();
        applyFlashMode();              // 恢复照片档位（含常亮）
    }

    /**
     * 切换拍照 / 扫描模式：拍照模式只绑 预览+拍照(+动态照片录像)，不跑分析；
     * 扫描模式全屏，只绑 预览+分析。少一路输出，相机管线也就浅一层。
     */
    private void onModeChanged() {
        Trace.log("Mode", "scan=" + (scanMode ? 1 : 0));
        if (scanMode && proMode) setProMode(false);
        // 扫描模式不需要动态照片，预录停掉，别占着编码器
        if (scanMode) stopRingDiscard();
        if (overlayView != null) overlayView.clear();
        smoother.reset();
        tracking = false;
        stopRenderLoop();
        stopVideo();
        updateModeChrome();
        updatePreviewBox();
        applyInsetsToCurrentLayout();
        refreshScanChip();
        if (cameraProvider != null) bindUseCases();
    }

    /** 扫描模式全屏：藏起控制台与快门，取景盒去圆角铺满 */
    private void updateModeChrome() {
        int chrome = scanMode ? View.GONE : View.VISIBLE;
        if (consoleUi != null) consoleUi.setVisibility(chrome);
        if (shutter != null) shutter.setVisibility(chrome);
        if (previewBox != null) {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dpH(18));
            bg.setColor(Color.BLACK);
            previewBox.setBackground(bg);
            previewBox.setClipToOutline(true);
        }
        if (flashBtn != null) {
            // 进扫描模式先关灯，出去再按照片档位恢复
            flashBtn.setActiveColor(scanMode ? SCAN_TORCH_BLUE : FLASH_YELLOW);
            flashBtn.setActive(scanMode ? torchOn : flashMode == 3);
        }
        if (overlayView != null) {
            // 扫描模式的可见性完全由「显示追踪框」三态决定；拍照模式一律不画
            overlayView.setBorderVisible(scanMode
                    && borderMode != SettingsActivity.BORDER_OFF);
        }
        refreshViewfinder();
    }

    /** 角标只用于「扫描模式 + 空库」提示：拍照模式永远不显示，非空扫描也不显示。 */
    private void refreshViewfinder() {
        if (viewfinder == null) return;
        boolean show = scanMode && (store == null || store.size() == 0);
        viewfinder.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** 顶栏状态文字：库空 / 扫描中 / 已认出某个目标 */
    private void refreshLibraryState() {
        if (paused || statusText == null) return;
        if (!scanMode) {
            refreshScanChip();          // 拍照模式不扫描，按钮固定显示「扫描模式」
            return;
        }
        if (matcherLoading) {
            statusText.setText("目标加载 " + matcherLoadDone + "/" + matcherLoadTotal);
            statusText.setTextColor(Color.parseColor("#FBBF24"));
            return;
        }
        int n = matcher == null ? 0 : matcher.targetCount();
        if (n == 0) {
            statusText.setText("目标库为空 · 请先上传或同步作品");
            statusText.setTextColor(Color.parseColor("#99FFFFFF"));
        } else if (currentIdx >= 0 && currentIdx < store.size()) {
            statusText.setText("自动识别 · " + store.name(currentIdx));
            statusText.setTextColor(UiKit.OK);
        } else {
            statusText.setText("扫描中 · 库内 " + n + " 个目标");
            statusText.setTextColor(Color.parseColor("#99FFFFFF"));
        }
    }

    /**
     * 把整库图片装进匹配器（目标索引 = store 下标），全自动识别的前提。
     *
     * <p>111 张目标的瓶颈是每张两遍 ORB（8 层 + 12 层深金字塔），不是解码。所以这里：
     * ① 只允许一个重建在跑（重复发起会 clearTargets 把进度清零）；
     * ② 多个 Builder 各自带 ORB 并行提特征，只在 addBuilt 这一步入库锁；
     * ③ 先装「当前选中 / 最近命中」，最常用的目标开机就能用；
     * ④ 状态栏显示真实进度，不再看起来像卡死。</p>
     */
    private void rebuildMatcher() {
        if (matcher == null) {
            toast("还在初始化，请稍候");
            return;
        }
        if (matcherLoading) return;
        final int n = store.size();
        final long storeVersion = store.version();
        final int[] order = buildLoadOrder(n);
        final int gen = ++matcherGen;
        matcherLoading = true;
        matcherLoadDone = 0;
        matcherLoadTotal = n;
        Trace.log("Matcher", "重建开始 n=" + n);
        final FeatureMatcher fm = matcher;
        final String cacheKey = TargetCache.key(fm.params());
        final List<String> bad = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger done = new AtomicInteger();
        final AtomicInteger cached = new AtomicInteger();
        final AtomicInteger next = new AtomicInteger();
        final int workers = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 2));
        final CountDownLatch latch = new CountDownLatch(workers);
        new Thread(() -> {
            fm.clearTargets();
            for (int w = 0; w < workers; w++) {
                final String tname = "target-build-" + w;
                new Thread(() -> {
                    FeatureMatcher.Builder b = fm.newBuilder();
                    try {
                        while (gen == matcherGen && storeVersion == store.version()) {
                            int pos = next.getAndIncrement();
                            if (pos >= n) break;
                            int idx = order[pos];
                            String name = store.name(idx);
                            File src = store.fileFor(idx);
                            File cache = src == null ? null : store.orbCacheFile(src.getName());
                            FeatureMatcher.Target t = TargetCache.load(cache, src, cacheKey);
                            if (t != null) cached.incrementAndGet();
                            if (t == null) {
                                Bitmap bmp = store.loadForMatcher(idx);
                                if (bmp == null) {
                                    bad.add(name + "（图片读不出来）");
                                } else {
                                    org.opencv.core.Mat m = Mats.gray(bmp, 960);
                                    bmp.recycle();
                                    if (m == null) {
                                        bad.add(name + "（解码失败）");
                                    } else {
                                        t = b.build(m);
                                        m.release();
                                        if (t != null && cache != null) {
                                            TargetCache.save(cache, src, cacheKey, t);
                                        }
                                    }
                                }
                            }
                            if (t == null) bad.add(name);
                            else fm.addBuilt(t, name, idx);
                            final int d = done.incrementAndGet();
                            main.post(() -> {
                                if (gen == matcherGen) matcherLoadDone = d;
                            });
                        }
                    } finally {
                        b.release();
                        latch.countDown();
                    }
                }, tname).start();
            }
            try {
                latch.await();
            } catch (InterruptedException ignore) {
            }
            if (gen != matcherGen) return;
            // 目标都进了匹配器，再把"最近命中"顺序回填：进程重启后第一帧就能优先比对这些
            fm.setRecent(store.recentIndices());
            store.pruneOrbCache();
            final int ready = fm.targetCount();
            final int hitCache = cached.get();
            main.post(() -> {
                if (gen != matcherGen || isFinishing() || isDestroyed()) return;
                matcherLoading = false;
                matcherLoadTotal = 0;
                boolean stale = store.version() != storeVersion;
                if (!stale) matcherStoreVersion = storeVersion;
                if (currentIdx >= store.size()) currentIdx = -1;
                if (analyzer != null) analyzer.setPreferred(currentIdx);
                overlayView.clear();
                smoother.reset();
                lastOkTs = 0;
                tracking = false;
                missFrames = 0;
                refreshGuide();
                Trace.log("Matcher", "重建完成 " + ready + "/" + n + " 缓存命中 " + hitCache);
                if (n == 0) {
                    toast("目标库已清空");
                } else if (ready < n) {
                    // 把差的那几个是谁打出来，否则永远只能看到「个别图片特征不足」
                    StringBuilder sb = new StringBuilder("目标就绪 " + ready + "/" + n);
                    sb.append("，特征不足：");
                    for (int i = 0; i < bad.size() && i < 2; i++) {
                        if (i > 0) sb.append("、");
                        sb.append(bad.get(i));
                    }
                    if (bad.size() > 2) sb.append(" 等 " + bad.size() + " 张");
                    toastLong(sb.toString());
                    Trace.log("Matcher", "重建缺 " + bad.size() + " 个：" + bad);
                }
                // 预热期间又入库/删除/重新加载了目标：补一轮（此时 matcherLoading 已放开）
                if (stale || store.size() != n) main.postDelayed(this::rebuildMatcher, 400);
            });
        }, "rebuild-matcher").start();
    }

    /** 预热顺序：当前选中 → 最近命中 → 其余。常用的目标先可用，不用等整库装完。 */
    private int[] buildLoadOrder(int n) {
        int[] order = new int[n];
        boolean[] used = new boolean[n];
        int k = 0;
        if (currentIdx >= 0 && currentIdx < n && !used[currentIdx]) {
            order[k++] = currentIdx;
            used[currentIdx] = true;
        }
        for (int idx : store.recentIndices()) {
            if (idx >= 0 && idx < n && !used[idx]) {
                order[k++] = idx;
                used[idx] = true;
            }
        }
        for (int i = 0; i < n; i++) {
            if (!used[i]) order[k++] = i;
        }
        return order;
    }

    /** 相册键：打开系统相册多选，选中后直接上传到云端相册 */
    private void openCloudUpload() {
        if (backend == null || !backend.loggedIn()) {
            Dialogs.message(this, "上传到云端", "请先在设置里登录后端账号。", "去设置", "取消", d -> {
                d.dismiss();
                startActivity(new Intent(this, SettingsActivity.class));
            });
            return;
        }
        if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
            multiUploadLauncher.launch(new PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE)
                    .build());
        } else {
            launchPhotoPick();
        }
    }

    /** 本机相册照片选择（系统照片选择器不可用时） */
    private void launchPhotoPick() {
        try {
            Intent i = new Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            photoPickLauncher.launch(i);
        } catch (Throwable t) {
            Log.w(TAG, "photo picker unavailable", t);
            toast("没有可用的相册应用");
        }
    }

    /** 本机相册视频选择（照片选完后再决定要不要带视频） */
    private void launchVideoPick() {
        try {
            Intent i = new Intent(Intent.ACTION_PICK, MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            videoPickLauncher.launch(i);
        } catch (Throwable t) {
            Log.w(TAG, "video picker unavailable", t);
            // 没有视频选择器也要把已选照片传上去
            Uri photo = pendingPhotoUri;
            pendingPhotoUri = null;
            if (photo != null) {
                List<Uri> uris = new ArrayList<>();
                uris.add(photo);
                startCloudUpload(uris);
            }
        }
    }

    /**
     * 上传规则：N 张照片（N≥1）各自成一个作品，视频以后可单独补；
     * 或者「1 张照片 + 1 段视频」。多段视频、多张照片配 1 段视频都会被拒。
     */
    private void startCloudUpload(List<Uri> uris) {
        // 复用 UploadFlow：动态照片拆分、队列回填、目标入库都只维护一份。
        UploadFlow.upload(this, backend, uris, () -> {
            if (matcher != null) rebuildMatcher();
            refreshGuide();
        });
    }

    /** 从本地索引恢复上次选中的目标；索引为空时只刷新提示 */
    private void restoreLibrary() {
        if (matcher == null || store.size() == 0) {
            refreshLibraryState();
            return;
        }
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        int idx = store.indexOfFile(sp.getString(KEY_CUR_FILE, ""));
        currentIdx = idx >= 0 ? idx : -1;
        rebuildMatcher();
    }

    /** 长按相册：目标库列表，可逐个删除或清空 */
    private void showLibrary() {
        final int n = store.size();
        if (n == 0) {
            toast("目标库为空，请先上传或同步作品");
            return;
        }
        String[] items = new String[n + 1];
        for (int i = 0; i < n; i++) {
            items[i] = (i == currentIdx ? "● " : "○ ") + store.name(i);
        }
        items[n] = "清空全部（" + n + "）";
        new AlertDialog.Builder(this)
                .setTitle("目标库")
                .setItems(items, (d, which) -> {
                    if (which == n) confirmClearAll();
                    else confirmDelete(which);
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void confirmClearAll() {
        new AlertDialog.Builder(this)
                .setTitle("清空目标库")
                .setMessage("删除全部 " + store.size() + " 个目标？")
                .setPositiveButton("清空", (d, w) -> {
                    for (int i = store.size() - 1; i >= 0; i--) store.remove(i);
                    currentIdx = -1;
                    setStoredCurrent("");
                    overlayView.clear();
                    smoother.reset();
                    tracking = false;
                    rebuildMatcher();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDelete(final int idx) {
        if (idx < 0 || idx >= store.size()) return;
        new AlertDialog.Builder(this)
                .setTitle("删除目标")
                .setMessage("移除「" + store.name(idx) + "」？")
                .setPositiveButton("删除", (d, w) -> {
                    boolean wasCurrent = idx == currentIdx;
                    store.remove(idx);
                    if (wasCurrent) {
                        currentIdx = -1;
                        setStoredCurrent("");
                        overlayView.clear();
                        smoother.reset();
                        tracking = false;
                    } else if (idx < currentIdx) {
                        currentIdx--;
                    }
                    rebuildMatcher();
                })
                .setNegativeButton("取消", null)
                .show();
    }


    private void setStoredCurrent(String file) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_CUR_FILE, file).apply();
    }

    // ======================= 相机 =======================

    private void ensurePermissionThenCamera() {
        if (matcher == null) return;
        List<String> need = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.CAMERA);
        }
        // Android 7~9 写相册需要存储权限；10+ 走 MediaStore 不需要
        if (Build.VERSION.SDK_INT < 29
                && ContextCompat.checkSelfPermission(this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (need.isEmpty()) {
            startCamera();
        } else {
            permissionLauncher.launch(need.toArray(new String[0]));
        }
    }

    private void startCamera() {
        if (!opencvReady) return;
        if (analysisExecutor == null) analysisExecutor = Executors.newSingleThreadExecutor();

        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                cameraProvider = future.get();
                bindUseCases();
            } catch (Throwable t) {
                Log.e(TAG, "camera provider failed", t);
                statusText.setText("相机启动失败");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void switchCamera() {
        if (cameraProvider == null) return;
        if (capturing || videoRecording || videoStopping) {
            toast("正在拍摄/录像，请稍候再切镜头");
            return;
        }
        frontCam = !frontCam;
        torchOn = false;
        flashBtn.setActive(false);
        bindUseCases();
    }

    private void bindUseCases() {
        // 4:3 是手机传感器的原生比例，比 16:9 多出上下各约 12% 的取景范围。
        // 预览明确要 1920×1440：默认按屏幕尺寸给的流常常只有 720p，取景画面会发虚。
        ResolutionSelector previewRs = new ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(new ResolutionStrategy(new Size(1920, 1440),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build();

        Preview.Builder previewBuilder = new Preview.Builder()
                .setResolutionSelector(previewRs);
        Preview preview = previewBuilder.build();
        previewUseCase = preview;
        preview.setSurfaceProvider(previewView);

        // 旧分析器必须等分析线程把手上的帧跑完再释放：先停用让新帧直接丢弃，
        // 再把 release 排到同一条单线程队列尾部，避免与 decode 竞争 native Mat 导致崩溃
        final TrackerAnalyzer old = analyzer;
        analyzer = null;
        if (old != null) {
            old.stop();
            if (analysisExecutor != null && !analysisExecutor.isShutdown()) {
                analysisExecutor.execute(old::release);
            } else {
                old.release();
            }
        }
        // 分析流只在扫描模式绑定：做识别/跟踪。拍照模式不绑分析流，
        // 避免空跑帧处理；滤镜预览走相机管线本身。
        analyzer = new TrackerAnalyzer(engine, new TrackerAnalyzer.Listener() {
            @Override
            public void onTrack(FeatureMatcher.ScanResult sr) {
                onAnalyzed(sr);
            }
        });
        analyzer.setPreferred(currentIdx);
        applyFilterMode();

        // 分析帧默认只有 640x480，映射到 1080p 屏上 1px 误差会放大成 2~3px，
        // 边框自然“贴不准”。抬到 1280x960：ORB 仍在缩到 640 的低清帧上跑，
        // 高清帧只用于角点亚像素精化和光流跟踪。
        // 拍照模式的分析流只服务滤镜预览，提到 1920×1440 换取更锐的取景画面；
        // 扫描模式还要跑跟踪，维持 1280×960 控制开销
        // 扫描模式：hi 帧本来就是 960 长边，分析流给 1280x960 只是多一次缩放/拷贝；
        // 直接要 960x720（= hi 帧的原生尺寸）省掉这一步，识别精度不变。
        Size analysisSize = scanMode ? new Size(960, 720) : new Size(1920, 1440);
        ResolutionSelector analysisRs = new ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(new ResolutionStrategy(analysisSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build();
        ImageAnalysis.Builder ab = new ImageAnalysis.Builder()
                .setResolutionSelector(analysisRs)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888);
        if (scanMode) {
            // 绑了录像用例时相机常退化成 CONTINUOUS_VIDEO（几乎不主动重新合焦）；
            // 扫描模式显式要"积极往目标上合焦"的 CONTINUOUS_PICTURE。
            try {
                androidx.camera.camera2.interop.Camera2Interop.Extender<
                        androidx.camera.core.ImageAnalysis> ext =
                        new androidx.camera.camera2.interop.Camera2Interop.Extender<>(ab);
                ext.setCaptureRequestOption(
                        android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE,
                        android.hardware.camera2.CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                Trace.log("Cam", "scan interop: AF=CONTINUOUS_PICTURE");
            } catch (Throwable t) {
                Trace.log("Cam", "af interop failed: " + t);
            }
        }
        ImageAnalysis analysis = ab.build();
        analysis.setAnalyzer(analysisExecutor, analyzer);
        analysisUseCase = analysis;

        // 拍摄走最高分辨率 + 画质优先，避免 4:3 小图导致成片糊
        ResolutionSelector shotRs = new ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build();
        if (scanMode) {
            imageCapture = null;            // 扫描模式不绑拍照流：少一路输出，管线更浅
        } else {
        imageCapture = new ImageCapture.Builder()
                .setResolutionSelector(shotRs)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(100)
                .setFlashMode(toImageFlashMode())
                .build();
        }

        // 视频用例：拍摄瞬间同时录一段短片，和照片一起上传（设备不支持时自动降级为纯图片）
        Recorder rec = null;
        VideoCapture<Recorder> vcap = null;
        try {
            if (scanMode) throw new IllegalStateException("scan mode: no recorder");
            rec = new Recorder.Builder()
                    // 动态照片的视频只是叠在目标上的短片：1080p 足够，
                    // 4K 会抢占相机带宽/发热，还可能压低同绑照片的分辨率。
                    // 强制 4:3，与照片同视角/同比例，云端播放不再出现 16:9 裁切。
                    .setAspectRatio(AspectRatio.RATIO_4_3)
                    .setQualitySelector(QualitySelector.from(Quality.FHD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
                    .build();
            vcap = VideoCapture.withOutput(rec);
        } catch (Throwable t) {
            Log.w(TAG, "video capture unavailable", t);
            rec = null; vcap = null;
        }

        try {
            cameraProvider.unbindAll();
            CameraSelector sel = frontCam
                    ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;
            // 按模式组装用例：扫描模式 2 路（预览+分析），拍照模式 2~3 路（预览+拍照[+视频]）
            List<androidx.camera.core.UseCase> ucs = new ArrayList<>();
            ucs.add(preview);
            if (scanMode && analysisUseCase != null) ucs.add(analysisUseCase);
            if (imageCapture != null) ucs.add(imageCapture);
            if (vcap != null) ucs.add(vcap);
            try {
                camera = cameraProvider.bindToLifecycle(this, sel,
                        ucs.toArray(new androidx.camera.core.UseCase[0]));
                recorder = rec;
                videoCapture = vcap;
                videoReady = vcap != null;
            } catch (Throwable t) {
                // 视频这条路不被设备接受时降级成纯图片
                Log.w(TAG, "bind with video failed, fallback", t);
                ucs.remove(vcap);
                camera = cameraProvider.bindToLifecycle(this, sel,
                        ucs.toArray(new androidx.camera.core.UseCase[0]));
                recorder = null;
                videoCapture = null;
                videoReady = false;
            }
            cameraControl = camera.getCameraControl();
            applyScanFpsLock();
            // 6 自由度平面位姿约束需要内参：拿到相机就喂给分析器（fx/宽，分辨率无关）
            if (analyzer != null) {
                try {
                    analyzer.setFocalNorm(CameraIntrinsics.focalNorm(camera.getCameraInfo()));
                } catch (Throwable ignore) {
                }
            }
            proCamera.attach(camera);
            if (proMode) reapplyPro();
            syncCaptureRotation();
            applyFlashMode();
            try {
                androidx.camera.core.ZoomState zs = camera.getCameraInfo().getZoomState().getValue();
                if (zs != null) {
                    minZoom = zs.getMinZoomRatio();
                    maxZoom = zs.getMaxZoomRatio();
                } else {
                    minZoom = 1f;
                    maxZoom = 5f;
                }
            } catch (Throwable ignore) {
                minZoom = 1f;
                maxZoom = 5f;
            }
            baseFocalMm = computeBaseFocalMm(camera);
            zoomRatio = 1f;
            try {
                if (cameraControl != null) cameraControl.setZoomRatio(zoomRatio);
            } catch (Throwable ignore) {
            }
            overlayView.clear();
            smoother.reset();
            lastOkTs = 0;
            buildZoomChips();
            if (shutter != null) shutter.setReady(true);
            Trace.log("Cam", "bound scan=" + (scanMode ? 1 : 0) + " streams=" + ucs.size()
                    + " analysis=" + (analysisUseCase != null ? 1 : 0)
                    + " shot=" + (imageCapture != null ? 1 : 0)
                    + " video=" + (videoReady ? 1 : 0)
                    + " focalMm=" + baseFocalMm + " zoom=[" + minZoom + "," + maxZoom + "]");
            Log.i(TAG, "camera bound 4:3, focalMm=" + baseFocalMm + " zoom=" + minZoom + ".." + maxZoom);
            // 相机就绪后就把预录滚起来（仅拍照模式 + 开了动态照片）
            main.postDelayed(this::startRingRecord, 500);
        } catch (Throwable t) {
            Log.e(TAG, "bind failed", t);
            statusText.setText("相机绑定失败");
            if (shutter != null) shutter.setReady(false);
        }
    }

    /**
     * 当前显示方向。CameraX 的 ImageCapture / VideoCapture / ImageAnalysis 都用它决定
     * 照片 EXIF、视频旋转元数据和分析帧方向；横竖屏切换时必须同步，否则拍出来的
     * 照片/视频会一直是竖的，识别框也会歪。
     */
    private int displayRotation() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Display d = getDisplay();
                if (d != null) return d.getRotation();
            }
        } catch (Throwable ignore) {
        }
        try {
            return getWindowManager().getDefaultDisplay().getRotation();
        } catch (Throwable ignore) {
            return Surface.ROTATION_0;
        }
    }

    /**
     * 预览、分析流、成片统一跟着手机实际朝向走。
     */
    private void syncCaptureRotation() {
        int shotRotation = deviceTargetRotation();
        // 预览和分析流跟 UI 走（锁竖屏 → 0）：这是 AR 追踪一直正确的那个坐标语义。
        // 之前让它们跟着手机姿态转，横持时分析帧的朝向变了，追踪四角就整体错位，
        // 视频贴上去和目标的四角完全对不上。成片方向仍然单独跟手机姿态。
        int uiRotation = displayRotation();
        try {
            if (previewUseCase != null) previewUseCase.setTargetRotation(uiRotation);
        } catch (Throwable ignore) {
        }
        try {
            if (analysisUseCase != null) analysisUseCase.setTargetRotation(uiRotation);
        } catch (Throwable ignore) {
        }
        try {
            if (imageCapture != null) imageCapture.setTargetRotation(shotRotation);
        } catch (Throwable ignore) {
        }
        try {
            if (videoCapture != null) videoCapture.setTargetRotation(shotRotation);
        } catch (Throwable ignore) {
        }
    }

    /**
     * 扫描模式锁帧率。
     *
     * <p>室内自动曝光会把帧间隔拉长到 1/10~1/15 秒，分析流跟着掉到 10fps，追踪就会发飘。
     * 从设备真正支持的 FPS 档里挑一档不低于 30 的（没有就挑上限最高的），运行时下发，
     * 比在 builder 上写死 (30,30) 安全——不支持的机型不会把整个请求打回。</p>
     */
    private void applyScanFpsLock() {
        try {
            if (camera == null || cameraControl == null) return;
            if (!scanMode) {
                // 拍照/录像模式还原相机自己的曝光策略
                androidx.camera.camera2.interop.Camera2CameraControl.from(cameraControl)
                        .setCaptureRequestOptions(
                                new androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
                                        .build());
                return;
            }
            android.util.Range<Integer>[] ranges =
                    androidx.camera.camera2.interop.Camera2CameraInfo.from(camera.getCameraInfo())
                            .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics
                                    .CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges == null || ranges.length == 0) return;
            android.util.Range<Integer> best = null;
            for (android.util.Range<Integer> r : ranges) {
                if (r.getLower() >= 30 && (best == null || r.getUpper() > best.getUpper())) best = r;
            }
            if (best == null) {
                for (android.util.Range<Integer> r : ranges) {
                    if (best == null || r.getUpper() > best.getUpper()) best = r;
                }
            }
            if (best == null) return;
            androidx.camera.camera2.interop.Camera2CameraControl.from(cameraControl)
                    .setCaptureRequestOptions(
                            new androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
                                    .setCaptureRequestOption(
                                            android.hardware.camera2.CaptureRequest
                                                    .CONTROL_AE_TARGET_FPS_RANGE, best)
                                    .build());
            Trace.log("Cam", "scan fps range " + best);
        } catch (Throwable t) {
            Trace.log("Cam", "fps lock failed: " + t);
        }
    }

    /** 重力方向 0/90/180/270 → Surface 旋转常量 */
    private int deviceTargetRotation() {
        switch (deviceRotationDeg) {
            // 实测：恒等映射时横屏成片整体差 180°，重力方向 90° 要用 ROTATION_270
            case 90: return android.view.Surface.ROTATION_270;
            case 180: return android.view.Surface.ROTATION_180;
            case 270: return android.view.Surface.ROTATION_90;
            default: return android.view.Surface.ROTATION_0;
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 录像时方向被锁住；真走到这里也不要动布局，避免录到一半画面重组
        if (videoRecording) return;
        // 旋转后旧的追踪框/叠加视频坐标系已失效，先清掉，再按新方向重排
        stopVideo();
        if (overlayView != null) overlayView.clear();
        if (smoother != null) smoother.reset();
        tracking = false;
        currentIdx = -1;
        missFrames = 0;
        setStoredCurrent("");
        if (analyzer != null) analyzer.setPreferred(-1);
        applyOrientationLayout();
        syncCaptureRotation();
    }

    /** 录像期间锁住当前横竖方向，避免录到一半画面旋转/旋转元数据变化 */
    private void lockRecordingOrientation() {
        try {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LOCKED);
        } catch (Throwable ignore) {
        }
    }

    private void unlockRecordingOrientation() {
        try {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        } catch (Throwable ignore) {
        }
    }

    // ======================= 渲染期位姿预测 =======================

    private void startRenderLoop() {
        if (renderLoop || gyro == null || !gyro.isRunning()) return;
        renderLoop = true;
        Choreographer.getInstance().postFrameCallback(renderCallback);
    }

    private void stopRenderLoop() {
        renderLoop = false;
        predBase = null;
        predBaseRef = null;
        java.util.Arrays.fill(predDelta, 0f);
        lastPredQuad = null;
    }

    /**
     * 视频四边形相对识别框的放大系数（以四边形中心为基准）。
     *
     * <p>用户要求 **1.03**：打印出来的实体照片边缘会露出相机预览（白边/纸边），
     * 视频比框大 3% 正好把这圈边缘盖住。别再改回 1.0（会露边），也别改回 1.05
     * （用户嫌盖得太多）。</p>
     */
    private static final float VIDEO_GROW = 1.03f;
    private final float[] videoQuadBuf = new float[8];
    /** 最后一次「凸」的四边形：凹四边形按 TRIANGLE_STRIP 画会缺一角，宁可用上一帧的位置 */
    private float[] lastDrawQuad;
    /** 当前目标在显示方向上的真实宽高比（叠加视频居中裁切的依据） */
    private float curTargetAspect;

    /** 把识别框四角以中心为基准放大 {@link #VIDEO_GROW} 倍，交给视频叠加层（复用同一缓冲） */
    private float[] grownQuad(float[] q) {
        float cx = (q[0] + q[2] + q[4] + q[6]) * 0.25f;
        float cy = (q[1] + q[3] + q[5] + q[7]) * 0.25f;
        for (int i = 0; i < 4; i++) {
            videoQuadBuf[i * 2] = cx + (q[i * 2] - cx) * VIDEO_GROW;
            videoQuadBuf[i * 2 + 1] = cy + (q[i * 2 + 1] - cy) * VIDEO_GROW;
        }
        return videoQuadBuf;
    }

    /**
     * 四边形是不是凸的。
     *
     * <p>GL 用两个三角形（TRIANGLE_STRIP）铺四边形：凸的时候正好铺满，一旦某个角被平滑/预测
     * 拽到另外三点形成的三角形内部（凹四边形），两个三角形就会互相错开——要么缺一块（纸露出来），
     * 要么糊到纸外面。平滑器逐角钳位移时有可能把形状掰凹，所以画之前必须挡一道。</p>
     */
    private static boolean isConvexQuad(float[] q) {
        int sign = 0;
        for (int i = 0; i < 4; i++) {
            float x0 = q[i * 2], y0 = q[i * 2 + 1];
            float x1 = q[((i + 1) % 4) * 2], y1 = q[((i + 1) % 4) * 2 + 1];
            float x2 = q[((i + 2) % 4) * 2], y2 = q[((i + 2) % 4) * 2 + 1];
            double cross = (x1 - x0) * (y2 - y1) - (y1 - y0) * (x2 - x1);
            int s = cross > 0 ? 1 : -1;
            if (sign == 0) sign = s;
            else if (s != sign) return false;
        }
        return true;
    }

    /**
     * 把四边形交给两个叠加层。
     *
     * <p>平滑后的形状可能被逐角钳位移掰凹，凹四边形用两个三角形画必然缺一块；
     * 这时退回本帧未经平滑的观测值（识别内核已经保证它是凸的），再不行才沿用上一帧。</p>
     */
    private void applyQuadToViews(float[] q, float[] raw, float weight) {
        float[] use = null;
        if (q != null && isConvexQuad(q)) use = q;
        else if (raw != null && isConvexQuad(raw)) use = raw;
        if (use != null) lastDrawQuad = use.clone();
        float[] draw = lastDrawQuad;
        if (draw == null) return;
        overlayView.setQuad(draw.clone(), weight);
        videoGlView.setQuad(grownQuad(draw));
        // 叠加视频的居中裁切按目标真实比例算：用四边形实测边长会随斜视角度漂，
        // 越斜裁得越多（视频像被放大后切掉两侧），而不是跟着照片做透视变形。
        if (curTargetAspect > 0f) videoGlView.setTargetAspect(curTargetAspect);
    }

    /** 预测位移小于 0.3px 就不必重绘，静止时省掉每帧的 invalidate */
    private static boolean movedEnough(float[] q, float[] last) {
        if (last == null) return true;
        for (int i = 0; i < 8; i++) {
            if (Math.abs(q[i] - last[i]) > 0.3f) return true;
        }
        return false;
    }

    /**
     * 每个 vsync 把上一帧位姿按陀螺仪实测转角推到当前时刻。
     * 预测量是"测量"出来的，不是速度外推，因此不会像纯速度预测那样冲过头。
     */
    private void onRenderFrame(long frameTimeNanos) {
        if (!renderLoop || !tracking || predBase == null) {
            renderLoop = false;
            return;
        }
        long nowNs = SystemClock.elapsedRealtimeNanos();
        // 太新（离采集不到 6ms）时预测意义不大，等下一帧
        if (nowNs - predTsNs >= 6_000_000L) {
            float[] q = predictQuad(nowNs);
            if (q != null && isConvexQuad(q) && movedEnough(q, lastPredQuad)) {
                lastPredQuad = q;
                overlayView.setQuad(q, 0.9f);
                // 没在放视频时不必每帧往 GL 线程送坐标
                if (videoPlaying()) videoGlView.setQuad(grownQuad(q));
            }
        }
        Choreographer.getInstance().postFrameCallback(renderCallback);
    }

    /**
     * 预览画面相对"此刻"滞后多少。
     *
     * <p>分析帧端到端延迟 que 里，相机管线那部分是预览同样要付的；
     * 只有灰度转换 + ORB/LK 的耗时（an）是预览不用付的。所以预览滞后 ≈ que - an。
     * 预测必须补到"用户眼前那一帧"：补到 now 会多推一整段摄像机管线，
     * 观感就是视频/边框跑在手前面——这是之前"陀螺仪开了更糟"的真正原因。</p>
     */
    /** 预测补量：直接是"把位姿往前推多少毫秒的手部运动" */
    private long predSpanNs() {
        return Math.max(0, predSpanMs) * 1_000_000L;
    }

    private float[] predictQuad(long nowNs) {
        // 默认关：只补"分析帧时刻 → 预览末帧时刻"这段差，
        // 补到 now 会多推约一帧，观感就是视频比手快（超调）。
        if (!gyroPredict) return null;
        if (gyro == null || !gyro.available() || predBase == null || predRawW <= 0 || predRawH <= 0) {
            return null;
        }
        try {
            if (kUnrot == null) {
                double f = CameraIntrinsics.focalPx(camera == null ? null : camera.getCameraInfo(), predRawW);
                kUnrot = RotationMath.cameraK(f, predRawW / 2.0, predRawH / 2.0);
            }
            long targetNs = predTsNs + predSpanNs();
            if (targetNs <= predTsNs) return null;
            double[] h = gyro.predictionHomography(predTsNs, targetNs, predRot, kUnrot,
                    predRawW, predRawH);
            if (h == null) return null;
            // 帧坐标 -> 视图坐标是"缩放 + 平移"，把预测单应共轭过去
            double[] sv = {predS, 0, predDx, 0, predS, predDy, 0, 0, 1};
            double[] svi = RotationMath.invert3(sv);
            if (svi == null) return null;
            double[] hv = RotationMath.mul3(RotationMath.mul3(sv, h), svi);

            float[] out = new float[8];
            float[] pt = new float[2];
            for (int i = 0; i < 4; i++) {
                if (!Homog.apply(hv, predBase[i * 2], predBase[i * 2 + 1], pt)) return null;
                // 兜底：时间戳错位或陀螺仪异常时，别把画面甩到屏幕外
                if (Math.abs(pt[0] - predBase[i * 2]) > 90
                        || Math.abs(pt[1] - predBase[i * 2 + 1]) > 90) {
                    return null;
                }
                out[i * 2] = pt[0];
                out[i * 2 + 1] = pt[1];
            }
            // 静止时陀螺预测只剩噪声：死区 + 低通，让"静止不抖、运动跟手"
            float maxD = 0f;
            for (int i = 0; i < 8; i++) {
                float d = Math.abs(out[i] - predBase[i]);
                if (d > maxD) maxD = d;
            }
            if (maxD < PRED_DEAD_PX) {
                java.util.Arrays.fill(predDelta, 0f);
                predCx = 0f;
                predCy = 0f;
                return null;
            }
            float a = predBase != predBaseRef ? 1f : PRED_SMOOTH;   // 新基准直接接管
            for (int i = 0; i < 8; i++) {
                predDelta[i] += (out[i] - predBase[i] - predDelta[i]) * a;
                out[i] = predBase[i] + predDelta[i];
            }
            // 诊断：预测把框中心推了多少像素（分轴，用来判断俯仰到底补到了哪个方向）
            predCx = ((out[0] + out[2] + out[4] + out[6])
                    - (predBase[0] + predBase[2] + predBase[4] + predBase[6])) / 4f;
            predCy = ((out[1] + out[3] + out[5] + out[7])
                    - (predBase[1] + predBase[3] + predBase[5] + predBase[7])) / 4f;
            dirPredX = predCx;
            dirPredY = predCy;
            if (gyro != null) gyro.lastRates(predGyro);   // 预测时刻的角速度，别用 HUD 缓存
            predBaseRef = predBase;
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    // ======================= 追踪结果 =======================

    private void onAnalyzed(FeatureMatcher.ScanResult sr) {
        if (paused || !foreground) return;
        if (!scanMode) return;          // 拍照模式不识别：丢弃重启相机时在飞的帧
        long now = SystemClock.elapsedRealtime();
        if (lastFrameTs > 0) {
            float inst = 1000f / Math.max(1, now - lastFrameTs);
            fps = fps <= 0 ? inst : fps * 0.85f + inst * 0.15f;
        }
        lastFrameTs = now;

        // 只保留最新一帧：主线程来不及处理时直接覆盖，避免 Runnable 在主线程队列里堆积
        pendingFrame = sr;
        if (applyScheduled.compareAndSet(false, true)) {
            // 上队首：位姿是"过期就废"的数据，排在 HUD/列表刷新后面等于白算
            main.postAtFrontOfQueue(() -> {
                FeatureMatcher.ScanResult f = pendingFrame;
                long arrived = SystemClock.elapsedRealtime();
                applyScheduled.set(false);
                if (f != null) {
                    f.arriveMs = arrived;
                    applyResult(f);
                }
            });
        }
    }

    private void applyResult(FeatureMatcher.ScanResult sr) {
        // 切回拍照模式时可能还有一帧排在主线程队列里：直接丢弃，别把框画回去
        if (!scanMode) {
            if (overlayView != null) overlayView.clear();
            return;
        }
        final int hitIdx = sr != null ? sr.storeIdx : -1;
        final boolean ok = sr != null && hitIdx >= 0 && sr.result != null && sr.result.ok;
        final int good = ok ? sr.result.goodMatches : 0;
        final int inliers = ok ? sr.result.inliers : 0;
        final int scanned = sr != null ? sr.scanned : 0;
        final int total = sr != null ? sr.total : 0;
        final boolean trackedFrame = sr != null && sr.tracked;
        final int frameW = sr != null ? sr.frameW : 0;
        final int frameH = sr != null ? sr.frameH : 0;
        final long latencyMs = sr != null ? sr.latencyMs : 0;
        final float[] corners = ok ? sr.result.corners.clone() : null;
        // 采集时刻：卡尔曼用它算 dt。原来的"回调到达时刻"混着分析耗时与主线程排队抖动
        final long sampleMs = sr != null && sr.tsMs > 0 ? sr.tsMs : SystemClock.elapsedRealtime();
        final long now = SystemClock.elapsedRealtime();

        // 自动识别：命中即锁定该目标；连续丢失若干帧后释放，回到全库扫描
        if (ok) {
            missFrames = 0;
            if (hitIdx != currentIdx && hitIdx < store.size()) {
                Trace.log("Main", "hit idx=" + hitIdx + " name=" + store.name(hitIdx)
                        + " video=" + store.videoFile(hitIdx) + " remote=" + store.remoteId(hitIdx));
                currentIdx = hitIdx;
                setStoredCurrent(store.file(hitIdx));
                if (analyzer != null) analyzer.setPreferred(hitIdx);
                // 记住这张：下次进识别模式先比对它（落盘在后台线程）
                store.touchRecent(hitIdx);
            }
            if (hitIdx < store.size()) syncVideoFor(hitIdx);
        } else {
            missFrames++;
            if (currentIdx >= 0 && missFrames >= LOST_FRAMES) {
                currentIdx = -1;
                setStoredCurrent("");
                if (analyzer != null) analyzer.setPreferred(-1);
            }
        }

        int vw = overlayView.getWidth();
        int vh = overlayView.getHeight();

        boolean drew = false;
        if (ok && frameW > 0 && frameH > 0 && vw > 0 && vh > 0) {
            if (frontCam) {          // 前置预览是镜像的，分析帧不是，坐标需翻转
                for (int i = 0; i < 4; i++) corners[i * 2] = frameW - corners[i * 2];
            }
            // 竖屏预览 FILL 铺满取景框，横屏预览 FIT 居中（全屏浮层布局），
            // 识别框必须按同样的缩放规则映射，否则会与画面错位
            float s = Math.max(vw / (float) frameW, vh / (float) frameH);
            float dx = (vw - frameW * s) / 2f;
            float dy = (vh - frameH * s) / 2f;
            float[] q = new float[8];
            for (int i = 0; i < 4; i++) {
                q[i * 2] = corners[i * 2] * s + dx;
                q[i * 2 + 1] = corners[i * 2 + 1] * s + dy;
            }
            // 光流跟踪帧位姿连续且稳定，直接给高权重；ORB 命中帧按内点数爬升
            float weight = trackedFrame
                    ? 0.9f
                    : Math.min(1f, Math.max(0.5f, inliers / 50f));
            // 跟踪帧：自适应低通（不做速度外推，所以不会超调），慢速时压掉逐帧抖动
            // 跟踪帧的可信度按内点数给：信号黄/红之间跳时内点少，平滑更重，四角才不会跟着跳
            float quality = Math.min(1f, Math.max(0.25f, inliers / 40f));
            float[] sm = trackedFrame
                    ? smoother.follow(q, quality, sampleMs)
                    : smoother.update(q, weight, sampleMs);
            lastOkTs = now;
            checkPredictDirection(q, sr.arriveMs);
            nudgeFocus(sm, inliers);
            if (sr.targetAspect > 0f) curTargetAspect = sr.targetAspect;
            applyQuadToViews(sm, q, weight);
            if ((quadTrace++ % 20) == 0) {
                // lat : 采集→上屏总延迟；an : 分析耗时；que : 采集→分析回调（相机管线）；
                // post: 回调→主线程执行（主线程排队）。三者相加≈lat，能定位延迟在哪一段
                long capturedToCb = sr.arriveMs > 0 ? sr.arriveMs - sampleMs : -1;
                long postMs = sr.arriveMs > 0 && now > sr.arriveMs ? now - sr.arriveMs : -1;
                Trace.log("Quad", String.format(java.util.Locale.US,
                        "q=[%.0f,%.0f %.0f,%.0f %.0f,%.0f %.0f,%.0f] view=%dx%d"
                                + " fs=%dx%d lat=%d an=%d que=%d post=%d trk=%d pred=%d"
                                + " span=%d dir=%d/%d pd=%.1f,%.1f od=%.1f,%.1f"
                                + " gyro=%.1f,%.1f,%.1f rot=%d"
                                + " dirP=%d/%d dirY=%d/%d fps=%.0f",
                        sm[0], sm[1], sm[2], sm[3], sm[4], sm[5], sm[6], sm[7],
                        videoGlView.getWidth(), videoGlView.getHeight(),
                        frameW, frameH, now - sampleMs, latencyMs,
                        capturedToCb, postMs, trackedFrame ? 1 : 0,
                        gyroPredict ? 1 : 0,
                        predSpanMs,
                        dirSame, dirSame + dirOpposite,
                        predCx, predCy, obsDx, obsDy,
                        predGyro[0] * 57.2958f, predGyro[1] * 57.2958f,
                        predGyro[2] * 57.2958f, sr.rotation,
                        dirSameP, dirTotalP, dirSameY, dirTotalY, fps));
            }
            // 视频正在叠加时把追踪框藏起来，只留画面
            overlayView.setBorderVisible(borderMode != SettingsActivity.BORDER_OFF);
            drew = true;

            // 记录预测基准：渲染循环每帧把它按陀螺仪增量推到上屏时刻
            predBase = sm.clone();
            predTsNs = sampleMs * 1_000_000L;
            predS = s;
            predDx = dx;
            predDy = dy;
            predRawW = sr.rawW;
            predRawH = sr.rawH;
            predRot = sr.rotation;
            kUnrot = null;
            tracking = true;
            startRenderLoop();
        }
        if (!drew) {
            if (smoother.isInited() && now - lastOkTs < HOLD_MS) {
                // 保持期间把叠加视频先收掉（只留框），否则视频会停在原地像卡死
                if (now - lastOkTs > 120 && videoPlaying()) {
                    stopVideo();
                    overlayView.setTexture(null);
                }
                float[] hold = smoother.peek().clone();
                applyQuadToViews(hold, null, 0.5f);   // 短暂丢失保持
                overlayView.setBorderVisible(borderMode != SettingsActivity.BORDER_OFF);
            } else {
                overlayView.clear();
                videoGlView.clearQuad();
                smoother.reset();
                tracking = false;
                stopRenderLoop();
                stopVideo();
            }
        }

        if (!drew) focusWatchdog(now);
        updateVideoGain();
        if (now - lastHudTs > 160) {
            lastHudTs = now;
            int n = matcher == null ? 0 : matcher.targetCount();
            if (!scanMode) {
                refreshScanChip();
            } else if (paused) {
                statusText.setText("已暂停");
                statusText.setTextColor(Color.parseColor("#FBBF24"));
            } else if (matcherLoading) {
                statusText.setText("目标加载 " + matcherLoadDone + "/" + matcherLoadTotal);
                statusText.setTextColor(Color.parseColor("#FBBF24"));
            } else if (n == 0) {
                statusText.setText("目标库为空 · 请先上传或同步作品");
                statusText.setTextColor(Color.parseColor("#99FFFFFF"));
            } else if (tracking && currentIdx >= 0 && currentIdx < store.size()) {
                String extra = "";
                // 只显示真实下载进度；播完一轮回到 0% 是解码循环，不是缓冲，不能显示
                if (videoStreaming && videoProgress >= 0 && videoProgress < 100) {
                    extra = " · 缓冲 " + videoProgress + "%";
                }
                else if (videoMsg != null && !videoMsg.isEmpty()) extra = " · " + videoMsg;
                statusText.setText("自动识别 · " + store.name(currentIdx) + extra
                        + (inliers >= 30 ? "" : " · 信号弱"));
                statusText.setTextColor(inliers >= 30 ? UiKit.OK
                        : (inliers >= 15 ? UiKit.WARN : UiKit.BAD));
            } else {
                statusText.setText("扫描中 · 库内 " + n + " 个目标");
                statusText.setTextColor(Color.parseColor("#99FFFFFF"));
            }
            String nccStr = (sr != null && sr.result != null && sr.result.ncc >= 0)
                    ? String.format(Locale.US, "%.2f", sr.result.ncc) : "--";
            String stages = sr == null ? "" : String.format(Locale.US,
                    "（prep %.1f · orb %.1f · match %.1f · align %.1f ms）",
                    sr.stats.prepMs, sr.stats.orbMs, sr.stats.matchMs, sr.stats.alignMs);
            metricText.setText(String.format(Locale.US,
                    "命中 #%d · 内点 %d · 特征 %d\n本帧扫 %d/%d · %.1f fps%s\n"
                            + "耗时 %d ms%s · 模板 %s · 缩放 %.1f×\n"
                            + "分析帧 %dx%d · 取景框 %dx%d · rot %d",
                    hitIdx, inliers, good, scanned, total, fps,
                    trackedFrame ? " · 跟踪" : " · 重扫", latencyMs, stages, nccStr, zoomRatio,
                    frameW, frameH, vw, vh, sr != null ? sr.rotation : 0));
        }

    }

    // ======================= 云端素材库 =======================

    /** 设置面板：服务器 / 账号 / 云端相册 / 同步 / 拍摄格式 / AI / 清库 */
    /** 命中目标后按需加载它的叠加视频：本地有完整文件直接播，否则边下边播 */
    private void syncVideoFor(final int idx) {
        try {
            syncVideoForInner(idx);
        } catch (Throwable t) {
            Log.w(TAG, "syncVideoFor failed", t);
            videoMsg = "视频播放失败";
        }
    }

    private void syncVideoForInner(final int idx) {
        if (!foreground) return;      // 后台一律不起播
        if (!scanMode) {              // 拍照模式：一律不起播，顺手把可能残留的播放停掉
            stopVideo();
            return;
        }
        if (borderMode == SettingsActivity.BORDER_ONLY) {
            // 仅追踪框（调试）：不叠视频、也不画占位纹理，只留边框判断贴合度
            applyBorderOnly();
            return;
        }
        if (idx < 0 || idx >= store.size()) {
            stopVideo();
            return;
        }
        if (idx == videoIdx && !videoKey.isEmpty()) return;   // 已启动过，别每帧重复解析
        if (idx == videoNoneIdx) return;      // 这条已经确认没有视频，不必每帧再探
        String vf = store.videoFile(idx);
        if (vf != null) {
            File f = new File(vf);
            // 短动图（HEIF 转出的视频）常常不到 1MB，按「能解码就播」判断，别再卡体积阈值
            if (f.exists() && f.length() > 0) {
                playVideo(idx, f);
                return;
            }
        }
        final String rid = store.remoteId(idx);
        if (rid == null || backend == null || !backend.loggedIn()) {
            stopVideo();          // 本地目标：保持占位纹理
            return;
        }
        if (videoIdx == idx && videoOverlay.isPlaying()) return;
        // 同一目标的解析已经在飞：慢网下每帧都排一次队会瞬间打满队列
        if (videoLookupIdx == idx) return;
        videoLookupIdx = idx;
        final int seq = videoLookupSeq.incrementAndGet();
        videoLookup.execute(() -> {
            String vn = null;
            String st = null;
            try {
                vn = backend.videoNameOf(rid);
                if (vn != null) st = backend.statusOf(rid);
            } catch (Throwable t) {
                Log.w(TAG, "remote video lookup failed", t);
                Trace.log("Main", "video lookup failed", t);
            }
            final String fvn = vn;
            final String fst = st;
            main.post(() -> finishRemoteVideo(idx, rid, seq, fvn, fst));
        });
    }

    /** 远端解析结果回主线程处理：起播/提示/静默都要保证只在主线程动状态 */
    private void finishRemoteVideo(final int idx, final String rid, final int seq,
                                   final String vn, final String st) {
        if (seq != videoLookupSeq.get()) return;       // 期间目标已切换或已停止，结果作废
        if (videoLookupIdx == idx) videoLookupIdx = -1;
        if (!foreground) return;
        // 解析在飞时可能已经切回拍照模式：结果作废，不能让视频"漏"出来
        if (!scanMode) {
            videoLookupIdx = -1;
            stopVideo();
            return;
        }
        if (idx < 0 || idx >= store.size()) return;
        if (vn == null || !vn.matches("[A-Za-z0-9._-]+")) {
            // 这条云端记录本身就没有叠加视频：明确告诉用户，而不是静默停在静态贴图上
            stopVideo();
            videoNoneIdx = idx;
            videoIdx = idx;
            videoMsg = "该目标无叠加视频";
            return;
        }
        if ("processing".equalsIgnoreCase(st) && videoMsg.isEmpty()) {
            // 服务端还在转 H.264，先把原始文件流下来，通常机型也能硬解
            videoMsg = "视频转码中";
        }
        String ext = vn.contains(".") ? vn.substring(vn.lastIndexOf('.')) : ".mp4";
        File cache = new File(store.videosDir(), rid + ext);
        playStream(idx, rid, backend.absolute("/f/" + vn), cache);
    }

    /** 边下边播：不必等整段视频下完，解码器读多少播多少；缓存满后直接登记为本地文件 */
    private void playStream(final int idx, final String rid, final String url, final File cache) {
        if (System.currentTimeMillis() < videoRetryAt) return;
        String key = "s:" + rid;
        if (key.equals(videoKey)) return;
        Trace.log("Main", "playStream idx=" + idx + " rid=" + rid);
        videoStreaming = true;
        videoKey = key;
        videoNoneIdx = -1;
        videoIdx = idx;
        videoMsg = "";
        videoProgress = -1;
        VideoOverlay.Source src = VideoOverlay.Source.streaming(url, backend.cookieHeader(), cache, () -> {
            int i = store.indexOfRemote(rid);
            if (i >= 0) store.setVideo(i, cache.getAbsolutePath());
        }, pct -> {
            // 回调在下载线程；只更新 volatile 进度，状态栏在主线程读取
            if (videoIdx == idx) videoProgress = pct;
        });
        // 视频由 GL 层解码直出，OverlayView 只留边框：清掉静态贴图避免盖住
        overlayView.setTexture(null);
        videoGlView.showVideo(true);
        videoGlView.ensureEngine();
        videoGlView.reset();
        // 解码进度不是缓冲进度：不再拿它刷状态栏，否则循环播放会 0%→100% 无限刷
        videoOverlay.play(this, src, msg -> onVideoError(idx, msg), null);
    }

    /** 播放失败：记录提示、进入冷却并恢复静态占位图，避免每帧重建解码器 */
    private void onVideoError(final int idx, final String msg) {
        videoRetryAt = System.currentTimeMillis() + 8000;
        videoProgress = -1;
        videoKey = "";
        if (videoGlView != null) videoGlView.showVideo(false);
        // 「显示追踪框」关闭时任何路径都不能把框放出来；仅追踪框模式只放框、不放占位视频。
        boolean showBorder = borderMode != SettingsActivity.BORDER_OFF;
        if (overlayView != null) overlayView.setBorderVisible(showBorder);
        if (videoIdx != idx) return;
        videoMsg = msg == null ? "视频播放失败" : msg;
        videoIdx = -1;
        if (overlayView != null) {
            overlayView.setTexture(showBorder && borderMode != SettingsActivity.BORDER_ONLY
                    ? placeholderTex : null);
        }
    }

    /**
     * 让叠加视频的亮度和实景对齐。
     *
     * <p>暗环境里相机会自己压暗预览，但叠加的视频是固定曝光的 SDR，看起来就"发亮"、
     * 像贴了张亮纸。这里按分析帧的平均亮度算一个系数（只压不抬，避免亮环境过曝），
     * 再做时间平滑，防止画面忽明忽暗。</p>
     */
    private void updateVideoGain() {
        if (analyzer == null || videoGlView == null || !videoPlaying()) return;
        float luma = analyzer.getSceneLuma();
        if (luma <= 1f) return;
        float target = 118f;                       // 参考亮度：正常室内
        float raw = Math.max(0.35f, Math.min(1f, luma / target));
        // 减光强度调整为原来的 1/3，别把叠加视频压得太黑。
        float g = 1f - (1f - raw) / 3f;
        sceneGain += (g - sceneGain) * 0.06f;
        videoGlView.setBrightness(sceneGain);
    }

    /** 视频确实在出帧（GL/直连都算），此时不画追踪框 */
    private boolean videoPlaying() {
        return videoIdx >= 0 && videoOverlay != null && videoOverlay.isPlaying();
    }

    /** 读「显示追踪框」三态；老版本只有布尔开关，读到就迁移过来 */
    private static int readBorderMode(SharedPreferences sp) {
        if (sp.contains(SettingsActivity.K_BORDER_MODE)) {
            return sp.getInt(SettingsActivity.K_BORDER_MODE, SettingsActivity.BORDER_OFF);
        }
        return sp.getBoolean(K_BORDER_VIDEO, false)
                ? SettingsActivity.BORDER_ON : SettingsActivity.BORDER_OFF;
    }

    /**
     * 「仅追踪框」调试模式：停掉叠加视频、清掉占位纹理，画面里只剩相机预览和识别框。
     * 每帧都会调用，未在播放时开销可忽略。
     */
    private void applyBorderOnly() {
        if (borderMode != SettingsActivity.BORDER_ONLY) return;
        if (videoIdx != -1 || videoPlaying()) stopVideo();
        if (overlayView != null) overlayView.setTexture(null);
    }

    private void playVideo(final int idx, final File f) {
        if (!scanMode) return;          // 拍照模式不叠视频
        if (idx < 0 || idx >= store.size()) return;
        if (System.currentTimeMillis() < videoRetryAt) return;
        // 每帧都会走到这里：同一源只启动一次，播放/失败状态的判定不依赖 isPlaying 时序
        String key = "f:" + f.getAbsolutePath();
        if (key.equals(videoKey)) return;
        Trace.log("Main", "playVideo idx=" + idx + " file=" + f.getName() + " len=" + f.length());
        videoStreaming = false;
        videoKey = key;
        videoNoneIdx = -1;
        videoIdx = idx;
        VideoOverlay.Source src = VideoOverlay.Source.ofFile(f);
        videoMsg = "";
        videoProgress = -1;
        overlayView.setTexture(null);
        videoGlView.showVideo(true);
        videoGlView.ensureEngine();
        videoGlView.reset();
        // 解码进度不是缓冲进度：不再拿它刷状态栏，否则循环播放会 0%→100% 无限刷
        videoOverlay.play(this, src, msg -> onVideoError(idx, msg), null);
    }

    private void stopVideo() {
        videoLookupSeq.incrementAndGet();   // 作废在飞的远端解析
        videoLookupIdx = -1;
        videoProgress = -1;
        videoNoneIdx = -1;
        videoKey = "";
        videoStreaming = false;
        // 直连模式不会自行重绘，离开目标时必须整层隐藏，否则最后一帧会一直挂在相机画面上
        if (videoGlView != null) {
            videoGlView.clearQuad();
            videoGlView.showVideo(false);
        }
        if (overlayView != null) {
            overlayView.setTexture(placeholderTex);
            // 拍照模式下滑个残留的追踪框没有意义；扫描模式保留，交给 applyResult 收尾
            if (!scanMode) overlayView.clear();
            else overlayView.setBorderVisible(borderMode != SettingsActivity.BORDER_OFF);
        }
        if (videoIdx == -1 && !videoOverlay.isPlaying()) return;
        videoOverlay.stop();
        videoIdx = -1;
    }

    /**
     * 陀螺预测方向自检：预测把框往哪边推，下一帧实际观测又往哪边动，
     * 点积为正说明同向（方向正确），为负说明补偿把框推反了。
     * 每 20 帧汇总一次打到 {@code Quad} 行的 dir=同向/总数。
     */
    private void checkPredictDirection(float[] q, long arriveMs) {
        float cx = (q[0] + q[2] + q[4] + q[6]) / 4f;
        float cy = (q[1] + q[3] + q[5] + q[7]) / 4f;
        if (gyroPredict && hasObsCenter) {
            float pdcx = dirPredX, pdcy = dirPredY;
            float odx = cx - lastObsCx, ody = cy - lastObsCy;
            float pm = (float) Math.hypot(pdcx, pdcy), om = (float) Math.hypot(odx, ody);
            if (pm > 1.5f && om > 1.5f) {      // 两边都在真的动，才谈得上方向
                boolean same = pdcx * odx + pdcy * ody > 0f;
                if (same) dirSame++;
                else dirOpposite++;
                // 按本帧主导的角速度轴分开统计
                float gx = Math.abs(predGyro[0]), gy = Math.abs(predGyro[1]);
                if (gx > gy * 1.5f) {
                    dirTotalP++;
                    if (same) dirSameP++;
                } else if (gy > gx * 1.5f) {
                    dirTotalY++;
                    if (same) dirSameY++;
                }
            }
        }
        if (hasObsCenter) {
            obsDx = cx - lastObsCx;
            obsDy = cy - lastObsCy;
        }
        lastObsCx = cx;
        lastObsCy = cy;
        hasObsCenter = true;
    }

    /**
     * 扫描模式的「对焦看门狗」：没认出目标时把钉住的对焦区域松开，让相机重新走一遍对焦行程。
     *
     * <p>{@link #nudgeFocus()} 会把 AF 区域钉在目标框上（为了拉开距离时优先往目标对焦），
     * 但目标一旦因为"拉远了、糊了"而认不出来，就没有任何东西再去更新对焦——镜头会一直停在
     * 上一段距离上，越看越糊，越糊越认不出，锁死在那儿。这里在连续 0.9s 没有命中时
     * {@code cancelFocusAndMetering()}：AF 区域被清掉后相机会回到默认的连续对焦，
     * 自己重新扫一遍对焦范围，通常一两秒内就能把拉远后的画面拉回清晰。</p>
     */
    private void focusWatchdog(long now) {
        if (!scanMode || cameraControl == null) return;
        if (now - lastOkTs < 900) return;                 // 有目标的时候交给 nudgeFocus
        if (now - lastFocusKickMs < 1200) return;
        lastFocusKickMs = now;
        try {
            cameraControl.cancelFocusAndMetering();
            Trace.log("Focus", "watchdog: 松开对焦区域，等待连续对焦重新合焦");
        } catch (Throwable t) {
            Trace.log("Focus", "watchdog failed: " + t);
        }
    }

    /**
     * 把 AF/AE 测光点钉在被识别出的目标框上。
     *
     * <p>相机默认的连续对焦只保证"画面里有东西合焦"，远景卡片占比很小，
     * 常常一直锁在近处的桌面上——识别距离就上不去。这里按框中心 + 两个对角
     * 各给一个测光点（CameraX 最多 3 个），周期性重申一次，
     * 让相机持续往目标那边拉对焦。</p>
     */
    private void nudgeFocus(float[] q, int inliers) {
        if (cameraControl == null || previewView == null || q == null || q.length < 8) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastTargetFocusMs < FOCUS_RENUDGE_MS) return;
        lastTargetFocusMs = now;
        try {
            float cx = (q[0] + q[2] + q[4] + q[6]) / 4f;
            float cy = (q[1] + q[3] + q[5] + q[7]) / 4f;
            // 框在 overlayView 坐标系，它和 previewView 同尺寸同位置，可以直接拿来测光
            androidx.camera.core.MeteringPointFactory f = previewView.getMeteringPointFactory();
            FocusMeteringAction act = new FocusMeteringAction.Builder(
                    f.createPoint(cx, cy),
                    FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                    // 两个对角只参与 AF：AE 全铺开会让整幅预览跟着目标亮度来回变
                    .addPoint(f.createPoint(q[0], q[1]), FocusMeteringAction.FLAG_AF)
                    .addPoint(f.createPoint(q[4], q[5]), FocusMeteringAction.FLAG_AF)
                    .setAutoCancelDuration(4, TimeUnit.SECONDS)
                    .build();
            cameraControl.startFocusAndMetering(act);
            Trace.log("Focus", "target=" + (int) cx + "," + (int) cy
                    + " w=" + (int) (q[2] - q[0]) + " inliers=" + inliers);
        } catch (Throwable t) {
            Log.w(TAG, "target focus failed", t);
        }
    }

    private static Bitmap scaleTo(Bitmap src, int maxSide) {
        float s = maxSide / (float) Math.max(src.getWidth(), src.getHeight());
        if (s >= 1f) return src;
        try {
            return Bitmap.createScaledBitmap(src,
                    Math.max(2, Math.round(src.getWidth() * s)),
                    Math.max(2, Math.round(src.getHeight() * s)), true);
        } catch (Throwable t) {
            return src;
        }
    }

    private static Bitmap decodeFile(File f, int maxSide) {
        return ImageKit.decodeSampledOriented(f, maxSide);
    }


    // ======================= 拍摄 =======================

    // ---- 长按快门录像 ----

    /** 100ms 一次的录像计时器：推进按钮进度 + 上方时间文字，到 20 秒自动停止 */
    private final Runnable videoTick = new Runnable() {
        @Override
        public void run() {
            if (!videoRecording) return;
            long elapsed = Math.min(VIDEO_MAX_MS,
                    SystemClock.elapsedRealtime() - videoRecordStartTs);
            updateRecordingUi(elapsed);
            if (videoRecording && elapsed >= VIDEO_MAX_MS) {
                stopVideoRecording(true);
            } else if (videoRecording) {
                main.postDelayed(this, VIDEO_TICK_MS);
            }
        }
    };

    /** CameraX Finalize 超时兜底：不让界面一直停在「录像中」 */
    private final Runnable videoFinalizeFallback = new Runnable() {
        @Override
        public void run() {
            if (videoSaveHandled || !videoStopping) return;
            Log.w(TAG, "video finalize timeout");
            File f = videoRecordFile;
            handleVideoFinalized(f, f != null && f.length() > 0);
        }
    };

    /**
     * 长按快门开始录像。Recorder 与照片的 UseCase 同绑，固定 4:3、1080p，
     * 因此成片比例与照片一致；已授权麦克风时录环境音。
     *
     * @return false 表示没起来，ShutterButton 会吞掉这次手势，避免再拍一张
     */
    @SuppressLint("MissingPermission")   // 上方 hasMicPermission 已显式检查，并整体 try/catch
    private boolean startVideoRecording() {
        if (videoRecording || videoStopping) {
            toast("正在录像，请稍候");
            return false;
        }
        if (capturing) {
            toast("正在拍摄，请稍候");
            return false;
        }
        if (recorder == null || !videoReady) {
            toast("当前设备不支持录像");
            return false;
        }
        if (!hasMicPermission()) {
            toast("录像需要麦克风权限，请授权后再长按");
            try {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
            } catch (Throwable ignore) {
            }
            return false;
        }
        File dir = new File(getFilesDir(), "videos");
        if (!dir.exists() && !dir.mkdirs()) {
            toast("存储不可用");
            return false;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                .format(new Date());
        File out = new File(dir, "AR_VID_" + stamp + ".mp4");
        // 先按当前屏幕方向同步一次，再锁住横竖方向：录到一半旋转会让视频元数据错乱
        syncCaptureRotation();
        lockRecordingOrientation();
        videoRatio = captureRatio;
        videoLandscape = deviceLandscape;
        videoRecordFile = out;
        videoLut = currentLut();          // 开录那一刻的滤镜，收尾转码时烘焙进画面
        videoRecordStartTs = SystemClock.elapsedRealtime();
        videoRecordedMs = 0;
        videoAutoStopped = false;
        videoSaveHandled = false;
        videoStopping = false;
        videoRecording = true;
        paused = true;                       // 录制时冻结追踪框，成片只拍环境
        // 录像期间关闭目标识别：不做特征扫描，清掉目标叠加层/取景框，状态栏让给时间
        if (analyzer != null) {
            analyzer.setPreferred(-1);
            analyzer.setPaused(true);
        }
        stopVideo();
        overlayView.clear();
        videoGlView.clearQuad();
        smoother.reset();
        tracking = false;
        currentIdx = -1;
        missFrames = 0;
        setStoredCurrent("");
        if (viewfinder != null) viewfinder.setVisibility(View.GONE);
        if (metricRow != null) metricRow.setVisibility(View.GONE);
        updateRecordingUi(0);
        main.removeCallbacks(videoTick);
        main.postDelayed(videoTick, VIDEO_TICK_MS);
        // 动态照片的预录可能正在跑：CameraX 同一时刻只允许一段录制，
        // 得先让它 Finalize 再开长按录像，否则 start 会直接抛异常
        startVideoRecordingNow(out);
        return true;
    }

    /** 真正把长按录像的录制请求发下去（必要时先等预录收尾） */
    @SuppressLint("MissingPermission")
    private void startVideoRecordingNow(File out) {
        Runnable begin = () -> {
            if (!videoRecording) return;            // 等预录收尾的这段时间里已经松手/退后台
            try {
                FileOutputOptions fo = new FileOutputOptions.Builder(out).build();
                PendingRecording pr = recorder.prepareRecording(this, fo);
                pr = pr.withAudioEnabled();         // 环境音；权限已在上方确认
                videoRecordingHandle = pr.start(ContextCompat.getMainExecutor(this), event -> {
                    if (event instanceof VideoRecordEvent.Finalize) {
                        VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) event;
                        handleVideoFinalized(out, !fin.hasError());
                    }
                });
                main.removeCallbacks(videoFinalizeFallback);
                main.postDelayed(videoFinalizeFallback, 6000);
            } catch (Throwable t) {
                Log.w(TAG, "start video failed", t);
                videoRecording = false;
                videoRecordingHandle = null;
                videoRecordFile = null;
                videoStopping = false;
                paused = false;
                if (analyzer != null) analyzer.setPaused(false);
                unlockRecordingOrientation();
                main.removeCallbacks(videoTick);
                resetRecordingUi();
                if (shutter != null) shutter.setRecording(false);
                toast("录像启动失败");
                main.postDelayed(this::startRingRecord, 400);
            }
        };
        if (ringMode || activeRecording != null) stopRingThen(begin);
        else begin.run();
    }

    private boolean hasMicPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 松手 / 到 20 秒：停止录像，保存交给 CameraX Finalize 回调 */
    private void stopVideoRecording(boolean auto) {
        if (!videoRecording || videoStopping) return;
        videoRecordedMs = Math.max(1, Math.min(VIDEO_MAX_MS,
                SystemClock.elapsedRealtime() - videoRecordStartTs));
        videoAutoStopped = auto;
        videoStopping = true;
        videoRecording = false;
        main.removeCallbacks(videoTick);
        paused = false;
        if (analyzer != null) analyzer.setPaused(false);
        resetRecordingUi();
        if (shutter != null) shutter.setRecording(false);

        Recording rec = videoRecordingHandle;
        if (rec == null) {
            handleVideoFinalized(videoRecordFile, false);
            return;
        }
        try {
            rec.stop();
        } catch (Throwable t) {
            Log.w(TAG, "stop video failed", t);
            videoRecordingHandle = null;
            handleVideoFinalized(videoRecordFile, false);
            return;
        }
        main.removeCallbacks(videoFinalizeFallback);
        main.postDelayed(videoFinalizeFallback, 6000);
    }

    /** CameraX Finalize 后统一收尾：恢复界面、视频写系统相册 */
    private void handleVideoFinalized(File out, boolean ok) {
        if (videoSaveHandled) return;
        videoSaveHandled = true;
        main.removeCallbacks(videoTick);
        main.removeCallbacks(videoFinalizeFallback);
        videoRecording = false;
        videoStopping = false;
        videoRecordingHandle = null;
        videoRecordFile = null;
        paused = false;
        unlockRecordingOrientation();
        if (analyzer != null) analyzer.setPaused(false);
        resetRecordingUi();
        if (shutter != null) {
            shutter.setRecording(false);
            shutter.setReady(true);
        }

        final long duration = videoRecordedMs > 0 ? videoRecordedMs
                : Math.max(0, Math.min(VIDEO_MAX_MS,
                SystemClock.elapsedRealtime() - videoRecordStartTs));
        final boolean auto = videoAutoStopped;
        if (!ok || out == null || !out.exists() || out.length() == 0) {
            if (out != null && out.exists()) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
            }
            toast("视频保存失败");
            main.postDelayed(this::startRingRecord, 400);
            return;
        }
        // 录像结束，恢复动态照片的预录
        main.postDelayed(this::startRingRecord, 400);
        // 有滤镜时成片要重编码一遍才能把 LUT 烘焙进去，给个提示免得以为没反应
        if (videoLut != null) toast("正在把滤镜应用到视频，请稍候…");
        new Thread(() -> {
            final File cropped = VideoCrop.crop(this, out, videoRatio, videoLandscape,
                    videoLut, 0L);
            final boolean saved = saveVideoToGallery(cropped) != null;
            main.post(() -> {
                if (!saved) {
                    toast("视频已存本地，写入相册失败");
                } else if (auto) {
                    toast("已拍摄视频（20 秒上限），已保存到相册");
                } else {
                    toast("已拍摄视频，已保存到相册");
                }
                Trace.log("Main", "video saved duration=" + duration);
            });
        }, "video-save").start();
    }

    /** 录制中：按钮绿色进度 + 顶栏时间（直接占用「扫描中 · 库内 N 个目标」的位置） */
    private void updateRecordingUi(long elapsedMs) {
        long clamped = Math.max(0, Math.min(VIDEO_MAX_MS, elapsedMs));
        if (statusText != null) {
            long totalSec = VIDEO_MAX_MS / 1000;
            long sec = clamped / 1000;
            statusText.setText(String.format(Locale.US, "● %02d:%02d / %02d:%02d",
                    sec / 60, sec % 60, totalSec / 60, totalSec % 60));
            statusText.setTextColor(Color.WHITE);
        }
        if (shutter != null) {
            shutter.setRecordProgress(VIDEO_MAX_MS <= 0 ? 0f : clamped / (float) VIDEO_MAX_MS);
        }
    }

    /** 退出录像态：按钮进度归零，恢复顶栏扫描文字、取景角标和识别 */
    private void resetRecordingUi() {
        if (shutter != null) shutter.setRecordProgress(0f);
        if (metricRow != null) metricRow.setVisibility(metricsOpen ? View.VISIBLE : View.GONE);
        refreshGuide();
    }

    /**
     * 按下快门的即时反馈：取景框黑一下 + 快门按钮变暗，两者同时开始、同时结束。
     * 真正的保存/合成都在后台继续，不再让按钮"暗到保存完"（那要一秒多）。
     */
    private void flashShutterFeedback() {
        if (shotFlash != null) shotFlash.setVisibility(View.VISIBLE);
        if (shutter != null) shutter.setReady(false);
        main.postDelayed(() -> {
            if (shotFlash != null) shotFlash.setVisibility(View.GONE);
            if (shutter != null) shutter.setReady(true);
        }, SHOT_FLASH_MS);
    }

    /** 快门：高质量拍一张 JPEG；开启动态照片时同时录一段短视频，合成动态照片存相册并上传云端 */
    private void takePhotoAsTarget() {
        if (videoRecording || videoStopping) {
            toast("正在录像，请稍候");
            return;
        }
        if (capturing) {
            toast("正在拍摄，请稍候");
            return;
        }
        if (imageCapture == null) {
            toast("相机未就绪");
            return;
        }
        if (matcher == null) {
            toast("识别引擎初始化中，请稍候");
            return;
        }
        File dir = new File(getCacheDir(), "shots");
        if (!dir.exists() && !dir.mkdirs()) {
            toast("存储不可用");
            return;
        }
        // 照片/动态照片的短片按按下快门时的方向保存；锁住方向避免 2.6 秒录制期间被旋转打断
        lockRecordingOrientation();
        shotRatio = captureRatio;
        shotLandscape = deviceLandscape;
        capturing = true;
        paused = true;                       // 拍摄瞬间冻结追踪，避免框抖动
        flashShutterFeedback();              // 黑闪 + 快门变暗，100ms 后一起恢复

        final long ts = System.currentTimeMillis();
        lastShotTs = ts;
        recordFile = null;
        clipTrimStartMs = 0;
        clipStillMs = 0;
        clipFromRing = false;
        if (captureMotion) {
            if (ringMode && activeRecording != null) {
                // 预录段一直在跑：按下快门只是在这段里做个记号，
                // 成片要往前截 PREROLL_MS，所以记下快门在这段里的偏移
                long at = Math.max(0, ts - ringStartWall);
                clipFromRing = true;
                clipTrimStartMs = Math.max(0, at - PREROLL_MS);
                clipStillMs = Math.max(0, at - clipTrimStartMs);
                Trace.log("Shot", "ring at=" + at + " trim=" + clipTrimStartMs
                        + " still=" + clipStillMs);
            } else {
                // 预录没起来（刚进相机/设备不支持）：退回「按下才开始录」的老路径
                startClipRecord(ts);
            }
        }
        // CameraX 1.3.4 的 ImageCapture 只输出 JPEG；文件名写 .heic 会得到
        // “JPEG 内容 + HEIC 扩展名/MIME”的假 HEIC，系统相册不识别动态照片，
        // 照片选择器也常因 MIME 与内容不符而缩略图失败。这里固定写 .jpg。
        shoot(new File(dir, "cap_" + ts + ".jpg"), ts);
    }

    /** 实际按一次快门 */
    private void shoot(File out, long ts) {
        if (imageCapture == null) {          // 扫描模式没有拍照流
            capturing = false;
            paused = false;
            if (shutter != null) shutter.setReady(true);
            toast("扫描模式下不能拍照");
            return;
        }
        ImageCapture.OutputFileOptions opt =
                new ImageCapture.OutputFileOptions.Builder(out).build();
        imageCapture.takePicture(opt, ContextCompat.getMainExecutor(this),
                new ImageCapture.OnImageSavedCallback() {
                    @Override
                    public void onImageSaved(ImageCapture.OutputFileResults res) {
                        // JPEG 已经落盘、相机这一张就拍完了：静态拍照立刻放开快门，
                        // 解码/EXIF 归一/入库都在后台继续，这样手快点就能连拍。
                        // （动态照片还要等短片收尾，共享的快门状态不能提前放）
                        if (!captureMotion) {
                            capturing = false;
                            paused = false;
                            if (shutter != null) shutter.setReady(true);
                        }
                        if (!captureMotion) {
                            // 静态拍照没有短片要等，JPEG 落盘就立刻收尾；以前也等 2.6s，
                            // 连拍时相册要过好几秒才出现照片。
                            stopClipRecord(0, () -> finishCapture(out, ts));
                        } else {
                            // 动态照片：按下快门后再录 POSTROLL_MS 就收；兜底路径凑满 RECORD_MS
                            long el = System.currentTimeMillis() - ts;
                            long total = clipFromRing ? POSTROLL_MS : RECORD_MS;
                            long delay = Math.max(0, total - el);
                            main.postDelayed(() -> stopClipRecord(6000, () -> finishCapture(out, ts)), delay);
                        }
                    }

                    @Override
                    public void onError(ImageCaptureException e) {
                        Log.w(TAG, "capture failed " + out.getName(), e);
                        stopClipRecord(0, null);
                        capturing = false;
                        paused = false;
                        unlockRecordingOrientation();
                        if (shutter != null) shutter.setReady(true);
                        toast("拍摄失败：" + e.getMessage());
                    }
                });
    }

    /** 开始录一段短视频（无视频用例时静默跳过，后续由服务端生成推近视频） */
    private void startClipRecord(long ts) {
        recordFile = null;
        recordStartTs = ts;
        if (!videoReady || recorder == null) return;
        File dir = new File(getFilesDir(), "clips");
        if (!dir.exists() && !dir.mkdirs()) return;
        final File out = new File(dir, "clip_" + ts + ".mp4");
        try {
            FileOutputOptions fo = new FileOutputOptions.Builder(out).build();
            PendingRecording pr = recorder.prepareRecording(this, fo);
            activeRecording = pr.start(ContextCompat.getMainExecutor(this), event -> {
                if (event instanceof VideoRecordEvent.Start) {
                } else if (event instanceof VideoRecordEvent.Finalize) {
                    activeRecording = null;
                    VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) event;
                    if (fin.hasError()) {
                        Log.w(TAG, "clip finalize error " + fin.getError());
                        recordFile = null;
                    } else if (fin.getOutputResults().getOutputUri() != null) {
                        recordFile = out;
                    } else if (out.exists() && out.length() > 0) {
                        recordFile = out;
                    }
                    runPendingFinish();
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "start clip failed", t);
            activeRecording = null;
        }
    }

    // ---------------- 动态照片预录（按下快门之前的 1.5 秒） ----------------

    /** 现在能不能让预录跑起来 */
    private boolean ringEligible() {
        return captureMotion && !scanMode && videoReady && recorder != null
                && foreground && !videoRecording && !videoStopping
                && activeRecording == null;
    }

    /**
     * 起一段预录。到 RING_MAX_MS 会被 CameraX 自己收尾，回调里立刻接下一段，
     * 这样取景期间始终握着最近这一段的画面，按下快门就能往前截。
     */
    private void startRingRecord() {
        if (!ringEligible() || ringMode) return;
        File dir = new File(getCacheDir(), "ring");
        if (!dir.exists() && !dir.mkdirs()) return;
        pruneRing(dir);
        final long ts = System.currentTimeMillis();
        final File out = new File(dir, "ring_" + ts + ".mp4");
        try {
            FileOutputOptions fo = new FileOutputOptions.Builder(out)
                    .setDurationLimitMillis(RING_MAX_MS)
                    .build();
            ringMode = true;
            ringStartWall = ts;
            PendingRecording pr = recorder.prepareRecording(this, fo);
            activeRecording = pr.start(ContextCompat.getMainExecutor(this), event -> {
                if (event instanceof VideoRecordEvent.Start) {
                    // 编码真正开始的时间才是短视频的第 0 帧，用它算快门偏移更准
                    if (ringMode) ringStartWall = System.currentTimeMillis();
                } else if (event instanceof VideoRecordEvent.Finalize) {
                    onRingFinalize(out, (VideoRecordEvent.Finalize) event);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "start ring failed", t);
            ringMode = false;
            activeRecording = null;
        }
    }

    /** 预录段收尾：有快门在等就交片，否则丢弃并续下一段 */
    private void onRingFinalize(File out, VideoRecordEvent.Finalize fin) {
        activeRecording = null;
        boolean hadShot = pendingFinish != null;
        Runnable yield = ringYield;
        ringYield = null;
        ringMode = false;
        ringStartWall = 0;
        if (yield != null) {
            // 让位给长按录像：这段直接扔掉，立刻把录制权交出去
            //noinspection ResultOfMethodCallIgnored
            if (out.exists()) out.delete();
            yield.run();
            return;
        }
        if (hadShot) {
            if (fin.hasError()) {
                Log.w(TAG, "ring finalize error " + fin.getError());
                recordFile = null;
            } else {
                recordFile = out;
            }
            runPendingFinish();
            // 拍摄流程还要处理照片/转码，这里只负责把取景期的预录接上
            main.postDelayed(this::startRingRecord, 200);
            return;
        }
        // 时长上限自己收尾：这段没有快门，直接扔掉，马上接一段新的
        //noinspection ResultOfMethodCallIgnored
        if (out.exists()) out.delete();
        if (ringEligible()) main.postDelayed(this::startRingRecord, 80);
    }

    /** 清掉上次进程被杀死时留下的预录残片（超过 5 分钟就没有回溯价值了） */
    private void pruneRing(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        long cut = System.currentTimeMillis() - 5 * 60_000L;
        for (File f : fs) {
            if (f != null && f.isFile() && f.lastModified() < cut) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /** 停掉预录并丢弃这段（切后台、进扫描模式、长按录像、关掉动态照片时） */
    private void stopRingDiscard() {
        if (!ringMode) return;
        Recording rec = activeRecording;
        ringMode = false;
        ringStartWall = 0;

        // 快门后的 Finalize 窗口里可能已经有照片在等短片（pendingFinish）。
        // 这时不能把它清掉：onPause/进设置/进扫描会走到这里，清掉就会丢静帧，
        // 并且 capturing 永远不回位、快门一直停在“正在拍摄”。交片优先于丢预录。
        if (pendingFinish != null) {
            if (rec == null) {
                activeRecording = null;
                runPendingFinish();
                return;
            }
            try {
                rec.stop();
            } catch (Throwable t) {
                Log.w(TAG, "stop ring (pending) failed", t);
                activeRecording = null;
                runPendingFinish();
                return;
            }
            // Finalize 万一不来，不能让拍照流程永远等下去。
            main.postDelayed(() -> {
                if (pendingFinish != null) {
                    activeRecording = null;
                    runPendingFinish();
                }
            }, 2500);
            return;
        }

        pendingFinish = null;
        if (rec == null) return;
        try {
            rec.stop();          // 没有快门在等：Finalize 里走丢弃分支
        } catch (Throwable t) {
            Log.w(TAG, "stop ring failed", t);
            activeRecording = null;
        }
    }

    /** 停掉预录，等它的 Finalize 回调之后再执行 next（把录制权让给长按录像） */
    private void stopRingThen(Runnable next) {
        Recording rec = activeRecording;
        if (!ringMode || rec == null) {
            if (next != null) next.run();
            return;
        }
        ringMode = false;
        ringStartWall = 0;
        ringYield = next;
        try {
            rec.stop();
        } catch (Throwable t) {
            Log.w(TAG, "stop ring failed", t);
            activeRecording = null;
            ringYield = null;
            if (next != null) next.run();
            return;
        }
        // Finalize 万一不来，也不能把长按录像卡死：1.2 秒后强制续上
        main.postDelayed(() -> {
            Runnable r = ringYield;
            if (r == null) return;
            Log.w(TAG, "ring finalize timeout, yield anyway");
            ringYield = null;
            activeRecording = null;
            r.run();
        }, 1200);
    }

    private volatile Runnable pendingFinish;
    private Recording activeRecording;

    /**
     * 停止录像并在 Finalize 回调后继续；timeoutMs<=0 表示不等待（失败/取消路径）。
     */
    private void stopClipRecord(long timeoutMs, Runnable after) {
        pendingFinish = after;
        Recording rec = activeRecording;
        if (rec == null) {
            ringMode = false;
            ringStartWall = 0;
            runPendingFinish();
            return;
        }
        try {
            rec.stop();
        } catch (Throwable t) {
            Log.w(TAG, "stop clip failed", t);
            activeRecording = null;
            ringMode = false;
            ringStartWall = 0;
            runPendingFinish();
            return;
        }
        if (timeoutMs > 0) {
            main.postDelayed(() -> {
                if (pendingFinish != null) {
                    Log.w(TAG, "clip finalize timeout");
                    activeRecording = null;
                    ringMode = false;
                    ringStartWall = 0;
                    runPendingFinish();
                }
            }, timeoutMs);
        }
    }

    private void runPendingFinish() {
        Runnable r = pendingFinish;
        if (r == null) return;
        pendingFinish = null;
        main.post(r);
    }

    /**
     * 收尾：解码校验 → 原图存系统相册 + 写入待上传队列。
     *
     * <p>不在这里加入目标库：本地目标库只收「已上传到云端」的作品，
     * 否则拍一张就多一个目标，数量很快超过云端作品数。上传成功后由
     * {@link TargetSync#addUploaded} 入库。
     */
    private void finishCapture(File photo, long ts) {
        final File clip = recordFile;
        // 预录段：成片要裁掉快门之前多录的头部，静态帧位置也跟着变
        final long trimMs = clipFromRing ? clipTrimStartMs : 0L;
        final long stillUs = (clipFromRing ? clipStillMs : 0L) * 1000L;
        // 照片和短片用同一张 LUT：中途换滤镜不会导致成片和动态照片颜色不一致
        final LutFilter lut = currentLut();
        // 按文件头判断真实格式：CameraX 实际输出 JPEG，不能信扩展名
        final String kind = UploadKit.kindOf(photo);
        // 只做 bounds 探测判断能不能解，不再先解一张 2400px；normalizeCapture 需要时才解一次。
        final boolean decodable = isDecodable(photo);
        if (shotFinishExecutor.isShutdown()) return;
        shotFinishExecutor.execute(() -> {
            try {
            File saved = persistCapture(photo, ts, kind);
            // 新拍照片统一把 EXIF 方向“烧”进像素并清掉 EXIF：
            // 系统相册、云端、目标库、视频叠加都按同一方向显示。
            saved = normalizeCapture(saved, shotRatio, shotLandscape, lut);
            final File clipSaved = persistClip(clip, lut, trimMs);
            File motion = null;
            if (saved != null && clipSaved != null) {
                File dir = new File(getCacheDir(), "motion");
                if (dir.exists() || dir.mkdirs()) {
                    motion = MotionPhoto.embed(this, saved, clipSaved,
                            new File(dir, saved.getName()), stillUs);
                }
            }
            final boolean hasMotion = motion != null;
            final File savedForQueue = saved;
            if (saved != null) {
                saveToGallery(hasMotion ? motion : saved, kind);
            }
            if (motion != null) {
                //noinspection ResultOfMethodCallIgnored
                motion.delete();
            }
            main.post(() -> {
                if (!decodable) {
                    if (ts == lastShotTs) {
                        capturing = false;
                        paused = false;
                        unlockRecordingOrientation();
                        if (shutter != null) shutter.setReady(true);
                    }
                    toast("拍摄失败，请重试");
                    return;
                }
                String vf = (clipSaved != null) ? clipSaved.getAbsolutePath() : null;
                // 连拍时可能有更新的一张还在拍：只有"最后这一张"才允许收尾这组状态
                if (ts == lastShotTs) {
                    capturing = false;
                    paused = false;
                    unlockRecordingOrientation();
                    if (shutter != null) shutter.setReady(true);
                }
                CaptureQueue.Entry e = new CaptureQueue.Entry();
                e.photoName = savedForQueue != null ? savedForQueue.getName() : photo.getName();
                e.photoPath = savedForQueue != null
                        ? savedForQueue.getAbsolutePath() : photo.getAbsolutePath();
                e.videoPath = vf;
                e.ts = ts;
                if (captureQueue != null) captureQueue.add(e);
                if (hasMotion) {
                    toastLong("已拍摄动态照片，可在系统相册中编辑封面后上传");
                }
                refreshGuide();
            });
            } catch (Throwable t) {
                // 12MP+滤镜/裁剪的异常不能把 capturing 卡死；OOM 也走这里回收按钮。
                Log.e(TAG, "photo finish failed", t);
                Trace.log("Shot", "finish failed: " + t);
                main.post(() -> {
                    if (ts == lastShotTs) {
                        capturing = false;
                        paused = false;
                        unlockRecordingOrientation();
                        if (shutter != null) shutter.setReady(true);
                    }
                    toast("照片处理失败，请重试");
                });
            }
        });
    }

    /** 不解全图，只读边界判断文件是否可解码；避免连拍时为“判空”多解一张大图。 */
    private static boolean isDecodable(File f) {
        if (f == null || !f.isFile() || f.length() == 0) return false;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try {
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        } catch (Throwable t) {
            return false;
        }
        return o.outWidth > 0 && o.outHeight > 0;
    }

    /** 把非 Normal 的 EXIF 方向物理旋转进像素；无旋转时原样返回，不重编码 */
    /**
     * 把 EXIF 方向烧进像素，并按拍摄比例中心裁剪；两件事都不需要就直接返回原文件，
     * 避免无谓的二次 JPEG 压缩。
     */
    /** 专业模式下改过色温或红绿 = 手动白平衡（走数字 LUT，不碰相机 AWB） */
    private boolean wbManual() {
        return proMode && (proWbKelvin != null || proTint != 0);
    }

    /** 白平衡增益表（相对 5500K 中性） */
    private LutFilter wbLut() {
        if (!wbManual()) return null;
        float[] g = ProCamera.wbGains(proWbKelvin == null ? 5500 : proWbKelvin, proTint);
        return LutFilter.fromGains(g[0], g[1], g[2]);
    }

    /** 当前要套的颜色表：白平衡与滤镜复合，三者共用同一个出口 */
    private LutFilter currentLut() {
        LutFilter filter = currentFilter == null ? null : currentFilter.lut();
        LutFilter wb = wbLut();
        if (wb == null) return filter;
        if (filter == null) return wb;
        return wb.compose(filter);
    }

    private static File normalizeCapture(File f, CaptureRatio ratio, boolean landscape,
                                         LutFilter lut) {
        if (f == null || !f.isFile()) return f;
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try {
            orientation = new ExifInterface(f.getAbsolutePath())
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Throwable ignore) {
        }
        boolean needRotate = orientation != ExifInterface.ORIENTATION_NORMAL
                && orientation != ExifInterface.ORIENTATION_UNDEFINED;
        if (!needRotate && ratio == null && lut == null) return f;
        Bitmap bmp = decodeFile(f, 4096);     // decodeFile 内部已按 EXIF 旋正
        if (bmp == null) return f;
        if (ratio != null) {
            int[] r = ratio.cropRect(bmp.getWidth(), bmp.getHeight(), landscape);
            if (r[2] < bmp.getWidth() || r[3] < bmp.getHeight()) {
                Bitmap c = Bitmap.createBitmap(bmp, r[0], r[1], r[2], r[3]);
                if (c != bmp) {
                    bmp.recycle();
                    bmp = c;
                }
                needRotate = true;               // 裁过就必须重写文件
            }
        }
        if (lut != null) {
            Bitmap filtered = lut.apply(bmp);
            if (filtered != null && filtered != bmp) {
                bmp.recycle();
                bmp = filtered;
            }
            needRotate = true;
        }
        if (!needRotate) {
            bmp.recycle();
            return f;
        }
        File tmp = new File(f.getParentFile(), f.getName() + ".norm");
        try {
            boolean ok;
            try (OutputStream os = new FileOutputStream(tmp)) {
                ok = bmp.compress(Bitmap.CompressFormat.JPEG, 98, os);
                os.flush();
            }
            if (ok && tmp.length() > 0) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                if (!tmp.renameTo(f)) {
                    copyFile(tmp, f);
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } else {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "normalize capture failed", t);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        } finally {
            bmp.recycle();
        }
        return f;
    }

    /** 原图搬进 files/captures，文件名带时间戳，便与相册 DISPLAY_NAME 对上 */
    private File persistCapture(File src, long ts, String kind) {
        try {
            File dir = new File(getFilesDir(), "captures");
            if (!dir.exists() && !dir.mkdirs()) return null;
            String ext = "heic".equals(kind) ? ".heic" : ".jpg";
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                    .format(new Date(ts));
            File dst = new File(dir, "AR_" + stamp + ext);
            copyFile(src, dst);
            if (src.exists()) src.delete();
            return dst;
        } catch (Throwable t) {
            Log.w(TAG, "persist capture failed", t);
            return src;
        }
    }

    /** 短视频搬进 files/clips，避免 cache 被系统回收后上传缺视频 */
    private File persistClip(File src, LutFilter lut, long trimStartMs) {
        if (src == null || !src.exists() || src.length() == 0) return null;
        File target = src;
        try {
            File dir = new File(getFilesDir(), "clips");
            if (dir.exists() || dir.mkdirs()) {
                File dst = new File(dir, src.getName());
                if (!dst.getAbsolutePath().equals(src.getAbsolutePath())) {
                    copyFile(src, dst);
                    //noinspection ResultOfMethodCallIgnored
                    src.delete();
                    target = dst;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "persist clip failed", t);
        }
        // 动态照片/录像都要按拍摄比例裁；1:1、2:3 这类 CameraX 录不出来的比例只能重编码
        try {
            return VideoCrop.crop(this, target, videoRatio, videoLandscape, lut, trimStartMs);
        } catch (Throwable t) {
            Log.w(TAG, "clip crop failed", t);
            return target;
        }
    }

    /** 写入系统相册：Android 10+ 走 MediaStore，7~9 写应用图片目录并通知相册 */
    private String saveToGallery(File file, String kind) {
        String mime = UploadKit.mimeOfKind(kind);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, file.getName());
                v.put(MediaStore.Images.Media.MIME_TYPE, mime);
                v.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/AR相册");
                v.put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis());
                v.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return null;
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) return null;
                try (OutputStream out = os) {
                    copyFile(file, out);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                return uri.toString();
            }
            File pub = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "AR相册");
            if (!pub.exists() && !pub.mkdirs()) {
                pub = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "AR相册");
                if (!pub.exists() && !pub.mkdirs()) return null;
            }
            File dst = new File(pub, file.getName());
            copyFile(file, dst);
            android.media.MediaScannerConnection.scanFile(this,
                    new String[]{dst.getAbsolutePath()}, new String[]{mime}, null);
            return Uri.fromFile(dst).toString();
        } catch (Throwable t) {
            Log.w(TAG, "save to gallery failed", t);
            return null;
        }
    }

    /** 录制完成的视频写系统相册（Android 10+ 走 MediaStore，7~9 写公共 Movies 并通知相册） */
    private String saveVideoToGallery(File file) {
        String mime = "video/mp4";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, file.getName());
                v.put(MediaStore.Video.Media.MIME_TYPE, mime);
                v.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/AR相册");
                v.put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis());
                v.put(MediaStore.Video.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return null;
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) {
                        getContentResolver().delete(uri, null, null);
                        return null;
                    }
                    copyFile(file, out);
                } catch (Throwable t) {
                    // 拷到一半失败就删掉挂起项，避免相册里留一条打不开的视频
                    getContentResolver().delete(uri, null, null);
                    throw t;
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                return uri.toString();
            }
            File pub = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES), "AR相册");
            if (!pub.exists() && !pub.mkdirs()) {
                pub = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "AR相册");
                if (!pub.exists() && !pub.mkdirs()) return null;
            }
            File dst = new File(pub, file.getName());
            copyFile(file, dst);
            android.media.MediaScannerConnection.scanFile(this,
                    new String[]{dst.getAbsolutePath()}, new String[]{mime}, null);
            return Uri.fromFile(dst).toString();
        } catch (Throwable t) {
            Log.w(TAG, "save video to gallery failed", t);
            return null;
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new java.io.FileInputStream(src);
             OutputStream os = new FileOutputStream(dst)) {
            copyStream(in, os);
        }
    }

    private static void copyFile(File src, OutputStream os) throws IOException {
        try (InputStream in = new java.io.FileInputStream(src)) {
            copyStream(in, os);
        }
    }

    private static void copyStream(InputStream in, OutputStream os) throws IOException {
        byte[] buf = new byte[128 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
    }

    // ======================= 闪光灯 =======================

    /** 点闪灯图标：横向展开 自动/打开/关闭/常亮 */
    private void showFlashPanel() {
        final LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dpH(6), dpH(4), dpH(6), dpH(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#E614171D"));
        bg.setCornerRadius(dpH(18));
        bg.setStroke(dpH(1), Color.parseColor("#33FFFFFF"));
        bar.setBackground(bg);

        final android.widget.PopupWindow pw = new android.widget.PopupWindow(bar,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        pw.setOutsideTouchable(true);
        pw.setElevation(dpH(8));

        for (int i = 0; i < FLASH_LABELS.length; i++) {
            final int mode = i;
            TextView t = new TextView(this);
            t.setText(FLASH_LABELS[i]);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            t.setGravity(Gravity.CENTER);
            t.setPadding(dpH(12), dpH(7), dpH(12), dpH(7));
            t.setTextColor(mode == flashMode ? FLASH_YELLOW : Color.WHITE);
            t.setOnClickListener(v -> {
                setFlashMode(mode);
                pw.dismiss();
            });
            bar.addView(t);
        }
        // 从闪灯按钮正下方横向弹出
        pw.showAsDropDown(flashBtn, dpH(-10), dpH(2));
    }

    /** 设置闪光灯档位：0 自动 / 1 打开 / 2 关闭 / 3 常亮 */
    /** 扫描模式的常亮手电筒（两态，默认关） */
    private void setScanTorch(boolean on) {
        torchOn = on;
        try {
            if (cameraControl != null) cameraControl.enableTorch(on);
        } catch (Throwable t) {
            Log.w(TAG, "torch failed", t);
        }
        if (flashBtn != null) {
            flashBtn.setActiveColor(on ? SCAN_TORCH_BLUE : FLASH_YELLOW);
            flashBtn.setActive(on);
        }
        Trace.log("Scan", "torch=" + (on ? 1 : 0));
    }

    private void setFlashMode(int mode) {
        flashMode = Math.max(0, Math.min(3, mode));
        applyFlashMode();
        toast("闪光灯：" + FLASH_LABELS[flashMode]);
    }

    /** 把档位同步到 ImageCapture（常亮走 torch） */
    private void applyFlashMode() {
        if (imageCapture != null) {
            try {
                imageCapture.setFlashMode(toImageFlashMode());
            } catch (Throwable ignore) {}
        }
        boolean steady = flashMode == 3;
        if (cameraControl != null) {
            if (frontCam && steady) {
                toast("前置镜头没有闪光灯");
                flashMode = 0;
                if (imageCapture != null) {
                    try { imageCapture.setFlashMode(toImageFlashMode()); } catch (Throwable ignore) {}
                }
                steady = false;
            }
            try {
                cameraControl.enableTorch(steady);
            } catch (Throwable ignore) {}
        }
        torchOn = steady;
        if (flashBtn != null) flashBtn.setActive(steady);
    }

    private int toImageFlashMode() {
        switch (flashMode) {
            case 1: return ImageCapture.FLASH_MODE_ON;
            case 2: return ImageCapture.FLASH_MODE_OFF;
            case 3: return ImageCapture.FLASH_MODE_OFF;   // 常亮由 torch 承担
            default: return ImageCapture.FLASH_MODE_AUTO;
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        super.onDestroy();
        // 0. 录像中的计时器/超时兜底一律撤销；还在录就先收尾
        main.removeCallbacks(videoTick);
        main.removeCallbacks(videoFinalizeFallback);
        if (videoRecording) stopVideoRecording(false);
        // 1. 停掉远端解析线程，避免退后台后还在拉全库
        videoLookupSeq.incrementAndGet();
        videoLookup.shutdownNow();
        // 2. 先停渲染/播放，避免销毁过程中还有解码回调打到已释放的 Surface
        videoOverlay.stop();
        videoOverlay.shutdown();
        if (videoGlView != null) videoGlView.shutdown();
        main.removeCallbacks(hideZoom);
        stopRenderLoop();
        if (gyro != null) gyro.stop();

        // 3. 解绑用例，停止投递新帧
        if (analyzer != null) analyzer.stop();
        if (cameraProvider != null) {
            try {
                cameraProvider.unbindAll();
            } catch (Throwable t) {
                Log.w(TAG, "unbindAll failed", t);
            }
        }

        // 3. 等分析线程把手上的帧跑完，再释放 native Mat（否则 use-after-free 崩溃）。
        // shutdownNow() 只发中断，不保证线程已经退出；低端机一帧 6 目标 ORB 可能超过
        // 500ms。必须再等一次，仍不退出就宁可泄漏 native 内存，也不能在退出瞬间 UAF。
        boolean analysisStopped = analysisExecutor == null;
        if (analysisExecutor != null) {
            try {
                analysisExecutor.shutdown();
                if (!analysisExecutor.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                    analysisExecutor.shutdownNow();
                    analysisStopped = analysisExecutor.awaitTermination(2500, TimeUnit.MILLISECONDS);
                } else {
                    analysisStopped = true;
                }
            } catch (InterruptedException e) {
                analysisExecutor.shutdownNow();
                Thread.currentThread().interrupt();
                analysisStopped = false;
            }
        }
        shotFinishExecutor.shutdownNow();
        try {
            shotFinishExecutor.awaitTermination(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (analysisStopped) {
            if (analyzer != null) analyzer.release();
            if (matcher != null) matcher.release();
        } else {
            // 进程马上退出；这里只记录，避免 native Mat 被仍在跑的帧线程使用。
            Log.e(TAG, "analysis thread still alive on destroy; skip native release to avoid UAF");
        }
    }
}
