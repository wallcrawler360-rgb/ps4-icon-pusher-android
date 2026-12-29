package com.ps4.iconpusher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class Pic1Processor {
    public static final int TARGET_WIDTH = 1920;
    public static final int TARGET_HEIGHT = 1080;

    public static final class Pic1Files {
        public final File pngFile;
        public final File ddsFile;

        public Pic1Files(File pngFile, File ddsFile) {
            this.pngFile = pngFile;
            this.ddsFile = ddsFile;
        }
    }

    private Pic1Processor() {}

    public static Pic1Files preparePic1(Context context, Uri sourceUri) throws IOException {
        Bitmap decoded;
        try (InputStream in = context.getContentResolver().openInputStream(sourceUri)) {
            if (in == null) throw new IOException("Unable to open selected image");
            decoded = BitmapFactory.decodeStream(in);
        }
        if (decoded == null) throw new IOException("Failed to decode image");

        Bitmap fitted = centerCropScale(decoded, TARGET_WIDTH, TARGET_HEIGHT);
        if (fitted != decoded) decoded.recycle();

        File outDir = new File(context.getCacheDir(), "pic1_out");
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new IOException("Failed to create output directory");
        }

        File pngFile = new File(outDir, "pic1.png");
        try (FileOutputStream fos = new FileOutputStream(pngFile)) {
            fitted.compress(Bitmap.CompressFormat.PNG, 100, fos);
        }

        byte[] ddsBytes = encodeDxt1Dds(fitted);
        fitted.recycle();

        File ddsFile = new File(outDir, "pic1.dds");
        try (FileOutputStream fos = new FileOutputStream(ddsFile)) {
            fos.write(ddsBytes);
        }

        return new Pic1Files(pngFile, ddsFile);
    }

    private static Bitmap centerCropScale(Bitmap src, int dstW, int dstH) {
        int srcW = src.getWidth();
        int srcH = src.getHeight();
        float scale = Math.max((float) dstW / srcW, (float) dstH / srcH);
        int scaledW = Math.round(srcW * scale);
        int scaledH = Math.round(srcH * scale);

        Bitmap scaled = Bitmap.createScaledBitmap(src, scaledW, scaledH, true);
        int x = Math.max(0, (scaledW - dstW) / 2);
        int y = Math.max(0, (scaledH - dstH) / 2);
        Bitmap cropped = Bitmap.createBitmap(scaled, x, y, dstW, dstH);
        if (cropped != scaled) scaled.recycle();
        return cropped;
    }

    private static byte[] encodeDxt1Dds(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);

        int blocksX = (w + 3) / 4;
        int blocksY = (h + 3) / 4;
        int dataSize = blocksX * blocksY * 8;

        ByteBuffer buf = ByteBuffer.allocate(128 + dataSize).order(ByteOrder.LITTLE_ENDIAN);

        buf.putInt(0x20534444); // "DDS "
        buf.putInt(124);
        buf.putInt(0x00081007);
        buf.putInt(h);
        buf.putInt(w);
        buf.putInt(dataSize);
        buf.putInt(0);
        buf.putInt(0);
        for (int i = 0; i < 11; i++) buf.putInt(0);

        buf.putInt(32);
        buf.putInt(0x4);
        buf.putInt(0x31545844); // "DXT1"
        for (int i = 0; i < 5; i++) buf.putInt(0);

        buf.putInt(0x1000);
        for (int i = 0; i < 4; i++) buf.putInt(0);

        int[] block = new int[16];
        for (int by = 0; by < blocksY; by++) {
            for (int bx = 0; bx < blocksX; bx++) {
                for (int py = 0; py < 4; py++) {
                    int yy = Math.min(by * 4 + py, h - 1);
                    for (int px = 0; px < 4; px++) {
                        int xx = Math.min(bx * 4 + px, w - 1);
                        block[py * 4 + px] = pixels[yy * w + xx];
                    }
                }
                writeDxt1Block(buf, block);
            }
        }
        return buf.array();
    }

    private static void writeDxt1Block(ByteBuffer out, int[] rgba) {
        int minR = 255, minG = 255, minB = 255;
        int maxR = 0, maxG = 0, maxB = 0;

        for (int c : rgba) {
            int r = (c >>> 16) & 0xFF;
            int g = (c >>> 8) & 0xFF;
            int b = c & 0xFF;
            if (r < minR) minR = r;
            if (g < minG) minG = g;
            if (b < minB) minB = b;
            if (r > maxR) maxR = r;
            if (g > maxG) maxG = g;
            if (b > maxB) maxB = b;
        }

        int c0 = toRgb565(maxR, maxG, maxB);
        int c1 = toRgb565(minR, minG, minB);
        if (c0 < c1) {
            int tmp = c0;
            c0 = c1;
            c1 = tmp;
        }
        if (c0 == c1) {
            c1 = (c0 > 0) ? c0 - 1 : c0 + 1;
        }

        int[] p0 = fromRgb565(c0);
        int[] p1 = fromRgb565(c1);
        int[][] palette = new int[4][3];
        palette[0] = p0;
        palette[1] = p1;
        palette[2] = new int[] {
            (2 * p0[0] + p1[0]) / 3,
            (2 * p0[1] + p1[1]) / 3,
            (2 * p0[2] + p1[2]) / 3
        };
        palette[3] = new int[] {
            (p0[0] + 2 * p1[0]) / 3,
            (p0[1] + 2 * p1[1]) / 3,
            (p0[2] + 2 * p1[2]) / 3
        };

        int indices = 0;
        for (int i = 0; i < 16; i++) {
            int c = rgba[i];
            int r = (c >>> 16) & 0xFF;
            int g = (c >>> 8) & 0xFF;
            int b = c & 0xFF;

            int bestIdx = 0;
            int bestDist = Integer.MAX_VALUE;
            for (int k = 0; k < 4; k++) {
                int dr = r - palette[k][0];
                int dg = g - palette[k][1];
                int db = b - palette[k][2];
                int dist = dr * dr + dg * dg + db * db;
                if (dist < bestDist) {
                    bestDist = dist;
                    bestIdx = k;
                }
            }
            indices |= (bestIdx << (2 * i));
        }

        out.putShort((short) c0);
        out.putShort((short) c1);
        out.putInt(indices);
    }

    private static int toRgb565(int r, int g, int b) {
        return ((r >>> 3) << 11) | ((g >>> 2) << 5) | (b >>> 3);
    }

    private static int[] fromRgb565(int v) {
        int r = (v >>> 11) & 0x1F;
        int g = (v >>> 5) & 0x3F;
        int b = v & 0x1F;
        return new int[] {
            (r << 3) | (r >>> 2),
            (g << 2) | (g >>> 4),
            (b << 3) | (b >>> 2)
        };
    }
}
