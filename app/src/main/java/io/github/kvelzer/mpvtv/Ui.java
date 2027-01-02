// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;
import android.app.AlertDialog;
import android.app.UiModeManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
public final class Ui {
  private static final Map<View, int[]> SYSTEM_BAR_PADDING =
      Collections.synchronizedMap(new WeakHashMap<View, int[]>());
  private static volatile Boolean cachedHardwareTv;
  private Ui() {}
  public interface Input {
    void accept(String value);
  }
  public static boolean isTelevision(Context c) {
    if (c.getSharedPreferences("player-preferences", Context.MODE_PRIVATE).getBoolean("tv_mode", false))
      return true;
    UiModeManager um = (UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
    if (um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION)
      return true;
    Boolean hw = cachedHardwareTv;
    if (hw != null) return hw;
    PackageManager pm = c.getPackageManager();
    boolean detected = pm != null && (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        || pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        || pm.hasSystemFeature("android.software.leanback_only"));
    cachedHardwareTv = detected;
    return detected;
  }
  public static int tvOverscanH(Context c) { return 0; }
  public static int tvOverscanV(Context c) { return 0; }
  public static int dialogTextColor(Context c) {
    if (c instanceof PlayerActivity) return 0xfff2f2f2;
    return textPrimary(c);
  }
  public static String themeMode(Context c) {
    String mode = c.getSharedPreferences("player-preferences", Context.MODE_PRIVATE)
        .getString("ui_theme", "system");
    if ("dark".equals(mode) || "light".equals(mode) || "system".equals(mode)) return mode;
    return "system";
  }
  public static boolean isDarkTheme(Context c) {
    String mode = themeMode(c);
    if ("dark".equals(mode)) return true;
    if ("light".equals(mode)) return false;
    if (isTelevision(c)) return true;
    int night = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
    return night == Configuration.UI_MODE_NIGHT_YES;
  }
  public static boolean applyAppTheme(android.app.Activity activity) {
    boolean dark = isDarkTheme(activity);
    activity.setTheme(dark ? R.style.AppTheme_Dark : R.style.AppTheme);
    return dark;
  }
  public static int bgColor(Context c) { return isDarkTheme(c) ? 0xff0b0a10 : 0xffffffff; }
  public static int barColor(Context c) { return isDarkTheme(c) ? 0xff161322 : 0xffede9fe; }
  public static int textPrimary(Context c) { return isDarkTheme(c) ? 0xfff5f3ff : 0xff1c1926; }
  public static int textSecondary(Context c) { return isDarkTheme(c) ? 0xffa7a1be : 0xff5f5872; }
  public static int textBody(Context c) { return isDarkTheme(c) ? 0xffe4e0f2 : 0xff2d283d; }
  public static int iconColor(Context c) { return isDarkTheme(c) ? 0xfff5f3ff : 0xff211c30; }
  public static int rowIconColor(Context c) { return isDarkTheme(c) ? 0xffbcb5d6 : 0xff4f4668; }
  public static int selectedRowColor(Context c) { return isDarkTheme(c) ? 0xff271b42 : 0xffede9fe; }
  public static int thumbBgColor(Context c) { return isDarkTheme(c) ? 0xff1d192b : 0xfff3f0ff; }
  public static int folderColor(Context c) { return isDarkTheme(c) ? 0xff9f7aea : 0xff6d28d9; }
  public static int accentTextColor(Context c) { return isDarkTheme(c) ? 0xffa78bfa : 0xff5b21b6; }
  public static int focusFillColor() { return 0x387c3aed; }
  public static int focusStrokeColor() { return 0xffa78bfa; }
  public static StateListDrawable focusDrawable(Context c, int cornerDp, int normalColor) {
    float radius = dp(c, cornerDp);
    GradientDrawable focused = new GradientDrawable();
    focused.setCornerRadius(radius);
    focused.setColor(0x387c3aed);
    focused.setStroke(dp(c, 2.5f), 0xffa78bfa);
    GradientDrawable normal = new GradientDrawable();
    normal.setCornerRadius(radius);
    normal.setColor(normalColor);
    StateListDrawable states = new StateListDrawable();
    states.addState(new int[] {android.R.attr.state_focused}, focused);
    states.addState(new int[] {android.R.attr.state_selected}, focused);
    states.addState(new int[] {}, normal);
    return states;
  }
  public static StateListDrawable rowFocusDrawable(
      Context c, int cornerDp, int normalColor, int selectedColor) {
    float radius = dp(c, cornerDp);
    GradientDrawable focusedSelected = new GradientDrawable();
    focusedSelected.setCornerRadius(radius);
    focusedSelected.setColor(selectedColor);
    focusedSelected.setStroke(dp(c, 2.5f), 0xffa78bfa);
    GradientDrawable focused = new GradientDrawable();
    focused.setCornerRadius(radius);
    focused.setColor(0x387c3aed);
    focused.setStroke(dp(c, 2.5f), 0xffa78bfa);
    GradientDrawable selected = new GradientDrawable();
    selected.setCornerRadius(radius);
    selected.setColor(selectedColor);
    GradientDrawable normal = new GradientDrawable();
    normal.setCornerRadius(radius);
    normal.setColor(normalColor);
    StateListDrawable states = new StateListDrawable();
    states.addState(
        new int[] {android.R.attr.state_focused, android.R.attr.state_selected}, focusedSelected);
    states.addState(new int[] {android.R.attr.state_focused}, focused);
    states.addState(new int[] {android.R.attr.state_selected}, selected);
    states.addState(new int[] {}, normal);
    return states;
  }
  public static void makeFocusable(View view, int cornerDp, int normalColor) {
    view.setFocusable(true);
    view.setBackground(focusDrawable(view.getContext(), cornerDp, normalColor));
  }
  /**
   * Allow TV remote Left/Right arrows while focus is inside an AlertDialog's ListView to jump
   * directly to the leftmost or rightmost visible bottom action button, without scrolling through
   * every row or replacing any OnShowListener.
   */
  public static AlertDialog enableDialogButtonShortcut(AlertDialog dialog) {
    if (dialog == null) return null;
    final int[] redirectedKey = {0};
    dialog.setOnKeyListener((d, keyCode, event) -> {
      if (event == null) return false;
      if (keyCode != android.view.KeyEvent.KEYCODE_DPAD_LEFT
          && keyCode != android.view.KeyEvent.KEYCODE_DPAD_RIGHT) {
        if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) redirectedKey[0] = 0;
        return false;
      }
      int action = event.getAction();
      if (action == android.view.KeyEvent.ACTION_UP) {
        if (redirectedKey[0] == keyCode) {
          redirectedKey[0] = 0;
          return true;
        }
        return false;
      }
      if (action != android.view.KeyEvent.ACTION_DOWN) return false;
      if (event.getRepeatCount() > 0) {
        return redirectedKey[0] == keyCode;
      }
      if (!event.hasNoModifiers()) return false;
      android.widget.ListView list = dialog.getListView();
      View focused = dialog.getCurrentFocus();
      if (list == null || focused == null) return false;
      if (focused instanceof EditText || focused instanceof android.widget.AbsSeekBar) return false;
      boolean inList = false;
      for (View v = focused; v != null; ) {
        if (v == list) { inList = true; break; }
        android.view.ViewParent parent = v.getParent();
        v = parent instanceof View ? (View) parent : null;
      }
      if (!inList) return false;
      int[] ids = {AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE};
      android.widget.Button leftmost = null, rightmost = null;
      int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
      int[] loc = new int[2];
      for (int id : ids) {
        android.widget.Button btn = dialog.getButton(id);
        if (btn == null || btn.getVisibility() != View.VISIBLE || !btn.isEnabled() || !btn.isFocusable())
          continue;
        btn.getLocationInWindow(loc);
        int x = loc[0];
        if (leftmost == null || x < minX) {
          minX = x;
          leftmost = btn;
        }
        if (rightmost == null || x >= maxX) {
          maxX = x;
          rightmost = btn;
        }
      }
      android.widget.Button target = keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
          ? leftmost : rightmost;
      if (target == null) return false;
      boolean moved = target.requestFocus();
      if (moved) redirectedKey[0] = keyCode;
      return moved;
    });
    return dialog;
  }
  public static AlertDialog showListDialog(AlertDialog.Builder builder) {
    AlertDialog dialog = builder.create();
    enableDialogButtonShortcut(dialog);
    dialog.show();
    return dialog;
  }
  public static StateListDrawable pillFocusDrawable(
      Context c, int cornerDp, int normalFill, int normalStroke) {
    float radius = dp(c, cornerDp);
    GradientDrawable focused = new GradientDrawable();
    focused.setCornerRadius(radius);
    focused.setColor(0x487c3aed);
    focused.setStroke(dp(c, 2.5f), 0xffa78bfa);
    GradientDrawable normal = new GradientDrawable();
    normal.setCornerRadius(radius);
    normal.setColor(normalFill);
    if (normalStroke != 0) normal.setStroke(dp(c, 1.2f), normalStroke);
    StateListDrawable states = new StateListDrawable();
    states.addState(new int[] {android.R.attr.state_focused}, focused);
    states.addState(new int[] {android.R.attr.state_selected}, focused);
    states.addState(new int[] {}, normal);
    return states;
  }
  public static GradientDrawable roundedBackground(Context c, int cornerDp, int color) {
    GradientDrawable bg = new GradientDrawable();
    bg.setCornerRadius(dp(c, cornerDp));
    bg.setColor(color);
    return bg;
  }
  public static GradientDrawable verticalGradient(int topColor, int bottomColor) {
    return new GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM, new int[] {topColor, bottomColor});
  }
  public static void stylePlayerSeekBar(android.widget.SeekBar bar) {
    Context c = bar.getContext();
    int trackHeight = Math.max(2, dp(c, 3.5f));
    float radius = trackHeight / 2f;
    GradientDrawable bg = new GradientDrawable();
    bg.setCornerRadius(radius);
    bg.setColor(0x38ffffff);
    bg.setSize(-1, trackHeight);
    GradientDrawable sec = new GradientDrawable();
    sec.setCornerRadius(radius);
    sec.setColor(0x78a78bfa);
    sec.setSize(-1, trackHeight);
    GradientDrawable prog = new GradientDrawable();
    prog.setCornerRadius(radius);
    prog.setColor(0xd87c3aed);
    prog.setSize(-1, trackHeight);
    android.graphics.drawable.ClipDrawable secClip =
        new android.graphics.drawable.ClipDrawable(sec, android.view.Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);
    android.graphics.drawable.ClipDrawable progClip =
        new android.graphics.drawable.ClipDrawable(prog, android.view.Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);
    android.graphics.drawable.LayerDrawable layers = new android.graphics.drawable.LayerDrawable(
        new android.graphics.drawable.Drawable[] {bg, secClip, progClip});
    layers.setId(0, android.R.id.background);
    layers.setId(1, android.R.id.secondaryProgress);
    layers.setId(2, android.R.id.progress);
    int vInset = dp(c, 22);
    bar.setProgressDrawable(new android.graphics.drawable.InsetDrawable(layers, 0, vInset, 0, vInset));
    GradientDrawable thumbNormal = new GradientDrawable();
    thumbNormal.setShape(GradientDrawable.OVAL);
    int thumbSize = dp(c, 14);
    thumbNormal.setSize(thumbSize, thumbSize);
    thumbNormal.setColor(0xd8f5f3ff);
    thumbNormal.setStroke(dp(c, 2), 0xcc7c3aed);
    GradientDrawable thumbFocused = new GradientDrawable();
    thumbFocused.setShape(GradientDrawable.OVAL);
    int focusSize = dp(c, 20);
    thumbFocused.setSize(focusSize, focusSize);
    thumbFocused.setColor(0xffffffff);
    thumbFocused.setStroke(dp(c, 3), 0xffa78bfa);
    StateListDrawable thumbStates = new StateListDrawable();
    thumbStates.addState(new int[] {android.R.attr.state_focused}, thumbFocused);
    thumbStates.addState(new int[] {android.R.attr.state_pressed}, thumbFocused);
    thumbStates.addState(new int[] {}, thumbNormal);
    bar.setThumb(thumbStates);
    bar.setBackground(focusDrawable(c, 8, 0x00000000));
    bar.setSplitTrack(false);
  }
  public static void applySystemBarInsets(View view, boolean top, boolean bottom, boolean sides) {
    final int[] initial;
    synchronized (SYSTEM_BAR_PADDING) {
      int[] saved = SYSTEM_BAR_PADDING.get(view);
      if (saved == null) {
        saved = new int[] {view.getPaddingLeft(), view.getPaddingTop(),
            view.getPaddingRight(), view.getPaddingBottom()};
        SYSTEM_BAR_PADDING.put(view, saved);
      }
      initial = saved;
    }
    view.setOnApplyWindowInsetsListener((v, windowInsets) -> {
      int left = 0, insetTop = 0, right = 0, insetBottom = 0;
      if (Build.VERSION.SDK_INT >= 30) {
        int[] insets = Api30.systemBars(windowInsets);
        left = insets[0];
        insetTop = insets[1];
        right = insets[2];
        insetBottom = insets[3];
      } else {
        left = windowInsets.getSystemWindowInsetLeft();
        insetTop = windowInsets.getSystemWindowInsetTop();
        right = windowInsets.getSystemWindowInsetRight();
        insetBottom = windowInsets.getSystemWindowInsetBottom();
      }
      v.setPadding(initial[0] + (sides ? left : 0), initial[1] + (top ? insetTop : 0),
          initial[2] + (sides ? right : 0), initial[3] + (bottom ? insetBottom : 0));
      return windowInsets;
    });
    if (view.isAttachedToWindow()) view.requestApplyInsets();
  }
  private static final class Api30 {
    static int[] systemBars(WindowInsets insets) {
      android.graphics.Insets i =
          insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
      return new int[] {i.left, i.top, i.right, i.bottom};
    }
  }
  public static int dp(Context c, float n) {
    return Math.round(n * c.getResources().getDisplayMetrics().density);
  }
  public static TextView text(Context c, String value, int size, int color) {
    TextView v = new TextView(c);
    v.setText(value);
    v.setTextSize(size);
    v.setTextColor(color);
    return v;
  }
  public static void input(Context c, String title, String initial, int type, Input result) {
    EditText field = inputField(c, initial, type);
    int p = dp(c, 20);
    field.setPadding(p, p, p, p);
    field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
    AlertDialog dialog = new AlertDialog.Builder(c)
        .setTitle(title)
        .setView(field)
        .setPositiveButton("OK", (d, w) -> result.accept(field.getText().toString().trim()))
        .setNegativeButton("Cancel", null)
        .create();
    field.setOnEditorActionListener((v, actionId, event) -> {
      if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
          || (event != null && event.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER
              && event.getAction() == android.view.KeyEvent.ACTION_DOWN)) {
        result.accept(field.getText().toString().trim());
        dialog.dismiss();
        return true;
      }
      return false;
    });
    dialog.show();
  }
  static EditText inputField(Context context, String initial, int type) {
    EditText field = new EditText(context);
    field.setSingleLine(true);
    field.setText(initial);
    field.setInputType(type);
    field.setSelectAllOnFocus(true);
    return field;
  }
  public static void message(Context c, String value) {
    Toast.makeText(c, value, Toast.LENGTH_LONG).show();
  }
  public static String time(long ms) {
    long s = Math.max(0, ms) / 1000;
    return s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                     : String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
  }
  public static String size(long bytes) {
    return bytes > 1024 * 1024 * 1024
        ? String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
        : bytes > 1024 * 1024 ? String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
                              : String.format(Locale.US, "%.0f KB", bytes / 1024.0);
  }
}
