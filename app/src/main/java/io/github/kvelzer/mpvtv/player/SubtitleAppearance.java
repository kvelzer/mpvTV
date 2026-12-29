// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.TextPaint;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Independent appearance settings for plain captions; authored ASS styles remain intact. */
public final class SubtitleAppearance {
  private SubtitleAppearance() {}

  /** Includes legacy integer/string settings without creating a preference during a read. */
  public static float textSizeSp(Context context, SharedPreferences preferences) {
    return textSizeSp(context, preferences.getAll());
  }

  private static float textSizeSp(Context context, Map<String, ?> all) {
    float chosen = number(all, "subtitle_font_size", 0);
    if (chosen <= 0) {
      DisplayMetrics metrics = context.getResources().getDisplayMetrics();
      int size = context.getResources().getConfiguration().screenLayout
          & Configuration.SCREENLAYOUT_SIZE_MASK;
      float divisor = size >= Configuration.SCREENLAYOUT_SIZE_XLARGE ? 19.2f : 18f;
      chosen = Math.min(metrics.widthPixels, metrics.heightPixels)
          / (Math.max(0.01f, metrics.scaledDensity) * divisor);
    }
    return clamp(chosen, 16, 60);
  }

  /** Does not change subtitle selection, delay, alternate-renderer scale or vertical placement. */
  public static void apply(Context context, SharedPreferences preferences, TextView caption,
      MediaEngine engine, int viewportHeight) {
    apply(context, preferences, caption, engine, viewportHeight, "no");
  }

  /**
   * Applies caption and native plain-subtitle appearance. Pass {@code null} for
   * {@code assStyleOverride} when the caller applies a single final override policy separately,
   * avoiding redundant {@code UPDATE_SUB_HARD} libass reinitializations.
   */
  public static void apply(Context context, SharedPreferences preferences, TextView caption,
      MediaEngine engine, int viewportHeight, String assStyleOverride) {
    Map<String, ?> all = preferences.getAll();
    float sizeSp = textSizeSp(context, all);
    String family = string(all, "subtitle_typeface_name", "sans-serif");
    if (!family.equals("serif") && !family.equals("monospace"))
      family = "sans-serif";
    int style = integer(all, "subtitle_typeface_style", Typeface.BOLD)
        & (Typeface.BOLD | Typeface.ITALIC);
    int color = integer(all, "subtitle_text_color", Color.WHITE);
    int alignment = integer(all, "subtitle_alignment", Gravity.CENTER_HORIZONTAL);
    if (alignment != Gravity.LEFT && alignment != Gravity.RIGHT)
      alignment = Gravity.CENTER_HORIZONTAL;
    boolean shadow = bool(all, "subtitle_shadow_enabled", true);
    boolean background = bool(all, "subtitle_text_background_color_enabled", false);
    int backgroundColor = integer(all, "subtitle_text_background_color", Color.BLACK);
    boolean border = bool(all, "subtitle_border_enabled", false);
    int borderColor = integer(all, "subtitle_border_color", Color.BLACK);
    float thickness = clamp(number(all, "subtitle_border_thickness", 0.08f), 0.05f, 0.30f);
    float pixels = sizeSp * context.getResources().getDisplayMetrics().scaledDensity;
    if (caption != null) {
      caption.setTextSize(sizeSp);
      // Let Android shape mixed RTL/CJK/combining text from its content rather
      // than the UI locale; Unicode bidi controls in cues remain effective.
      caption.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
      caption.setTypeface(Typeface.create(family, style));
      caption.setTextColor(color);
      caption.setGravity(alignment | Gravity.BOTTOM);
      caption.setBackgroundColor(Color.TRANSPARENT);
      caption.setShadowLayer(shadow ? 2 : 0, shadow ? 1 : 0, shadow ? 1 : 0, Color.BLACK);
      if (caption instanceof CaptionTextView) {
        ((CaptionTextView) caption).setTextBackground(background, backgroundColor);
        ((CaptionTextView) caption).setOutline(border ? pixels * thickness : 0, borderColor);
      }
    }
    if (!(engine instanceof MpvEngine))
      return;
    MpvEngine mpv = (MpvEngine) engine;
    if (assStyleOverride != null) {
      // mpv's secondary default strips ASS. Both slots must explicitly share the chosen policy.
      mpv.setSubtitleOption("sub-ass-override", assStyleOverride);
      mpv.setSubtitleOption("secondary-sub-ass-override", assStyleOverride);
    }
    File bundledFonts = bundledFonts(context);
    if (bundledFonts != null) mpv.setSubtitleOption("sub-fonts-dir", bundledFonts.getAbsolutePath());
    mpv.setSubtitleOption("sub-font", family.equals("serif") ? "Noto Serif"
        : family.equals("monospace")                ? "Droid Sans Mono"
                                                     : "Roboto");
    float scaledPixels = pixels * 720f / Math.max(1, viewportHeight);
    if (viewportHeight > 0)
      mpv.setSubtitleOption("sub-font-size", Float.toString(scaledPixels));
    mpv.setSubtitleOption("sub-bold", (style & Typeface.BOLD) != 0 ? "yes" : "no");
    mpv.setSubtitleOption("sub-italic", (style & Typeface.ITALIC) != 0 ? "yes" : "no");
    mpv.setSubtitleOption("sub-color", colorString(color));
    mpv.setSubtitleOption("sub-align-x", alignment == Gravity.LEFT ? "left"
        : alignment == Gravity.RIGHT                              ? "right"
                                                                   : "center");
    mpv.setSubtitleOption("sub-border-style", background ? "background-box" : "outline-and-shadow");
    mpv.setSubtitleOption("sub-back-color", colorString(background ? backgroundColor : Color.BLACK));
    mpv.setSubtitleOption("sub-border-color", colorString(borderColor));
    mpv.setSubtitleOption("sub-border-size", Float.toString(border ? scaledPixels * thickness : 0));
    // For a background box mpv uses this offset as box padding, not as a separate shadow.
    mpv.setSubtitleOption("sub-shadow-offset", background ? "2" : shadow ? "1" : "0");
  }

