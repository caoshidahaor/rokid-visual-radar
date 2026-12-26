package com.zrd.radar;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.media.Image;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.Writer;
import java.io.BufferedReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 视觉雷达：读 /sdcard/RadarBench/seq/ 下的图片序列（模拟相机输入），
 * 跑检测 → 算距离/方位 → 扇形 HUD。
 */
public class RadarActivity extends Activity {

    static final String SEQ_DIR = "/sdcard/RadarBench/seq";
    static final String MODEL_ASSET = "effdet_lite2_int8.tflite";   // 448 输入，看得更远
    static final float CAM_H = 1.70f;      // 相机高度
    static final float RANGE_MAX = 9f;

    // 输入源视场（视频是 9:16 裁切，见文档）
    float fovH = 89.3f, fovV = 105.6f;   // 默认按相机；退回测试帧时才改
    /** 地平线在画面中的归一化高度。0.5 = 平视；测试视频是低头骑行，实测 ≈0.32 */
    float horizonV = 0.5f;
    static final String OUT_DIR = "/sdcard/RadarBench/out/";
    static final String REC_DIR = "/sdcard/RadarBench/rec/";
    int recIdx = 0;
    VideoRecorder vr;               // 异步录像（相机 → mp4）
    volatile boolean useVideo = false;
    Writer csv;
    long t0Run = 0;

    HudView hud;
    volatile boolean running = true;
    volatile Detector det;
    Thread engineThread;
    volatile boolean detectOn = false;     // 默认关闭，单击开启
    volatile boolean recording = false;    // 后滑开/关

    // ===== 状态 =====
    static class Track {
        int id;
        int kind;
        float z, bearing, score;
        long born, seen;
        boolean fresh;
        int hits;          // 连续命中次数，>=2 才画出来
        float u1, v1, u2, v2;   // 最近一次检测框（供相机小窗画框）
    }

    final List<Track> tracks = new ArrayList<Track>();
    int nextTid = 1;
    final List<String> logs = new ArrayList<String>();
    float fps = 0;
    float cpuTemp = 0, gpuTemp = 0, batPct = 0;
    int memAvailMb = 0, lastMs = 0;
    float cpuCurGhz = 0, cpuMaxGhz = 0;
    volatile Bitmap preview;
    volatile String statusLine = "BOOT";
    long lastKeyMs = 0;
    volatile int lastKeyCode = 0;
    volatile boolean loading = false;      // 模型加载中（画进度条）
    long loadStartMs = 0;
    Cam cam;
    volatile Bitmap pendingFrame;
    int yuvErr = 0;
    volatile float pitchNow = 0f;
    volatile boolean showCam = false;      // 前滑：HUD 左下方叠加"相机+识别框"
    volatile Bitmap camSnap;               // 最近一帧（缩略），带框显示用
    volatile List<Detector.Det> lastDets = new ArrayList<Detector.Det>();
    int frameNo = 0;
    int detCount = 0;
    String status = "starting";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        hud = new HudView();
        FrameLayout root = new FrameLayout(this);
        root.addView(hud, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        final android.os.Handler uh = new android.os.Handler(getMainLooper());
        uh.post(new Runnable() {
            public void run() {
                hud.invalidate();
                uh.postDelayed(this, 33);
            }
        });

        startEngine();
    }

    @Override
    protected void onPause() {
        super.onPause();
        running = false;          // 退到后台就停，避免一直跑把眼镜烤热
    }

    @Override
    protected void onResume() {
        super.onResume();
        startEngine();
    }

