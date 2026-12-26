package com.zrd.radar;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.util.Log;

/**
 * 俯仰角（IMU）。静止时加速度计测得重力方向，低通后算"相机相对水平面的仰角"。
 * 约定：+ 抬头，- 低头。
 * 佩戴姿势未知，所以启动后 2 秒内用"假设用户大致平视"自动判定正负号。
 */
public class Imu implements SensorEventListener {

    public volatile float pitchDeg = 0f;     // + 抬头
    public volatile boolean ok = false;

    SensorManager sm;
    float gy = 0, gz = 9.8f;
    int sign = -1;        // 实测：低头读数变大，故取反；+ = 抬头
    boolean locked = false;
    long t0;
    double sumPlus = 0, sumMinus = 0;
    int nCal = 0;

    public boolean start(Context ctx) {
        try {
            sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
            Sensor a = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (a == null) return false;
            sm.registerListener(this, a, SensorManager.SENSOR_DELAY_GAME);
            t0 = System.currentTimeMillis();
            ok = true;
            return true;
        } catch (Throwable t) {
            Log.i("RADARKEY", "imu ERR " + t);
            return false;
        }
    }

    public void stop() {
        try { if (sm != null) sm.unregisterListener(this); } catch (Throwable ignored) { }
        ok = false;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float y = e.values[1], z = e.values[2];
        // 低通：约 200ms 时间常数
        gy = gy * 0.92f + y * 0.08f;
        gz = gz * 0.92f + z * 0.08f;

        if (!locked) {
            if (System.currentTimeMillis() - t0 < 2000) {
                double p = Math.toDegrees(Math.atan2(gz, gy));
                sumPlus += Math.abs(p);
                sumMinus += Math.abs(-p);
                nCal++;
                return;
            }
            locked = true;
            Log.i("RADARKEY", "imu locked sign=" + sign + " (avg |p| plus=" +
                    (nCal > 0 ? sumPlus / nCal : 0) + " minus=" + (nCal > 0 ? sumMinus / nCal : 0) + ")");
        }

        double p = Math.toDegrees(Math.atan2(gz, gy)) * sign;
        // 限幅，避免异常值
        if (p > 45) p = 45;
        if (p < -45) p = -45;
        pitchDeg = (float) (pitchDeg * 0.8 + p * 0.2);
    }

    @Override
    public void onAccuracyChanged(Sensor s, int a) { }
}