  private static final Pattern SYSTEM_FONT = Pattern.compile("[A-Za-z0-9._-]+\\.(?:ttf|otf|ttc)");
  private static File preparedFonts;

  /** Clear flat entries only. System fonts in this directory are symbolic links. */
  public static synchronized boolean clearBundledFonts(Context context) {
    preparedFonts = null;
    File directory = new File(context.getFilesDir(), "subtitle-fonts-v2");
    File[] entries = directory.listFiles();
    if (entries == null) return !directory.exists();
    for (File entry : entries) entry.delete();
    return directory.delete();
  }

  /** Layout and control changes reapply style, but the font inventory is process-stable. */
  static synchronized File bundledFonts(Context context) {
    File directory = new File(context.getFilesDir(), "subtitle-fonts-v2");
    try {
      if (directory.equals(preparedFonts) && directory.isDirectory()) return directory;
      if (!directory.isDirectory() && !directory.mkdirs()) return null;
      File systemFonts = new File("/system/fonts");
      File[] sysFiles = systemFonts.listFiles();
      if (sysFiles != null) {
        for (File font : sysFiles) {
          String name = font.getName();
          if (!SYSTEM_FONT.matcher(name).matches() || !font.isFile()) continue;
          File link = new File(directory, name);
          if (link.exists()) continue;
          try { android.system.Os.symlink(font.getAbsolutePath(), link.getAbsolutePath()); }
          catch (android.system.ErrnoException ignored) { }
        }
      }
      String[] names = context.getAssets().list("fonts");
      if (names != null) {
        for (String name : names) {
          if (!name.matches("[A-Za-z0-9._-]+\\.(?:ttf|otf)")) continue;
          File output = new File(directory, name), temporary = new File(directory, name + ".tmp");
          if (output.isFile() && output.length() > 0) continue;
          try (InputStream input = context.getAssets().open("fonts/" + name);
               FileOutputStream stream = new FileOutputStream(temporary)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) >= 0) if (count > 0) stream.write(buffer, 0, count);
            stream.getFD().sync();
          }
          if (output.isFile() && !output.delete()) { temporary.delete(); continue; }
          if (!temporary.renameTo(output)) { temporary.delete(); return null; }
        }
      }
      preparedFonts = directory;
      return directory;
    } catch (IOException | RuntimeException unavailable) {
      return null;
    }
  }

  public static String colorString(int color) {
    return String.format(Locale.US, "#%08X", color);
  }

  private static float clamp(float value, float minimum, float maximum) {
    return Math.max(minimum, Math.min(maximum, value));
  }
  private static float number(Map<String, ?> all, String key, float fallback) {
    Object value = all.get(key);
    try {
      float parsed = value instanceof Number ? ((Number) value).floatValue()
          : value instanceof String         ? Float.parseFloat((String) value)
                                            : fallback;
      return Float.isNaN(parsed) || Float.isInfinite(parsed) ? fallback : parsed;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }
  private static int integer(Map<String, ?> all, String key, int fallback) {
    Object value = all.get(key);
    return value instanceof Number ? ((Number) value).intValue() : fallback;
  }
  private static String string(Map<String, ?> all, String key, String fallback) {
    Object value = all.get(key);
    return value instanceof String ? (String) value : fallback;
  }
  private static boolean bool(Map<String, ?> all, String key, boolean fallback) {
    Object value = all.get(key);
    return value instanceof Boolean ? (Boolean) value : fallback;
  }

  /** Plain-caption outline pass; ordinary TextView callers retain the other appearance controls. */
  public static final class CaptionTextView extends TextView {
    private float outlineWidth;
    private int outlineColor;
    private boolean textBackground;
    private final Paint backgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    public CaptionTextView(Context context) {
      super(context);
    }
    public void setOutline(float width, int color) {
      float clamped = Math.max(0, width);
      if (outlineWidth == clamped && outlineColor == color) return;
      outlineWidth = clamped;
      outlineColor = color;
      invalidate();
    }
    public void setTextBackground(boolean enabled, int color) {
      if (textBackground == enabled && backgroundPaint.getColor() == color) return;
      textBackground = enabled;
      backgroundPaint.setColor(color);
      invalidate();
    }
    @Override
    protected void onDraw(Canvas canvas) {
      Layout layout = getLayout();
      if ((outlineWidth > 0 || textBackground) && layout != null && length() > 0) {
        TextPaint paint = getPaint();
        TextPaint original = new TextPaint(paint);
        int available = getHeight() - getExtendedPaddingTop() - getExtendedPaddingBottom();
        int extra = Math.max(0, available - layout.getHeight());
        int vertical = getGravity() & Gravity.VERTICAL_GRAVITY_MASK;
        int offset = vertical == Gravity.BOTTOM ? extra
            : vertical == Gravity.CENTER_VERTICAL ? extra / 2 : 0;
        int saved = canvas.save();
        try {
          canvas.translate(getCompoundPaddingLeft() - getScrollX(),
              getExtendedPaddingTop() + offset - getScrollY());
          if (textBackground) {
            float padding = 2 * getResources().getDisplayMetrics().density;
            for (int line = 0; line < layout.getLineCount(); line++) {
              float left = layout.getLineLeft(line), right = layout.getLineRight(line);
              if (right > left)
                canvas.drawRect(left - padding, layout.getLineTop(line), right + padding,
                    layout.getLineBottom(line), backgroundPaint);
            }
          }
          if (outlineWidth > 0) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(outlineWidth);
            paint.setColor(outlineColor);
            paint.clearShadowLayer();
            layout.draw(canvas);
          }
        } finally {
          paint.set(original);
          canvas.restoreToCount(saved);
        }
      }
      super.onDraw(canvas);
    }
  }
}