    void startEngine() {
        if (engineThread != null && engineThread.isAlive()) return;
        running = true;
        engineThread = new Thread(new Runnable() { public void run() { engine(); } });
        engineThread.start();
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            int k = e.getKeyCode();
            long now = System.currentTimeMillis();
            // 与 WordHUD / 眼镜工具箱 完全一致：只用标准键码
            //   单击 = ENTER / DPAD_CENTER     后滑 = DPAD_LEFT     前滑 = DPAD_RIGHT
            if (now - lastKeyMs < 120) return true;   // 同一手势的连发，吞掉
            switch (k) {
                case android.view.KeyEvent.KEYCODE_ENTER:
                case android.view.KeyEvent.KEYCODE_DPAD_CENTER:
                    lastKeyMs = now;
                    detectOn = !detectOn;
                    log("ENTER -> detect " + (detectOn ? "ON" : "OFF"));
                    if (!detectOn) { synchronized (tracks) { tracks.clear(); } }
                    return true;
                case android.view.KeyEvent.KEYCODE_DPAD_LEFT:
                    lastKeyMs = now;
                    recording = !recording;
                    if (recording && !detectOn) { detectOn = true; log("detect ON (auto)"); }
                    log("LEFT -> REC " + (recording ? "ON" : "OFF"));
                    return true;
                case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:
                    lastKeyMs = now;
                    showCam = !showCam;
                    log("RIGHT -> CAM " + (showCam ? "ON" : "OFF"));
                    return true;
                default:
                    if (k != android.view.KeyEvent.KEYCODE_BACK)
                        log("other key " + k);
                    break;
            }
        }        return super.dispatchKeyEvent(e);
    }

    void log(String s) {
        android.util.Log.i("RADARKEY", s);      // 同时也进 logcat，方便事后取证
        synchronized (logs) {
            logs.add(s);
            while (logs.size() > 6) logs.remove(0);
        }
    }

    // ================= 引擎 =================
    void engine() {
        try {
            log("engine start");
            new File(OUT_DIR).mkdirs();
            t0Run = System.currentTimeMillis();
            log("tap=detect  back=rec");
            log(String.format(Locale.US, "fov +-%.0f deg  range %.0fm", (float) (Math.toDegrees(Math.atan(Math.tan(Math.toRadians(fovH / 2))))), RANGE_MAX));
            statusLine = "READY  tap to start";
            if (det == null) {
                String mp = ensureAsset();
                log("loading model (GPU)");
                final long loadT0 = System.currentTimeMillis();
                loadStartMs = loadT0;
                loading = true;
                Thread tick = new Thread(new Runnable() {
                    public void run() {
                        while (det == null && running) {
                            statusLine = String.format(Locale.US, "LOADING MODEL %ds",
                                    (System.currentTimeMillis() - loadT0) / 1000);
                            try { Thread.sleep(400); } catch (InterruptedException e) { return; }
                        }
                    }
                });
                tick.start();
                Detector d2 = new Detector(mp, true);
                det = d2;
                loading = false;
                log(String.format(Locale.US, "model ready %dms", d2.loadMs));
                try { tick.join(500); } catch (InterruptedException ignored) { }
            }
            status = "running";
            startImuProbe();

            // ---------- 数据源：相机优先，失败退回测试帧 ----------
            Cam c = new Cam(this, 1280, 960);
            final boolean camOk = c.start(new Cam.Cb() {
                public void onImage(Image img) {
                    if (!detectOn && !recording) return;
                    boolean wantDet = pendingFrame == null;
                    if (!wantDet && !recording) return;          // 检测没空位就不转，省算力
                    try {
                        Bitmap b = Yuv.toPortraitBitmap(img, 360, 480);
                        // 录像独立走：不受检测帧率限制，视频更流畅
                        if (recording && vr != null && vr.ok()) {
                            try {
                                Bitmap snap = Bitmap.createScaledBitmap(b, 320, 427, true);
                                vr.feed(snap, System.nanoTime() / 1000L);
                            } catch (Throwable ignored) { }
                        }
                        if (wantDet) {
                            Bitmap old = pendingFrame;
                            pendingFrame = b;
                            if (old != null && old != b) old.recycle();
                        } else {
                            b.recycle();
                        }
                    } catch (Throwable t) {
                        if (yuvErr++ < 3) log("yuv ERR " + t);
                    }
                }
            });
            cam = c;
            File[] seqFiles = null;
            int seqIdx = 0;
            if (camOk) {
                fovH = 89.3f; fovV = 105.6f; horizonV = 0.5f;
                log("src: camera 1280x960" + (c.isManual() ? " (manual exp)" : " (auto exp)"));
            } else {
                log("camera FAIL " + c.err);
                seqFiles = new File(SEQ_DIR).listFiles();
                if (seqFiles == null || seqFiles.length == 0) { log("no frames"); return; }
                Arrays.sort(seqFiles);
                fovH = 73f; fovV = 105.6f; horizonV = 0.32f;
                log("src: seq " + seqFiles.length);
            }

            while (running) {
                // 俯仰：每轮都更新（检测关着也要显示，方便核对符号）
                if (imu != null && imu.ok) {
                    pitchNow = imu.pitchDeg;
                    horizonV = (float) (0.5 + Math.tan(Math.toRadians(pitchNow))
                            / Math.tan(Math.toRadians(fovV / 2)) * 0.5);
                }
                Bitmap bmp;
                String srcName;
                if (camOk) {
                    bmp = pendingFrame;
                    if (bmp == null) { Thread.sleep(8); continue; }
                    pendingFrame = null;
                    frameNo++;
                    srcName = "cam" + frameNo;
                } else {
                    File ff = seqFiles[seqIdx % seqFiles.length];
                    seqIdx++;
                    frameNo++;
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inSampleSize = 2;
                    bmp = BitmapFactory.decodeFile(ff.getAbsolutePath(), o);
                    if (bmp == null) { Thread.sleep(20); continue; }
                    srcName = ff.getName();
                }


                // 录制状态切换
                if (recording && csv == null) {
                    String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
                    csv = new FileWriter(OUT_DIR + "state-" + stamp + ".csv", false);
                    csv.write("# 视觉雷达 state log\n");
                    csv.write("# src=" + SEQ_DIR + " fovH=" + fovH + " fovV=" + fovV + " camH=" + CAM_H
                            + " model=" + MODEL_ASSET + " gpu=1\n");
                    csv.write("frame,src,t_ms,infer_ms,fps,kind,id,z,bearing,score,u1,v1,u2,v2\n");
                    csv.flush();
                    log("rec -> " + stamp + ".csv");
                    try {
                        java.io.File rd = new java.io.File(REC_DIR);
                        new java.io.File(REC_DIR + "hud").mkdirs();
                        new java.io.File(REC_DIR + "cam").mkdirs();
                        File[] oldH = new java.io.File(REC_DIR + "hud").listFiles();
                        if (oldH != null) for (File of : oldH) of.delete();
                        File[] oldC = new java.io.File(REC_DIR + "cam").listFiles();
                        if (oldC != null) for (File of : oldC) of.delete();
                        writeRecMeta();
                    } catch (Exception ignored) { }
                    recIdx = 0;
                    useVideo = false;
                    try {
                        String stamp2 = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
                        vr = new VideoRecorder(REC_DIR + "cam-" + stamp2 + ".mp4", 320, 568, 1500000, 30);
                        useVideo = vr.ok();
                        log(useVideo ? "rec video ON" : "rec video FAIL");
                    } catch (Throwable t) {
                        useVideo = false;
                        log("rec video ERR");
                    }
                } else if (!recording && csv != null) {
                    csv.close(); csv = null;
                    if (vr != null) {
                        vr.stop();
                        log("rec saved " + vr.stats());
                        vr = null;
                    } else {
                        log("rec saved");
                    }
                }

                if (!detectOn) {
                    bmp.recycle();
                    fps = 0; detCount = 0;
                    statusLine = "IDLE  tap to start";
                    cpuTemp = readTempOf("cpu-0-0");
                    gpuTemp = readTempOf("gpuss-0");
                    memAvailMb = readMemAvailableMb();
                    batPct = readBatteryPct();
                    cpuCurGhz = readKhz("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq") / 1e6f;
                    cpuMaxGhz = readKhz("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq") / 1e6f;
                    synchronized (tracks) { tracks.clear(); }
                    Thread.sleep(400);
                    continue;
                }
                long t0 = System.currentTimeMillis();
                List<Detector.Det> ds;
                try {
                    ds = det.detect(bmp, fovH, fovV, CAM_H, horizonV);
                } catch (Throwable te) {
                    log("frame ERR " + te);
                    bmp.recycle();
                    Thread.sleep(50);
                    continue;
                }
                if (showCam) {
                    try {
                        Bitmap oldSnap = camSnap;
                        camSnap = Bitmap.createScaledBitmap(bmp, 120,
                                Math.max(1, 120 * bmp.getHeight() / bmp.getWidth()), true);
                        if (oldSnap != null && oldSnap != camSnap) oldSnap.recycle();
                    } catch (Throwable ignored) { }
                }
                updateTracks(ds);
                lastDets = ds;
                detCount = ds.size();
                bmp.recycle();      // 录像已经由相机回调独立喂了

                long used = System.currentTimeMillis() - t0;
                fps = 1000f / Math.max(1, used);
                statusLine = recording ? "RECORDING" : (detectOn ? "SCANNING" : "IDLE  tap to start");
                cpuTemp = readTempOf("cpu-0-0");
                gpuTemp = readTempOf("gpuss-0");
                memAvailMb = readMemAvailableMb();
                batPct = readBatteryPct();
                lastMs = (int) used;
                cpuCurGhz = readKhz("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq") / 1e6f;
                cpuMaxGhz = readKhz("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq") / 1e6f;
                if (frameNo % 5 == 0)
                    log(String.format(Locale.US, "f%d %dobj %dms", frameNo, ds.size(), used));
                writeCsv(srcName, frameNo, used, ds);

                long wait = Math.max(0, 100 - used);   // 目标 10fps
                Thread.sleep(wait);
            }
        } catch (Throwable t) {
            status = "ERR: " + t;
            log("ERR " + t);
        } finally {
            status = "paused";
            try { if (cam != null) { cam.stop(); cam = null; } } catch (Throwable ignored) { }
            // 必须把录像收尾，否则 mp4 没有 moov 索引 → 文件损坏
            try { finalizeRec(); } catch (Throwable ignored) { }
        }
    }

    void finalizeRec() {
        recording = false;
        try { if (csv != null) { csv.close(); csv = null; } } catch (Exception ignored) { }
        if (vr != null) {
            try { vr.stop(); } catch (Throwable ignored) { }
            log("rec saved " + vr.stats());
            vr = null;
        }
    }

    Imu imu;
    void startImuProbe() {
        imu = new Imu();
        if (imu.start(this)) log("imu on");
        else log("imu unavailable");
    }
    void writeRecMeta() {
        try {
            java.io.FileWriter w = new java.io.FileWriter(REC_DIR + "meta.txt", false);
            w.write("src=" + SEQ_DIR + "\n");
            w.write("fovH=" + fovH + "\nfovV=" + fovV + "\ncamH=" + CAM_H + "\nhorizonV=" + horizonV + "\n");
            w.write("hud=480x380\n");
            w.write("note=composite: screen/add blend of hud/*.jpg over cam/*.jpg\n");
            w.close();
        } catch (Exception ignored) { }
    }
    void writeCsv(String f, int frameIdx, long inferMs, List<Detector.Det> ds) {
        if (csv == null) return;
        try {
            long t = System.currentTimeMillis() - t0Run;
            for (Detector.Det d : ds) {
                csv.write(String.format(Locale.US, "%d,%s,%d,%d,%.1f,%d,%d,%.2f,%.2f,%.3f,%.4f,%.4f,%.4f,%.4f%n",
                        frameIdx, f, t, inferMs, fps, d.kind, d.tid, d.z, d.bearing, d.score,
                        d.u1, d.v1, d.u2, d.v2));
            }
            csv.flush();
        } catch (Exception e) {
            log("csv ERR " + e);
        }
    }

    void updateTracks(List<Detector.Det> ds) {
        long now = System.currentTimeMillis();
        for (Track t : tracks) t.fresh = false;
        for (Detector.Det d : ds) {
            Track best = null;
            float bd = 1e9f;
            for (Track t : tracks) {
                if (t.kind != d.kind || t.fresh) continue;
                float dist = Math.abs(t.z - d.z) * 1.2f + Math.abs(t.bearing - d.bearing) * 0.5f;
                if (dist < bd) { bd = dist; best = t; }
            }
            if (best != null && bd < 4.0f) {
                best.z = best.z * 0.5f + d.z * 0.5f;
                best.bearing = best.bearing * 0.5f + d.bearing * 0.5f;
                best.score = d.score;
                best.seen = now;
                best.fresh = true;
                best.hits++;
                best.u1 = d.u1; best.v1 = d.v1; best.u2 = d.u2; best.v2 = d.v2;
                d.tid = best.id;
            } else {
                Track t = new Track();
                t.id = nextTid++;
                d.tid = t.id;
                t.kind = d.kind;
                t.z = d.z;
                t.bearing = d.bearing;
                t.score = d.score;
                t.born = now;
                t.seen = now;
                t.fresh = true;
                t.hits = 1;
                t.u1 = d.u1; t.v1 = d.v1; t.u2 = d.u2; t.v2 = d.v2;
                tracks.add(t);
            }
        }
        // 丢掉 1.2s 没再出现的
        for (int k = tracks.size() - 1; k >= 0; k--) {
            Track t = tracks.get(k);
            if (now - t.seen > 450) {
                if (t.seen - t.born > 500)
                    log(String.format(Locale.US, "lost %s %.1fm", Detector.kindName(t.kind), t.z));
                tracks.remove(k);
            }
        }
        while (tracks.size() > 12) tracks.remove(0);
    }

    static float readTempOf(String name) {
        for (int i = 0; i < 40; i++) {
            String type = readLine("/sys/class/thermal/thermal_zone" + i + "/type");
            if (type == null) continue;
            if (type.trim().equals(name)) {
                String t = readLine("/sys/class/thermal/thermal_zone" + i + "/temp");
                if (t != null) {
                    try { return Integer.parseInt(t.trim()) / 1000f; } catch (Exception e) { return 0; }
                }
            }
        }
        return 0;
    }

    static int readKhz(String p) {
        try {
            String s = readLine(p);
            return s == null ? 0 : Integer.parseInt(s.trim());
        } catch (Exception e) { return 0; }
    }

    static int readMemAvailableMb() {
        try {
            BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"));
            String s;
            while ((s = r.readLine()) != null) {
                if (s.startsWith("MemAvailable:")) {
                    String[] a = s.trim().split("\\s+");
                    r.close();
                    return Integer.parseInt(a[1]) / 1024;
                }
            }
            r.close();
        } catch (Exception ignored) { }
        return 0;
    }

    float readBatteryPct() {
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(android.content.Context.BATTERY_SERVICE);
            return bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        } catch (Exception e) { return 0; }
    }

    static String readLine(String p) {
        try {
            BufferedReader r = new BufferedReader(new FileReader(p));
            String s = r.readLine();
            r.close();
            return s;
        } catch (Exception e) { return null; }
    }

    String ensureAsset() throws Exception {
        File dst = new File(getFilesDir(), MODEL_ASSET);
        if (!dst.exists() || dst.length() == 0) {
            java.io.InputStream in = getAssets().open("models/" + MODEL_ASSET);
            java.io.FileOutputStream os = new java.io.FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.close(); in.close();
        }
        return dst.getAbsolutePath();
    }

    // ================= HUD =================
    class HudView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint camPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        Bitmap recBmp;
        android.graphics.Canvas recCanvas;
        static final int MG = 16;

        HudView() {
            super(RadarActivity.this);
            pt.setTypeface(Typeface.create("sans-serif-condensed", Typeface.NORMAL));
            setBackgroundColor(Color.BLACK);
        }

        void bracket(Canvas c, float x, float y, float dx, float dy, float size) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(Color.rgb(0, 255, 102));
            c.drawLine(x, y, x + dx * size, y, p);
            c.drawLine(x, y, x, y + dy * size, p);
        }

        @Override
        protected void onDraw(Canvas c) {
            drawHud(c, getWidth(), getHeight(), true);
        }

        void drawHud(Canvas c, int W, int H, boolean solidBg) {
            float apexX = W / 2f, apexY = H - 26f;
            float half = (float) (Math.toDegrees(Math.atan(Math.tan(Math.toRadians(fovH / 2)))));
            float R = Math.min(apexY - 8f, (W / 2f - 6f) / (float) Math.sin(Math.toRadians(half)));   // 别让扇形出屏

            p.setStyle(Paint.Style.FILL);
            p.setColor(solidBg ? Color.BLACK : Color.argb(150, 0, 0, 0));
            c.drawRect(0, 0, W, H, p);

            // 四角框（不画整圈）
            bracket(c, MG - 6, MG - 6, 1, 1, 16);
            bracket(c, W - MG + 6, MG - 6, -1, 1, 16);
            bracket(c, MG - 6, H - MG + 6, 1, -1, 16);
            bracket(c, W - MG + 6, H - MG + 6, -1, -1, 16);

            // 标题行
            pt.setColor(Color.rgb(0, 255, 102));
            pt.setTextSize(13);
            c.drawText(stateWord(), MG, MG + 8, pt);
            pt.setTextSize(9);

            if (recording) {
                boolean on = (System.currentTimeMillis() % 800) < 450;
                pt.setTextSize(15);
                pt.setColor(Color.rgb(0, 255, 102));   // 文字常亮，保证任何一眼都能看到
                c.drawText("REC", W / 2f - 10, MG + 13, pt);
                if (on) {
                    dotPaint.setColor(Color.rgb(0, 255, 102));
                    c.drawCircle(W / 2f - 28, MG + 8, 6, dotPaint);
                } else {
                    dotPaint.setColor(Color.rgb(0, 80, 32));
                    c.drawCircle(W / 2f - 28, MG + 8, 6, dotPaint);
                }
                pt.setTextSize(9);
            }



            // 扇形
            p.setStrokeWidth(2);
            p.setColor(Color.rgb(0, 170, 68));
            c.drawLine(apexX, apexY, apexX + R * (float) Math.sin(Math.toRadians(-half)),
                    apexY - R * (float) Math.cos(Math.toRadians(-half)), p);
            c.drawLine(apexX, apexY, apexX + R * (float) Math.sin(Math.toRadians(half)),
                    apexY - R * (float) Math.cos(Math.toRadians(half)), p);
            p.setColor(Color.rgb(0, 255, 102));
            c.drawArc(new RectF(apexX - R, apexY - R, apexX + R, apexY + R), 270 - half, half * 2, false, p);
            p.setColor(Color.argb(45, 0, 255, 102));
            float r5 = R * 0.5f;
            c.drawArc(new RectF(apexX - r5, apexY - r5, apexX + r5, apexY + r5), 270 - half, half * 2, false, p);

            // 刻度
            p.setStrokeWidth(1);
            for (int m = 1; m <= (int) RANGE_MAX; m++) {
                float y = apexY - R * m / RANGE_MAX;
                boolean big = (m % 5 == 0);
                p.setColor(big ? Color.argb(160, 0, 255, 102) : Color.argb(60, 0, 255, 102));
                c.drawLine(apexX - (big ? 10 : 5), y, apexX + (big ? 10 : 5), y, p);
                if (big || m == (int) RANGE_MAX) {
                    pt.setColor(Color.rgb(0, 170, 68));
                    pt.setTextSize(9);
                    boolean top = (m == (int) RANGE_MAX);
                    c.drawText(m + "m", apexX + (top ? 18 : 14), top ? y + 16 : y + 3, pt);
                }
            }

            // 目标点
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(0, 255, 102));
            c.drawCircle(apexX, apexY, 4, p);
            List<Track> snap;
            synchronized (tracks) { snap = new ArrayList<Track>(tracks); }
            for (Track t : snap) {
                if (t.hits < 2) continue;          // 连续两帧都命中才画，滤掉一闪而过的杂点
                float z = Math.min(t.z, RANGE_MAX);
                float brg = Math.max(-half + 0.5f, Math.min(half - 0.5f, t.bearing));
                float r = R * z / RANGE_MAX;
                float x = apexX + r * (float) Math.sin(Math.toRadians(brg));
                float y = apexY - r * (float) Math.cos(Math.toRadians(brg));
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2);
                p.setColor(t.score > 0.5f ? Color.rgb(0, 255, 102) : Color.argb(150, 0, 255, 102));
                c.drawCircle(x, y, 5, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(x, y, 1.5f, p);
            }

            // 前滑打开的相机小窗（带识别框）
            if (showCam) {
                Bitmap snap2 = camSnap;
                if (snap2 != null && !snap2.isRecycled()) {
                    float pw = 108, ph = 192;
                    float x0 = 8, y0 = H - ph - 14;
                    Paint ip = new Paint(Paint.FILTER_BITMAP_FLAG);
                    c.drawBitmap(snap2, null, new RectF(x0, y0, x0 + pw, y0 + ph), ip);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(1);
                    p.setColor(Color.rgb(0, 120, 48));
                    c.drawRect(new RectF(x0, y0, x0 + pw, y0 + ph), p);
                    List<Detector.Det> dd = lastDets;
                    p.setColor(Color.rgb(0, 255, 102));
                    p.setStrokeWidth(1);
                    for (Detector.Det d : dd) {
                        float bx1 = x0 + d.u1 * pw, by1 = y0 + d.v1 * ph;
                        float bx2 = x0 + d.u2 * pw, by2 = y0 + d.v2 * ph;
                        c.drawRect(new RectF(bx1, by1, bx2, by2), p);
                    }
                    pt.setTextSize(9);
                    pt.setColor(Color.rgb(0, 170, 68));
                    c.drawText("CAM", x0 + 3, y0 + 11, pt);
                }
            }

            // 左侧日志（带竖线）
            List<String> lg;
            synchronized (logs) { lg = new ArrayList<String>(logs); }
            // 加载进度条（左上角，状态字下面）
            if (loading) {
                float bw = 70, bh = 5, bx = MG, by = MG + 13;
                float frac = Math.min(0.96f, (System.currentTimeMillis() - loadStartMs) / 9000f);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(1);
                p.setColor(Color.argb(130, 0, 255, 102));
                c.drawRect(new RectF(bx, by, bx + bw, by + bh), p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.rgb(0, 255, 102));
                c.drawRect(new RectF(bx + 1, by + 1, bx + 1 + (bw - 2) * frac, by + bh - 1), p);
                pt.setTextSize(8);
                pt.setColor(Color.rgb(0, 200, 80));
                c.drawText((int) (frac * 100) + "%", bx + bw + 5, by + bh, pt);
            }
            int ly = H - 166;
            if (showCam) lg = new ArrayList<String>();
            pt.setTextSize(13);
            int logTop = ly;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1);
            p.setColor(Color.argb(45, 0, 255, 102));
            c.drawLine(MG - 5, logTop + 6, MG - 5, logTop + 6 + lg.size() * 17, p);
            for (int i = 0; i < lg.size(); i++) {
                pt.setColor(i == lg.size() - 1 ? Color.argb(200, 0, 255, 102) : Color.argb(110, 0, 255, 102));
                c.drawText(trim(lg.get(i), 18), MG, logTop + i * 17, pt);
            }

            // 右下监控块
            String[] info = {
                    String.format(Locale.US, "pitch %+.0f  hor %.2f", pitchNow, horizonV),
                    String.format(Locale.US, "CPU %.0fC  GPU %.0fC", cpuTemp, gpuTemp),
                    String.format(Locale.US, "%.2f/%.2f GHz", cpuCurGhz, cpuMaxGhz),
                    String.format(Locale.US, "%.0f fps  %d ms", fps, lastMs),
                    String.format(Locale.US, "MEM %dM  BAT %.0f%%", memAvailMb, batPct)
            };
            pt.setTextSize(13);
            pt.setTextAlign(Paint.Align.RIGHT);
            for (int i = 0; i < info.length; i++) {
                pt.setColor(Color.rgb(0, 190, 76));
                c.drawText(info[i], W - MG, H - MG - 18 - (info.length - 1 - i) * 18, pt);
            }
            pt.setTextAlign(Paint.Align.LEFT);
        }

        String stateWord() {
            if (loading) return "LOADING";
            if (recording) return "RECORD";
            if (!detectOn) return "IDLE";
            return "SCAN";
        }

        String trim(String s, int n) {
            return s.length() <= n ? s : s.substring(0, n);
        }
    }
}