package com.zrd.radar;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;

import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;
import org.tensorflow.lite.gpu.GpuDelegate;
import org.tensorflow.lite.gpu.GpuDelegateFactory;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * EfficientDet-Lite0 int8 检测器：预处理(letterbox) → GPU 推理 → 锚框解码 → NMS。
 * 只保留 person / bicycle / car / motorcycle / bus / truck 六类。
 */
public class Detector {

    public static final String[] COCO = {
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light"};
    /** COCO 索引 → 我们的类别（0=人, 1=两轮车, 2=汽车）；-1 忽略 */
    static int kindOf(int coco) {
        switch (coco) {
            case 0: return 0;              // person
            case 1: case 3: return 1;      // bicycle / motorcycle
            case 2: case 5: case 7: return 2; // car / bus / truck
            default: return -1;
        }
    }
    public static String kindName(int k) {
        return k == 0 ? "person" : (k == 1 ? "2wheel" : "car");
    }

    public static class Det {
        public int kind;
        public float score;
        public float u1, v1, u2, v2;   // 归一化到原图 (0..1)，v 从上往下
        public float z, bearing;        // 米、度（右为正）
        public int tid = -1;            // 跟踪 id（由 RadarActivity 填，写进 CSV）
    }

    Interpreter it;
    GpuDelegate dg;
    int inW, inH;
    float[][] anchors;
    ByteBuffer inBuf;
    byte[] rgbBuf;
    Object[] outObjs;
    java.util.Map<Integer, Object> outMap;
    int[] outOrder;              // 每个输出下标是 boxes 还是 cls
    int boxIdx = -1, clsIdx = -1;
    public long loadMs = -1;
    public long lastInferMs = 0;
    public int rawCandidates = 0;

    public Detector(String modelPath, boolean useGpu) throws Exception {
        Interpreter.Options o = new Interpreter.Options();
        if (useGpu) {
            GpuDelegateFactory.Options g = new GpuDelegateFactory.Options();
            g.setPrecisionLossAllowed(true);
            g.setQuantizedModelsAllowed(true);
            g.setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED);
            dg = new GpuDelegate(g);
            o.addDelegate(dg);
        } else {
            o.setNumThreads(3);
        }
        long t0 = System.currentTimeMillis();
        FileInputStream is = new FileInputStream(modelPath);
        MappedByteBuffer mbb = is.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, new File(modelPath).length());
        is.close();
        it = new Interpreter(mbb, o);
        Tensor tin = it.getInputTensor(0);
        int[] sh = tin.shape();
        inH = sh[1];
        inW = sh[2];
        anchors = genAnchors(inW);
        // 预分配复用缓冲
        inBuf = ByteBuffer.allocateDirect(inW * inH * 3).order(ByteOrder.nativeOrder());
        rgbBuf = new byte[inW * inH * 3];
        int oc = it.getOutputTensorCount();
        outObjs = new Object[oc];
        outMap = new java.util.HashMap<Integer, Object>();
        for (int i = 0; i < oc; i++) {
            int[] osh = it.getOutputTensor(i).shape();
            Object ob = allocFloat(osh);
            outObjs[i] = ob;
            outMap.put(i, ob);
            if (osh[2] == 4) boxIdx = i; else clsIdx = i;
        }
        if (boxIdx < 0 || clsIdx < 0) throw new IllegalStateException("unexpected outputs");
        loadMs = System.currentTimeMillis() - t0;
    }

    public void close() {
        try { if (it != null) it.close(); } catch (Exception ignored) { }
        try { if (dg != null) dg.close(); } catch (Exception ignored) { }
    }

    static float[][] genAnchors(int size) {
        int[] levels = {3, 4, 5, 6, 7};
        float anchorScale = 4.0f;
        float[] scales = {1.0f, 1.2599211f, 1.5874011f};
        float[] ratios = {1.0f, 2.0f, 0.5f};
        ArrayList<float[]> list = new ArrayList<float[]>();
        for (int lv : levels) {
            int stride = 1 << lv;
            float as = anchorScale * stride;
            int f = (int) Math.ceil((float) size / stride);
            for (int y = 0; y < f; y++)
                for (int x = 0; x < f; x++) {
                    float cy = (y + 0.5f) * stride / size;
                    float cx = (x + 0.5f) * stride / size;
                    for (float sc : scales)
                        for (float rt : ratios)
                            list.add(new float[]{cy, cx,
                                    as * sc / (float) Math.sqrt(rt) / size,
                                    as * sc * (float) Math.sqrt(rt) / size});
                }
        }
        return list.toArray(new float[0][]);
    }

    /**
     * @param bmp  已经旋正的原图
     * @param fovH 水平视场（度）
     * @param fovV 垂直视场（度）
     * @param camH 相机高度（米）
     */
    public List<Det> detect(Bitmap bmp, float fovH, float fovV, float camH, float horizonV) {
        List<Det> out = new ArrayList<Det>();
        int sw = bmp.getWidth(), sh = bmp.getHeight();
        float s = Math.min((float) inW / sw, (float) inH / sh);
        int cw = Math.round(sw * s), ch = Math.round(sh * s);
        int padX = (inW - cw) / 2, padY = (inH - ch) / 2;

        Bitmap scaled = Bitmap.createScaledBitmap(bmp, cw, ch, true);
        int[] px = new int[cw * ch];
        scaled.getPixels(px, 0, cw, 0, 0, cw, ch);
        byte[] rgb = rgbBuf;
        Arrays.fill(rgb, (byte) 128);
        for (int y = 0; y < ch; y++) {
            int row = y * cw, o3 = ((y + padY) * inW + padX) * 3;
            for (int x = 0; x < cw; x++) {
                int p = px[row + x];
                rgb[o3] = (byte) (p & 0xFF);
                rgb[o3 + 1] = (byte) ((p >> 8) & 0xFF);
                rgb[o3 + 2] = (byte) ((p >> 16) & 0xFF);
                o3 += 3;
            }
        }
        if (scaled != bmp) scaled.recycle();

        inBuf.clear();
        inBuf.put(rgb, 0, rgb.length);
        inBuf.rewind();

        float[][][] cls = (float[][][]) outObjs[clsIdx];
        float[][][] box = (float[][][]) outObjs[boxIdx];

        long t0 = System.nanoTime();
        it.runForMultipleInputsOutputs(new Object[]{inBuf}, outMap);
        lastInferMs = (System.nanoTime() - t0) / 1000000L;

        int n = Math.min(anchors.length, cls[0].length);
        ArrayList<Det> cand = new ArrayList<Det>();
        rawCandidates = 0;
        for (int i = 0; i < n; i++) {
            float bs = 0; int bc = -1;
            for (int c = 0; c < 10; c++) {          // 只看 COCO 前 10 类里我们要的
                float v = cls[0][i][c];
                if (v > bs && kindOf(c) >= 0) { bs = v; bc = c; }
            }
            if (bc < 0 || bs < 0.45f) continue;   // 抬高阈值，压掉低置信度杂点
            rawCandidates++;
            float[] a = anchors[i];
            float ty = box[0][i][0], tx = box[0][i][1], th = box[0][i][2], tw = box[0][i][3];
            float cy = a[0] + ty * a[2], cx = a[1] + tx * a[3];
            float hh = (float) Math.exp(th) * a[2], ww = (float) Math.exp(tw) * a[3];
            Det d = new Det();
            d.kind = kindOf(bc);
            d.score = bs;
            // 去掉 letterbox，映射回原图 0..1
            d.u1 = (cx - ww / 2) * inW / 1f; // 先转成输入像素
            d.u1 = ((cx - ww / 2) * inW - padX) / cw;
            d.v1 = ((cy - hh / 2) * inH - padY) / ch;
            d.u2 = ((cx + ww / 2) * inW - padX) / cw;
            d.v2 = ((cy + hh / 2) * inH - padY) / ch;
            cand.add(d);
        }
        Collections.sort(cand, new Comparator<Det>() {
            public int compare(Det a, Det b) { return Float.compare(b.score, a.score); }
        });
        // NMS
        for (Det d : cand) {
            boolean ok = true;
            for (Det k : out) {
                if (k.kind == d.kind && iou(k, d) > 0.45f) { ok = false; break; }
            }
            if (ok) out.add(d);
            if (out.size() >= 12) break;
        }
        // 距离与方位
        double tv = Math.tan(Math.toRadians(fovV / 2.0));
        double th = Math.tan(Math.toRadians(fovH / 2.0));
        float[] klassH = {1.70f, 1.60f, 1.50f};   // 人 / 两轮 / 汽车 的典型高度
        // 融合参数：没有 IMU，俯仰按"平视 ±"给一个先验不确定度
        final double SIGMA_PITCH = Math.toRadians(2.0);   // 俯仰不确定度（弧度）
        final double K_HEIGHT = 0.10;                     // 身高先验的相对误差
        for (Det d : out) {
            float uc = (d.u1 + d.u2) / 2f, vb = d.v2;
            double beta = Math.atan((uc - 0.5) * 2.0 * th);
            d.bearing = (float) Math.toDegrees(beta);

            double hNorm = Math.max(1e-4, d.v2 - d.v1);
            double zHeight = klassH[Math.min(d.kind, 2)] / (2.0 * hNorm * tv);

            double alpha = Math.atan((vb - horizonV) * 2.0 * tv);
            double zGround = (alpha > 0.03) ? camH / Math.tan(alpha) : -1;

            double z;
            if (zGround > 0 && zGround < 60) {
                // 接地法：误差随距离平方增长  σ ≈ z²·σ_pitch / H
                double sG = zGround * zGround * SIGMA_PITCH / camH;
                double sH = K_HEIGHT * zHeight;
                double wG = 1.0 / (sG * sG), wH = 1.0 / (sH * sH);
                z = (wG * zGround + wH * zHeight) / (wG + wH);
                // 两种方法差太多 → 说明有一个不可靠，降置信度
                double diff = Math.abs(zGround - zHeight) / Math.max(0.1, Math.min(zGround, zHeight));
                if (diff > 0.35) d.score *= (float) Math.max(0.55, 1.0 - (diff - 0.35) * 1.2);
            } else {
                z = zHeight;                 // 框底在地平线以上，只能靠身高
                d.score *= 0.85f;
            }
            d.z = (float) Math.max(0.5, Math.min(z, 60));
        }
        return out;
    }

    static float iou(Det a, Det b) {
        float x1 = Math.max(a.u1, b.u1), y1 = Math.max(a.v1, b.v1);
        float x2 = Math.min(a.u2, b.u2), y2 = Math.min(a.v2, b.v2);
        float w = Math.max(0, x2 - x1), h = Math.max(0, y2 - y1);
        float inter = w * h;
        float aa = (a.u2 - a.u1) * (a.v2 - a.v1);
        float bb = (b.u2 - b.u1) * (b.v2 - b.v1);
        float u = aa + bb - inter;
        return u > 0 ? inter / u : 0;
    }

    static Object allocFloat(int[] sh) {
        switch (sh.length) {
            case 1: return new float[sh[0]];
            case 2: return new float[sh[0]][sh[1]];
            case 3: return new float[sh[0]][sh[1]][sh[2]];
            case 4: return new float[sh[0]][sh[1]][sh[2]][sh[3]];
            default: throw new IllegalArgumentException("rank " + sh.length);
        }
    }
}
