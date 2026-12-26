package com.zrd.radarbench;

import android.media.Image;

/**
 * YUV_420_888 -> 缩放后的 RGB 字节缓冲（最近邻采样）。
 * 直接用 Plane 的 ByteBuffer 绝对读，不拷贝整帧（拷贝 1.2MB 会吃掉十几毫秒）。
 */
public final class Yuv {

    public final int outW, outH;
    public final byte[] rgb;
    /** 每一行输出对应的源行号（预计算） */
    private int[] mapY;
    /** 每一列输出对应的源列号（预计算） */
    private int[] mapX;
    private int mapW = -1, mapH = -1;

    public Yuv(int outW, int outH) {
        this.outW = outW;
        this.outH = outH;
        this.rgb = new byte[outW * outH * 3];
    }

    public long convert(Image img) {
        long t0 = System.nanoTime();
        int w = img.getWidth(), h = img.getHeight();
        Image.Plane[] p = img.getPlanes();
        java.nio.ByteBuffer yb = p[0].getBuffer();
        java.nio.ByteBuffer ub = p[1].getBuffer();
        java.nio.ByteBuffer vb = p[2].getBuffer();
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int uRow = p[1].getRowStride(), uPix = p[1].getPixelStride();
        int vRow = p[2].getRowStride(), vPix = p[2].getPixelStride();

        float sx = (float) outW / w, sy = (float) outH / h;
        float s = Math.min(sx, sy);
        int contentW = Math.max(1, Math.round(w * s));
        int contentH = Math.max(1, Math.round(h * s));
        int padLeft = (outW - contentW) / 2;
        int padTop = (outH - contentH) / 2;

        if (mapW != contentW || mapH != contentH) {
            mapX = new int[contentW];
            mapY = new int[contentH];
            for (int i = 0; i < contentW; i++) {
                int v = (int) ((i + 0.5f) / s);
                mapX[i] = Math.min(v, w - 1);
            }
            for (int i = 0; i < contentH; i++) {
                int v = (int) ((i + 0.5f) / s);
                mapY[i] = Math.min(v, h - 1);
            }
            mapW = contentW;
            mapH = contentH;
        }

        java.util.Arrays.fill(rgb, (byte) 128);

        for (int ty = 0; ty < contentH; ty++) {
            int srcY = mapY[ty];
            int yBase = srcY * yRow;
            int uRowBase = (srcY >> 1) * uRow;
            int vRowBase = (srcY >> 1) * vRow;
            int o = ((ty + padTop) * outW + padLeft) * 3;
            for (int tx = 0; tx < contentW; tx++) {
                int srcX = mapX[tx];
                int Y = yb.get(yBase + srcX * yPix) & 0xFF;
                int uvX = srcX >> 1;
                int U = ub.get(uRowBase + uvX * uPix) & 0xFF;
                int V = vb.get(vRowBase + uvX * vPix) & 0xFF;
                int r = clamp((298 * (Y - 16) + 409 * (V - 128) + 128) >> 8);
                int g = clamp((298 * (Y - 16) - 100 * (U - 128) - 208 * (V - 128) + 128) >> 8);
                int b = clamp((298 * (Y - 16) + 516 * (U - 128) + 128) >> 8);
                rgb[o] = (byte) r;
                rgb[o + 1] = (byte) g;
                rgb[o + 2] = (byte) b;
                o += 3;
            }
        }
        return System.nanoTime() - t0;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
