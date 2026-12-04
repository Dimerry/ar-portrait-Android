package com.dimerry.artrack;

/**
 * 追踪内核的全部可调参数。
 *
 * <p>bench 会针对同一段合成序列扫不同参数组合，因此这里必须能在运行时整体替换，
 * 不能写成 static final 常量。</p>
 */
public final class TrackParams {

    public enum RefineMode {
        /** 不做角点精化，单应直接给出的四角 */
        NONE,
        /** 现有做法：hi 帧上 cornerSubPix */
        CORNERS,
        /** 新做法：沿四条边做法向梯度搜索 + 鲁棒直线拟合 + 交点 */
        LINES,
        /** 先试线拟合，失败回退 cornerSubPix */
        AUTO
    }

    // ---- 分辨率 ----
    /** 匹配（ORB）用长边 */
    public int matchLongSide = 640;
    /** 精化/光流用长边 */
    public int hiLongSide = 960;
    /** 目标图入库长边 */
    public int targetLongSide = 960;
    /**
     * 远距离（目标在画面里很小）时用的匹配分辨率。
     * 640 那一路会把目标再缩 0.67 倍，和 960 模板的尺度差超过 ORB 金字塔的覆盖范围，
     * 所以搜索超过 searchHiAfterMs 还没命中就抬到 960 再扫。
     */
    public int matchLongSideSearch = 960;
    public int searchHiAfterMs = 400;
    /** 目标宽度占画面宽度的比例低于此值，按"小目标"处理，识别门槛更严 */
    public float smallTargetFrac = 0.25f;
    /** 小目标识别时要求的最低模板相关系数（压掉粗尺度误匹配） */
    public float smallTargetNcc = 0.55f;
    /** 认出过小目标后，这段时间内继续用远距离模式扫描（避免每丢一次就退回 640 重等） */
    public int smallHoldMs = 4000;

    // ---- ORB ----
    public int frameFeatures = 800;
    public int targetFeatures = 1500;
    /** 模板金字塔层数（近处用，定位准） */
    public int targetLevels = 8;
    /**
     * 深金字塔层数（远处搜索用）。目标在画面里只占百分之十几时，它的表观尺度比模板小
     * 6~8 倍，已经超出 8 层金字塔 1.2^8≈4.3 倍的覆盖范围，必须有一份粗尺度描述子才匹配得上。
     */
    public int targetLevelsDeep = 12;
    public float ratio = 0.78f;
    public int minGood = 10;
    public int minInliers = 18;
    public float minCover = 0.12f;
    public double homoThresh = 3.0;

    // ---- 跟踪期校验 ----
    /**
     * 跟踪态每隔多少帧做一次"只对锁定目标"的 ORB 校验（0=关闭）。
     *
     * <p>光流跟踪再稳也会慢性漂移；靠 180 帧后的重播种太晚。这里每十几帧花一次
     * 单目标 ORB 的代价，把位姿往真值上拉一点，漂移就不会累积。</p>
     */
    public int verifyEvery = 15;
    /** 校验位姿与光流位姿差超过这个像素数就开始慢慢纠偏（每帧拉 35%） */
    public float verifyPullPx = 2f;
    /** 差得更大（比如真跟丢了）就直接换成校验位姿并重新播种 */
    public float verifyAdoptPx = 24f;
    /** 每次校验纠正的比例；太大画面会"跳"，太小纠不回来 */
    public float verifyPullGain = 0.35f;

    // ---- 光流跟踪 ----
    public int reseedEvery = 180;
    public int minTrackPts = 12;
    public int minTrackInliers = 10;
    /**
     * 已经处于跟踪态时的准入内点数（低于 minTrackInliers）。
     * 迟滞：信号在阈值附近抖动时，避免"跟丢→ORB→又跟上"逐帧来回切换，
     * 那个切换正是四角在黄红信号区间乱跳的来源。
     */
    public int minTrackInliersKeep = 6;
    /** 单帧跟丢后允许连续重试的次数，超过才丢弃状态改走 ORB */
    public int maxTrackMiss = 2;
    /** LK 只在外扩后的 ROI 上跑，省掉整幅金字塔 */
    public boolean roiFlow = true;
    /** ROI 外扩比例（相对跟踪点包围盒） */
    public float roiMargin = 0.35f;
    /** ROI 外扩的像素下限 */
    public int roiMarginMin = 48;

