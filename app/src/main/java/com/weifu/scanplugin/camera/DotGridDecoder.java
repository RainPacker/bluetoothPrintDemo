package com.weifu.scanplugin.camera;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.Result;
import com.google.zxing.common.DecoderResult;
import com.google.zxing.datamatrix.decoder.Decoder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DotPeen 点阵 DM 网格直解器（点式定位边专项兜底层）。
 * <p>
 * 根因（平板暗底 DotPeen 图实测分析，testimages/dotpeen_flash_dark.png）：
 * DotPeen 点阵码的 L 定位边由孤立圆点构成（非实线），zxing MultiFormatReader /
 * zxing-cpp 的 DM 定位器都依赖"实线 L 边 + 对角扫描线过渡"，点式定位边导致
 * 定位阶段直接失败——即使二值化完全干净（Otsu 阈值下点阵结构清晰可辨），
 * 全部现有链族（自适应阈值/形态学/cpp 多尺度）也 0 成功组合。
 * 而跳过定位器、把重建的位矩阵直接交给 DM 解码内核（ECC200 纠错）即可成功
 * （阈值 135~168 全区间解码成功，纠错 0~2 错误）。
 * <p>
 * 本类实现"网格采样直解内核"管线：
 * 1. Otsu 全局二值化（暗底亮点/亮底暗点双极性）；
 * 2. 连通域质心提取（面积过滤去噪）；
 * 3. 最近邻距离中位数 → 点距；质心百分位边界 → 码区范围；
 * 4. 候选符号尺寸（N-2..N+2 偶数）× 网格相位/点距局部搜索（mask 对比度最大化）；
 * 5. 行/列晶格漂移精化；
 * 6. 格心亮度采样 → 阈值扫描 × 极性 × 四方向 → DM 解码内核直解；
 * 7. 文本多数派投票输出。
 * <p>
 * 线程模型：无共享可变状态（Decoder 内核每次调用新建），可在解码线程直接调用。
 * 仅依赖 ImagePreprocessor 与 zxing core，桌面 JVM 可离线验证（Diag8）。
 */
final class DotGridDecoder {

    private DotGridDecoder() {
    }

    /** 质心数量上限（防噪点洪水） */
    private static final int MAX_CENTROIDS = 2000;
    /** 网格对比度门槛：低于此值视为无点阵结构 */
    private static final double MIN_CONTRAST = 0.15;
    /**
     * ECC200 方形规格：10~26 步进 2，其后 32~52 步进 4（更大规格超出点阵码
     * 常态，不列）。原 MAX_N=26 硬上限对 32x32 及以上方形码候选为空集
     */
    private static final int[] VALID_SQUARES = {
            10, 12, 14, 16, 18, 20, 22, 24, 26, 32, 36, 40, 44, 48, 52,
    };
    /**
     * ECC200 矩形规格（行x列）。真机场景：铝面 clean DotPeen 码
     * P5317576|S26030016|V523690 为 12x26——方形-only 的网格直解对矩形码
     * 永远失败（离线实测未识别），只能等更慢的定位器/链族路径，表现为
     * "矩形码比方形码明显慢"
     */
    private static final int[][] VALID_RECT_DIMS = {
            {8, 18}, {8, 32}, {12, 26}, {12, 36}, {16, 36}, {16, 48},
    };
    /** 宽高跨度比超过此值判定为矩形码 */
    private static final double RECT_ASPECT_RATIO = 1.25;

    /**
     * 入口：先原尺寸解码；失败且图较大时 /2 降采样重试一次
     * （特写/测试图点距可达 14px+，降采样把点距推入搜索区间）。
     */
    /** 最近一次解码尝试的阶段诊断（供 miss 日志暴露卡死阶段） */
    public static volatile String lastDiag = "-";

    static Result decode(byte[] gray, int width, int height) {
        // 帧失效标记在 decode 入口统一置（decodeOnce 不重置，使原尺寸与 /2
        // 重试两次尝试的质心段累积到同一帧语义下）
        spanFresh = false;
        Result r = decodeOnce(gray, width, height);
        if (r != null) {
            return r;
        }
        if (Math.max(width, height) >= 400 && width % 2 == 0 && height % 2 == 0) {
            byte[] small = ImagePreprocessor.downscale(gray, width, height, 2);
            return decodeOnce(small, width / 2, height / 2);
        }
        return null;
    }

    /** 仅原尺寸单次尝试（离线诊断用：区分原尺寸与 /2 重试各自的卡点） */
    static Result decodeNoRetry(byte[] gray, int width, int height) {
        return decodeOnce(gray, width, height);
    }

    /** 最近一次 decode 中质心数≥40 档的网格点距（dg 质心法比 run 统计
     *  的 estimatePitch 可靠——锈蚀背景上后者乱跳 8~74，前者逐帧稳定），
     *  供 DecodeEngine 平滑 pitchEst */
    static double lastGridPitch = -1;

    /** 最近一次 decode 的码区跨度占图比例（按本图 max(w,h) 归一化，对均匀
     *  缩放不变；调用方按 crop 比率折算回 ROI 原图尺度）。近距防呆信号：
     *  帧内多候选（pBn 噪声簇/pDn 真码带）取最大 + 跨帧 ×0.7 衰减累积——
     *  "最后写入"语义下噪声簇(0.30~0.42)会逐帧覆盖真码带(1.00)致近距信号
     *  闪烁（真机 12-04 13:26:00.924 zoom req 漏拦实证）；跨帧衰减保证
     *  拉远后 ~3 帧自然回落。跨会话残留由 DecodeEngine 会话首帧重置 */
    public static volatile double lastSpanFrac = -1;
    /** 本帧（decode 调用）是否产出 ≥40 质心段：无段帧 lastSpanFrac 保持
     *  上帧累积值，靠本标记失效（调用方不刷新快照时间戳，TTL 自然过期） */
    static volatile boolean spanFresh = false;

    /** 离线诊断开关：置真时 lastDebugMat 记录最后一次格心采样矩阵（生产不开） */
    static boolean DEBUG_DUMP = false;
    static String lastDebugMat = "-";

