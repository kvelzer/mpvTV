// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.view.View;

/** Original geometric UI artwork drawn from app-owned vector instructions. */
public final class IconView extends View {
  public String kind;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final int color;
  public IconView(Context context, String kind, int color) {
    super(context);
    this.kind = kind;
    this.color = color;
    setContentDescription(kind);
    setFocusable(true);
  }
  public void setKind(String kind) {
    if (kind != null && kind.equals(this.kind)) return;
    this.kind = kind;
    setContentDescription(kind);
    invalidate();
  }
  @Override
  protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
    super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
    invalidate();
  }
  @Override
  protected void onDraw(Canvas c) {
    super.onDraw(c);
    if (isFocused()) {
      float pad = Ui.dp(getContext(), 2);
      float r = Ui.dp(getContext(), 8);
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(Ui.focusFillColor());
      c.drawRoundRect(pad, pad, getWidth() - pad, getHeight() - pad, r, r, paint);
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(Ui.dp(getContext(), 2.5f));
      paint.setColor(Ui.focusStrokeColor());
      c.drawRoundRect(pad, pad, getWidth() - pad, getHeight() - pad, r, r, paint);
    }
    c.save();
    float scale = Math.min(getWidth(), getHeight()) / 48f;
    c.translate(getWidth() / 2f, getHeight() / 2f);
    c.scale(scale, scale);
    paint.setColor(color);
    paint.setStrokeWidth(2.5f);
    paint.setStyle(Paint.Style.STROKE);
    if ("Search".equals(kind)) {
      c.drawCircle(-2, -2, 7, paint);
      c.drawLine(3, 3, 10, 10, paint);
    } else if ("Close".equals(kind)) {
      c.drawLine(-7, -7, 7, 7, paint);
      c.drawLine(-7, 7, 7, -7, paint);
    } else if ("More".equals(kind)) {
      paint.setStyle(Paint.Style.FILL);
      for (int i = -1; i <= 1; i++) c.drawCircle(0, i * 7, 1.8f, paint);
    } else if ("Grid".equals(kind)) {
      for (int x = -1; x <= 0; x++)
        for (int y = -1; y <= 0; y++)
          c.drawRect(x * 11 + 1, y * 11 + 1, x * 11 + 10, y * 11 + 10, paint);
    } else if ("Pause".equals(kind)) {
      paint.setStyle(Paint.Style.FILL);
      c.drawRect(-7, -9, -2, 9, paint);
      c.drawRect(2, -9, 7, 9, paint);
    } else if ("Folder".equals(kind)) {
      paint.setStyle(Paint.Style.FILL);
      Path p = new Path();
      p.moveTo(-14, -8);
      p.lineTo(-3, -8);
      p.lineTo(0, -4);
      p.lineTo(14, -4);
      p.lineTo(14, 10);
      p.lineTo(-14, 10);
      p.close();
      c.drawPath(p, paint);
    } else if ("Refine".equals(kind)) {
      c.drawLine(-10, 10, 10, -10, paint);
      c.drawLine(10, -10, 1, -10, paint);
      c.drawLine(10, -10, 10, 1, paint);
    } else if ("Back".equals(kind)) {
      c.drawLine(10, 0, -10, 0, paint);
      c.drawLine(-10, 0, -2, -8, paint);
      c.drawLine(-10, 0, -2, 8, paint);
    } else if ("Next".equals(kind) || "Previous".equals(kind)) {
      paint.setStyle(Paint.Style.FILL);
      int d = "Next".equals(kind) ? 1 : -1;
      Path p = new Path();
      p.moveTo(-8 * d, -9);
      p.lineTo(7 * d, 0);
      p.lineTo(-8 * d, 9);
      p.close();
      c.drawPath(p, paint);
      c.drawRect(d == 1 ? 8 : -11, -9, d == 1 ? 11 : -8, 9, paint);
    } else if ("Subtitles".equals(kind)) {
      c.drawRoundRect(-13, -9, 13, 9, 2, 2, paint);
      c.drawLine(-8, 2, -1, 2, paint);
      c.drawLine(3, 2, 8, 2, paint);
      c.drawLine(-8, 5, 8, 5, paint);
    } else if ("Audio".equals(kind)) {
      paint.setStyle(Paint.Style.FILL);
      c.drawCircle(-6, 7, 3.8f, paint);
      c.drawCircle(6, 5, 3.8f, paint);
      paint.setStyle(Paint.Style.STROKE);
      c.drawLine(-2.5f, 7, -2.5f, -8, paint);
      c.drawLine(9.5f, 5, 9.5f, -10, paint);
      c.drawLine(-2.5f, -8, 9.5f, -10, paint);
    } else if ("Lock".equals(kind)) {
      c.drawRoundRect(-9, -2, 9, 10, 2.5f, 2.5f, paint);
      c.drawArc(-5.5f, -11, 5.5f, 1, 180, 180, false, paint);
      paint.setStyle(Paint.Style.FILL);
      c.drawCircle(0, 4, 2f, paint);
    } else if ("Aspect".equals(kind)) {
      c.drawRoundRect(-12, -8, 12, 8, 2, 2, paint);
      c.drawLine(-7, -4, -3, -4, paint);
      c.drawLine(-7, -4, -7, 0, paint);
      c.drawLine(7, 4, 3, 4, paint);
      c.drawLine(7, 4, 7, 0, paint);
    } else if ("Volume".equals(kind) || "VolumeMute".equals(kind)) {
      paint.setStyle(Paint.Style.FILL);
      Path p = new Path();
      p.moveTo(-12, -4);
      p.lineTo(-6, -4);
      p.lineTo(1, -10);
      p.lineTo(1, 10);
      p.lineTo(-6, 4);
      p.lineTo(-12, 4);
      p.close();
      c.drawPath(p, paint);
      paint.setStyle(Paint.Style.STROKE);
      if ("VolumeMute".equals(kind)) {
        c.drawLine(5, -4, 12, 4, paint);
        c.drawLine(12, -4, 5, 4, paint);
      } else {
        c.drawArc(0, -6, 8, 6, -50, 100, false, paint);
        c.drawArc(2, -10, 13, 10, -50, 100, false, paint);
      }
    } else {
      paint.setStyle(Paint.Style.FILL);
      Path p = new Path();
      p.moveTo(-6, -10);
      p.lineTo(11, 0);
      p.lineTo(-6, 10);
      p.close();
      c.drawPath(p, paint);
    }
    c.restore();
  }
}
