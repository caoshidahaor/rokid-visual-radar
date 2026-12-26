package com.zrd.radarbench;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.widget.ScrollView;
import android.widget.TextView;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;
import org.tensorflow.lite.gpu.GpuDelegate;
import org.tensorflow.lite.gpu.GpuDelegateFactory;
import org.tensorflow.lite.task.core.BaseOptions;
import org.tensorflow.lite.task.vision.detector.Detection;
import org.tensorflow.lite.task.vision.detector.ObjectDetector;
import org.tensorflow.lite.support.image.TensorImage;
import org.tensorflow.lite.support.label.Category;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * M0 基准：测这台眼镜上「相机 → 预处理 → TFLite int8 推理」的真实耗时。
 * 结果同时写 logcat(tag=RADARBENCH) 和 /sdcard/RadarBench/bench.txt。
 */
public class BenchActivity extends Activity {

    static final String TAG = "RADARBENCH";
    static final String DIR = "/sdcard/RadarBench/";
    static final String MODEL_DIR = DIR + "models/";

    final StringBuilder out = new StringBuilder();
    TextView tv;
    FileWriter fw;

    final int[][] CAM_SIZES = {{640, 480}, {1280, 720}, {1280, 960}};

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView sv = new ScrollView(this);
        tv = new TextView(this);
        tv.setTextSize(11);
        tv.setTextColor(Color.rgb(0, 255, 102));
        tv.setBackgroundColor(Color.BLACK);
        tv.setGravity(Gravity.TOP | Gravity.START);
        tv.setPadding(10, 8, 10, 8);
        sv.addView(tv);
        setContentView(sv);

