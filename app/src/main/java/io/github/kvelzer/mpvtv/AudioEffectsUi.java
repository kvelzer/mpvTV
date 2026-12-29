// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.*;
import java.util.Locale;
import io.github.kvelzer.mpvtv.core.AudioEffects;
import io.github.kvelzer.mpvtv.player.PlaybackSession;

/** Live, globally persisted controls for the independent software effects profile. */
public final class AudioEffectsUi {
  private AudioEffectsUi() {}
  public static void show(Context context, PlaybackSession session) {
    LinearLayout pane = new LinearLayout(context);
    pane.setOrientation(LinearLayout.VERTICAL);
    int padding = Ui.dp(context, 16);
    pane.setPadding(padding, padding, padding, padding);
    Switch nightMode = new Switch(context);
    nightMode.setText("Night mode (dialogue boost)");
    nightMode.setChecked(session.audioEffects.nightMode);
    pane.addView(nightMode);
    Switch master = new Switch(context);
    master.setText("Audio effects"); master.setChecked(session.audioEffects.enabled);
    pane.addView(master);
    LinearLayout body = new LinearLayout(context); body.setOrientation(LinearLayout.VERTICAL);
    pane.addView(body);
    Spinner presets = new Spinner(context);
    presets.setAdapter(new ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item,
        AudioEffects.PRESETS));
    presets.setContentDescription("Equalizer preset");
    body.addView(presets);
    LinearLayout row = new LinearLayout(context);
    body.addView(row);
    BandSlider[] sliders = new BandSlider[5];
    TextView[] gains = new TextView[5];
    boolean[] refreshing = {false};
    Runnable refresh = () -> {
      refreshing[0] = true;
      nightMode.setChecked(session.audioEffects.nightMode);
      master.setChecked(session.audioEffects.enabled);
      presets.setSelection(session.audioEffects.preset);
      for (int i = 0; i < 5; i++) {
        sliders[i].level = session.audioEffects.bands[i]; sliders[i].invalidate();
        sliders[i].setEnabled(session.audioEffects.enabled);
        gains[i].setText(String.format(Locale.US, "%.1f dB", session.audioEffects.bands[i] / 100.0));
      }
      presets.setEnabled(session.audioEffects.enabled);
      refreshing[0] = false;
    };
    for (int i = 0; i < 5; i++) {
      final int band = i;
      LinearLayout column = new LinearLayout(context); column.setOrientation(LinearLayout.VERTICAL);
      column.setGravity(android.view.Gravity.CENTER);
      row.addView(column, new LinearLayout.LayoutParams(0, -2, 1));
      gains[i] = new TextView(context); gains[i].setTextSize(12);
      column.addView(gains[i]);
      sliders[i] = new BandSlider(context, AudioEffects.FREQUENCIES[i], value -> {
        AudioEffects.State next = session.audioEffects.copy(); next.setBand(band, value);
        if (!session.updateAudioEffects(next)) Ui.message(context, "Equalizer could not be applied");
        refresh.run();
      });
      column.addView(sliders[i], new LinearLayout.LayoutParams(Ui.dp(context, 40), Ui.dp(context, 160)));
      TextView frequency = new TextView(context); frequency.setTextSize(11);
      frequency.setText(AudioEffects.FREQUENCIES[i] + " Hz"); column.addView(frequency);
    }
    refresh.run();
    presets.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
      public void onNothingSelected(AdapterView<?> parent) {}
      public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
        if (refreshing[0] || position == session.audioEffects.preset) return;
        AudioEffects.State next = session.audioEffects.copy(); next.selectPreset(position);
        if (!session.updateAudioEffects(next)) Ui.message(context, "Preset could not be applied");
        refresh.run();
      }
    });
    Spinner reverb = new Spinner(context);
    reverb.setAdapter(new ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item,
        AudioEffects.REVERBS));
    reverb.setContentDescription("Reverb"); reverb.setSelection(session.audioEffects.reverb);
    TextView reverbLabel = new TextView(context); reverbLabel.setText("Reverb"); body.addView(reverbLabel);
    body.addView(reverb);
    reverb.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
      public void onNothingSelected(AdapterView<?> parent) {}
      public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
        if (position == session.audioEffects.reverb) return;
        AudioEffects.State next = session.audioEffects.copy(); next.reverb = position;
        if (!session.updateAudioEffects(next)) {
          Ui.message(context, "Reverb could not be applied"); reverb.setSelection(session.audioEffects.reverb);
        }
      }
    });
    SeekBar bass = strength(context, body, "Bass boost", session.audioEffects.bass, value -> {
      AudioEffects.State next = session.audioEffects.copy(); next.bass = value;
      return session.updateAudioEffects(next);
    });
    SeekBar virtualizer = strength(context, body, "Virtualizer", session.audioEffects.virtualizer, value -> {
      AudioEffects.State next = session.audioEffects.copy(); next.virtualizer = value;
      return session.updateAudioEffects(next);
    });
    Runnable enable = () -> {
      boolean on = session.audioEffects.enabled;
      reverb.setEnabled(on); bass.setEnabled(on); virtualizer.setEnabled(on);
      refresh.run();
    };
    nightMode.setOnCheckedChangeListener((button, checked) -> {
      if (refreshing[0]) return;
      AudioEffects.State next = session.audioEffects.copy(); next.nightMode = checked;
      if (!session.updateAudioEffects(next)) Ui.message(context, "Night mode could not be applied");
      enable.run();
    });
    master.setOnCheckedChangeListener((button, checked) -> {
      if (refreshing[0]) return;
      AudioEffects.State next = session.audioEffects.copy(); next.enabled = checked;
      if (!session.updateAudioEffects(next)) Ui.message(context, "Audio effects could not be applied");
      enable.run();
    });
    enable.run();
    ScrollView scroll = new ScrollView(context); scroll.addView(pane);
    new AlertDialog.Builder(context).setTitle("Equalizer").setView(scroll)
        .setPositiveButton("Done", null).show();
  }
  private interface Level { void change(int value); }
  private interface Strength { boolean change(int value); }
  private static SeekBar strength(Context context, LinearLayout parent, String name, int value, Strength action) {
    TextView label = new TextView(context); label.setText(name + " " + value / 10 + "%"); parent.addView(label);
    SeekBar bar = new SeekBar(context); bar.setMax(1000); bar.setProgress(value);
    bar.setContentDescription(name); parent.addView(bar);
    bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      int accepted = value;
      public void onStartTrackingTouch(SeekBar v) {}
      public void onStopTrackingTouch(SeekBar v) {}
      public void onProgressChanged(SeekBar v, int progress, boolean user) {
        if (user) {
          if (action.change(progress)) accepted = progress;
          else { Ui.message(context, name + " could not be applied"); v.setProgress(accepted); }
        }
        label.setText(name + " " + v.getProgress() / 10 + "%");
      }
    });
    return bar;
  }
  private static final class BandSlider extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Level listener;
    private final int frequency;
    int level;
    private boolean adjusting;
    BandSlider(Context context, int frequency, Level listener) {
      super(context); this.frequency = frequency; this.listener = listener;
      setFocusable(true); setContentDescription("Equalizer " + frequency + " Hz");
    }
    private float edge() { return Ui.dp(getContext(), 12); }
    @Override protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect prev) {
      super.onFocusChanged(gainFocus, direction, prev);
      if (!gainFocus) adjusting = false;
      invalidate();
    }
    @Override protected void onDraw(Canvas canvas) {
      if (isFocused()) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(adjusting ? 0x557c3aed : 0x307c3aed);
        float r = Ui.dp(getContext(), 6);
        canvas.drawRoundRect(2, 2, getWidth() - 2, getHeight() - 2, r, r, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Ui.dp(getContext(), adjusting ? 3 : 2));
        paint.setColor(adjusting ? 0xffc4b5fd : 0xffa78bfa);
        canvas.drawRoundRect(2, 2, getWidth() - 2, getHeight() - 2, r, r, paint);
        paint.setStyle(Paint.Style.FILL);
      }
      float x = getWidth() / 2f, edge = edge(), length = Math.max(1, getHeight() - edge * 2);
      paint.setStrokeWidth(Ui.dp(getContext(), 3)); paint.setColor(isEnabled() ? 0xff9b95b0 : 0xff4b465c);
      canvas.drawLine(x, edge, x, getHeight() - edge, paint);
      paint.setColor(isEnabled() ? (adjusting ? 0xffc4b5fd : 0xff8b5cf6) : 0xff6e6880);
      canvas.drawCircle(x, edge + (1500 - level) * length / 3000f, Ui.dp(getContext(), isFocused() ? 10 : 8), paint);
    }
    @Override public boolean onTouchEvent(MotionEvent event) {
      if (!isEnabled()) return false;
      if (event.getActionMasked() == MotionEvent.ACTION_DOWN
          || event.getActionMasked() == MotionEvent.ACTION_MOVE
          || event.getActionMasked() == MotionEvent.ACTION_UP) {
        getParent().requestDisallowInterceptTouchEvent(true);
        int value = Math.max(-1500, Math.min(1500, Math.round((1500 -
            (event.getY() - edge()) * 3000 / Math.max(1, getHeight() - edge() * 2)) / 10f) * 10));
        if (value != level) listener.change(value);
        if (event.getActionMasked() == MotionEvent.ACTION_UP) performClick();
        return true;
      }
      return event.getActionMasked() == MotionEvent.ACTION_CANCEL;
    }
    @Override public boolean performClick() { super.performClick(); return true; }
    @Override public boolean onKeyDown(int key, KeyEvent event) {
      if (isEnabled() && (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER)) {
        adjusting = !adjusting;
        invalidate();
        return true;
      }
      if (adjusting && key == KeyEvent.KEYCODE_BACK) {
        adjusting = false;
        invalidate();
        return true;
      }
      if (isEnabled() && adjusting && (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN)) {
        listener.change(Math.max(-1500, Math.min(1500, level + (key == KeyEvent.KEYCODE_DPAD_UP ? 100 : -100))));
        return true;
      }
      return super.onKeyDown(key, event);
    }
    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
      super.onInitializeAccessibilityNodeInfo(info); info.setClassName(SeekBar.class.getName());
      info.setContentDescription("Equalizer " + frequency + " Hz " + level / 100f + " dB");
      info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
          -15, 15, level / 100f));
      if (isEnabled()) { info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD); }
    }
    @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
      if (isEnabled() && (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
          || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
        listener.change(Math.max(-1500, Math.min(1500, level +
            (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 100 : -100)))); return true;
      }
      return super.performAccessibilityAction(action, arguments);
    }
  }
}
