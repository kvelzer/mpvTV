// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** App-owned software DSP profile; curves are not proprietary engine presets. */
public final class AudioEffects {
  public static final String KEY = "audio_effects_v1";
  public static final int[] FREQUENCIES = {60, 230, 910, 3600, 14000};
  public static final String[] PRESETS = {"Custom", "Flat", "Bass boost", "Voice", "Treble boost"};
  public static final String[] REVERBS = {"None", "Small room", "Medium room", "Large room",
      "Medium hall", "Large hall", "Plate"};
  private static final int[][] CURVES = {{0, 0, 0, 0, 0}, {0, 0, 0, 0, 0},
      {600, 300, 0, 0, 0}, {-200, 0, 400, 200, -200}, {0, 0, 0, 300, 500}};
  private AudioEffects() {}
  public static final class State {
    public boolean enabled, nightMode;
    public int preset, bass, virtualizer, reverb, stereo;
    public final int[] bands = new int[5], custom = new int[5];
    public State copy() {
      State out = new State();
      out.enabled = enabled; out.nightMode = nightMode; out.preset = preset; out.bass = bass;
      out.virtualizer = virtualizer; out.reverb = reverb; out.stereo = stereo;
      System.arraycopy(bands, 0, out.bands, 0, 5);
      System.arraycopy(custom, 0, out.custom, 0, 5);
      return out;
    }
    public boolean sameSettings(State other) {
      if (other == null) return false;
      return enabled == other.enabled
          && nightMode == other.nightMode
          && bass == other.bass
          && virtualizer == other.virtualizer
          && reverb == other.reverb
          && stereo == other.stereo
          && java.util.Arrays.equals(bands, other.bands);
    }
    public void selectPreset(int value) {
      preset = clamp(value, 0, PRESETS.length - 1);
      System.arraycopy(preset == 0 ? custom : CURVES[preset], 0, bands, 0, 5);
    }
    public void setBand(int index, int millibels) {
      if (index < 0 || index >= 5) throw new IllegalArgumentException("Invalid band");
      bands[index] = clamp(millibels, -1500, 1500);
      preset = 0;
      System.arraycopy(bands, 0, custom, 0, 5);
    }
  }
  private static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }
  public static State read(SharedPreferences preferences) {
    State state = new State();
    try {
      JSONObject data = new JSONObject(preferences.getString(KEY, "{}"));
      state.enabled = data.optBoolean("enabled", false);
      state.nightMode = data.optBoolean("night_mode", false);
      state.preset = clamp(data.optInt("preset"), 0, PRESETS.length - 1);
      state.bass = clamp(data.optInt("bass"), 0, 1000);
      state.virtualizer = clamp(data.optInt("virtualizer"), 0, 1000);
      state.reverb = clamp(data.optInt("reverb"), 0, 6);
      int stereo = data.optInt("stereo");
      state.stereo = stereo >= 1 && stereo <= 3 ? stereo : 0;
      JSONArray bands = data.optJSONArray("bands"), custom = data.optJSONArray("custom");
      for (int i = 0; i < 5; i++) {
        state.bands[i] = clamp(bands == null ? 0 : bands.optInt(i), -1500, 1500);
        state.custom[i] = clamp(custom == null ? 0 : custom.optInt(i), -1500, 1500);
      }
    } catch (Exception ignored) { return new State(); }
    return state;
  }
  public static void save(SharedPreferences preferences, State state) {
    try {
      JSONObject data = new JSONObject();
      data.put("enabled", state.enabled).put("night_mode", state.nightMode)
          .put("preset", state.preset).put("bass", state.bass)
          .put("virtualizer", state.virtualizer).put("reverb", state.reverb).put("stereo", state.stereo);
      JSONArray bands = new JSONArray(), custom = new JSONArray();
      for (int i = 0; i < 5; i++) { bands.put(state.bands[i]); custom.put(state.custom[i]); }
      data.put("bands", bands).put("custom", custom);
      preferences.edit().putString(KEY, data.toString()).apply();
    } catch (org.json.JSONException ex) { throw new IllegalStateException(ex); }
  }
  public static int effectiveStereo(int selected, boolean reverseLandscape, boolean wired) {
    return selected == 3 ? reverseLandscape && !wired ? 2 : 0 : selected;
  }
  private static String decimal(double value) { return String.format(Locale.US, "%.3f", value); }
  private static String join(List<String> values) {
    StringBuilder out = new StringBuilder();
    for (String value : values) { if (out.length() > 0) out.append(','); out.append(value); }
    return out.toString();
  }
  public static String filters(State state, boolean reverseLandscape, boolean wired) {
    return filters(state, reverseLandscape, wired, 2);
  }
  /** Channel routing needs at least two source channels; retain the saved choice. */
  public static String filters(State state, boolean reverseLandscape, boolean wired, int inputChannels) {
    List<String> filters = new ArrayList<>();
    if (state.nightMode) {
      // Dynamic range normalization: lifts quiet dialogue and tames loud peaks at night.
      filters.add("dynaudnorm=f=150:g=15:p=0.9:m=10:s=12");
    }
    if (state.enabled) {
      for (int i = 0; i < 5; i++) if (state.bands[i] != 0)
        filters.add("equalizer=f=" + FREQUENCIES[i] + ":t=o:w=1:g=" + decimal(state.bands[i] / 100.0));
      if (state.bass > 0) filters.add("bass=g=" + decimal(state.bass * .012) + ":f=100:t=q:w=0.7");
      if (state.virtualizer > 0) {
        filters.add("aformat=channel_layouts=stereo");
        filters.add("extrastereo=m=" + decimal(1 + state.virtualizer / 1000.0) + ":c=0");
      }
      // Simple echo profiles approximating room reverb presets.
      if (state.reverb > 0 && state.reverb <= 6) {
        int[] delay = {0, 20, 40, 60, 80, 120, 30};
        double[] decay = {0, .15, .2, .25, .3, .35, .3};
        filters.add("aecho=0.8:0.8:" + delay[state.reverb] + ":" + decimal(decay[state.reverb]));
      }
    }
    int stereo = inputChannels == 1 ? 0 : effectiveStereo(state.stereo, reverseLandscape, wired);
    if (stereo == 1 || stereo == 2) {
      filters.add("aformat=channel_layouts=stereo");
      filters.add(stereo == 1 ? "pan=stereo|c0=0.5*c0+0.5*c1|c1=0.5*c0+0.5*c1"
                             : "pan=stereo|c0=c1|c1=c0");
    }
    return filters.isEmpty() ? "" : "lavfi=[" + join(filters) + "]";
  }
}
