package com.zrd.radar;

import android.graphics.Bitmap;
import android.media.Image;

/**
 * YUV_420_888（相机横向原始帧）→ 旋正后的竖向 Bitmap。
 * 传感器朝向 270°，所以要转 90°CCW：dest(dx,dy) ← src(W-1-dy, dx)。
 */
public final class Yuv {

    /** @param outW 输出宽（=源高，竖向） @param outH 输出高（=源宽） */
    public static Bitmap toPortraitBitmap(Image img, int outW, int outH) {
        int W = img.getWidth(), H = img.getHeight();     // 源：横向 W×H
        Image.Plane[] p = img.getPlanes();
        java.nio.ByteBuffer yb = p[0].getBuffer();
        java.nio.ByteBuffer ub = p[1].getBuffer();
        java.nio.ByteBuffer vb = p[2].getBuffer();
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int uRow = p[1].getRowStride(), uPix = p[1].getPixelStride();
        int vRow = p[2].getRowStride(), vPix = p[2].getPixelStride();

        // 一次性把三个平面拷成数组（memcpy 很快），避免逐像素 ByteBuffer.get(index)
        byte[] Y = new byte[yb.remaining()];
        yb.get(Y); yb.rewind();
        byte[] U = new byte[ub.remaining()];
        ub.get(U); ub.rewind();
        byte[] V = new byte[vb.remaining()];
        vb.get(V); vb.rewind();

        int[] argb = new int[outW * outH];
        float sx = (float) H / outW;      // dest x → src y
        float sy = (float) W / outH;      // dest y → src x

        for (int dy = 0; dy < outH; dy++) {
            int srcX = W - 1 - (int) (dy * sy);
            if (srcX < 0) srcX = 0;
            if (srcX >= W) srcX = W - 1;
            int rowBase = dy * outW;
            for (int dx = 0; dx < outW; dx++) {
                int srcY = (int) (dx * sx);
                if (srcY >= H) srcY = H - 1;
                int yy = Y[srcY * yRow + srcX * yPix] & 0xFF;
                int uu = U[(srcY >> 1) * uRow + (srcX >> 1) * uPix] & 0xFF;
                int vv = V[(srcY >> 1) * vRow + (srcX >> 1) * vPix] & 0xFF;
                int r = clamp((298 * (yy - 16) + 409 * (vv - 128) + 128) >> 8);
                int g = clamp((298 * (yy - 16) - 100 * (uu - 128) - 208 * (vv - 128) + 128) >> 8);
                int b = clamp((298 * (yy - 16) + 516 * (uu - 128) + 128) >> 8);
                argb[rowBase + dx] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        return Bitmap.createBitmap(argb, outW, outH, Bitmap.Config.ARGB_8888);
    }

    private static int clamp(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
}
