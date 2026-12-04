package com.weifu.scanplugin.camera;

/**
 * 图像预处理器（F-25 ~ F-28）
 * <p>
 * DPM（Direct Part Marking，零件直接刻印码）增强核心：
 * 金属刻印的 DM 码普遍存在低对比度、明暗不均、反光、点阵网格等问题，
 * zxing 默认的全局阈值二值化对此类图像几乎无识别能力。
 * <p>
 * 本类提供以下处理（均基于灰度 byte[]，每像素 0~255）：
 * 1. 自适应二值化：积分图求局部均值，O(1)/像素，解决明暗不均（F-25）；
 * 2. 反色：适配暗底亮码（激光刻印白字）（F-26）；
 * 3. 旋转：0/90/180/270 四方向重试（F-27）；
 * 4. ROI 裁剪 + 2 倍最近邻放大：提升小尺寸 DM 码模块分辨率（F-28）。
 */
final class ImagePreprocessor {

    private ImagePreprocessor() {
    }

    /** 自适应二值化窗口（奇数） */
    static final int ADAPTIVE_WINDOW = 25;
    /** 均值偏移阈值 C：像素低于局部均值-C 判为黑 */
    static final int ADAPTIVE_C = 12;

    /**
     * 自适应二值化（局部均值法，积分图加速）
     *
     * @param gray   灰度图（将被原地修改）
     * @param width  宽
     * @param height 高
     */
    static void adaptiveThreshold(byte[] gray, int width, int height) {
        adaptiveThreshold(gray, width, height, ADAPTIVE_WINDOW, ADAPTIVE_C);
    }

    /**
     * 自适应二值化（可调窗口与阈值偏移）：
     * - 窗口需覆盖 ≥2 个模块间距，否则局部均值跟随圆点自适应，会把点"吃掉"；
     *   ROI 放大路径中模块间距同步放大，窗口需按放大倍数同步扩大；
     * - C 是"黑判定余量"：低对比圆点码（点与背景灰度差 < C）需减小 C 才能取到弱黑点。
     *
     * @param window 局部均值窗口边长（奇数化处理）
     * @param c      像素低于局部均值-c 判为黑
     */
    static void adaptiveThreshold(byte[] gray, int width, int height, int window, int c) {
        if (window < 3) {
            window = 3;
        } else if (window % 2 == 0) {
            window++;
        }
        // 积分图 (width+1) x (height+1)，用 long 防溢出
        long[] integral = new long[(width + 1) * (height + 1)];
        for (int y = 0; y < height; y++) {
            long rowSum = 0;
            for (int x = 0; x < width; x++) {
                rowSum += (gray[y * width + x] & 0xFF);
                integral[(y + 1) * (width + 1) + (x + 1)] =
                        integral[y * (width + 1) + (x + 1)] + rowSum;
            }
        }
        int half = window / 2;
        for (int y = 0; y < height; y++) {
            int y1 = Math.max(0, y - half);
            int y2 = Math.min(height - 1, y + half);
            for (int x = 0; x < width; x++) {
                int x1 = Math.max(0, x - half);
                int x2 = Math.min(width - 1, x + half);
                int area = (y2 - y1 + 1) * (x2 - x1 + 1);
                long sum = integral[(y2 + 1) * (width + 1) + (x2 + 1)]
                        - integral[y1 * (width + 1) + (x2 + 1)]
                        - integral[(y2 + 1) * (width + 1) + x1]
                        + integral[y1 * (width + 1) + x1];
                int mean = (int) (sum / area);
                int pixel = gray[y * width + x] & 0xFF;
                gray[y * width + x] = (byte) (pixel < mean - c ? 0 : 255);
            }
        }
    }

    /**
     * 反色（F-26）
     */
    static void invert(byte[] gray) {
        for (int i = 0; i < gray.length; i++) {
            gray[i] = (byte) (255 - (gray[i] & 0xFF));
        }
    }