        new Thread(new Runnable() {
            public void run() {
                try {
                    new File(DIR).mkdirs();
                    fw = new FileWriter(DIR + "bench.txt", false);
                    runBench();
                } catch (Throwable t) {
                    e("FATAL " + t);
                } finally {
                    try { if (fw != null) fw.close(); } catch (Exception ignored) { }
                    say("=== DONE ===");
                }
            }
        }).start();
    }

    void say(final String s) {
        Log.i(TAG, s);
        out.append(s).append('\n');
        try { if (fw != null) { fw.write(s + "\n"); fw.flush(); } } catch (Exception ignored) { }
        runOnUiThread(new Runnable() {
            public void run() { tv.setText(out.toString()); }
        });
    }

    void e(String s) { say("ERR| " + s); }

    // ============================ 主流程 ============================

    void runBench() {
        say("=== RADAR BENCH " + Build.MODEL + " / SDK " + Build.VERSION.SDK_INT + " ===");
        deviceInfo();
        File md = new File(MODEL_DIR);
        say("modelDir exists=" + md.exists() + " canRead=" + md.canRead());
        File[] mfs = md.listFiles();
        if (mfs != null) for (File m : mfs) say("  file " + m.getName() + " " + m.length() + "B readable=" + m.canRead());

        List<String> models = Arrays.asList(
                ensureAsset("effdet_lite0_int8.tflite"),
                ensureAsset("effdet_lite2_int8.tflite"));

        // 自写锚框解码：试两种 delta 缩放（TF2 OD 的 BoxCoder 会把 delta 除以 [10,10,5,5]）
        String img3 = "/sdcard/RadarBench/frames/cap1.jpg";
        if (new File(img3).exists()) {
            detectRawTest(img3, models.get(0), 1f, 1f, -90);
            detectRawTest(img3, models.get(0), 10f, 5f, -90);
            String img4 = "/sdcard/RadarBench/frames/class.jpg";
            if (new File(img4).exists()) {
                detectRawTest(img4, models.get(0), 1f, 1f, 0);
                detectRawTest(img4, models.get(0), 10f, 5f, 0);
            }
        }

        // MediaPipe Tasks：锚框解码+NMS 在 C++ 侧，Java 只拿回少量框
        String img2 = "/sdcard/RadarBench/frames/cap1.jpg";
        for (String mp : models) {
            if (new File(mp).exists()) {
                benchmarkTask(mp, img2, false);
                benchmarkTask(mp, img2, true);
            }
        }

        // GPU（OpenCL）对比：int8 需要显式允许
        for (String mp : models) {
            if (new File(mp).exists()) { benchmarkGpu(new File(mp), false); benchmarkGpu(new File(mp), true); }
        }

        // 单图检测（验证解码格式）：先跑不旋转，再跑旋转 -90（正立）
        String img = "/sdcard/RadarBench/frames/cap1.jpg";
        if (new File(img).exists()) {
            detectTest(img, models.get(0), 0);
            detectTest(img, models.get(0), -90);
        } else say("no test image at " + img);

        for (String path : models) {
            File f = new File(path);
            if (!f.exists()) { e("model missing: " + path); continue; }
            benchmarkModel(f);
        }

        // 相机各分辨率：先测"采集+预处理"极限帧率，再测"采集+预处理+推理"端到端
        String useModel = new File(models.get(0)).exists() ? models.get(0) : null;
        for (int[] sz : CAM_SIZES) {
            try {
                captureBench(sz[0], sz[1], useModel);
            } catch (Throwable t) {
                e("camera " + sz[0] + "x" + sz[1] + " failed: " + t);
            }
        }

        deviceInfo();
    }

    void deviceInfo() {
        say("--- device ---");
        say("cpu_cores=" + Runtime.getRuntime().availableProcessors());
        say("cpu_max_khz=" + readLine("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq"));
        String mi = readAll("/proc/meminfo");
        for (String line : mi.split("\n")) {
            if (line.startsWith("MemTotal") || line.startsWith("MemAvailable")) say(line.trim());
        }
        say("meminfo_ok=" + (mi.length() > 0));
        thermal();
        Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (bi != null) {
            say("battery_temp_c=" + (bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -999) / 10.0)
                    + " level=" + bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1));
        }
        BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
        say("battery_current_ua=" + bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW));
    }

    void thermal() {
        for (int i = 0; i < 40; i++) {
            String type = readLine("/sys/class/thermal/thermal_zone" + i + "/type");
            String temp = readLine("/sys/class/thermal/thermal_zone" + i + "/temp");
            if (type == null || temp == null) continue;
            String t = type.toLowerCase(Locale.US);
            if (t.contains("cpu") || t.contains("gpu") || t.contains("bat") || t.contains("quiet") || t.contains("ddr")) {
                say("temp|" + type + "=" + (parseInt(temp, 0) / 1000.0));
            }
        }
    }

    // ============================ 模型 ============================

    void benchmarkModel(File f) {
        say("--- model " + f.getName() + " (" + (f.length() / 1024) + " KB) ---");
        for (int threads : new int[]{1, 2, 4}) {
            try {
                long t0 = System.currentTimeMillis();
                MappedByteBuffer mbb;
                FileInputStream is = new FileInputStream(f);
                mbb = is.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, f.length());
                is.close();
                Interpreter.Options o = new Interpreter.Options();
                o.setNumThreads(threads);
                Interpreter it = new Interpreter(mbb, o);
                long loadMs = System.currentTimeMillis() - t0;

                Tensor tin = it.getInputTensor(0);
                int[] inShape = tin.shape();
                int inBytes = tin.numBytes();
                int outCount = it.getOutputTensorCount();
                StringBuilder osb = new StringBuilder();
                Object[] outputs = new Object[outCount];
                for (int i = 0; i < outCount; i++) {
                    Tensor to = it.getOutputTensor(i);
                    outputs[i] = allocFloat(to.shape());
                    osb.append(i).append(':').append(Arrays.toString(to.shape()))
                            .append('/').append(to.dataType()).append(' ');
                }
                ByteBuffer in = ByteBuffer.allocateDirect(inBytes).order(ByteOrder.nativeOrder());
                for (int k = 0; k < inBytes; k++) in.put((byte) 128);
                in.rewind();

                if (threads == 1) {
                    StringBuilder sb2 = new StringBuilder();
                    for (int i = 0; i < outCount; i++)
                        sb2.append(i).append(":bytes=").append(tensorBytes(it.getOutputTensor(i)))
                           .append(":numBytes=").append(it.getOutputTensor(i).numBytes()).append(' ');
                    say("outbytes| " + sb2);
                    say("in|shape=" + Arrays.toString(inShape) + " dtype=" + tin.dataType()
                            + " q=" + tin.quantizationParams().getScale() + "/" + tin.quantizationParams().getZeroPoint()
                            + " bytes=" + inBytes + " load_ms=" + loadMs);
                    say("out|" + osb.toString().trim());
                }

                java.util.Map<Integer, Object> outs = new java.util.HashMap<Integer, Object>();
                for (int i = 0; i < outCount; i++) outs.put(i, outputs[i]);
                Object[] ins = new Object[]{in};
                for (int i = 0; i < 3; i++) { in.rewind(); it.runForMultipleInputsOutputs(ins, outs); }  // warmup
                int N = 8;
                long[] ms = new long[N];
                for (int i = 0; i < N; i++) {
                    in.rewind();
                    long s = System.nanoTime();
                    it.runForMultipleInputsOutputs(ins, outs);
                    ms[i] = (System.nanoTime() - s) / 1000000L;
                }
                Arrays.sort(ms);
                say("BENCH|infer|" + shortName(f.getName()) + "|threads=" + threads
                        + "|min=" + ms[0] + "|med=" + ms[N / 2] + "|p90=" + ms[(int) (N * 0.9)]
                        + "|fps=" + (ms[N / 2] > 0 ? 1000 / ms[N / 2] : -1));
                it.close();
            } catch (Throwable t) {
                e("infer " + f.getName() + " threads=" + threads + ": " + t
                        + " @" + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : "?"));
            }
        }
    }

    /** 生成 EfficientDet 锚框：5 层(3..7) × 9 个(3 尺度×3 比例)，顺序 = 层 → y → x → 锚 */
    static float[][] genAnchors(int size) {
        int[] levels = {3, 4, 5, 6, 7};
        float anchorScale = 4.0f;
        float[] scales = {1.0f, 1.2599211f, 1.5874011f};
        float[] ratios = {1.0f, 2.0f, 0.5f};
        java.util.ArrayList<float[]> list = new java.util.ArrayList<float[]>();
        for (int lv : levels) {
            int stride = 1 << lv;
            float anchorSize = anchorScale * stride;
            int fh = (int) Math.ceil((float) size / stride);
            int fw = fh;
            for (int y = 0; y < fh; y++) {
                for (int x = 0; x < fw; x++) {
                    float cy = (y + 0.5f) * stride / size;
                    float cx = (x + 0.5f) * stride / size;
                    for (float sc : scales) {
                        for (float rt : ratios) {
                            float w = anchorSize * sc * (float) Math.sqrt(rt) / size;
                            float h = anchorSize * sc / (float) Math.sqrt(rt) / size;
                            list.add(new float[]{cy, cx, h, w});
                        }
                    }
                }
            }
        }
        return list.toArray(new float[0][]);
    }

    void detectRawTest(String imgPath, String modelPath, float sxy, float swh, int rot) {
        say("--- raw decode " + new File(modelPath).getName() + " sxy=" + sxy + " swh=" + swh + " ---");
        try {
            Bitmap src = BitmapFactory.decodeFile(imgPath);
            if (rot != 0) {
                Matrix m = new Matrix(); m.postRotate(rot);
                src = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
            }
            int sw = src.getWidth(), sh = src.getHeight();

            Interpreter.Options o = new Interpreter.Options();
            o.setNumThreads(4);
            FileInputStream is = new FileInputStream(modelPath);
            MappedByteBuffer mbb = is.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, new File(modelPath).length());
            is.close();
            Interpreter it = new Interpreter(mbb, o);

            Tensor tin = it.getInputTensor(0);
            int[] shp = tin.shape();
            int iw = shp[2], ih = shp[1];
            ByteBuffer in = ByteBuffer.allocateDirect(tin.numBytes()).order(ByteOrder.nativeOrder());
            float s = Math.min((float) iw / sw, (float) ih / sh);
            int cw = Math.round(sw * s), chh = Math.round(sh * s);
            int padX = (iw - cw) / 2, padY = (ih - chh) / 2;
            Bitmap sc2 = Bitmap.createScaledBitmap(src, cw, chh, true);
            int[] px = new int[cw * chh];
            sc2.getPixels(px, 0, cw, 0, 0, cw, chh);
            byte[] rgb = new byte[iw * ih * 3];
            Arrays.fill(rgb, (byte) 128);
            for (int y = 0; y < chh; y++)
                for (int x = 0; x < cw; x++) {
                    int p = px[y * cw + x];
                    int o3 = ((y + padY) * iw + (x + padX)) * 3;
                    rgb[o3] = (byte) (p & 0xFF);
                    rgb[o3 + 1] = (byte) ((p >> 8) & 0xFF);
                    rgb[o3 + 2] = (byte) ((p >> 16) & 0xFF);
                }
            in.put(rgb, 0, Math.min(rgb.length, tin.numBytes()));
            in.rewind();

            java.util.Map<Integer, Object> outs = new java.util.HashMap<Integer, Object>();
            float[][][] cls = null, box = null;
            for (int i = 0; i < it.getOutputTensorCount(); i++) {
                Object ob = allocFloat(it.getOutputTensor(i).shape());
                outs.put(i, ob);
                if (it.getOutputTensor(i).shape()[2] == 4) box = (float[][][]) ob;
                else cls = (float[][][]) ob;
            }
            it.runForMultipleInputsOutputs(new Object[]{in}, outs);
            float[][] anchors = genAnchors(iw);
            say("anchors=" + anchors.length + " vs out=" + cls[0].length);

            int n = Math.min(anchors.length, cls[0].length);
            // 取人/车/非机动车 4 类
            int[] want = {0, 1, 2, 3};
            java.util.List<float[]> cand = new java.util.ArrayList<float[]>();
            for (int i = 0; i < n; i++) {
                float bs = 0; int bc = -1;
                for (int c = 0; c < cls[0][i].length; c++) if (cls[0][i][c] > bs) { bs = cls[0][i][c]; bc = c; }
                if (bs < 0.30f) continue;
                float[] a = anchors[i];
                float ty = box[0][i][0] * sxy, tx = box[0][i][1] * sxy;
                float th = box[0][i][2] * swh, tw = box[0][i][3] * swh;
                float cy = a[0] + ty * a[2], cx = a[1] + tx * a[3];
                float hh = (float) Math.exp(th) * a[2], ww = (float) Math.exp(tw) * a[3];
                cand.add(new float[]{bc, bs, cx - ww / 2, cy - hh / 2, cx + ww / 2, cy + hh / 2});
            }
            say("candidates=" + cand.size());
            cand.sort(new java.util.Comparator<float[]>() {
                public int compare(float[] x, float[] y) { return Float.compare(y[1], x[1]); }
            });
            // NMS
            java.util.List<float[]> keep = new java.util.ArrayList<float[]>();
            for (float[] r : cand) {
                boolean ok = true;
                for (float[] k2 : keep) {
                    if ((int) k2[0] != (int) r[0]) continue;
                    if (iou(k2, r) > 0.45f) { ok = false; break; }
                }
                if (ok) keep.add(r);
                if (keep.size() >= 15) break;
            }
            for (float[] r : keep) {
                // 去掉 letterbox：映射回原图 0..1
                float u1 = (r[2] * iw - padX) / cw, v1 = (r[3] * ih - padY) / chh;
                float u2 = (r[4] * iw - padX) / cw, v2 = (r[5] * ih - padY) / chh;
                say(String.format(Locale.US, "det2|%s|%.3f|%.4f,%.4f,%.4f,%.4f",
                        cocoName((int) r[0]), r[1], u1, v1, u2, v2));
            }
            it.close();
        } catch (Throwable t) {
            e("raw: " + t + " @" + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : "?"));
        }
    }


    void benchmarkTask(String modelPath, String imgPath, boolean gpu) {
        say("--- task " + new File(modelPath).getName() + " gpu=" + gpu + " ---");
        ObjectDetector det = null;
        try {
            BaseOptions.Builder bb = BaseOptions.builder().setNumThreads(4);
            if (gpu) bb.useGpu();
            ObjectDetector.ObjectDetectorOptions opt = ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(bb.build())
                    .setMaxResults(10)
                    .setScoreThreshold(0.3f)
                    .build();
            long t0 = System.currentTimeMillis();
            GpuDelegate keepAlive = null;
            det = ObjectDetector.createFromFileAndOptions(new File(modelPath), opt);
            long load = System.currentTimeMillis() - t0;
            say("task load_ms=" + load);

            Bitmap bmp = BitmapFactory.decodeFile(imgPath);
            if (bmp == null) { e("no img"); return; }
            Matrix m = new Matrix(); m.postRotate(-90);
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            TensorImage ti = TensorImage.fromBitmap(bmp);

            java.util.List<Detection> res = det.detect(ti);   // warmup
            int N = 8;
            long[] ms = new long[N];
            for (int i = 0; i < N; i++) {
                long s = System.nanoTime();
                res = det.detect(ti);
                ms[i] = (System.nanoTime() - s) / 1000000L;
            }
            Arrays.sort(ms);
            say("BENCH|task|" + shortName(new File(modelPath).getName()) + "|gpu=" + gpu
                    + "|min=" + ms[0] + "|med=" + ms[N / 2] + "|p90=" + ms[(int) (N * 0.9)]
                    + "|fps=" + (ms[N / 2] > 0 ? 1000 / ms[N / 2] : -1) + "|n=" + res.size());
            for (Detection d : res) {
                android.graphics.RectF r = d.getBoundingBox();
                Category c = d.getCategories().get(0);
                say(String.format(Locale.US, "taskdet|%s|%.3f|%.0f,%.0f-%.0f,%.0f",
                        c.getLabel(), c.getScore(), r.left, r.top, r.right, r.bottom));
            }
        } catch (Throwable t) {
            e("task gpu=" + gpu + ": " + t + " @" + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : "?"));
        } finally {
            try { if (det != null) det.close(); } catch (Exception ignored) { }
        }
    }

    void benchmarkGpu(File f, boolean lossAllowed) {
        say("--- gpu " + f.getName() + " loss=" + lossAllowed + " ---");
        GpuDelegate dg = null;
        Interpreter it = null;
        try {
            GpuDelegateFactory.Options g = new GpuDelegateFactory.Options();
            g.setPrecisionLossAllowed(lossAllowed);
            g.setQuantizedModelsAllowed(true);
            g.setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED);
            dg = new GpuDelegate(g);
            Interpreter.Options o = new Interpreter.Options();
            o.addDelegate(dg);

            FileInputStream is = new FileInputStream(f);
            MappedByteBuffer mbb = is.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, f.length());
            is.close();
            long t0 = System.currentTimeMillis();
            it = new Interpreter(mbb, o);
            long load = System.currentTimeMillis() - t0;
            say("gpu load_ms=" + load);

            Tensor tin = it.getInputTensor(0);
            ByteBuffer in = ByteBuffer.allocateDirect(tin.numBytes()).order(ByteOrder.nativeOrder());
            for (int k = 0; k < tin.numBytes(); k++) in.put((byte) 128);
            in.rewind();
            java.util.Map<Integer, Object> outs = new java.util.HashMap<Integer, Object>();
            for (int i = 0; i < it.getOutputTensorCount(); i++)
                outs.put(i, allocFloat(it.getOutputTensor(i).shape()));
            Object[] ins = new Object[]{in};

            for (int i = 0; i < 3; i++) { in.rewind(); it.runForMultipleInputsOutputs(ins, outs); }
            int N = 8;
            long[] ms = new long[N];
            for (int i = 0; i < N; i++) {
                in.rewind();
                long s = System.nanoTime();
                it.runForMultipleInputsOutputs(ins, outs);
                ms[i] = (System.nanoTime() - s) / 1000000L;
            }
            Arrays.sort(ms);
            say("BENCH|gpu|" + shortName(f.getName()) + "|loss=" + lossAllowed
                    + "|min=" + ms[0] + "|med=" + ms[N / 2] + "|p90=" + ms[(int) (N * 0.9)]
                    + "|fps=" + (ms[N / 2] > 0 ? 1000 / ms[N / 2] : -1));
        } catch (Throwable t) {
            e("gpu " + f.getName() + " loss=" + lossAllowed + ": " + t
                    + " @" + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : "?"));
        } finally {
            try { if (it != null) it.close(); } catch (Exception ignored) { }
            try { if (dg != null) dg.close(); } catch (Exception ignored) { }
        }
    }

    // ============================ 单图检测测试 ============================

    static final String[] COCO = {
            "person","bicycle","car","motorcycle","airplane","bus","train","truck","boat","traffic light",
            "fire hydrant","stop sign","parking meter","bench","bird","cat","dog","horse","sheep","cow",
            "elephant","bear","zebra","giraffe","backpack","umbrella","handbag","tie","suitcase","frisbee",
            "skis","snowboard","sports ball","kite","baseball bat","baseball glove","skateboard","surfboard",
            "tennis racket","bottle","wine glass","cup","fork","knife","spoon","bowl","banana","apple",
            "sandwich","orange","broccoli","carrot","hot dog","pizza","donut","cake","chair","couch",
            "potted plant","bed","dining table","toilet","tv","laptop","mouse","remote","keyboard","cell phone",
            "microwave","oven","toaster","sink","refrigerator","book","clock","vase","scissors","teddy bear",
            "hair drier","toothbrush"};

    static String cocoName(int i) {
        return (i >= 0 && i < COCO.length) ? COCO[i] : ("#" + i);
    }

    static float iou(float[] a, float[] b) {
        float x1 = Math.max(a[2], b[2]), y1 = Math.max(a[3], b[3]);
        float x2 = Math.min(a[4], b[4]), y2 = Math.min(a[5], b[5]);
        float w = Math.max(0, x2 - x1), h = Math.max(0, y2 - y1);
        float inter = w * h;
        float aa = (a[4] - a[2]) * (a[5] - a[3]);
        float bb = (b[4] - b[2]) * (b[5] - b[3]);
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

    void detectTest(String imgPath, String modelPath, int rotateDeg) {
        say("--- detect test " + imgPath + " rot=" + rotateDeg + " ---");
        try {
            Bitmap src = BitmapFactory.decodeFile(imgPath);
            if (src == null) { e("decode img fail"); return; }
            if (rotateDeg != 0) {
                Matrix m = new Matrix();
                m.postRotate(rotateDeg);
                src = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
            }
            say("img=" + src.getWidth() + "x" + src.getHeight());

            Interpreter.Options o = new Interpreter.Options();
            o.setNumThreads(4);
            FileInputStream is = new FileInputStream(modelPath);
            MappedByteBuffer mbb = is.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, new File(modelPath).length());
            is.close();
            final Interpreter it = new Interpreter(mbb, o);

            Tensor tin = it.getInputTensor(0);
            int[] sh = tin.shape();
            int iw = sh[2], ih = sh[1];
            int inBytes = tin.numBytes();
            ByteBuffer in = ByteBuffer.allocateDirect(inBytes).order(ByteOrder.nativeOrder());

            // letterbox
            int sw = src.getWidth(), shh = src.getHeight();
            float s = Math.min((float) iw / sw, (float) ih / shh);
            int cw = Math.round(sw * s), chh = Math.round(shh * s);
            int padX = (iw - cw) / 2, padY = (ih - chh) / 2;
            Bitmap scaled = Bitmap.createScaledBitmap(src, cw, chh, true);
            int[] px = new int[cw * chh];
            scaled.getPixels(px, 0, cw, 0, 0, cw, chh);
            byte[] rgb = new byte[iw * ih * 3];
            Arrays.fill(rgb, (byte) 128);
            for (int y = 0; y < chh; y++) {
                for (int x = 0; x < cw; x++) {
                    int p = px[y * cw + x];
                    int o3 = ((y + padY) * iw + (x + padX)) * 3;
                    rgb[o3] = (byte) (p & 0xFF);
                    rgb[o3 + 1] = (byte) ((p >> 8) & 0xFF);
                    rgb[o3 + 2] = (byte) ((p >> 16) & 0xFF);
                }
            }
            in.put(rgb, 0, Math.min(rgb.length, inBytes));
            in.rewind();

            java.util.Map<Integer, Object> outs = new java.util.HashMap<Integer, Object>();
            for (int i = 0; i < it.getOutputTensorCount(); i++)
                outs.put(i, allocFloat(it.getOutputTensor(i).shape()));

            long t0 = System.nanoTime();
            it.runForMultipleInputsOutputs(new Object[]{in}, outs);
            long ms = (System.nanoTime() - t0) / 1000000L;
            say("ran in " + ms + " ms");

            // 找出 90 类和 4 类这两个输出
            float[][][] cls = null, box = null;
            for (int i = 0; i < it.getOutputTensorCount(); i++) {
                int[] os2 = it.getOutputTensor(i).shape();
                if (os2[2] == 4) box = (float[][][]) outs.get(i);
                else cls = (float[][][]) outs.get(i);
            }
            if (cls == null || box == null) { e("unexpected outputs"); return; }
            int n = cls[0].length;
            float lo = 1e9f, hi = -1e9f;
            for (int i = 0; i < n; i++)
                for (int c = 0; c < cls[0][i].length; c++) {
                    float v = cls[0][i][c];
                    if (v < lo) lo = v;
                    if (v > hi) hi = v;
                }
            say(String.format(Locale.US, "score range = %.4f .. %.4f, anchors=%d", lo, hi, n));

            // 取 top
            int K = 10;
            float[] bestS = new float[K];
            int[] bestC = new int[K];
            int[] bestI = new int[K];
            Arrays.fill(bestS, -1f);
            for (int i = 0; i < n; i++) {
                int bc = 0; float bs = -1f;
                for (int c = 0; c < cls[0][i].length; c++)
                    if (cls[0][i][c] > bs) { bs = cls[0][i][c]; bc = c; }
                if (bs <= bestS[K - 1]) continue;
                int k = K - 1;
                while (k > 0 && bestS[k - 1] < bs) {
                    bestS[k] = bestS[k - 1]; bestC[k] = bestC[k - 1]; bestI[k] = bestI[k - 1];
                    k--;
                }
                bestS[k] = bs; bestC[k] = bc; bestI[k] = i;
            }
            for (int k = 0; k < K; k++) {
                if (bestS[k] <= 0f) continue;
                float[] b = box[0][bestI[k]];
                say(String.format(Locale.US, "det|%s|%.3f|box=%.3f,%.3f,%.3f,%.3f|px=(%.0f,%.0f)-(%.0f,%.0f)",
                        cocoName(bestC[k]), bestS[k], b[0], b[1], b[2], b[3],
                        b[1] * iw, b[0] * ih, b[3] * iw, b[2] * ih));
            }
            it.close();
        } catch (Throwable t) {
            e("detectTest: " + t + " @" + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : "?"));
        }
    }

    // ============================ 相机 ============================

    void captureBench(final int cw, final int ch, final String modelPath) throws Exception {
        say("--- camera " + cw + "x" + ch + " ---");
        final CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        String[] ids = cm.getCameraIdList();
        if (ids.length == 0) { e("no camera"); return; }
        final String id = ids[0];

        // 该尺寸是否支持 YUV_420_888
        CameraCharacteristics cc = cm.getCameraCharacteristics(id);
        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888);
        boolean ok = false;
        for (Size s : sizes) if (s.getWidth() == cw && s.getHeight() == ch) ok = true;
        if (!ok) { e("size not supported: " + cw + "x" + ch); return; }

        final Interpreter it;
        final Object[] outputs;
        final java.util.Map<Integer, Object> outMap;
        final ByteBuffer inBuf;
        final int inBytes;
        final int inH, inW;
        if (modelPath != null && new File(modelPath).exists()) {
            Interpreter.Options o = new Interpreter.Options();
            o.setNumThreads(4);
            MappedByteBuffer mbb;
            FileInputStream is = new FileInputStream(modelPath);
            mbb = is.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, new File(modelPath).length());
            is.close();
            it = new Interpreter(mbb, o);
            outMap = new java.util.HashMap<Integer, Object>();
            Tensor tin = it.getInputTensor(0);
            int[] sh = tin.shape();
            inH = sh[1];
            inW = sh[2];
            inBytes = tin.numBytes();
            inBuf = ByteBuffer.allocateDirect(inBytes).order(ByteOrder.nativeOrder());
            outputs = new Object[it.getOutputTensorCount()];
            for (int i = 0; i < outputs.length; i++) {
                Tensor to = it.getOutputTensor(i);
                Object obj = allocFloat(to.shape());
                outputs[i] = obj;
                outMap.put(i, obj);
            }
        } else {
            it = null; outputs = null; outMap = null; inBuf = null; inBytes = 0; inH = 0; inW = 0;
        }

        final Yuv yuv = new Yuv(inW > 0 ? inW : 320, inH > 0 ? inH : 320);
        final ImageReader reader = ImageReader.newInstance(cw, ch, android.graphics.ImageFormat.YUV_420_888, 3);
        final HandlerThread ht = new HandlerThread("cam");
        ht.start();
        final Handler h = new Handler(ht.getLooper());
        final CountDownLatch openLatch = new CountDownLatch(1);
        final CountDownLatch firstFrame = new CountDownLatch(1);

        final CameraDevice[] devRef = new CameraDevice[1];
        final boolean[] opened = new boolean[1];

        // 统计容器
        final List<Long> stamps = new ArrayList<Long>();
        final List<Long> convNs = new ArrayList<Long>();
        final List<Long> inferMs = new ArrayList<Long>();
        final int WARM = 8;
        final int PHASE1 = 45;   // 只做预处理
        final int PHASE2 = 15;   // 预处理 + 推理

        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            public void onImageAvailable(ImageReader r) {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) return;
                    int idx = stamps.size();
                    stamps.add(System.nanoTime());
                    if (idx < WARM) { if (idx == WARM - 1) firstFrame.countDown(); return; }

                    long c = yuv.convert(img);
                    convNs.add(c / 1000000L);

                    if (idx >= WARM + PHASE1 && it != null) {
                        // 把 yuv.rgb 刷进模型输入
                        long s = System.nanoTime();
                        inBuf.rewind();
                        inBuf.put(yuv.rgb, 0, Math.min(yuv.rgb.length, inBytes));
                        inBuf.rewind();
                        for (int k = yuv.rgb.length; k < inBytes; k++) inBuf.put((byte) 128);
                        inBuf.rewind();
                        it.runForMultipleInputsOutputs(new Object[]{inBuf}, outMap);
                        inferMs.add((System.nanoTime() - s) / 1000000L);
                    }
                } catch (Throwable t) {
                    e("frame: " + t);
                } finally {
                    if (img != null) img.close();
                }
            }
        }, h);

        cm.openCamera(id, new CameraDevice.StateCallback() {
            public void onOpened(CameraDevice d) {
                devRef[0] = d;
                opened[0] = true;
                openLatch.countDown();
            }
            public void onDisconnected(CameraDevice d) { d.close(); }
            public void onError(CameraDevice d, int err) { e("camera error " + err); d.close(); openLatch.countDown(); }
        }, h);

        openLatch.await(5, TimeUnit.SECONDS);
        if (!opened[0]) { e("camera open failed " + cw + "x" + ch); ht.quitSafely(); return; }

        final CameraDevice dev = devRef[0];
        final CountDownLatch sess = new CountDownLatch(1);
        dev.createCaptureSession(Arrays.asList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
            public void onConfigured(CameraCaptureSession s) {
                try {
                    CaptureRequest.Builder br = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    br.addTarget(reader.getSurface());
                    // 手动曝光：AUTO 会让本机 camera provider 崩
                    br.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF);
                    br.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                    br.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                    br.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                    br.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 10000000L);
                    br.set(CaptureRequest.SENSOR_SENSITIVITY, 800);
                    br.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new android.util.Range<Integer>(30, 30));
                    s.setRepeatingRequest(br.build(), null, h);
                } catch (Throwable t) {
                    e("request: " + t);
                }
                sess.countDown();
            }
            public void onConfigureFailed(CameraCaptureSession s) { e("session configure failed"); sess.countDown(); }
        }, h);
        sess.await(5, TimeUnit.SECONDS);

        // 等够帧数
        int target = WARM + PHASE1 + PHASE2 + 6;
        long deadline = System.currentTimeMillis() + 25000;
        while (stamps.size() < target && System.currentTimeMillis() < deadline) Thread.sleep(50);

        // 统计
        int n = stamps.size();
        say("frames=" + n + " (want " + target + ")");
        if (n >= 10) {
            long sum = 0; int cnt = 0;
            for (int i = WARM + 1; i < Math.min(n, WARM + PHASE1); i++) {
                sum += stamps.get(i) - stamps.get(i - 1);
                cnt++;
            }
            double meanMs = cnt > 0 ? sum / 1e6 / cnt : -1;
            say("BENCH|cam|" + cw + "x" + ch + "|interval_ms=" + String.format(Locale.US, "%.1f", meanMs)
                    + "|cam_fps=" + String.format(Locale.US, "%.1f", meanMs > 0 ? 1000 / meanMs : -1));
        }
        say("BENCH|convert|" + cw + "x" + ch + "->" + yuv.outW + "x" + yuv.outH
                + "|med=" + pct(convNs, 0.5) + "ms|p90=" + pct(convNs, 0.9) + "ms");
        if (!inferMs.isEmpty()) {
            say("BENCH|e2e|" + cw + "x" + ch + "+" + shortName(new File(modelPath).getName())
                    + "|infer_med=" + pct(inferMs, 0.5) + "ms|n=" + inferMs.size());
        }

        try { dev.close(); } catch (Exception ignored) { }
        try { reader.close(); } catch (Exception ignored) { }
        if (it != null) it.close();
        h.post(new Runnable() { public void run() { } });
        ht.quitSafely();
        Thread.sleep(400);
        thermal();
    }

    // ============================ 工具 ============================

    /** 不信任 numBytes()：某些输出张量它返回 0，按 shape×dtype 自行计算 */
    static int tensorBytes(Tensor t) {
        long e = 1;
        for (int d : t.shape()) e *= d;
        int bpe = t.dataType().byteSize();
        return (int) Math.min(e * bpe, Integer.MAX_VALUE);
    }

    /** 模型放 assets 里，首次运行拷到私有目录再 mmap（避开 /sdcard 权限问题） */
    String ensureAsset(String name) {
        try {
            File dst = new File(getFilesDir(), name);
            if (!dst.exists() || dst.length() == 0) {
                java.io.InputStream in = getAssets().open("models/" + name);
                java.io.FileOutputStream os = new java.io.FileOutputStream(dst);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.close();
                in.close();
            }
            return dst.getAbsolutePath();
        } catch (Throwable t) {
            e("ensureAsset " + name + ": " + t);
            return MODEL_DIR + name;
        }
    }

    static String shortName(String n) {
        return n.replace("effdet_", "").replace("_int8.tflite", "");
    }

    static String pct(List<Long> v, double p) {
        if (v.isEmpty()) return "-";
        List<Long> c = new ArrayList<Long>(v);
        java.util.Collections.sort(c);
        int i = (int) Math.min(c.size() - 1, Math.round(p * (c.size() - 1)));
        return String.valueOf(c.get(i));
    }

    static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    static String readLine(String path) {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(path));
            String s = r.readLine();
            r.close();
            return s;
        } catch (Exception e) { return null; }
    }

    static String readAll(String path) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(path);
            byte[] buf = new byte[8192];
            int k = in.read(buf);
            in.close();
            return k > 0 ? new String(buf, 0, k) : "";
        } catch (Exception e) { return ""; }
    }
}