    private static String dumpMatrix(int rows, int cols, float[][] lum, boolean brightDots,
                                     int otsu, double score, double p, double[] colX, double[] rowY) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("score=%.3f p=%.2f otsu=%d gx=%.1f gy=%.1f colXstep=%.2f rowYstep=%.2f%n",
                score, p, otsu, colX[0], rowY[0],
                cols > 1 ? (colX[cols - 1] - colX[0]) / (cols - 1.0) : 0,
                rows > 1 ? (rowY[rows - 1] - rowY[0]) / (rows - 1.0) : 0));
        for (int my = 0; my < rows; my++) {
            for (int mx = 0; mx < cols; mx++) {
                sb.append(brightDots ? (lum[my][mx] >= otsu ? '#' : '.') : (lum[my][mx] < otsu ? '#' : '.'));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static Result decodeOnce(byte[] gray, int width, int height) {
        if (width < 64 || height < 64 || gray.length != width * height) {
            return null;
        }
        // 近距信号本帧失效由 decode 入口 spanFresh 承担；lastSpanFrac 保持
        // 上帧累积值（跨帧 ×0.7 衰减见写入点），不在此清零
        int otsu = ImagePreprocessor.otsuThreshold(gray);
        StringBuilder diag = new StringBuilder("otsu=").append(otsu).append(' ');
        // 双极性：暗底亮点（闪存压痕）→ 高侧为点；亮底暗点 → 低侧为点。
        // 亮点极性优先（DotPeen 暗底图为主场景）
        for (boolean brightDots : new boolean[]{true, false}) {
            // 多档阈值质心召回：真机贴近拍（otsu=70~99）单档丢 ~70% 质心
            // （11-24 日志 pBn132 vs 实际 ~500 点）——弱反光点被全局 otsu 切掉
            // → n0 尺寸估计塌缩（span/pitch≈20 vs 真实 40）→ 候选尺寸全偏
            // → 网格一致性 lo → 贴近时段全 miss，拉远才命中。多档
            // （otsu±12/±25 步进）各自提质心后合并去重（0.5px 量化桶）；
            // 重复质心不去重会把最近邻点距拉到 0 破坏中值，面积过滤
            // （med*0.15~4）天然挡掉低阈值引入的大片底连通域
            List<double[]> cents = new ArrayList<>();
            // 主档（otsu）单独一份质心：多档合并被暗角/亮斑"泛滥"污染时回退用
            List<double[]> mainCents = null;
            // 合并带（多个圆点重叠连成的大连通域，如 L 定位边）：质心提取按面积
            // 上限丢弃它们，但其 bbox 是码区边界的可靠来源（见下方 bandB）
            List<int[]> bands = new ArrayList<>();
            boolean[] mask = new boolean[gray.length];
            int[] ths = brightDots
                    ? new int[]{otsu - 25, otsu - 12, otsu}
                    : new int[]{otsu, otsu + 12, otsu + 25};
            for (int t : ths) {
                if (t < 0 || t > 255) {
                    continue;
                }
                for (int i = 0; i < gray.length; i++) {
                    int v = gray[i] & 0xFF;
                    mask[i] = brightDots ? v >= t : v < t;
                }
                List<double[]> c = extractCentroids(mask, width, height, bands);
                if (t == otsu) {
                    mainCents = c;
                }
                if (c != null) {
                    // 线性距离去重（门限 1.5px）：跨档同点质心距离 ~0.3px，
                    // 量化桶法在桶边界抖动漏去重（合成图实测点距中值塌缩到
                    // 0.28 触发 rng 拒绝）。数量级 ~500 点，O(n²) 代价可忽略
                    outer:
                    for (double[] pt : c) {
                        for (double[] kept : cents) {
                            double dx = pt[0] - kept[0], dy = pt[1] - kept[1];
                            if (dx * dx + dy * dy < 2.25) {
                                continue outer;
                            }
                        }
                        cents.add(pt);
                    }
                }
            }
            if (cents.isEmpty()) {
                diag.append('p').append(brightDots ? 'B' : 'D').append(":none ");
                continue;
            }
            double pitch = nnMedianPitch(cents);
            // 泛滥守卫：外扩档（暗点极性 otsu+12/+25、亮点极性 otsu-12/-25）在
            // 有明暗梯度的图上会把暗角/亮斑整片放行（合成 alu_uneven 实测主档
            // 147 块、otsu+25 档 223 块 → 合并后点距 3.85，真值 14），噪声质心
            // 占多数后点距中位数塌缩、候选全错。主档单独点距与合并点距偏差
            // >25% 即判污染，弃合并集只用主档（弱反光点召回场景下主档点距与
            // 合并点距一致——多出的点在网格上，不触发）
            if (mainCents != null && mainCents.size() >= 40) {
                double pm = nnMedianPitch(mainCents);
                boolean mergedOutOfRange = pitch < 3.5 || pitch > 60;
                if (pm >= 3.5 && pm <= 60
                        && (mergedOutOfRange || Math.abs(pitch - pm) > 0.25 * pm)) {
                    cents = mainCents;
                    pitch = pm;
                    diag.append("mainOnly ");
                }
            }
            if (pitch < 3.5 || pitch > 60) {
                diag.append('p').append(brightDots ? 'B' : 'D')
                        .append("n").append(cents.size()).append("@").append(pitch).append("rng ");
                continue;
            }
            // 密度过滤：低阈值档把背景纹理/glare 碎片切成假质心散布全图
            // （真机 14:37:43 pBn855 vs 码实际 ~250 点），percentile 边界外扩
            // → n0 高估出 MAX_N → 候选空集。码点在 ~pitch 网格上密集（3x3
            // 桶邻域必有点），孤立散点剔除后重估点距/边界
            List<double[]> dense = filterDense(cents, pitch, width, height);
            if (dense.size() >= 24 && dense.size() < cents.size()) {
                cents = dense;
                double p2 = nnMedianPitch(cents);
                if (p2 >= 3.5 && p2 <= 60) {
                    pitch = p2;
                }
            }
            diag.append('p').append(brightDots ? 'B' : 'D')
                    .append("n").append(cents.size()).append('@').append(pitch).append(' ');
            if (cents.size() >= 40) {
                lastGridPitch = pitch;
            }
            // 网格搜索必须用主档（otsu）mask：多档循环结束时 mask 是最低阈值
            // 版本（背景污染——真机 24x24=0.045lo 的直接原因，合成图底干净
            // 未暴露），gridContrast 与格心采样的一致性分数会被污染 mask 稀释
            for (int i = 0; i < gray.length; i++) {
                int v = gray[i] & 0xFF;
                mask[i] = brightDots ? v >= otsu : v < otsu;
            }
            // 码区边界：密度聚簇（最大连通桶簇 bbox）优先，聚簇退化回退分位
            // （暗底帧低阈值档放行的背景噪质心散布全图且占多数时，2%/98%
            // 分位挡不住——n0 爆到 100+ 候选空集，真机 pBn111~650 无 NxN
            // 行实证）
            List<int[]> dims = new ArrayList<>();
            List<double[]> dimBounds = new ArrayList<>();
            // 三种码区边界，按可靠性依次派生候选（同规格先到先得，绑定其边界）：
            // ① 聚簇 bbox（真机标定的主路径）② 合并带 bbox ③ 质心分位边界
            double[] clusterB = clusterBounds(cents, pitch, width, height);
            double[] pb = percentileBounds(cents);
            double pSpanX = pb[1] - pb[0], pSpanY = pb[3] - pb[2];
            double cSpanX = clusterB[1] - clusterB[0], cSpanY = clusterB[3] - clusterB[2];
            // 分位边界密度门槛：散布全图的噪质心占多数时 2%/98% 分位挡不住
            // （真机 pBn111~650 帧实证），质心数 ≥ 格数 1/4 才可用
            double cells = (pSpanX / pitch + 1) * (pSpanY / pitch + 1);
            boolean pbFallback = cents.size() >= cells / 4;
            // 合并带：L 定位边的圆点相互重叠连成一条实带（点针走刀重叠的真实
            // 特征，DotPeenGen 亦如此渲染），质心提取按面积上限整条丢弃 →
            // 左列（x 最小）与底行（y 最大）的质心整体缺失，分位/聚簇边界向内
            // 缩 1~2 个模块（合成图实测 279x266 vs 真码 304x304），真实规格掉出
            // 匹配窗口。合并带 bbox 恰是码区外沿（带宽 = 点径）。仅取长度 ≥2 个
            // 点距的带（单点面积异常不算）；密度达标时与分位边界取并集补齐
            // 另两侧（单条带只覆盖左列或底行时）
            double[] bandB = null;
            double[] bandPseudo = null;
            for (int[] b : bands) {
                double bw = b[1] - b[0], bh = b[3] - b[2];
                if (Math.max(bw, bh) >= 2 * pitch) {
                    bandB = bandB == null
                            ? new double[]{b[0], b[1], b[2], b[3]}
                            : new double[]{Math.min(bandB[0], b[0]), Math.max(bandB[1], b[1]),
                                    Math.min(bandB[2], b[2]), Math.max(bandB[3], b[3])};
                }
                // 角点伪质心（打破晶格拟合的整数模块平移简并）：L 臂带向质心
                // 分位边界左下外侧延伸（列 0/底行质心被面积过滤丢弃的唯一来源），
                // 且不是背景颗粒连成的失控大块（faint_T1 低阈值档实测 447x335
                // 整幅块，角点 y=图像底边会把 gy 拉错 6 行）。左列+底行的 L 臂
                // 并集 bbox 的左下内角 = (列 0, 底行) 点心：edge + 0.5p（点径
                // 0.44~0.62p，折中取 0.5p 误差 ≤0.12p）。只取首个命中带（主档
                // otsu 最先入列，最可靠）
                if (bandPseudo == null
                        && b[0] <= pb[0] - 0.3 * pitch && b[0] > pb[0] - 3 * pitch
                        && b[3] >= pb[3] + 0.3 * pitch && b[3] < pb[3] + 3 * pitch
                        && b[0] > 2 && b[3] < height - 3) {
                    bandPseudo = new double[]{b[0] + 0.5 * pitch, b[3] - 0.5 * pitch};
                }
            }
            collectDims(clusterB, pitch, dims, dimBounds);
            if (bandB != null) {
                collectDims(bandB, pitch, dims, dimBounds);
                diag.append("band ");
            }
            // 分位边界：碎簇回退。码点只有 ~50% 占空（数据区随机 + 顶/右 timing
            // 行半占空），pitch 分桶的 8 连通簇在数据图案上随机断裂——合成
            // alu_clean 图实测最大簇 bbox 仅 126x84（真码 336x140）→ n0=10 →
            // 候选 10x10/12x12 全错；而 L 定位边呈分离圆点的图（实拍图）靠
            // 37 个 finder 质心把整码连成一簇才能命中。两者可能同样被 filterDense
            // 删掉的 timing 行/边缘孤立点侵蚀掉 1~2 个模块，但聚簇 bbox 的侵蚀
            // 方向随机（取决于数据图案哪里断裂），多套边界取并集才能把真实规格
            // 留进匹配窗口。排在最后：其边界被侵蚀，同规格时让位给更准的边界
            if (pbFallback) {
                collectDims(pb, pitch, dims, dimBounds);
            }
            diag.append('[').append(cents.size()).append("c cb=").append((int) cSpanX)
                    .append('x').append((int) cSpanY).append(" pb=").append((int) pSpanX)
                    .append('x').append((int) pSpanY).append(pbFallback ? " fbf" : "")
                    .append(bandB != null ? " band=" + (int) (bandB[1] - bandB[0])
                            + "x" + (int) (bandB[3] - bandB[2]) : "")
                    .append("] ");
            // 近距信号：码区最大跨度占本图比例。聚簇/合并带恒参与（真实 L 边
            // 特征），分位跨度仅密度达标（fbf）时参与——被噪质心撑大的分位
            // 边界会把"远端小码"误报成近距。本图归一化对 crop/×scale 均不变
            double spanFrac = Math.max(cSpanX, cSpanY);
            if (bandB != null) {
                spanFrac = Math.max(spanFrac,
                        Math.max(bandB[1] - bandB[0], bandB[3] - bandB[2]));
            }
            if (pbFallback) {
                spanFrac = Math.max(spanFrac, Math.max(pSpanX, pSpanY));
            }
            spanFrac /= Math.max(width, height);
            if (cents.size() >= 40) {
                // 帧内多候选（pBn 噪声簇/pDn 真码带）取最大 + 跨帧 ×0.7 衰减：
                // 真机 12-04 13:26 日志实证"最后写入"语义下噪声簇(0.30~0.42)
                // 逐帧覆盖真码带(1.00)，近距信号闪烁 → zoom req 漏拦（blocked 后
                // 0.7s 即 req 2.5）；衰减后拉远 ~3 帧自然回落，拉远前近距判定
                // 在噪声帧间隙保持粘滞
                lastSpanFrac = Math.max(spanFrac, lastSpanFrac * 0.7);
                spanFresh = true;
            }
            diag.append("near=")
                    .append(String.format("%.2f", spanFrac)).append(' ');
            Map<String, Integer> votes = new LinkedHashMap<>();
            for (int di = 0; di < dims.size(); di++) {
                int[] dim = dims.get(di);
                double[] bounds = dimBounds.get(di);
                int rows = dim[0], cols = dim[1];
                if ((rows - 1) * pitch > height * 1.2 || (cols - 1) * pitch > width * 1.2) {
                    continue;
                }
                // 网格相位/点距局部搜索（mask 对比度最大化）——相位两级粗→精：
                // 全枚举 = 25 档点距 × 17×17 相位 ≈ 7.2k 次评估/尺寸，多尺寸 ×
                // 双极性 miss 帧单此项数百 ms。相位维对比度周期 = 点距 p、对齐
                // 峰宽 ~p/3：粗扫步进 4（p/2 间距）必有过峰样本，峰邻域 ±4 步
                // （±p/2）精扫必包住真峰；点距维保持全分辨率 p/24 不动（峰窄，
                // 该密度是离线/真机标定的安全值）。评估数 289→106/档（-63%）
                double bestScore = -1;
                double bestP = pitch, bestGx = bounds[0], bestGy = bounds[2];
                double pStep = Math.max(0.1, pitch / 24);
                for (double p = pitch * 0.88; p <= pitch * 1.12; p += pStep) {
                    // 粗扫（5×5，步进 4）：找本档点距的相位峰位
                    int cbx = 0, cby = 0;
                    double cs = -1;
                    for (int ox = -8; ox <= 8; ox += 4) {
                        for (int oy = -8; oy <= 8; oy += 4) {
                            double gx = bounds[0] + ox * (p / 8);
                            double gy = bounds[2] + oy * (p / 8);
                            double s = gridContrast(mask, width, height, gx, gy, p, rows, cols);
                            if (s > cs) {
                                cs = s;
                                cbx = ox;
                                cby = oy;
                            }
                        }
                    }
                    // 精扫（粗扫最优相位 ±4 步）：粗扫点本身在精扫范围内重评，
                    // 全局最优不会被粗扫漏掉
                    for (int ox = cbx - 4; ox <= cbx + 4; ox++) {
                        for (int oy = cby - 4; oy <= cby + 4; oy++) {
                            double gx = bounds[0] + ox * (p / 8);
                            double gy = bounds[2] + oy * (p / 8);
                            double s = gridContrast(mask, width, height, gx, gy, p, rows, cols);
                            if (s > bestScore) {
                                bestScore = s;
                                bestP = p;
                                bestGx = gx;
                                bestGy = gy;
                            }
                        }
                    }
                }
                // 行/列晶格漂移精化。曲面畸变重评：圆柱工件上的码行列弯曲，
                // 静态直线网格对比度被压到门槛下（真机实拍 26x26=0.093，
                // 精化后可达标）——低分候选先精化再用非均匀网格重评
                double[] colX = null, rowY = null;
                if (bestScore < MIN_CONTRAST) {
                    if (bestScore >= 0.04) {
                        colX = refineCols(mask, width, height, bestGx, bestGy, bestP, cols);
                        rowY = refineRows(mask, width, height, colX, bestGy, bestP, rows, cols);
                        double s2 = gridContrastAt(mask, width, height, colX, rowY, rows, cols);
                        if (s2 >= MIN_CONTRAST) {
                            bestScore = s2;
                        }
                    }
                    if (bestScore < MIN_CONTRAST) {
                        diag.append(rows).append('x').append(cols)
                                .append('=').append(bestScore).append("lo ");
                        continue;
                    }
                }
                diag.append(rows).append('x').append(cols)
                        .append('=').append(bestScore)
                        .append(colX != null ? "+ " : " ");
                if (colX == null) {
                    // 质心晶格拟合校正相位。mask 网格对比度在胖点（点径 ~0.8p）
                    // 上是宽平台：±0.7p 内全高分，相位搜索锁在平台肩上——合成
                    // alu_clean 8x32 实测真原点 (91,91) 处对比度 -0.55（谷底，
                    // L 实带内格心踩不上独立码点）、肩位 (85,91) 反而 0.55 峰，
                    // 采样矩阵整体错位半格/一格 → 内核零票（faint/jitter/uneven
                    // 三张失败图的 lastDebugMat 全部如此）。质心是亚像素点心：
                    // 对真晶格残差 <0.1p、错位半格 ≥0.4p，甄别度远高于 mask
                    // 对比度。fitLattice 把格心拉回真晶格后再走常规精化链
                    // 合并带角点伪质心参与拟合：L 臂带的左下内角 = (列 0, 底行)
                    // 点心，只在真原点下与网格重合，打破整数模块平移简并
                    // （faint_T1 实测无带时拟合偏移 +1 列，采样矩阵右移一格 →
                    // 144/312 错）
                    List<double[]> fitPts = cents;
                    if (bandPseudo != null) {
                        fitPts = new ArrayList<>(cents.size() + 1);
                        fitPts.addAll(cents);
                        fitPts.add(bandPseudo);
                    }
                    double[] fit = fitLattice(fitPts, bounds, pitch, rows, cols);
                    if (fit != null) {
                        bestGx = fit[0];
                        bestGy = fit[1];
                        bestP = fit[2];
                    }
                    colX = refineCols(mask, width, height, bestGx, bestGy, bestP, cols);
                    rowY = refineRows(mask, width, height, colX, bestGy, bestP, rows, cols);
                }
                // 格心亮度采样（窗口 top-2 极值，保住 1~2px 小点信号且抗
                // edgeHighlight 反光环单像素污染）
                float[][] lum = sampleLum(gray, width, height, colX, rowY, bestP, brightDots);
                if (DEBUG_DUMP) {
                    lastDebugMat = dumpMatrix(rows, cols, lum, brightDots, otsu, bestScore, bestP, colX, rowY);
                }
                // mask 网格对比度合格说明晶格相位对了，但 faint 型浅打标在 Otsu
                // 下点缘残缺（dot=130 vs base=200，对比 70 刚过半影门槛）：点径
                // 视觉缩小 → 独立点亮度不足 → 全档阈值切不开 → 零票（faint_T1/T2
                // 实证）。格心亮度窗口放大半径：分数半径 0.35→0.5 追加一遍
                // top-2 采样，以本档矩阵 Otsu 重切——更大窗口把整个半影并进
                // 极值采样，浅点亮度抬到背景之上
                float[][] lumWide = sampleLum(gray, width, height, colX, rowY,
                        bestP * LUM_WIDE_RATIO, brightDots);
                int lumWideOtsu = lumMatrixOtsu(lumWide, rows, cols);
                int midWide = cellMidThreshold(lumWide, rows * cols);
                int mid = cellMidThreshold(lum, rows * cols);
                int lumOtsu = lumMatrixOtsu(lum, rows, cols);
                // {阈值, 是否宽窗}：宽窗档索引 ≥ base 档数
                int nBase = 7;
                int[] thresholds = {otsu - 20, otsu - 10, otsu, otsu + 10, otsu + 20,
                        mid, lumOtsu, lumWideOtsu, midWide};
                Decoder kernel = new Decoder();
                for (int ti = 0; ti < thresholds.length; ti++) {
                    int t = thresholds[ti];
                    if (t < 0 || t > 255) {
                        continue;
                    }
                    float[][] src = ti >= nBase ? lumWide : lum;
                    boolean[][] mat = new boolean[rows][cols];
                    for (int my = 0; my < rows; my++) {
                        for (int mx = 0; mx < cols; mx++) {
                            mat[my][mx] = brightDots ? src[my][mx] >= t : src[my][mx] < t;
                        }
                    }
                    tryKernelAllOrientations(mat, rows == cols, kernel, votes);
                    for (int c : votes.values()) {
                        if (c >= 2) {
                            lastDiag = diag.append("HIT2v").toString();
                            return buildVotedResult(votes);
                        }
                    }
                }
                if (!votes.isEmpty()) {
                    lastDiag = diag.append("HIT1v").toString();
                    return buildVotedResult(votes);
                }
            }
        }
        lastDiag = diag.toString();
        return null;
    }

    // ===== 候选尺寸 =====

    /**
     * 由码区边界派生候选尺寸：方形（n0±2 内的 ECC200 方形规格）+ 矩形
     * （宽高比超阈值时追加规格匹配的 ECC200 矩形）。每个候选绑定该边界
     * （网格相位搜索的起点），重复规格去重。
     */
    private static void collectDims(double[] b, double pitch,
                                    List<int[]> dims, List<double[]> dimBounds) {
        double spanX = b[1] - b[0];
        double spanY = b[3] - b[2];
        double span = Math.max(spanX, spanY);
        int n0 = (int) Math.round(span / pitch) + 1;
        for (int n : VALID_SQUARES) {
            if (Math.abs(n - n0) <= sizeTolerance(n, 2)) {
                addDim(dims, dimBounds, n, n, b);
            }
        }
        double aspect = spanX > spanY ? spanX / spanY : spanY / spanX;
        if (aspect >= RECT_ASPECT_RATIO) {
            int nRows0 = (int) Math.round(spanY / pitch) + 1;
            int nCols0 = (int) Math.round(spanX / pitch) + 1;
            for (int[] rect : VALID_RECT_DIMS) {
                if (Math.abs(rect[0] - nRows0) <= 1
                        && Math.abs(rect[1] - nCols0) <= sizeTolerance(rect[1], 1)) {
                    addDim(dims, dimBounds, rect[0], rect[1], b);
                }
            }
        }
    }

    /**
     * 规格匹配容差随规格放大：max(base, 1 + n/16)。固定容差对长码过紧——
     * 点距估计偏差 2% 在 32 模块上累计 0.6 模块（合成图实测 448px/13.69 →
     * nCols0=35，真值 32，±1 越界 → 候选缺失）；n≤26 时即原固定容差
     * （方形 base=2 / 矩形列 base=1），行为不变
     */
    private static int sizeTolerance(int n, int base) {
        return Math.max(base, 1 + n / 16);
    }

    private static void addDim(List<int[]> dims, List<double[]> dimBounds,
                               int rows, int cols, double[] b) {
        for (int[] d : dims) {
            if (d[0] == rows && d[1] == cols) {
                return;
            }
        }
        dims.add(new int[]{rows, cols});
        dimBounds.add(b);
    }

    // ===== 连通域质心 =====

    /**
     * 密度过滤剔除孤立假质心：按 pitch 分桶，3x3 桶邻域计数 <3 的质心
     * 视为孤立散点丢弃。码点间距 ~pitch，真实码区桶密度高；低阈值档
     * 召回的背景碎片质心孤立。O(n) 桶化 + O(n) 邻域求和
     */
    private static List<double[]> filterDense(List<double[]> cents, double pitch, int w, int h) {
        int bw = Math.max(1, (int) (w / pitch) + 1);
        int bh = Math.max(1, (int) (h / pitch) + 1);
        int[] cnt = new int[bw * bh];
        int[] bIdx = new int[cents.size()];
        for (int i = 0; i < cents.size(); i++) {
            double[] p = cents.get(i);
            int bx = (int) (p[0] / pitch);
            int by = (int) (p[1] / pitch);
            if (bx < 0) bx = 0; else if (bx >= bw) bx = bw - 1;
            if (by < 0) by = 0; else if (by >= bh) by = bh - 1;
            bIdx[i] = by * bw + bx;
            cnt[bIdx[i]]++;
        }
        List<double[]> out = new ArrayList<>(cents.size());
        for (int i = 0; i < cents.size(); i++) {
            int bx = bIdx[i] % bw, by = bIdx[i] / bw;
            int around = 0;
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int nx = bx + dx, ny = by + dy;
                    if (nx >= 0 && nx < bw && ny >= 0 && ny < bh) {
                        around += cnt[ny * bw + nx];
                    }
                }
            }
            if (around >= 3) {
                out.add(cents.get(i));
            }
        }
        return out;
    }

    /**
     * 连通域质心提取：4 邻接 BFS，面积两轮过滤（绝对 [3,4000] +
     * 相对中位数 [0.15x, 4x]），数量超限返回 null（视为非点阵图）。
     *
     * @param bandsOut 输出：被面积上限丢弃的"合并带"（面积 > 4 倍中位、
     *                 且 ≤ 图像 1/4——排除极性错误时整幅背景那种巨块）的 bbox
     *                 {minX, maxX, minY, maxY}（像素下标）
     */
    // BFS 复用缓冲（仅解码线程访问——decode 全部调用点都在 scan-decode-thread，
    // 与 DecodeEngine 复用 Bitmap 同一模式）：每帧最多 6 档阈值 × 2 趟（含
    // decode() 内部 /2 重试）= 12 次调用，各自 new int[n]（1MP 帧 4MB）+
    // boolean[n]（1MB）——每帧 ~60MB 垃圾是 miss 帧 GC 卡顿源
    private static int[] bfsStack = new int[0];
    private static boolean[] bfsVisited = new boolean[0];

    private static List<double[]> extractCentroids(boolean[] mask, int width, int height,
                                                   List<int[]> bandsOut) {
        int n = width * height;
        if (bfsStack.length < n) {
            bfsStack = new int[n];
            bfsVisited = new boolean[n];
        }
        int[] stack = bfsStack;
        boolean[] visited = bfsVisited;
        java.util.Arrays.fill(visited, 0, n, false);
        List<double[]> all = new ArrayList<>();
        // 超面积上限的大块（含合并带）：{minX, maxX, minY, maxY, cnt}，相对中位数出来后再筛
        List<int[]> big = new ArrayList<>();
        for (int seed = 0; seed < n; seed++) {
            if (!mask[seed] || visited[seed]) {
                continue;
            }
            long sumX = 0, sumY = 0;
            int cnt = 0, sp = 0;
            int minX = Integer.MAX_VALUE, maxX = -1, minY = Integer.MAX_VALUE, maxY = -1;
            stack[sp++] = seed;
            visited[seed] = true;
            while (sp > 0) {
                int p = stack[--sp];
                int x = p % width, y = p / width;
                sumX += x;
                sumY += y;
                cnt++;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
                if (x > 0 && mask[p - 1] && !visited[p - 1]) {
                    visited[p - 1] = true;
                    stack[sp++] = p - 1;
                }
                if (x < width - 1 && mask[p + 1] && !visited[p + 1]) {
                    visited[p + 1] = true;
                    stack[sp++] = p + 1;
                }
                if (y > 0 && mask[p - width] && !visited[p - width]) {
                    visited[p - width] = true;
                    stack[sp++] = p - width;
                }
                if (y < height - 1 && mask[p + width] && !visited[p + width]) {
                    visited[p + width] = true;
                    stack[sp++] = p + width;
                }
            }
            if (cnt >= 3) {
                if (cnt <= 4000) {
                    all.add(new double[]{(double) sumX / cnt, (double) sumY / cnt, cnt});
                }
                // 面积可能超过 4 倍中位的块（中位数出来前先按保守下限粗收）：
                // 4000/4=1000 对常规点是安全上限，但抖动大点的臂段连通域只有
                // 200~550（jitter_T3 实测），粗收线必须降到 150 才能捕获；
                // 细长形校验（下面）挡住普通大点误入
                if (cnt > 150) {
                    big.add(new int[]{minX, maxX, minY, maxY, cnt});
                }
            }
        }
        if (all.isEmpty()) {
            return null;
        }
        // 相对面积过滤
        List<Integer> areas = new ArrayList<>();
        for (double[] b : all) {
            areas.add((int) b[2]);
        }
        Collections.sort(areas);
        int med = areas.get(areas.size() / 2);
        List<double[]> cents = new ArrayList<>();
        for (double[] b : all) {
            if (b[2] >= med * 0.15 && b[2] <= med * 4) {
                cents.add(new double[]{b[0], b[1]});
            }
        }
        if (bandsOut != null) {
            for (int[] b : big) {
                if (b[4] > med * 4 && b[4] <= n / 4) {
                    bandsOut.add(new int[]{b[0], b[1], b[2], b[3]});
                }
            }
            // 抖动大点：单点面积超 4 倍中位（点径随机 0.85~1.15 倍 + 半影受
            // 阈值波动影响，jitter_T3 实测 L 臂点面积是中位的 4~6 倍）被面积
            // 过滤整条丢弃。粗收的大块里取细长形（长短边 ≥3 倍且短边 ≈ 点径
            // 量级）作为臂带候选——背景颗粒连成的块两个方向都宽，不会命中
            for (int[] b : big) {
                int bw = b[1] - b[0], bh = b[3] - b[2];
                int len = Math.max(bw, bh);
                int wid = Math.min(bw, bh);
                if (len >= 3 * wid && len >= 3) {
                    bandsOut.add(new int[]{b[0], b[1], b[2], b[3]});
                }
            }
        }
        if (cents.isEmpty() || cents.size() > MAX_CENTROIDS) {
            return null;
        }
        return cents;
    }

    /**
     * 最近邻距离中位数 → 点距（点阵高度规则，NN 中位数即点间距；
     * 同点分裂产生的微小距离被中位数自然淹没）。
     */
    private static double nnMedianPitch(List<double[]> cents) {
        int k = cents.size();
        int stride = k > 1200 ? k / 1200 + 1 : 1;
        List<Double> dists = new ArrayList<>();
        for (int i = 0; i < k; i += stride) {
            double best = Double.MAX_VALUE;
            double[] a = cents.get(i);
            for (int j = 0; j < k; j++) {
                if (j == i) {
                    continue;
                }
                double[] b = cents.get(j);
                double dx = a[0] - b[0], dy = a[1] - b[1];
                double d = dx * dx + dy * dy;
                if (d < best) {
                    best = d;
                }
            }
            if (best < Double.MAX_VALUE) {
                dists.add(Math.sqrt(best));
            }
        }
        if (dists.size() < 10) {
            return -1;
        }
        Collections.sort(dists);
        return dists.get(dists.size() / 2);
    }

    /**
     * 质心 2%/98% 分位边界（抗孤立噪点外扩）。
     */
    private static double[] percentileBounds(List<double[]> cents) {
        List<Double> xs = new ArrayList<>(), ys = new ArrayList<>();
        for (double[] c : cents) {
            xs.add(c[0]);
            ys.add(c[1]);
        }
        Collections.sort(xs);
        Collections.sort(ys);
        int lo = Math.max(0, (int) (xs.size() * 0.02));
        int hi = Math.min(xs.size() - 1, (int) (xs.size() * 0.98));
        return new double[]{xs.get(lo), xs.get(hi), ys.get(lo), ys.get(hi)};
    }

    /**
     * 质心密度聚簇边界：按 pitch 分桶，取最大连通占据桶簇的包围盒。
     * 暗底帧（flash_dark 型黑环氧压痕）低阈值档（otsu-25/-12）把背景噪点
     * 放行成散布全图的假质心——噪点占多数时 2%/98% 分位边界仍是全图，
     * n0 = span/pitch 爆到 100+，候选尺寸区间倒挂成空集，网格搜索整层
     * 根本没跑（真机 pBn111~650 帧无任何 NxN 行实证）。真码质心在 ~pitch
     * 网格上连续占据成紧密大簇、背景噪点成小碎片簇——最大连通簇 bbox
     * 即码区。聚簇退化（<4 桶）回退分位。桶数 ≤ 像素数，复用 BFS 缓冲。
     */
    private static double[] clusterBounds(List<double[]> cents, double pitch, int w, int h) {
        int bw = Math.max(1, (int) (w / pitch) + 1);
        int bh = Math.max(1, (int) (h / pitch) + 1);
        int nb = bw * bh;
        if (bfsStack.length < nb) {
            bfsStack = new int[nb];
            bfsVisited = new boolean[nb];
        }
        int[] stack = bfsStack;
        boolean[] seen = bfsVisited;
        java.util.Arrays.fill(seen, 0, nb, false);
        boolean[] occ = new boolean[nb];
        for (double[] c : cents) {
            int bx = (int) (c[0] / pitch), by = (int) (c[1] / pitch);
            if (bx < 0) bx = 0; else if (bx >= bw) bx = bw - 1;
            if (by < 0) by = 0; else if (by >= bh) by = bh - 1;
            occ[by * bw + bx] = true;
        }
        int bestSize = 0, bestLoX = 0, bestHiX = 0, bestLoY = 0, bestHiY = 0;
        for (int s = 0; s < nb; s++) {
            if (!occ[s] || seen[s]) {
                continue;
            }
            int top = 0, cnt = 0;
            stack[top++] = s;
            seen[s] = true;
            int loX = bw, hiX = -1, loY = bh, hiY = -1;
            while (top > 0) {
                int cur = stack[--top];
                cnt++;
                int cx = cur % bw, cy = cur / bw;
                if (cx < loX) loX = cx;
                if (cx > hiX) hiX = cx;
                if (cy < loY) loY = cy;
                if (cy > hiY) hiY = cy;
                if (cx + 1 < bw && occ[cur + 1] && !seen[cur + 1]) {
                    seen[cur + 1] = true;
                    stack[top++] = cur + 1;
                }
                if (cx > 0 && occ[cur - 1] && !seen[cur - 1]) {
                    seen[cur - 1] = true;
                    stack[top++] = cur - 1;
                }
                if (cy + 1 < bh && occ[cur + bw] && !seen[cur + bw]) {
                    seen[cur + bw] = true;
                    stack[top++] = cur + bw;
                }
                if (cy > 0 && occ[cur - bw] && !seen[cur - bw]) {
                    seen[cur - bw] = true;
                    stack[top++] = cur - bw;
                }
            }
            if (cnt > bestSize) {
                bestSize = cnt;
                bestLoX = loX;
                bestHiX = hiX;
                bestLoY = loY;
                bestHiY = hiY;
            }
        }
        if (bestSize >= 4) {
            return new double[]{bestLoX * pitch, (bestHiX + 1) * pitch,
                    bestLoY * pitch, (bestHiY + 1) * pitch};
        }
        return percentileBounds(cents);
    }

    // ===== 网格对齐 =====

    /**
     * 质心晶格最小二乘拟合：解 {gx, gy, p} 使质心到最近格心的残差平方和最小。
     * 多起点（gx/gy 各 ±半点距 5 档）防局部极小；内点（残差 <0.45p 的质心）
     * 数与 RMS 双门槛校验。返回 null = 无可信拟合（调用方保持原相位）。
     */
    private static double[] fitLattice(List<double[]> cents, double[] bounds,
                                       double pitch, int rows, int cols) {
        double bestRms = Double.MAX_VALUE;
        double[] best = null;
        int bestInl = 0;
        for (int oy = -2; oy <= 2; oy++) {
            for (int ox = -2; ox <= 2; ox++) {
                double gx = bounds[0] + ox * pitch * 0.25;
                double gy = bounds[2] + oy * pitch * 0.25;
                double p = pitch;
                int inl = 0;
                double rms = Double.MAX_VALUE;
                for (int it = 0; it < 3; it++) {
                    // 分配：质心 → 最近格心（残差 0.45p 内）
                    double sX = 0, sXc = 0, sC = 0, sCc = 0;
                    double sY = 0, sYr = 0, sR = 0, sRr = 0;
                    inl = 0;
                    for (double[] c : cents) {
                        int mx = (int) Math.round((c[0] - gx) / p);
                        int my = (int) Math.round((c[1] - gy) / p);
                        if (mx < 0 || mx >= cols || my < 0 || my >= rows) {
                            continue;
                        }
                        double rx = c[0] - gx - mx * p;
                        double ry = c[1] - gy - my * p;
                        if (rx * rx + ry * ry > 0.2025 * p * p) {
                            continue;
                        }
                        inl++;
                        sX += c[0];
                        sXc += c[0] * mx;
                        sC += mx;
                        sCc += (double) mx * mx;
                        sY += c[1];
                        sYr += c[1] * my;
                        sR += my;
                        sRr += (double) my * my;
                    }
                    if (inl < 8) {
                        rms = Double.MAX_VALUE;
                        break;
                    }
                    // 法方程解 gx + p·S_c/N = S_x/N …（x 轴含列号，y 轴含行号）
                    double detX = (double) inl * sCc - sC * sC;
                    double detY = (double) inl * sRr - sR * sR;
                    if (Math.abs(detX) < 1e-9 || Math.abs(detY) < 1e-9) {
                        rms = Double.MAX_VALUE;
                        break;
                    }
                    double ngx = (sX * sCc - sXc * sC) / detX;
                    double np = (inl * sXc - sC * sX) / detX;
                    double ngy = (sY * sRr - sYr * sR) / detY;
                    double npy = (inl * sYr - sR * sY) / detY;
                    // 行/列步距应一致（矩形码两方向同点距），取均值互相约束
                    p = Math.max(pitch * 0.85, Math.min(pitch * 1.15, (np + npy) / 2));
                    gx = ngx;
                    gy = ngy;
                    // 收敛后算 RMS
                    if (it == 2) {
                        double ss = 0;
                        for (double[] c : cents) {
                            int mx = (int) Math.round((c[0] - gx) / p);
                            int my = (int) Math.round((c[1] - gy) / p);
                            if (mx < 0 || mx >= cols || my < 0 || my >= rows) {
                                continue;
                            }
                            double rx = c[0] - gx - mx * p;
                            double ry = c[1] - gy - my * p;
                            double d2 = rx * rx + ry * ry;
                            if (d2 <= 0.45 * 0.45 * p * p) {
                                ss += d2;
                            }
                        }
                        rms = Math.sqrt(ss / Math.max(1, inl));
                    }
                }
                // 原点偏移整数倍点距的解与真解残差相同（简并），但会把边缘
                // 若干列/行的质心映射出网格（faint_T3 实测偏移 +2p 时 inl
                // 170→85）——真解内点数严格最多，以内点数优先、RMS 次之排序
                if (best == null || inl > bestInl
                        || (inl == bestInl && rms < bestRms)) {
                    bestRms = rms;
                    bestInl = inl;
                    best = new double[]{gx, gy, p};
                }
            }
        }
        // 校验：内点至少覆盖较长边（8x32 → ≥32 点），RMS < 0.3p
        if (DEBUG_DUMP) {
            System.out.println("fitLattice rows=" + rows + " cols=" + cols
                    + " bounds=[" + (int) bounds[0] + "," + (int) bounds[2] + "]"
                    + " best=" + (best == null ? "null" : String.format("(%.1f,%.1f,p=%.2f)", best[0], best[1], best[2]))
                    + " inl=" + bestInl + " rms=" + (bestRms == Double.MAX_VALUE ? "-" : String.format("%.2f", bestRms))
                    + " gate inl>=" + Math.max(rows, cols) + " rms<" + String.format("%.2f", 0.3 * pitch));
        }
        if (best == null || bestInl < Math.max(rows, cols) || bestRms > 0.3 * pitch) {
            return null;
        }
        return best;
    }

    /**
     * 网格对比度：晶格格心 mask 命中率 − 半点距偏移处命中率。
     * 点阵对齐时格心大量命中、间隙几乎为 0；失配时两者接近。
     */
    private static double gridContrast(boolean[] mask, int width, int height,
                                       double gx, double gy, double p, int rows, int cols) {
        double on = 0, off = 0;
        int cnt = 0;
        for (int my = 0; my < rows; my++) {
            for (int mx = 0; mx < cols; mx++) {
                int ix = (int) Math.round(gx + mx * p);
                int iy = (int) Math.round(gy + my * p);
                if (ix >= 0 && iy >= 0 && ix < width && iy < height) {
                    on += mask[iy * width + ix] ? 1 : 0;
                }
                int jx = (int) Math.round(gx + (mx + 0.5) * p);
                int jy = (int) Math.round(gy + (my + 0.5) * p);
                if (jx >= 0 && jy >= 0 && jx < width && jy < height) {
                    off += mask[jy * width + jx] ? 1 : 0;
                }
                cnt++;
            }
        }
        return cnt > 0 ? (on - off) / cnt : 0;
    }

    /**
     * 非均匀网格对比度：用行/列精化后的独立格心坐标重评。曲面弯曲/透视
     * 畸变场景下行列不直，静态直线网格分数失真；格心取精化坐标、
     * 空隙点取相邻格心中点（边界列/行按末差外推半格）。
     */
    private static double gridContrastAt(boolean[] mask, int width, int height,
                                         double[] colX, double[] rowY, int rows, int cols) {
        double on = 0, off = 0;
        int cnt = 0;
        for (int my = 0; my < rows; my++) {
            for (int mx = 0; mx < cols; mx++) {
                int ix = (int) Math.round(colX[mx]);
                int iy = (int) Math.round(rowY[my]);
                if (ix >= 0 && iy >= 0 && ix < width && iy < height) {
                    on += mask[iy * width + ix] ? 1 : 0;
                }
                double jx, jy;
                if (mx + 1 < cols) {
                    jx = (colX[mx] + colX[mx + 1]) / 2;
                } else if (mx > 0) {
                    jx = colX[mx] + (colX[mx] - colX[mx - 1]) / 2;
                } else {
                    jx = colX[mx] + 0.5;
                }
                if (my + 1 < rows) {
                    jy = (rowY[my] + rowY[my + 1]) / 2;
                } else if (my > 0) {
                    jy = rowY[my] + (rowY[my] - rowY[my - 1]) / 2;
                } else {
                    jy = rowY[my] + 0.5;
                }
                int jxi = (int) Math.round(jx), jyi = (int) Math.round(jy);
                if (jxi >= 0 && jyi >= 0 && jxi < width && jyi < height) {
                    off += mask[jyi * width + jxi] ? 1 : 0;
                }
                cnt++;
            }
        }
        return cnt > 0 ? (on - off) / cnt : 0;
    }

    /**
     * 列晶格漂移精化：每列在 ±p*0.3 内搜索整列 mask 命中峰值，
     * 再在峰值邻域求加权质心（0.5px 步进）。
     */
    private static double[] refineCols(boolean[] mask, int width, int height,
                                       double gx, double gy, double p, int n) {
        double[] colX = new double[n];
        int r = Math.max(2, (int) Math.round(p * 0.3));
        for (int mx = 0; mx < n; mx++) {
            double base = gx + mx * p;
            double best = -1;
            double bestD = 0;
            for (int d = -r; d <= r; d++) {
                double s = colHit(mask, width, height, base + d, gy, p, n);
                if (s > best) {
                    best = s;
                    bestD = d;
                }
            }
            double wsum = 0, sum = 0;
            for (double d = bestD - 1; d <= bestD + 1; d += 0.5) {
                double w = colHit(mask, width, height, base + d, gy, p, n);
                wsum += w;
                sum += w * (base + d);
            }
            colX[mx] = wsum > 0 ? sum / wsum : base;
        }
        return colX;
    }

    private static double[] refineRows(boolean[] mask, int width, int height,
                                       double[] colX, double gy, double p, int rows, int cols) {
        double[] rowY = new double[rows];
        int r = Math.max(2, (int) Math.round(p * 0.3));
        for (int my = 0; my < rows; my++) {
            double base = gy + my * p;
            double best = -1;
            double bestD = 0;
            for (int d = -r; d <= r; d++) {
                double s = rowHit(mask, width, height, colX, base + d, cols);
                if (s > best) {
                    best = s;
                    bestD = d;
                }
            }
            double wsum = 0, sum = 0;
            for (double d = bestD - 1; d <= bestD + 1; d += 0.5) {
                double w = rowHit(mask, width, height, colX, base + d, cols);
                wsum += w;
                sum += w * (base + d);
            }
            rowY[my] = wsum > 0 ? sum / wsum : base;
        }
        return rowY;
    }

    private static double colHit(boolean[] mask, int width, int height,
                                 double cx, double gy, double p, int n) {
        int ix = (int) Math.round(cx);
        if (ix < 0 || ix >= width) {
            return 0;
        }
        double sum = 0;
        for (int my = 0; my < n; my++) {
            int iy = (int) Math.round(gy + my * p);
            if (iy >= 0 && iy < height) {
                sum += mask[iy * width + ix] ? 1 : 0;
            }
        }
        return sum;
    }

    private static double rowHit(boolean[] mask, int width, int height,
                                 double[] colX, double cy, int cols) {
        int iy = (int) Math.round(cy);
        if (iy < 0 || iy >= height) {
            return 0;
        }
        double sum = 0;
        for (int mx = 0; mx < cols && mx < colX.length; mx++) {
            int ix = (int) Math.round(colX[mx]);
            if (ix >= 0 && ix < width) {
                sum += mask[iy * width + ix] ? 1 : 0;
            }
        }
        return sum;
    }

    // ===== 格心采样与内核解码 =====

    /** 浅打标补充档的格心采样窗放大比例（0.35→0.5，把半影并入极值窗） */
    private static final double LUM_WIDE_RATIO = Math.sqrt(2);

    /**
     * 格心亮度采样：半径 p*0.35 的方形窗均值（≈点径 0.8p 的内切区域）。
     */
    private static float[][] sampleLum(byte[] gray, int width, int height,
                                       double[] colX, double[] rowY, double p,
                                       boolean brightDots) {
        int rows = rowY.length, cols = colX.length;
        int r = Math.max(1, (int) Math.round(p * 0.35));
        float[][] lum = new float[rows][cols];
        for (int my = 0; my < rows; my++) {
            for (int mx = 0; mx < cols; mx++) {
                int cx = (int) Math.round(colX[mx]);
                int cy = (int) Math.round(rowY[my]);
                // 点径 1~2px 的码点在 (2r+1)^2 均值窗口里只占 ~4/25，信号被
                // 稀释 6 倍（暗点 v80 底 v130 → 均值 122，阈值全档切不开，
                // 真机网格达标后内核零 votes 的根因）——取窗口内最亮/最暗 2 像素
                // 的均值（top-2）：保住小点信号的同时，单像素的 edgeHighlight
                // 反光环污染（flash_dark 压痕受光侧凸起环微亮）被第二极值摊薄，
                // 比单极值抗噪
                int best1 = brightDots ? -1 : 256;
                int best2 = brightDots ? -1 : 256;
                for (int dy = -r; dy <= r; dy++) {
                    int y = cy + dy;
                    if (y < 0 || y >= height) {
                        continue;
                    }
                    for (int dx = -r; dx <= r; dx++) {
                        int x = cx + dx;
                        if (x < 0 || x >= width) {
                            continue;
                        }
                        int v = gray[y * width + x] & 0xFF;
                        if (brightDots ? v > best1 : v < best1) {
                            best2 = best1;
                            best1 = v;
                        } else if (brightDots ? v > best2 : v < best2) {
                            best2 = v;
                        }
                    }
                }
                // 哨兵回退：窗口空（越界）取 128；窗口单像素（1px 窗）取单极值
                int sample;
                if (brightDots) {
                    sample = best1 < 0 ? 128
                            : (best2 < 0 ? best1 : (best1 + best2) / 2);
                } else {
                    sample = best1 > 255 ? 128
                            : (best2 > 255 ? best1 : (best1 + best2) / 2);
                }
                lum[my][mx] = sample;
            }
        }
        return lum;
    }

    /** 采样矩阵自身的 Otsu 阈值：格心极值采样后点/底双峰分布与图像全局
     *  亮度分布差异大，用矩阵直方图 Otsu 自适应切分，比固定 otsu±20 档贴合 */
    private static int lumMatrixOtsu(float[][] lum, int rows, int cols) {
        int[] hist = new int[256];
        int n = 0;
        for (int y = 0; y < rows; y++) {
            for (int x = 0; x < cols; x++) {
                int v = (int) lum[y][x];
                if (v < 0) v = 0; else if (v > 255) v = 255;
                hist[v]++;
                n++;
            }
        }
        if (n == 0) {
            return 128;
        }
        double sum = 0;
        for (int i = 0; i < 256; i++) {
            sum += i * hist[i];
        }
        double sumB = 0, wB = 0;
        double bestVar = -1;
        int bestT = 128;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) {
                continue;
            }
            double wF = n - wB;
            if (wF == 0) {
                break;
            }
            sumB += t * hist[t];
            double mB = sumB / wB, mF = (sum - sumB) / wF;
            double var = wB * wF * (mB - mF) * (mB - mF);
            if (var > bestVar) {
                bestVar = var;
                bestT = t;
            }
        }
        return bestT;
    }

    /**
     * 格心亮度中值（排序取中）：阈值扫描补充档。
     */
    private static int cellMidThreshold(float[][] lum, int n) {
        List<Float> vals = new ArrayList<>();
        for (float[] row : lum) {
            for (float v : row) {
                vals.add(v);
            }
        }
        Collections.sort(vals);
        return Math.round(vals.get(vals.size() / 2));
    }

    /**
     * DM 解码内核直解 × 方向旋转（内核不做定位，需自行覆盖旋转）。
     * 矩形码旋转后尺寸不合法（内核 FormatException），仅方形尝试 4 方向。
     */
    private static void tryKernelAllOrientations(boolean[][] mat, boolean square, Decoder kernel,
                                                 Map<String, Integer> votes) {
        boolean[][] cur = mat;
        for (int rot = 0; rot < 4; rot++) {
            try {
                DecoderResult dr = kernel.decode(cur);
                String text = dr != null ? dr.getText() : null;
                if (text != null && !text.isEmpty()) {
                    votes.merge(text, 1, Integer::sum);
                    return; // 任一方向成功即可（旋转间结果相同）
                }
            } catch (Exception ignored) {
                // FormatException / ChecksumException：该方向/阈值不可解
            }
            if (!square) {
                return;
            }
            cur = rotate90(cur);
        }
    }

    private static boolean[][] rotate90(boolean[][] mat) {
        int n = mat.length;
        boolean[][] out = new boolean[n][n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                out[x][n - 1 - y] = mat[y][x];
            }
        }
        return out;
    }

    /**
     * 文本多数派输出：唯一文本直接采用；多文本取票数最高者
     * （不同阈值/极性读出一致才可信）。
     */
    private static Result buildVotedResult(Map<String, Integer> votes) {
        String bestText = null;
        int bestCnt = 0;
        for (Map.Entry<String, Integer> e : votes.entrySet()) {
            if (e.getValue() > bestCnt) {
                bestText = e.getKey();
                bestCnt = e.getValue();
            }
        }
        return bestText == null ? null
                : new Result(bestText, null, null, BarcodeFormat.DATA_MATRIX);
    }
}
