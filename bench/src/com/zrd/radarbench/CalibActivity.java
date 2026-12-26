package com.zrd.radarbench;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Gravity;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 标定工具：在「用户说的水平佩戴姿态」下采集
 *  (1) 静止 5 秒的加速度计/陀螺仪均值与方差 → 重力零位参考
 *  (2) 两张 1280x960 JPEG → 看地平线落在画面什么位置、以及画面内容
 * 结果写 /sdcard/RadarBench/calib.txt 与 frames/。
 */
public class CalibActivity extends Activity implements SensorEventListener {

    static final String TAG = "RADARBENCH";
    static final String DIR = "/sdcard/RadarBench/";
    TextView tv;
    final StringBuilder out = new StringBuilder();
    FileWriter fw;

    final double[] acc = new double[3], acc2 = new double[3];
    final double[] gyr = new double[3], gyr2 = new double[3];
    int nAcc, nGyr;
    final Object lock = new Object();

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
                    fw = new FileWriter(DIR + "calib.txt", false);
                    doCalib();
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
        runOnUiThread(new Runnable() { public void run() { tv.setText(out.toString()); } });
    }
    void e(String s) { say("ERR| " + s); }

    void doCalib() throws Exception {
        say("=== CALIB " + System.currentTimeMillis() + " ===");
        SensorManager sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        Sensor a = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor g = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        say("accel=" + (a != null) + " gyro=" + (g != null));
        synchronized (lock) {
            nAcc = 0; nGyr = 0;
            Arrays.fill(acc, 0); Arrays.fill(acc2, 0);
            Arrays.fill(gyr, 0); Arrays.fill(gyr2, 0);
        }
        sm.registerListener(this, a, SensorManager.SENSOR_DELAY_GAME);
        sm.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME);
        Thread.sleep(5000);
        sm.unregisterListener(this);

        synchronized (lock) {
            if (nAcc > 0) {
                double ax = acc[0] / nAcc, ay = acc[1] / nAcc, az = acc[2] / nAcc;
                double sx = Math.sqrt(acc2[0] / nAcc - ax * ax);
                double sy = Math.sqrt(acc2[1] / nAcc - ay * ay);
                double sz = Math.sqrt(acc2[2] / nAcc - az * az);
                say(String.format(Locale.US, "accel|n=%d mean=%.4f,%.4f,%.4f std=%.4f,%.4f,%.4f |g|=%.4f",
                        nAcc, ax, ay, az, sx, sy, sz, Math.sqrt(ax * ax + ay * ay + az * az)));
            } else say("accel|no samples");
            if (nGyr > 0) {
                double gx = gyr[0] / nGyr, gy = gyr[1] / nGyr, gz = gyr[2] / nGyr;
                double sx = Math.sqrt(gyr2[0] / nGyr - gx * gx);
                double sy = Math.sqrt(gyr2[1] / nGyr - gy * gy);
                double sz = Math.sqrt(gyr2[2] / nGyr - gz * gz);
                say(String.format(Locale.US, "gyro|n=%d mean=%.5f,%.5f,%.5f std=%.5f,%.5f,%.5f",
                        nGyr, gx, gy, gz, sx, sy, sz));
            } else say("gyro|no samples");
        }

        say("--- 相机 ---");
        captureStills();
    }

    @Override
    public void onSensorChanged(SensorEvent ev) {
        synchronized (lock) {
            if (ev.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                for (int i = 0; i < 3; i++) { acc[i] += ev.values[i]; acc2[i] += ev.values[i] * ev.values[i]; }
                nAcc++;
            } else if (ev.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
                for (int i = 0; i < 3; i++) { gyr[i] += ev.values[i]; gyr2[i] += ev.values[i] * ev.values[i]; }
                nGyr++;
            }
        }
    }
    @Override public void onAccuracyChanged(Sensor s, int a) { }

    void captureStills() throws Exception {
        final CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        String id = cm.getCameraIdList()[0];
        final int W = 1280, H = 960;
        final ImageReader reader = ImageReader.newInstance(W, H, android.graphics.ImageFormat.JPEG, 2);
        final HandlerThread ht = new HandlerThread("calibcam");
        ht.start();
        final Handler h = new Handler(ht.getLooper());
        final CountDownLatch openLatch = new CountDownLatch(1);
        final CameraDevice[] devRef = new CameraDevice[1];
        final boolean[] opened = new boolean[1];
        final int[] saved = new int[1];
        final CountDownLatch got = new CountDownLatch(2);

        File fd = new File(DIR + "frames");
        fd.mkdirs();

        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            public void onImageAvailable(ImageReader r) {
                Image img = r.acquireLatestImage();
                if (img == null) return;
                try {
                    ByteBuffer bb = img.getPlanes()[0].getBuffer();
                    byte[] data = new byte[bb.remaining()];
                    bb.get(data);
                    saved[0]++;
                    File f = new File(DIR + "frames/cap" + saved[0] + ".jpg");
                    FileOutputStream os = new FileOutputStream(f);
                    os.write(data);
                    os.close();
                    say("saved " + f.getName() + " " + data.length + "B");
                    got.countDown();
                } catch (Throwable t) {
                    e("save: " + t);
                } finally {
                    img.close();
                }
            }
        }, h);

        cm.openCamera(id, new CameraDevice.StateCallback() {
            public void onOpened(CameraDevice d) { devRef[0] = d; opened[0] = true; openLatch.countDown(); }
            public void onDisconnected(CameraDevice d) { d.close(); }
            public void onError(CameraDevice d, int e2) { e("cam err " + e2); d.close(); openLatch.countDown(); }
        }, h);
        openLatch.await(5, TimeUnit.SECONDS);
        if (!opened[0]) { e("open failed"); ht.quitSafely(); return; }

        final CameraDevice dev = devRef[0];
        final CountDownLatch sess = new CountDownLatch(1);
        dev.createCaptureSession(Arrays.asList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
            public void onConfigured(CameraCaptureSession s) {
                try {
                    CaptureRequest.Builder br = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                    br.addTarget(reader.getSurface());
                    br.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF);
                    br.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                    br.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                    br.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                    br.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 8000000L);
                    br.set(CaptureRequest.SENSOR_SENSITIVITY, 400);
                    br.set(CaptureRequest.JPEG_ORIENTATION, 0);
                    s.capture(br.build(), null, h);
                    Thread.sleep(600);
                    s.capture(br.build(), null, h);
                } catch (Throwable t) {
                    e("capture: " + t);
                }
                sess.countDown();
            }
            public void onConfigureFailed(CameraCaptureSession s) { e("session failed"); sess.countDown(); }
        }, h);
        sess.await(5, TimeUnit.SECONDS);
        got.await(6, TimeUnit.SECONDS);
        Thread.sleep(300);
        try { dev.close(); } catch (Exception ignored) { }
        try { reader.close(); } catch (Exception ignored) { }
        ht.quitSafely();
        say("--- done, saved=" + saved[0] + " ---");
    }
}