    // ---- 小目标容忍（拉远时别丢） ----
    /**
     * 已锁定目标的四边形面积占分析帧的比例低于此值，按「小目标」放宽跟踪门槛。
     *
     * <p>照片拉远后目标上只剩十几二十个可用角点，按正常门槛（12 点起跟、6 内点才续）
     * 会直接判跟丢；小目标场景下点少是常态，不是目标没了。放宽后仍由模板 NCC 兜底，
     * 位姿错了照样会被 NCC 挡掉。</p>
     */
    public float smallTrackArea = 0.03f;
    /** 小目标：光流点下限 */
    public int minTrackPtsSmall = 8;
    /** 小目标：已跟踪态的准入内点（正常是 minTrackInliersKeep） */
    public int minTrackInliersKeepSmall = 4;
    /** 小目标：重新播种时的准入内点（正常是 minTrackInliers） */
    public int minTrackInliersSmall = 6;
    /** 小目标：允许连续跟丢的帧数（正常是 maxTrackMiss），超了才丢锁 */
    public int maxTrackMissSmall = 5;
    /** 小目标：跟踪点至少要覆盖的象限数（正常 3） */
    public int quadrantsSmall = 2;
    /** 关掉小目标放宽，bench 用来做对照 */
    public boolean trackSmallRelax = true;

    // ---- 位姿约束 ----
    /**
     * 把单应约束成「已知长宽比的平面矩形」的 6 自由度位姿（针孔重投影）。
     *
     * <p>普通单应有 8 个自由度，多出来的两维是各向异性拉伸/剪切：噪声一大，框就会被
     * 拉歪、比例跑掉。印刷品是刚体矩形，用 fx 做一次 PnP 重投影能把这两维按死。</p>
     */
    public boolean planarPose = true;
    /** 约束后四角相对原四角的最大位移（占画面对角线比例），超了就认为拟合唱歪、放弃约束 */
    public float planarMaxShift = 0.03f;

    // ---- 匹配 ----
    /** 多个候选目标合并成一次 knnMatch */
    public boolean mergedMatch = true;

    // ---- 模板校验（NCC / 象限） ----
    public boolean nccGate = true;
    /** 模板相关系数（computeECC 打分）低于此值视为跟丢（线性光照变化不敏感） */
    public float nccMin = 0.40f;
    public boolean quadrantGate = true;
    /**
     * 自适应重播种：连续若干帧相关系数低于这个值，就认为已经滑走/遮挡，
     * 主动丢状态做一次 ORB 重定位。固定帧数重播种（reseedEvery）只作兜底。
     */
    public float nccReseedScore = 0.72f;
    public int nccReseedFrames = 3;

    // ---- 角点精化 ----
    /**
     * 默认 AUTO：先做线拟合，失败回退 cornerSubPix。
     * bench 实测（360 帧合成序列，App 默认参数下只换精化方式）：
     *   正对   RMSE 1.08→1.03，扫描帧 8.79→5.53ms
     *   斜视   RMSE 1.93→1.91，扫描帧 7.41→5.22ms
     *   小目标 4.57→4.57
     * 精度持平或略优、扫描帧省 35%；纯 LINES 在所有场景都更差，不采用。
     */
    public RefineMode refineMode = RefineMode.AUTO;
    /** 模板做 NCC 相关时的采样长边（只影响 templateScore，不影响特征描述子） */
    public int tplLongSide = 240;

    // ---- 空闲降频 ----
    /** 连续这么久没命中后开始降频扫描 */
    public int idleAfterMs = 1500;
    /** 降频后的最小扫描间隔 */
    public int idleIntervalMs = 100;

    public TrackParams() {
    }

    /** 只保留改动前的行为，bench 用来取基线 */
    public static TrackParams legacy() {
        TrackParams p = new TrackParams();
        p.roiFlow = false;
        p.mergedMatch = false;
        p.nccGate = false;
        p.quadrantGate = false;
        p.refineMode = RefineMode.CORNERS;
        p.maxTrackMiss = 1;
        p.idleAfterMs = 0;
        p.targetLevels = 8;
        p.targetLevelsDeep = 8;
        p.matchLongSideSearch = 640;
        p.smallTargetNcc = 0f;
        p.reseedEvery = 40;
        p.nccReseedFrames = 0;
        return p;
    }
}