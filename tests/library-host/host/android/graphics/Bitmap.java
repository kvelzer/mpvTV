// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package android.graphics;

public final class Bitmap {
    public enum Config { ARGB_8888, RGB_565 }
    private final int width, height;
    private volatile boolean recycled;

    private Bitmap(int width, int height) {
        this.width = width;
        this.height = height;
    }
    public static Bitmap createBitmap(int width, int height, Config config) {
        return new Bitmap(width, height);
    }
    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public int getByteCount() { return width * height * 4; }
    public boolean isRecycled() { return recycled; }
    public void recycle() { recycled = true; }
    public static Bitmap createScaledBitmap(Bitmap src, int dstWidth, int dstHeight, boolean filter) {
        return new Bitmap(dstWidth, dstHeight);
    }
}