    /**
     * 旋转灰度图（F-27）
     *
     * @param degrees 90/180/270，其他值原样返回
     * @return 旋转后的新数组（宽高互换）
     */
    static byte[] rotate(byte[] gray, int width, int height, int degrees) {
        if (degrees == 0) {
            return gray;
        }
        if (degrees == 180) {
            byte[] out = new byte[gray.length];
            for (int i = 0; i < gray.length; i++) {
                out[i] = gray[gray.length - 1 - i];
            }
            return out;
        }
        // 90 或 270（行列主序，目标图行宽 = newWidth = height）
        int newWidth = height;
        int newHeight = width;
        byte[] out = new byte[gray.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int src = y * width + x;
                int dst;
                if (degrees == 90) {
                    // 顺时针 90°: (x,y) -> 新图 (x'=height-1-y 列, y'=x 行)
                    // dst = y' * newWidth + x' = x * newWidth + (height - 1 - y)
                    // 注意分母是 height（源图高=目标行数相关），原公式误用 newHeight
                    // 导致 dst 越界（真机竖屏 rotation=90/270 每帧 ArrayIndexOutOfBounds）
                    dst = x * newWidth + (height - 1 - y);
                } else {
                    // 逆时针 90°（顺时针 270°）: (x,y) -> 新图 (x'=y 列, y'=width-1-x 行)
                    // dst = y' * newWidth + x' = (width - 1 - x) * newWidth + y
                    dst = (width - 1 - x) * newWidth + y;
                }
                out[dst] = gray[src];
            }
        }
        return out;
    }

    /**
     * 中心 ROI 裁剪 + 放大（F-28）
     *
     * @param ratioX  ROI 宽占原图比例 (0,1]
     * @param ratioY  ROI 高占原图比例 (0,1]
     * @param scale   放大倍数（>=1）
     * @return {bytes, width, height}
     */
    static Object[] cropAndScale(byte[] gray, int width, int height,
                                 float ratioX, float ratioY, int scale) {
        int cropW = Math.max(1, (int) (width * ratioX));
        int cropH = Math.max(1, (int) (height * ratioY));
        int offX = (width - cropW) / 2;
        int offY = (height - cropH) / 2;

        int outW = cropW * scale;
        int outH = cropH * scale;
        byte[] out = new byte[outW * outH];
        for (int y = 0; y < outH; y++) {
            int srcY = offY + y / scale;
            for (int x = 0; x < outW; x++) {
                int srcX = offX + x / scale;
                out[y * outW + x] = gray[srcY * width + srcX];
            }
        }
        return new Object[]{out, outW, outH};
    }

    /**
     * 中心裁剪 + 双线性放大（cropAndScale 的小点距分支升级版，wms-2.0 同款）。
     * 最近邻整数放大会把 1~2px 压痕圆点碎裂成块斑（质心提取丢点、DotGridDecoder
     * 网格对比度被污染）；双线性在整数倍下平滑点形，点径翻倍后质心召回完整。
     * 像素预算约束由调用方保证（输出 ≤1.2MP）。
     *
     * @return {bytes, width, height}
     */
    static Object[] cropAndScaleBilinear(byte[] gray, int width, int height,
                                         float ratioX, float ratioY, int scale) {
        if (scale <= 1) {
            // 无放大：纯中心裁剪，最近邻与双线性等价（1:1 映射）
            return cropAndScale(gray, width, height, ratioX, ratioY, 1);
        }
        int cropW = Math.max(1, (int) (width * ratioX));
        int cropH = Math.max(1, (int) (height * ratioY));
        int offX = (width - cropW) / 2;
        int offY = (height - cropH) / 2;
        int outW = cropW * scale;
        int outH = cropH * scale;
        byte[] out = new byte[outW * outH];
        for (int y = 0; y < outH; y++) {
            // 采样中心对齐（与 bilinearScale 同核）：(y+0.5)/scale - 0.5
            float sy = (y + 0.5f) / scale - 0.5f;
            int y0 = (int) Math.floor(sy);
            float fy = sy - y0;
            int y1 = Math.min(cropH - 1, y0 + 1);
            y0 = Math.max(0, y0);
            for (int x = 0; x < outW; x++) {
                float sx = (x + 0.5f) / scale - 0.5f;
                int x0 = (int) Math.floor(sx);
                float fx = sx - x0;
                int x1 = Math.min(cropW - 1, x0 + 1);
                x0 = Math.max(0, x0);
                float p = (gray[(offY + y0) * width + offX + x0] & 0xFF) * (1 - fx) * (1 - fy)
                        + (gray[(offY + y0) * width + offX + x1] & 0xFF) * fx * (1 - fy)
                        + (gray[(offY + y1) * width + offX + x0] & 0xFF) * (1 - fx) * fy
                        + (gray[(offY + y1) * width + offX + x1] & 0xFF) * fx * fy;
                out[y * outW + x] = (byte) Math.round(p);
            }
        }
        return new Object[]{out, outW, outH};
    }

    /**
     * Otsu 全局阈值（类间方差最大化）：点距估计专用。
     * adaptiveThreshold 的局部窗口在"点径≈窗口"时会切断大点（点中心局部
     * 均值被拉低反而不黑），run 统计失真——全局阈值保持点结构完整
     */
    static int otsuThreshold(byte[] gray) {
        int[] hist = new int[256];
        for (byte b : gray) {
            hist[b & 0xFF]++;
        }
        int total = gray.length;
        double sum = 0;
        for (int i = 0; i < 256; i++) {
            sum += (double) i * hist[i];
        }
        double sumB = 0;
        int wB = 0;
        double maxVar = -1;
        int threshold = 127;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) {
                continue;
            }
            int wF = total - wB;
            if (wF == 0) {
                break;
            }
            sumB += (double) t * hist[t];
            double mB = sumB / wB, mF = (sum - sumB) / wF;
            double var = wB * (double) wF * (mB - mF) * (mB - mF);
            if (var > maxVar) {
                maxVar = var;
                threshold = t;
            }
        }
        return threshold;
    }

    /** 投影自相关周期检测的最小/最大滞后（像素）：覆盖 /480 尺度下 3~60px 点距 */
    private static final int PITCH_MIN_LAG = 3;
    private static final int PITCH_MAX_LAG = 60;
    /** 周期峰显著性门槛（峰值 / 零滞后）：无点阵结构（纯噪/虚焦/纯平）低于此值 */
    private static final double PITCH_MIN_PROMINENCE = 0.18;
    /**
     * 倍频甄别：取第一个达到（局部峰）峰值 60% 的局部峰（点距 p 处），而非
     * 2p/3p——半点距处 comb 无峰（仅为 p 峰的 10~40%），2p 处与 p 等高或略低
     * （机械抖动图 2p 可高 ~7%），60% 两侧都留足余量
     */
    private static final double PITCH_HARMONIC_RATIO = 0.6;

    /**
     * 点阵码点距估计（像素，返回值与输入图同尺度；调用方自行决定是否先降采样）：
     * Otsu 全局二值化 → 黑像素列/行投影 → 投影自相关，取周期 = 点距。
     * <p>
     * 码点只出现在模块格位上，列（行）黑像素计数在点距处呈 comb 周期，与点径、
     * 极性（亮底暗点/暗底亮点）、半影都无关；半点距滞后处 comb 无峰（自相关在
     * p/2 处仅为峰值的 ~10~40%），倍频（2p/3p）与 p 等高——取"第一个达峰值 70%
     * 的局部峰"即 p。
     * <p>
     * 取代原"点径游程中位数 / 0.8"：该系数假设点径恒为点距 0.8 倍，实为渲染/
     * 拍摄相关（锐利实心圆点 ~0.6 倍 → 点距 14px 被估成 9~11，恰卡在下游
     * pitch 门两侧：真机相册同图 pitch=9 → pitchNorm 跳过全灭 / pitch=11 →
     * 命中）；且原实现对未排序游程取中位、细间隙被 run≥2 滤除，估计随机跳动。
     * 无显著周期（虚焦/无码/纯噪）返回 -1。
     */
    static int estimateDotPitch(byte[] gray, int width, int height) {
        try {
            int factor = Math.max(1, width / 480);
            int w = width / factor, h = height / factor;
            if (w < 100 || h < 100) {
                return -1;
            }
            // factor=1 时 downscale 原样返回入参——本函数只读不写，但保持克隆语义
            // 与旧实现 caller 图不被修改的预期一致（相册路径之后还要跑 dg/链族）
            byte[] img = factor == 1 ? gray : downscale(gray, width, height, factor);
            // Otsu 全局阈值而非 adaptiveThreshold：局部窗口与点径相当时会把
            // 大点切碎（点径 12px ≈ 窗口 15px 的生成图/特写照）
            int otsu = otsuThreshold(img);
            int[] colP = new int[w], rowP = new int[h];
            for (int y = 0; y < h; y++) {
                int base = y * w;
                for (int x = 0; x < w; x++) {
                    if ((img[base + x] & 0xFF) < otsu) {
                        colP[x]++;
                        rowP[y]++;
                    }
                }
            }
            int maxLag = Math.min(PITCH_MAX_LAG, Math.min(w, h) - 3);
            if (maxLag < PITCH_MIN_LAG) {
                return -1;
            }
            // 列/行投影自相关按各自零滞后归一后取平均（矩形码两个方向点距相同）
            double[] ac = new double[maxLag + 1];
            int dirs = 0;
            dirs += projectAutocorr(colP, maxLag, ac);
            dirs += projectAutocorr(rowP, maxLag, ac);
            if (dirs == 0) {
                return -1;
            }
            // 峰值只取"局部峰"：自相关从 lag 1 起单调衰减的包络尾巴（宽点/
            // 机械抖动点的 smooth 包络，lag 3 处可高于 comb 峰本身）不是周期峰，
            // 计入峰值会把真实点距的 comb 峰压到门槛下（alu_jitter 实测 0.78 vs
            // 尾巴 1.36 → 误返回 -1）
            double peak = 0;
            for (int lag = PITCH_MIN_LAG; lag <= maxLag; lag++) {
                if (isLocalMax(ac, lag, maxLag) && ac[lag] > peak) {
                    peak = ac[lag];
                }
            }
            if (peak / dirs < PITCH_MIN_PROMINENCE) {
                return -1;
            }
            double threshold = peak * PITCH_HARMONIC_RATIO;
            for (int lag = PITCH_MIN_LAG; lag <= maxLag; lag++) {
                if (ac[lag] >= threshold && isLocalMax(ac, lag, maxLag)) {
                    return lag;
                }
            }
            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** lag 处是否局部峰（两侧邻居均不高于本点）；ac 仅 1..maxLag 有值 */
    private static boolean isLocalMax(double[] ac, int lag, int maxLag) {
        return ac[lag] >= ac[lag - 1] && (lag == maxLag || ac[lag] >= ac[lag + 1]);
    }

    /**
     * 投影自相关（去均值），按零滞后归一后累加进 acc：
     * acc[lag] += R(lag) / R(0)。返回 1（有起伏）/ 0（投影恒定，不参与）。
     */
    private static int projectAutocorr(int[] p, int maxLag, double[] acc) {
        int n = p.length;
        double mean = 0;
        for (int v : p) {
            mean += v;
        }
        mean /= n;
        double[] d = new double[n];
        for (int i = 0; i < n; i++) {
            d[i] = p[i] - mean;
        }
        double r0 = 0;
        for (double v : d) {
            r0 += v * v;
        }
        if (r0 <= 0) {
            return 0;
        }
        // 从 lag=1 起算：PITCH_MIN_LAG 处的局部峰判定需要左侧邻居——投影自相关
        // 从 lag 1 起单调衰减（宽点的 smooth 包络），lag 3 只是衰减尾巴而非峰；
        // 不填 ac[2] 会把尾巴误判成局部峰（全分辨率点距 14 被估成 3）
        for (int lag = 1; lag <= maxLag; lag++) {
            double s = 0;
            for (int i = 0; i + lag < n; i++) {
                s += d[i] * d[i + lag];
            }
            acc[lag] += s / r0;
        }
        return 1;
    }

    /**
     * 平坦高对比底判定（点阵码链族优先级提示）：Otsu 高侧（背景）标准差小
     * 且与低侧（码点）均值差大——"铝面干净均匀光照"形态。
     * <p>
     * 这类图的直方图均衡化只会把窄分布的喷砂颗粒噪声拉伸到全量程（全参数
     * 扫描实证：合成 alu_clean 的 eq 变体 0 组合成功，唯一可解区是"原始灰度
     * + 大窗 + 低 C"）；而光照不均的图（eq 的目标场景）背景 std 显著更大。
     * 仅用于变体优先级排序，不据此跳过任何变体。
     */
    static boolean isFlatHighContrast(byte[] gray) {
        if (gray == null || gray.length < 64 * 64) {
            return false;
        }
        int otsu = otsuThreshold(gray);
        long sum = 0, sumSq = 0;
        int n = 0, dn = 0;
        long dSum = 0;
        for (byte b : gray) {
            int v = b & 0xFF;
            if (v > otsu) {
                sum += v;
                sumSq += (long) v * v;
                n++;
            } else if (v < otsu) {
                dSum += v;
                dn++;
            }
        }
        // 背景须占多数、码点须占一定比例（纯平图/满幅暗图都不是点阵码）
        if (n < gray.length / 4 || dn < gray.length / 50 || dn > gray.length / 2) {
            return false;
        }
        double mean = (double) sum / n;
        double std = Math.sqrt(Math.max(0, sumSq / (double) n - mean * mean));
        double contrast = mean - (double) dSum / dn;
        return std < 10 && contrast > 60;
    }

    /**
     * 双线性任意倍率缩放：相册大点距图（点距>11px）归一化到甜蜜区用。
     * 相机路径的 cropAndScale 只支持整数倍放大；相册单次解码面对任意
     * 分辨率的图（测试图/特写照点距 14px+），需要非整数缩放把点距
     * 精确推到 9~10px 链族参数基准区
     *
     * @return {bytes, width, height}
     */
    static Object[] bilinearScale(byte[] gray, int width, int height, float kx, float ky) {
        int outW = Math.max(1, Math.round(width * kx));
        int outH = Math.max(1, Math.round(height * ky));
        byte[] out = new byte[outW * outH];
        for (int y = 0; y < outH; y++) {
            float sy = (y + 0.5f) / ky - 0.5f;
            int y0 = (int) Math.floor(sy);
            float fy = sy - y0;
            int y1 = Math.min(height - 1, y0 + 1);
            y0 = Math.max(0, y0);
            for (int x = 0; x < outW; x++) {
                float sx = (x + 0.5f) / kx - 0.5f;
                int x0 = (int) Math.floor(sx);
                float fx = sx - x0;
                int x1 = Math.min(width - 1, x0 + 1);
                x0 = Math.max(0, x0);
                float p = (gray[y0 * width + x0] & 0xFF) * (1 - fx) * (1 - fy)
                        + (gray[y0 * width + x1] & 0xFF) * fx * (1 - fy)
                        + (gray[y1 * width + x0] & 0xFF) * (1 - fx) * fy
                        + (gray[y1 * width + x1] & 0xFF) * fx * fy;
                out[y * outW + x] = (byte) Math.round(p);
            }
        }
        return new Object[]{out, outW, outH};
    }

    /**
     * 均值降采样（2x2 盒滤波）：DPM 全帧管线提速用。
     * 相比最近邻，盒滤波保留局部亮度均值，降采样后二值化效果更稳定。
     *
     * @param factor 降采样倍数（>=1，1 时原样返回）
     */
    static byte[] downscale(byte[] gray, int width, int height, int factor) {
        if (factor <= 1) {
            return gray;
        }
        int outW = width / factor;
        int outH = height / factor;
        if (outW <= 0 || outH <= 0) {
            return gray;
        }
        byte[] out = new byte[outW * outH];
        for (int y = 0; y < outH; y++) {
            int sy = y * factor;
            for (int x = 0; x < outW; x++) {
                int sx = x * factor;
                int sum = 0;
                for (int dy = 0; dy < factor; dy++) {
                    int base = (sy + dy) * width + sx;
                    for (int dx = 0; dx < factor; dx++) {
                        sum += gray[base + dx] & 0xFF;
                    }
                }
                out[y * outW + x] = (byte) (sum / (factor * factor));
            }
        }
        return out;
    }

    /**
     * 平坦光照检测：8x8 宫格各自统计"确定背景"（Otsu+10 以上）像素的中位
     * 灰度，极差 &lt; 15 视为均匀光照面。
     * <p>
     * 用途：均衡化（equalizeHistogram/CLAHE）会把均匀面上窄分布的噪声拉伸
     * 到全量程——干净高对比面（alu_clean 型，喷砂噪声 ±8，背景恒 190）被洗
     * 成脏图，离线全参数扫描实测 eq 变体 0 命中；scratched/uneven/faint/
     * flash_dark 有真实光照梯度（宫格极差 21~54），均衡化才有效。管线据此
     * 跳过 eq 前置变体，把预算让给原始灰度链。
     * <p>
     * 语料实测（生成图 corpus + 实拍）：clean=3~4 / scratched=21 / uneven=34 /
     * faint=23 / jitter=21 / flash_dark=53~54 / dm.jpg=29，阈值 15 两侧余量足。
     * 逐宫格只取背景像素：码点（<Otsu）不参与，宫格内无背景像素回退 Otsu
     * （极差贡献 0，不会误判）。
     */
    static boolean isFlatLighting(byte[] gray, int width, int height) {
        try {
            int otsu = otsuThreshold(gray);
            int min = 255, max = 0;
            for (int cy = 0; cy < 8; cy++) {
                for (int cx = 0; cx < 8; cx++) {
                    int y0 = cy * height / 8, y1 = (cy + 1) * height / 8;
                    int x0 = cx * width / 8, x1 = (cx + 1) * width / 8;
                    int[] hist = new int[256];
                    int n = 0;
                    for (int y = y0; y < y1; y += 2) {
                        for (int x = x0; x < x1; x += 2) {
                            int v = gray[y * width + x] & 0xFF;
                            if (v > otsu + 10) {
                                hist[v]++;
                                n++;
                            }
                        }
                    }
                    int med = otsu;
                    if (n > 0) {
                        int acc = 0;
                        for (int v = 0; v < 256; v++) {
                            acc += hist[v];
                            if (acc >= n / 2) {
                                med = v;
                                break;
                            }
                        }
                    }
                    if (med < min) min = med;
                    if (med > max) max = med;
                }
            }
            return max - min < 15;
        } catch (Exception e) {
            return false;
        }
    }

    static void equalizeHistogram(byte[] gray) {
        int[] hist = new int[256];
        for (byte b : gray) {
            hist[b & 0xFF]++;
        }
        // 累积分布函数
        int[] cdf = new int[256];
        int acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            cdf[i] = acc;
        }
        // 找到 CDF 最小值（均衡化标准公式分母项）
        int cdfMin = 0;
        for (int i = 0; i < 256; i++) {
            if (cdf[i] > 0) {
                cdfMin = cdf[i];
                break;
            }
        }
        int total = gray.length;
        int denom = total - cdfMin;
        if (denom <= 0) {
            return; // 单色图
        }
        byte[] lut = new byte[256];
        for (int i = 0; i < 256; i++) {
            int v = (cdf[i] - cdfMin) * 255 / denom;
            lut[i] = (byte) Math.max(0, Math.min(255, v));
        }
        for (int i = 0; i < gray.length; i++) {
            gray[i] = lut[gray[i] & 0xFF];
        }
    }

    /**
     * CLAHE 限制对比度自适应直方图均衡化（DPM 增强）：
     * 8x8 分块各自均衡化 + clipLimit 抑制噪声放大 + tile 间双线性插值消除块边界。
     * 与全局 equalizeHistogram 的差异：金属面局部反光/阴影导致"一亮一暗两个区域"
     * 时，全局均衡化会把亮区压成一片白、暗区一片黑，分块均衡化保留局部对比度——
     * 正是金属打标码光照不均场景的对症手段。喷砂噪声的对比度放大由 clipLimit 约束。
     */
    static void clahe(byte[] gray, int width, int height) {
        final int GX = 8, GY = 8;
        // tile 最小 16px：更小时统计失真，退化不值得做
        if (width < GX * 16 || height < GY * 16) {
            return;
        }
        int tx = width / GX;
        int ty = height / GY;
        short[][] luts = new short[GY * GX][256];
        for (int gy = 0; gy < GY; gy++) {
            for (int gx = 0; gx < GX; gx++) {
                int x0 = gx * tx;
                int y0 = gy * ty;
                int x1 = (gx == GX - 1) ? width : (gx + 1) * tx;
                int y1 = (gy == GY - 1) ? height : (gy + 1) * ty;
                int[] hist = new int[256];
                for (int y = y0; y < y1; y++) {
                    for (int x = x0; x < x1; x++) {
                        hist[gray[y * width + x] & 0xFF]++;
                    }
                }
                int area = (x1 - x0) * (y1 - y0);
                // clipLimit factor=3：clip = 3*area/256（OpenCV 相同换算公式）
                int clip = 3 * area / 256;
                if (clip < 1) {
                    clip = 1;
                }
                int surplus = 0;
                for (int i = 0; i < 256; i++) {
                    if (hist[i] > clip) {
                        surplus += hist[i] - clip;
                        hist[i] = clip;
                    }
                }
                int bonus = surplus / 256;
                int acc = 0;
                for (int i = 0; i < 256; i++) {
                    acc += hist[i] + bonus;
                    int v = acc * 255 / area;
                    luts[gy * GX + gx][i] = (short) Math.min(255, v);
                }
            }
        }
        // 双线性插值映射：以 tile 中心为锚点，4 邻 tile LUT 加权；出界侧 clamp
        // 退化为最近 tile（边缘与角落平滑过渡，无块状边界）
        int halfX = tx / 2, halfY = ty / 2;
        for (int y = 0; y < height; y++) {
            float fy = (y - halfY) / (float) ty;
            int gy0 = (int) Math.floor(fy);
            float wy = fy - gy0;
            if (gy0 < 0) {
                gy0 = 0;
            }
            if (gy0 > GY - 1) {
                gy0 = GY - 1;
            }
            int gy1 = Math.min(GY - 1, gy0 + 1);
            int rowBase = y * width;
            for (int x = 0; x < width; x++) {
                float fx = (x - halfX) / (float) tx;
                int gx0 = (int) Math.floor(fx);
                float wx = fx - gx0;
                if (gx0 < 0) {
                    gx0 = 0;
                }
                if (gx0 > GX - 1) {
                    gx0 = GX - 1;
                }
                int gx1 = Math.min(GX - 1, gx0 + 1);
                int v = gray[rowBase + x] & 0xFF;
                short[] l00 = luts[gy0 * GX + gx0];
                short[] l10 = luts[gy0 * GX + gx1];
                short[] l01 = luts[gy1 * GX + gx0];
                short[] l11 = luts[gy1 * GX + gx1];
                float top = l00[v] + (l10[v] - l00[v]) * wx;
                float bot = l01[v] + (l11[v] - l01[v]) * wx;
                gray[rowBase + x] = (byte) (top + (bot - top) * wy + 0.5f);
            }
        }
    }

    /**
     * 3x3 拉普拉斯锐化（DPM 增强）：
     * 增强刻印码模块边界，反光模糊场景下提升模块可分辨度。
     * 核：[0,-1,0][-1,5,-1][0,-1,0]
     */
    static void sharpen(byte[] gray, int width, int height) {
        if (width < 3 || height < 3) {
            return;
        }
        byte[] src = gray.clone();
        for (int y = 1; y < height - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                int i = y * width + x;
                int c = src[i] & 0xFF;
                int up = src[i - width] & 0xFF;
                int down = src[i + width] & 0xFF;
                int left = src[i - 1] & 0xFF;
                int right = src[i + 1] & 0xFF;
                int v = 5 * c - up - down - left - right;
                gray[i] = (byte) Math.max(0, Math.min(255, v));
            }
        }
    }

    /**
     * 3x3 形态学腐蚀（原语）：邻域全黑才保留黑，收缩黑色区域
     */
    private static byte[] erode(byte[] bin, int width, int height) {
        byte[] out = new byte[bin.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) {
                    out[y * width + x] = (byte) 255;
                    continue;
                }
                boolean allBlack = true;
                for (int dy = -1; dy <= 1 && allBlack; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if ((bin[(y + dy) * width + (x + dx)] & 0xFF) == 255) {
                            allBlack = false;
                            break;
                        }
                    }
                }
                out[y * width + x] = (byte) (allBlack ? 0 : 255);
            }
        }
        return out;
    }

    /**
     * 3x3 形态学膨胀（原语）：邻域有黑即黑，扩张黑色区域
     */
    private static void dilateInPlace(byte[] bin, byte[] src, int width, int height) {
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) {
                    continue;
                }
                boolean anyBlack = false;
                for (int dy = -1; dy <= 1 && !anyBlack; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if ((src[(y + dy) * width + (x + dx)] & 0xFF) == 0) {
                            anyBlack = true;
                            break;
                        }
                    }
                }
                bin[y * width + x] = (byte) (anyBlack ? 0 : 255);
            }
        }
    }

    /**
     * 3x3 中值滤波（盐椒型颗粒噪声专项）：
     * 喷砂/金属表面颗粒噪声呈孤立亮暗点，均值类滤波会扩散噪声，
     * 中值滤波直接剔除孤立极值且保边，先于二值化执行可显著减少背景误判黑点。
     */
    static void medianFilter3(byte[] gray, int width, int height) {
        if (width < 3 || height < 3) {
            return;
        }
        byte[] src = gray.clone();
        int[] win = new int[9];
        for (int y = 1; y < height - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                int idx = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        win[idx++] = src[(y + dy) * width + x + dx] & 0xFF;
                    }
                }
                // 9 元素插入排序取中位（窗口极小，开销可忽略）
                for (int i = 1; i < 9; i++) {
                    int v = win[i];
                    int j = i - 1;
                    while (j >= 0 && win[j] > v) {
                        win[j + 1] = win[j];
                        j--;
                    }
                    win[j + 1] = v;
                }
                gray[y * width + x] = (byte) win[4];
            }
        }
    }

    /**
     * 3x3 形态学开运算去噪（腐蚀→膨胀，DPM 增强）：
     * 金属表面噪点/划痕在二值化后形成孤立散点，干扰 DM 码 Finder Pattern 检测，
     * 开运算可去除散点并保留码模块结构。
     */
    static void denoise(byte[] bin, int width, int height) {
        if (width < 3 || height < 3) {
            return;
        }
        byte[] eroded = erode(bin, width, height);
        dilateInPlace(bin, eroded, width, height);
    }

    /**
     * 连通域面积过滤去噪（保细长结构的小码专用）：
     * 开运算 denoise（erode→dilate）会连 1~2px 细条码条、2~3px 小 QR 模块
     * 一起抹掉，不能用于小码探针。本方法只清除面积 < minArea 的孤立黑色
     * （0）噪斑（铝面氧化斑/纹理噪点）：条码细条（1~2px 宽 × 长条面积大）、
     * QR 模块（≥3x3）均保留。
     * 实现：扫描线洪泛填充（span 三元组栈，栈深 O(周长) 远小于逐像素栈），
     * 每个连通域完整遍历后按面积裁决——不能用"面积超限提前中止"捷径：
     * 中止会让大连通域的尾部残留变成伪小组件被误清（1px 细条尾段实测
     * 被切掉 6px）。span 收集在面积超限后停止，大域不占收集内存。
     */
    static void despeckle(byte[] bin, int width, int height, int minArea) {
        if (width < 3 || height < 3 || minArea <= 1) {
            return;
        }
        byte[] visited = new byte[bin.length];
        int[] stack = new int[256];
        int[] spans = new int[96];
        for (int seed = 0; seed < bin.length; seed++) {
            if (visited[seed] != 0 || (bin[seed] & 0xFF) != 0) {
                continue;
            }
            int top = 0, nsp = 0, area = 0;
            boolean keep = false;
            stack[top++] = seed / width;
            stack[top++] = seed % width;
            stack[top++] = seed % width;
            visited[seed] = 1;
            while (top > 0) {
                int x1 = stack[--top], x0 = stack[--top], y = stack[--top];
                // 行内扩展：从 span 中点向两侧延伸连续黑像素
                int lx = x0;
                while (lx > 0 && visited[y * width + lx - 1] == 0
                        && (bin[y * width + lx - 1] & 0xFF) == 0) {
                    visited[y * width + --lx] = 1;
                }
                int rx = x1;
                while (rx < width - 1 && visited[y * width + rx + 1] == 0
                        && (bin[y * width + rx + 1] & 0xFF) == 0) {
                    visited[y * width + ++rx] = 1;
                }
                area += rx - lx + 1;
                if (!keep && area > minArea) {
                    keep = true;
                    nsp = 0;
                }
                if (!keep) {
                    if (nsp + 3 > spans.length) {
                        int[] bigger = new int[spans.length * 2];
                        System.arraycopy(spans, 0, bigger, 0, nsp);
                        spans = bigger;
                    }
                    spans[nsp++] = y;
                    spans[nsp++] = lx;
                    spans[nsp++] = rx;
                }
                // 上下邻行扫新 span（像素在 push 时标记 visited 防重复入栈）
                for (int ny = y - 1; ny <= y + 1; ny += 2) {
                    if (ny < 0 || ny >= height) {
                        continue;
                    }
                    int rowBase = ny * width;
                    int x = lx;
                    while (x <= rx) {
                        if (visited[rowBase + x] == 0 && (bin[rowBase + x] & 0xFF) == 0) {
                            int sx = x;
                            visited[rowBase + x] = 1;
                            while (x + 1 <= rx && visited[rowBase + x + 1] == 0
                                    && (bin[rowBase + x + 1] & 0xFF) == 0) {
                                x++;
                                visited[rowBase + x] = 1;
                            }
                            if (top + 3 > stack.length) {
                                int[] bigger = new int[stack.length * 2];
                                System.arraycopy(stack, 0, bigger, 0, top);
                                stack = bigger;
                            }
                            stack[top++] = ny;
                            stack[top++] = sx;
                            stack[top++] = x;
                        }
                        x++;
                    }
                }
            }
            if (!keep) {
                for (int k = 0; k < nsp; k += 3) {
                    int y = spans[k];
                    for (int x = spans[k + 1]; x <= spans[k + 2]; x++) {
                        bin[y * width + x] = (byte) 255;
                    }
                }
            }
        }
    }

    /**
     * 3x3 形态学闭运算（膨胀→腐蚀，圆点 DM 专项）：
     * DotPeen 圆点码每个模块是独立圆点、点间隙使模块连接性断裂，
     * 传统采样网格失配而无法识别。闭运算先膨胀（圆点长大弥合间隙）
     * 再腐蚀（恢复边界），把点阵"焊接"成连续模块形态，恢复可解码性。
     */
    static void closeMorph(byte[] bin, int width, int height) {
        closeMorph(bin, width, height, 1);
    }

    /**
     * 多次闭运算（等效半径 iterations 的圆形结构元）：
     * 击打圆点的点间隙可达 2~3px，单次 3x3 闭运算（半径1）焊不上，
     * 迭代 2 次等效半径 2，可弥合更宽间隙。
     *
     * @param iterations 膨胀/腐蚀迭代次数（>=1）
     */
    static void closeMorph(byte[] bin, int width, int height, int iterations) {
        if (width < 3 || height < 3 || iterations < 1) {
            return;
        }
        // 膨胀 ping-pong：dilateInPlace(dst, src)
        byte[] cur = bin.clone();
        for (int i = 0; i < iterations; i++) {
            byte[] next = cur.clone();
            dilateInPlace(next, cur, width, height);
            cur = next;
        }
        // 腐蚀 ping-pong：erode 返回新数组
        for (int i = 0; i < iterations; i++) {
            cur = erode(cur, width, height);
        }
        System.arraycopy(cur, 0, bin, 0, bin.length);
    }

    /**
     * 二值图填洞（圆点 DM 高光专项）：
     * 击打凹坑内壁反光使坑底中心比背景亮，二值化后圆点呈
     * "黑环 + 白心"而非实心黑块，解码器采样网格完全失配。
     * 从边界 flood fill 标记与外界连通的白（真背景），
     * 未被标记的白即"洞"（高光坑底/噪声孔洞）→ 填黑变实心。
     */
    static void fillHoles(byte[] bin, int width, int height) {
        if (width < 3 || height < 3) {
            return;
        }
        int n = width * height;
        byte[] outside = new byte[n];   // 1 = 与边界连通的白（真背景）
        int[] stack = new int[n];       // 手动栈，避免装箱开销
        int sp = 0;
        // 边界白像素入栈
        for (int x = 0; x < width; x++) {
            int top = x;
            int bottom = (height - 1) * width + x;
            if ((bin[top] & 0xFF) == 255 && outside[top] == 0) {
                outside[top] = 1;
                stack[sp++] = top;
            }
            if ((bin[bottom] & 0xFF) == 255 && outside[bottom] == 0) {
                outside[bottom] = 1;
                stack[sp++] = bottom;
            }
        }
        for (int y = 0; y < height; y++) {
            int left = y * width;
            int right = y * width + width - 1;
            if ((bin[left] & 0xFF) == 255 && outside[left] == 0) {
                outside[left] = 1;
                stack[sp++] = left;
            }
            if ((bin[right] & 0xFF) == 255 && outside[right] == 0) {
                outside[right] = 1;
                stack[sp++] = right;
            }
        }
        // 4 邻域 flood fill
        while (sp > 0) {
            int p = stack[--sp];
            int x = p % width;
            int y = p / width;
            if (x > 0) {
                int q = p - 1;
                if ((bin[q] & 0xFF) == 255 && outside[q] == 0) {
                    outside[q] = 1;
                    stack[sp++] = q;
                }
            }
            if (x < width - 1) {
                int q = p + 1;
                if ((bin[q] & 0xFF) == 255 && outside[q] == 0) {
                    outside[q] = 1;
                    stack[sp++] = q;
                }
            }
            if (y > 0) {
                int q = p - width;
                if ((bin[q] & 0xFF) == 255 && outside[q] == 0) {
                    outside[q] = 1;
                    stack[sp++] = q;
                }
            }
            if (y < height - 1) {
                int q = p + width;
                if ((bin[q] & 0xFF) == 255 && outside[q] == 0) {
                    outside[q] = 1;
                    stack[sp++] = q;
                }
            }
        }
        // 未与背景连通的白 = 洞 → 填黑
        for (int i = 0; i < n; i++) {
            if ((bin[i] & 0xFF) == 255 && outside[i] == 0) {
                bin[i] = 0;
            }
        }
    }

    /**
     * 简单对比度拉伸（灰度直方图 2% 分位裁剪后线性拉伸）
     * 用于低对比度刻印码的快速增强。
     */
    static void stretchContrast(byte[] gray) {
        int[] hist = new int[256];
        for (byte b : gray) {
            hist[b & 0xFF]++;
        }
        int total = gray.length;
        int lowCut = (int) (total * 0.02);
        int highCut = total - lowCut;
        int low = 0, high = 255, acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= lowCut) {
                low = i;
                break;
            }
        }
        acc = 0;
        for (int i = 255; i >= 0; i--) {
            acc += hist[i];
            if (acc >= lowCut) {
                high = i;
                break;
            }
        }
        if (high - low < 10) {
            return; // 近乎单色，无拉伸意义
        }
        int range = high - low;
        for (int i = 0; i < gray.length; i++) {
            int v = gray[i] & 0xFF;
            int nv = (v - low) * 255 / range;
            gray[i] = (byte) Math.max(0, Math.min(255, nv));
        }
    }
}
