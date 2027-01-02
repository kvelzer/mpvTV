// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.preference.*;
import android.text.InputType;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import io.github.kvelzer.mpvtv.core.BufferPolicy;
import io.github.kvelzer.mpvtv.core.PlaybackStateStore;
import io.github.kvelzer.mpvtv.core.SettingsBackup;
import io.github.kvelzer.mpvtv.core.DirectoryRenameJournal;
import io.github.kvelzer.mpvtv.core.DirectoryMutationGuard;
import io.github.kvelzer.mpvtv.player.SubtitleAppearance;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Settings organized into List, Player, Decoder, Audio, Subtitle, and General categories. */
public final class SettingsActivity extends PreferenceActivity {
    private static final String STATE_CATEGORY = "settings_category";
    private static final int REQUEST_IMPORT_SETTINGS = 1002;
    private static final String CAT_ROOT = "root";
    private static final String CAT_LIST = "list";
    private static final String CAT_PLAYER = "player";
    private static final String CAT_DECODER = "decoder";
    private static final String CAT_AUDIO = "audio";
    private static final String CAT_SUBTITLE = "subtitle";
    private static final String CAT_GENERAL = "general";

    private PlaybackStateStore store;
    private SharedPreferences preferences;
    private PreferenceCategory current;
    private TextView headerTitle;
    private String activeCategory = CAT_ROOT;
    private int lastRootIndex = 0;
    private boolean openedDirectly;

    @Override public void onCreate(Bundle state) {
        Ui.applyAppTheme(this);
        super.onCreate(state);
        getPreferenceManager().setSharedPreferencesName("player-preferences");
        store = new PlaybackStateStore(this);
        preferences = store.preferences();
        store.integerPreference("default_playback_speed", 100);
        store.integerPreference("subtitle_position", 95);
        store.integerPreference("new_badge_days", 7);
        store.floatPreference("subtitle_default_sync", 0);

        boolean tv = Ui.isTelevision(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bgColor(this));
        if (tv) root.setPadding(Ui.tvOverscanH(this), Ui.tvOverscanV(this), Ui.tvOverscanH(this), Ui.tvOverscanV(this));
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Ui.barColor(this));
        IconView back = new IconView(this, "Back", Ui.iconColor(this));
        back.setContentDescription("Back");
        back.setOnClickListener(v -> onBackPressed());
        header.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 56)));
        headerTitle = Ui.text(this, "Settings", 20, Ui.iconColor(this));
        headerTitle.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 16), 0);
        header.addView(headerTitle, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(header, new LinearLayout.LayoutParams(-1, Ui.dp(this, 56)));
        ListView lv = new ListView(this);
        lv.setId(android.R.id.list);
        lv.setClipToPadding(false);
        if (tv) {
            lv.setSelector(Ui.focusDrawable(this, 6, 0x00000000));
            lv.setDrawSelectorOnTop(true);
        }
        root.addView(lv, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        Ui.applySystemBarInsets(root, true, true, true);

        if (state != null) {
            activeCategory = state.getString(STATE_CATEGORY, CAT_ROOT);
            openedDirectly = state.getBoolean("opened_directly", false);
            lastRootIndex = state.getInt("last_root_index", 0);
        } else {
            String section = getIntent().getStringExtra("section");
            String mapped = mapSectionExtra(section);
            if (mapped != null) {
                activeCategory = mapped;
                openedDirectly = true;
            }
        }
        showCategory(activeCategory);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(STATE_CATEGORY, activeCategory);
        out.putBoolean("opened_directly", openedDirectly);
        out.putInt("last_root_index", lastRootIndex);
    }

    @Override public void onBackPressed() {
        if (!CAT_ROOT.equals(activeCategory) && !openedDirectly) {
            showCategory(CAT_ROOT);
            return;
        }
        super.onBackPressed();
    }

    private static String mapSectionExtra(String section) {
        if (section == null) return null;
        String s = section.trim().toLowerCase(Locale.US);
        if (s.startsWith("sub")) return CAT_SUBTITLE;
        if (s.equals("list") || s.equals("library")) return CAT_LIST;
        if (s.equals("player") || s.equals("controls")) return CAT_PLAYER;
        if (s.equals("decoder") || s.equals("network")) return CAT_DECODER;
        if (s.equals("audio")) return CAT_AUDIO;
        if (s.equals("general") || s.equals("about")) return CAT_GENERAL;
        return null;
    }

    private void showCategory(String cat) {
        activeCategory = cat;
        current = null;
        PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(this);
        if (CAT_LIST.equals(cat)) {
            headerTitle.setText("List");
            buildListScreen(screen);
        } else if (CAT_PLAYER.equals(cat)) {
            headerTitle.setText("Player");
            buildPlayerScreen(screen);
        } else if (CAT_DECODER.equals(cat)) {
            headerTitle.setText("Decoder");
            buildDecoderScreen(screen);
        } else if (CAT_AUDIO.equals(cat)) {
            headerTitle.setText("Audio");
            buildAudioScreen(screen);
        } else if (CAT_SUBTITLE.equals(cat)) {
            headerTitle.setText("Subtitle");
            buildSubtitleScreen(screen);
        } else if (CAT_GENERAL.equals(cat)) {
            headerTitle.setText("General");
            buildGeneralScreen(screen);
        } else {
            activeCategory = CAT_ROOT;
            headerTitle.setText("Settings");
            buildRootScreen(screen);
        }
        setPreferenceScreen(screen);
        ListView lv = getListView();
        if (lv != null) {
            final int targetIndex = CAT_ROOT.equals(activeCategory) ? Math.max(0, lastRootIndex) : 0;
            lv.post(() -> {
                lv.setSelection(targetIndex);
                lv.requestFocus();
            });
        }
    }

    private void buildRootScreen(PreferenceScreen screen) {
        addCategoryHeader(screen, 0, CAT_LIST, "List",
            "Theme, video info fields, folders, hidden files & .nomedia");
        addCategoryHeader(screen, 1, CAT_PLAYER, "Player",
            "Playback behavior, resume, speed, controls & gestures");
        addCategoryHeader(screen, 2, CAT_DECODER, "Decoder",
            "Default video & audio decoders, deinterlacing, CPU cores & buffer");
        addCategoryHeader(screen, 3, CAT_AUDIO, "Audio",
            "Audio output, volume boost, language, delay, focus & passthrough");
        addCategoryHeader(screen, 4, CAT_SUBTITLE, "Subtitle",
            "Encoding, appearance, layout, folders & online providers");
        addCategoryHeader(screen, 5, CAT_GENERAL, "General",
            "TV mode, HTTP user agent, history, reset settings & about");
    }

    private void addCategoryHeader(PreferenceScreen screen, int index, String id, String title, String summary) {
        Preference p = new Preference(this);
        p.setTitle(title);
        p.setSummary(summary);
        p.setOnPreferenceClickListener(pref -> {
            lastRootIndex = index;
            showCategory(id);
            return true;
        });
        screen.addPreference(p);
    }

    private void buildListScreen(PreferenceScreen screen) {
        category(screen, "Appearance");
        ListPreference theme = new ListPreference(this);
        theme.setKey("ui_theme");
        theme.setTitle("Theme");
        theme.setEntries(new String[]{"Follow system", "Light", "Dark"});
        theme.setEntryValues(new String[]{"system", "light", "dark"});
        theme.setDefaultValue("system");
        theme.setSummary("%s");
        theme.setOnPreferenceChangeListener((p, value) -> {
            preferences.edit().putString("ui_theme", String.valueOf(value)).apply();
            ListView list = getListView();
            if (list != null) list.post(this::recreate);
            else recreate();
            return true;
        });
        current.addPreference(theme);
        fields();
        toggle("library_show_fab", "Show Play Last button", true);
        integer("new_badge_days", "New video badge (days)", 7, 0, 365);
        toggle("play_last_in_folder", "Play last within the current folder or search", true);
        toggle("scroll_to_last_media", "Scroll to last played media", false);
        if (!Ui.isTelevision(this)) {
            toggle("library_swipe_refresh", "Pull down to refresh", true);
        }

        category(screen, "Scan & Folders");
        managedFolders("document_trees", "Chosen document folders", true);
        managedFolders("excluded_paths", "Hidden and excluded folders", false);
        toggle("skip_nomedia_folders", "Respect .nomedia folders", true);
        toggle("show_hidden", "Show hidden files and folders", false);
    }

    private void buildPlayerScreen(PreferenceScreen screen) {
        category(screen, "Playback");
        choice("resume_last", "Resume", "ask", new String[]{"Ask", "Resume", "Start over"}, new String[]{"ask", "resume", "startover"});
        toggle("remember_selections", "Remember track selections", true);
        findPreference(screen, "remember_selections").setSummary("Restore audio and subtitle choices per video");
        integer("default_playback_speed", "Default playback speed (%)", 100, 25, 400);
        toggle("fast_seek", "Fast seeking", true);
        toggle("back_to_list", "Back to list when playback finishes", false);
        toggle("background_play", "Background playback", false);
        boolean supportsPip = android.os.Build.VERSION.SDK_INT >= 26
            && getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE);
        if (supportsPip) {
            toggle("pip", "Picture in picture", false);
        }

        boolean tv = Ui.isTelevision(this);
        category(screen, "Screen");
        if (!tv) {
            choice("screen_orientation", "Screen orientation", "auto",
                new String[]{"Auto (Sensor)", "Landscape", "Portrait"},
                new String[]{"auto", "landscape", "portrait"});
        }
        toggle("keep_screen_on", "Keep screen on during playback", true);
        choice("display_frame_rate", "Match display refresh rate", "seamless",
            new String[]{"Off", "Seamless only (Default)", "Always match (HDMI switch)"},
            new String[]{"off", "seamless", "always"});
        choice("idle_dim_minutes", "Dim screen when paused idle", "5",
            new String[]{"Off", "2 minutes", "5 minutes (Default)", "10 minutes", "15 minutes", "30 minutes"},
            new String[]{"0", "2", "5", "10", "15", "30"});
        toggle("show_controls_on_start", "Show controls at startup", true);
        toggle("show_remaining_time", "Show remaining time", false);
        toggle("show_prev_next", "Show Previous / Next buttons", true);

        category(screen, "Controls");
        choice("seek_step_seconds", "Seek step (remote & double-tap)", "10",
            new String[]{"5 seconds", "10 seconds", "15 seconds", "20 seconds", "30 seconds"},
            new String[]{"5", "10", "15", "20", "30"});
        toggle("show_chapter_markers", "Show chapter markers on seekbar", true);
        toggle("show_chapter_name", "Show current chapter name", false);
        toggle("show_skip_intro", "Show Skip Intro / Chapter button", false);
        integer("skip_intro_seconds", "Skip Intro fallback jump (seconds)", 85, 5, 300);
        toggle("double_tap_back_key", "Double tap Back to exit", false);
        if (!tv) {
            lockModePreference();
        }
        toggle("interface_auto_hide", "Auto-hide playback controls", true);
        integer("interface_auto_hide_delay", "Control hide delay (ms)", tv ? 4000 : 2000, 1000, 60000);
        if (!tv) {
            toggle("gesture_long_press_speed", "Hold video for temporary speed", true);
            decimal("player_fast_speed", "Temporary playback speed", 2, .25f, 4);
            toggle("gesture_seek", "Swipe to seek", true);
            toggle("gesture_volume", "Swipe right side for volume", true);
            toggle("gesture_brightness", "Swipe left side for brightness", true);
            toggle("gesture_zoom", "Pinch to zoom", true);
            toggle("gesture_double_tap", "Double tap playback controls", true);
            toggle("gesture_subtitle_seek", "Swipe subtitles to previous or next cue", true);
            toggle("gesture_subtitle_zoom", "Pinch subtitles to change size", true);
            toggle("gesture_subtitles", "Swipe subtitles up or down", true);
        }
    }

    private void buildDecoderScreen(PreferenceScreen screen) {
        category(screen, "Video Decoder");
        choice("default_video_decoder_local", "Default video decoder (Local)", "Auto",
            new String[]{"Auto (HW zero-copy)", "HW (Zero-copy HDR)", "HW (GPU / Tone-mapping)", "SW (Software)"},
            new String[]{"Auto", "HW", "HW (GPU)", "SW"});
        choice("default_video_decoder_net", "Default video decoder (Network)", "Auto",
            new String[]{"Auto (HW zero-copy)", "HW (Zero-copy HDR)", "HW (GPU / Tone-mapping)", "SW (Software)"},
            new String[]{"Auto", "HW", "HW (GPU)", "SW"});
        toggle("remember_decoder", "Remember decoder per video", false);
        findPreference(screen, "remember_decoder").setSummary("Reopen each video with its last chosen decoder instead of the default");
        deinterlacerPreference();
        choice("core_limit", "SW decoder CPU core limit", "0",
            new String[]{"Auto", "1 core", "2 cores", "4 cores", "6 cores", "8 cores"},
            new String[]{"0", "1", "2", "4", "6", "8"});

        category(screen, "Audio Decoder");
        choice("default_audio_decoder_local", "Default audio decoder (Local)", "auto",
            new String[]{"Auto (SW PCM)", "SW (Stereo downmix)"},
            new String[]{"auto", "stereo"});
        choice("default_audio_decoder_net", "Default audio decoder (Network)", "auto",
            new String[]{"Auto (SW PCM)", "SW (Stereo downmix)"},
            new String[]{"auto", "stereo"});

        category(screen, "Network");
        String storedBuf = String.valueOf(preferences.getAll().get("network_buffer_mb"));
        if ("3072".equals(storedBuf) || "5120".equals(storedBuf))
            preferences.edit().putString("network_buffer_mb", "2048").apply();
        long totalRamMb = 0L;
        boolean lowRam = false;
        android.app.ActivityManager am =
            (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am != null) {
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            totalRamMb = Math.max(0L, mi.totalMem / (1024L * 1024L));
            lowRam = am.isLowRamDevice();
        }
        String[] bufValues = new String[]{"16", "32", "64", "128", "256", "512", "1024", "2048"};
        String[] bufLabels;
        if (BufferPolicy.supports512MbRam(lowRam, totalRamMb)) {
            bufLabels = new String[]{"16 MB (RAM)", "32 MB (RAM)", "64 MB (RAM, Default)",
                "128 MB (RAM)", "256 MB (RAM)", "512 MB (RAM)",
                "1 GB (Disk cache)", "2 GB (Disk cache)"};
        } else if (BufferPolicy.is64BitProcess()) {
            bufLabels = new String[]{"16 MB (RAM)", "32 MB (RAM)", "64 MB (RAM, Default)",
                "128 MB (RAM)", "256 MB (RAM)", "512 MB (Disk cache)",
                "1 GB (Disk cache)", "2 GB (Disk cache)"};
        } else {
            bufLabels = new String[]{"16 MB (RAM)", "32 MB (RAM)", "64 MB (RAM, Default)",
                "128 MB (RAM)", "256 MB (Disk cache)", "512 MB (Disk cache)",
                "1 GB (Disk cache)", "2 GB (Disk cache)"};
        }
        choice("network_buffer_mb", "Streaming buffer size", "64", bufLabels, bufValues);
        choice("network_back_buffer_percent", "Backward seek buffer share", "15",
            new String[]{"10% back / 90% ahead", "15% back / 85% ahead (Default)",
                "20% back / 80% ahead", "25% back / 75% ahead",
                "30% back / 70% ahead", "40% back / 60% ahead", "50% back / 50% ahead"},
            new String[]{"10", "15", "20", "25", "30", "40", "50"});
        Preference backSharePref = findPreference(screen, "network_back_buffer_percent");
        if (backSharePref != null) {
            backSharePref.setSummary("%s · Applies to in-memory buffer retention (disk cache uses total size cap)");
        }
    }

    private void buildAudioScreen(PreferenceScreen screen) {
        category(screen, "Audio");
        choice("audio_device", "Audio output", "auto",
            new String[]{"Auto (AudioTrack)", "AudioTrack", "OpenSL ES"},
            new String[]{"auto", "audiotrack", "opensles"});
        toggle("volume_boost", "Volume boost (200%)", false);
        CheckBoxPreference nightPref = new CheckBoxPreference(this);
        nightPref.setTitle("Night mode (dialogue boost)");
        nightPref.setSummary("Normalize dynamic range so quiet dialogue is clearer at night");
        nightPref.setPersistent(false);
        nightPref.setChecked(io.github.kvelzer.mpvtv.core.AudioEffects.read(preferences).nightMode);
        nightPref.setOnPreferenceChangeListener((p, val) -> {
            io.github.kvelzer.mpvtv.core.AudioEffects.State fx = io.github.kvelzer.mpvtv.core.AudioEffects.read(preferences);
            fx.nightMode = Boolean.TRUE.equals(val);
            io.github.kvelzer.mpvtv.core.AudioEffects.save(preferences, fx);
            return true;
        });
        current.addPreference(nightPref);
        text("audio_language", "Preferred audio language", "", false,
            "Comma-separated language codes in priority order, for example en,ja");
        decimal("audio_delay", "Default audio delay (seconds)", 0, -60, 60);
        toggle("audio_focus", "Respond to audio focus", true);
        toggle("media_buttons", "Media buttons", true);
        toggle("pause_on_headset_disconnected", "Pause when headset disconnected", true);
        toggle("audio_passthrough", "HDMI audio passthrough (bitstream)", false);
    }

    private void buildSubtitleScreen(PreferenceScreen screen) {
        category(screen, "General");
        String[][] charsets = io.github.kvelzer.mpvtv.core.SubtitleRepository.availableCharsets();
        String[] charsetLabels = new String[charsets.length], charsetValues = new String[charsets.length];
        for (int i = 0; i < charsets.length; i++) { charsetLabels[i] = charsets[i][0]; charsetValues[i] = charsets[i][1]; }
        choice("subtitle_encoding", "Text encoding", "", charsetLabels, charsetValues);
        text("subtitle_language", "Preferred subtitle language", "", false, "Comma-separated language codes in priority order, for example en,es");
        decimal("subtitle_default_sync", "Default subtitle delay (seconds)", 0, -3600, 3600);
        text("subtitle_folder", "Additional local subtitle folder", "", false, "Optional filesystem folder for matching sidecar subtitles");

        category(screen, "Text & Appearance");
        decimal("subtitle_font_size", "Plain subtitle text size (sp)", SubtitleAppearance.textSizeSp(this, preferences), 16, 60);
        Preference automaticSize = new Preference(this); automaticSize.setTitle("Use automatic subtitle text size");
        automaticSize.setOnPreferenceClickListener(p -> {
            preferences.edit().remove("subtitle_font_size").apply();
            Preference sizePref = findPreference("subtitle_font_size");
            if (sizePref != null) sizePref.setSummary(Float.toString(SubtitleAppearance.textSizeSp(this, preferences)));
            Ui.message(this, "Text size now follows the screen size"); return true;
        }); current.addPreference(automaticSize);
        choice("subtitle_typeface_name", "Plain subtitle font", "sans-serif", new String[]{"Sans serif", "Serif", "Monospace"}, new String[]{"sans-serif", "serif", "monospace"});
        styleFlag("Bold subtitle text", Typeface.BOLD);
        color("subtitle_text_color", "Subtitle text color", Color.WHITE);
        toggle("subtitle_shadow_enabled", "Subtitle text shadow", true);
        subtitleAlignment();
        toggle("subtitle_text_background_color_enabled", "Subtitle text background", false);
        color("subtitle_text_background_color", "Subtitle background color", Color.BLACK);
        toggle("subtitle_border_enabled", "Subtitle text outline", false);
        color("subtitle_border_color", "Subtitle outline color", Color.BLACK);
        outlineThickness();
        decimal("subtitle_scale", "Subtitle scale", 1f, 0.5f, 4f);
        toggle("ass_ignore_embedded_fonts", "Ignore ASS/SSA embedded styles & fonts", false);

        category(screen, "Layout");
        integer("subtitle_position", "Subtitle position (%)", 95, 0, 100);
        integer("subtitle_bottom_padding", "Subtitle bottom margin (dp)", io.github.kvelzer.mpvtv.core.SubtitlePadding.DEFAULT_DP, 0, 120);
        toggle("subtitle_fit_overlay_to_video", "Fit overlay subtitles to video", true);

        category(screen, "Online subtitles");
        final Preference apiKeyPref = textWithPaste("subtitle_provider_api_key", "Your API key", "",
            true, "Use an API key issued to your account", false, null);
        final Preference userPref = textWithPaste("subtitle_provider_username", "OpenSubtitles username", "",
            false, "Optional when Anonymous downloads is enabled", false, null);
        final Preference passPref = textWithPaste("subtitle_provider_password", "OpenSubtitles password", "",
            true, "Optional when Anonymous downloads is enabled", false, null);
        final Preference tokenPref = textWithPaste("subtitle_provider_token", "Account bearer token", "",
            true, "Optional manual token (populated automatically by Sign in)", false, null);
        final Preference loginPref = new Preference(this);
        final Preference urlPref = textWithPaste("subtitle_provider_url", "Service URL", "",
            false, "https://api.opensubtitles.com/api/v1 (default for OpenSubtitles)", true,
            (previousUrl, nextUrl) -> {
                SharedPreferences.Editor edit = preferences.edit().remove("subtitle_provider_base_url");
                boolean originChanged = previousUrl != null && !previousUrl.trim().isEmpty()
                    && !io.github.kvelzer.mpvtv.core.SubtitleSearchProvider.sameOrigin(previousUrl, nextUrl);
                if (originChanged) {
                    boolean hadCreds = !preferences.getString("subtitle_provider_api_key", "").trim().isEmpty()
                        || !preferences.getString("subtitle_provider_token", "").trim().isEmpty()
                        || !preferences.getString("subtitle_provider_username", "").trim().isEmpty()
                        || !preferences.getString("subtitle_provider_password", "").isEmpty();
                    edit.remove("subtitle_provider_api_key")
                        .remove("subtitle_provider_token")
                        .remove("subtitle_provider_username")
                        .remove("subtitle_provider_password");
                    edit.apply();
                    apiKeyPref.setSummary("Use an API key issued to your account");
                    userPref.setSummary("Optional when Anonymous downloads is enabled");
                    passPref.setSummary("Optional when Anonymous downloads is enabled");
                    tokenPref.setSummary("Optional manual token (populated automatically by Sign in)");
                    loginPref.setSummary("Sign in with username & password to obtain a session token");
                    if (hadCreds) Ui.message(SettingsActivity.this, "Service origin changed; saved credentials cleared");
                } else {
                    edit.apply();
                }
            });

        ListPreference providerPref = new ListPreference(this);
        providerPref.setKey("subtitle_provider_kind");
        providerPref.setTitle("Provider");
        providerPref.setEntries(new String[]{"OpenSubtitles REST", "Custom JSON service"});
        providerPref.setEntryValues(new String[]{"OPENSUBTITLES_REST", "GENERIC_JSON"});
        providerPref.setDefaultValue("OPENSUBTITLES_REST");
        providerPref.setSummary("%s");
        providerPref.setOnPreferenceChangeListener((p, next) -> {
            if ("OPENSUBTITLES_REST".equals(next)) {
                String currentUrl = preferences.getString("subtitle_provider_url", "").trim();
                if (currentUrl.isEmpty()) {
                    String def = io.github.kvelzer.mpvtv.core.SubtitleSearchProvider.DEFAULT_OPENSUBTITLES_ENDPOINT;
                    preferences.edit().putString("subtitle_provider_url", def).apply();
                    urlPref.setSummary(def);
                }
            }
            return true;
        });
        current.addPreference(providerPref);
        current.addPreference(urlPref);
        current.addPreference(apiKeyPref);
        CheckBoxPreference anonPref = new CheckBoxPreference(this);
        anonPref.setKey("subtitle_provider_anonymous");
        anonPref.setTitle("Anonymous downloads (API key only)");
        anonPref.setSummary("Download without signing in (requires 'Allow anonymous downloads' or 'Under dev' on your OpenSubtitles API consumer)");
        anonPref.setDefaultValue(false);
        current.addPreference(anonPref);
        current.addPreference(userPref);
        current.addPreference(passPref);
        loginPref.setTitle("Sign in to OpenSubtitles");
        loginPref.setSummary(preferences.getString("subtitle_provider_token", "").trim().isEmpty()
                ? "Sign in with username & password to obtain a session token"
                : "Session token saved (tap to refresh login)");
        loginPref.setOnPreferenceClickListener(p -> {
            io.github.kvelzer.mpvtv.core.SubtitleSearchProvider.Config cfg = new io.github.kvelzer.mpvtv.core.SubtitleSearchProvider.Config();
            cfg.kind = io.github.kvelzer.mpvtv.core.SubtitleSearchProvider.Kind.OPENSUBTITLES_REST;
            cfg.endpoint = preferences.getString("subtitle_provider_url", "").trim();
            if (cfg.endpoint.isEmpty())
                cfg.endpoint = io.github.kvelzer.mpvtv.core.SubtitleSearchProvider.DEFAULT_OPENSUBTITLES_ENDPOINT;
            cfg.apiKey = preferences.getString("subtitle_provider_api_key", "").trim();
            cfg.username = preferences.getString("subtitle_provider_username", "").trim();
            cfg.password = preferences.getString("subtitle_provider_password", "");
            if (cfg.apiKey.isEmpty() || cfg.username.isEmpty() || cfg.password.isEmpty()) {
                Ui.message(this, "Enter your OpenSubtitles API key, username, and password first");
                return true;
            }
            Ui.message(this, "Signing in to OpenSubtitles…");
            new Thread(() -> {
                try {
                    io.github.kvelzer.mpvtv.core.SubtitleSearchProvider provider =
                            new io.github.kvelzer.mpvtv.core.SubtitleSearchProvider(cfg);
                    io.github.kvelzer.mpvtv.core.SubtitleSearchProvider.LoginResult res =
                            provider.login(new io.github.kvelzer.mpvtv.core.Cancellation());
                    SharedPreferences.Editor edit = preferences.edit()
                            .putString("subtitle_provider_kind", "OPENSUBTITLES_REST")
                            .putString("subtitle_provider_url", cfg.endpoint)
                            .putString("subtitle_provider_token", res.token);
                    if (res.baseUrl != null && !res.baseUrl.isEmpty())
                        edit.putString("subtitle_provider_base_url", res.baseUrl);
                    else
                        edit.remove("subtitle_provider_base_url");
                    edit.apply();
                    StringBuilder info = new StringBuilder("Signed in to OpenSubtitles");
                    if (res.level != null && !res.level.isEmpty()) info.append(" (").append(res.level);
                    if (res.allowedDownloads >= 0) {
                        info.append(res.level != null && !res.level.isEmpty() ? " · " : " (")
                                .append(res.allowedDownloads).append(" downloads/day");
                    }
                    if ((res.level != null && !res.level.isEmpty()) || res.allowedDownloads >= 0) info.append(")");
                    final String summaryMsg = info.toString();
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        loginPref.setSummary("Session token saved (tap to refresh login)");
                        urlPref.setSummary(cfg.endpoint);
                        Ui.message(SettingsActivity.this, summaryMsg);
                    });
                } catch (Exception ex) {
                    final String err = ex.getMessage() == null ? "OpenSubtitles login failed" : ex.getMessage();
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) Ui.message(SettingsActivity.this, err);
                    });
                }
            }).start();
            return true;
        });
        current.addPreference(loginPref);
        current.addPreference(tokenPref);
        text("subtitle_provider_language", "Subtitle languages", Locale.getDefault().getLanguage(), false, "Comma-separated language codes, for example en,es");
        text("subtitle_provider_key_header", "Custom service API key header", "Api-Key", false, "Header name for a custom JSON service");
    }

    private void buildGeneralScreen(PreferenceScreen screen) {
        category(screen, "Interface & Device");
        CheckBoxPreference tvMode = new CheckBoxPreference(this);
        tvMode.setKey("tv_mode");
        tvMode.setTitle("TV mode");
        tvMode.setSummary("Use Android TV remote layout & dark theme");
        tvMode.setDefaultValue(false);
        tvMode.setOnPreferenceChangeListener((p, v) -> {
            preferences.edit().putBoolean("tv_mode", Boolean.TRUE.equals(v)).apply();
            ListView list = getListView();
            if (list != null) list.post(this::recreate);
            else recreate();
            return true;
        });
        current.addPreference(tvMode);

        category(screen, "Files & Network");
        toggle("delete_subtitle_files_together", "Delete subtitle files together", true);
        text("http_user_agent", "HTTP user agent", "", false, "Leave blank to use mpvTVPlayer/1.0.4");

        category(screen, "Backup & Restore");
        Preference exportSettings = new Preference(this);
        exportSettings.setTitle("Export settings");
        exportSettings.setSummary("Save app preferences to Downloads/mpvTV-Settings (JSON)");
        exportSettings.setOnPreferenceClickListener(p -> {
            new Thread(() -> {
                try {
                    SettingsBackup.ExportResult res = SettingsBackup.exportToFile(this);
                    runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("Settings exported")
                        .setMessage("Saved " + res.count + " settings to:\n" + res.displayPath
                            + "\n\n(History, folder permissions, and subtitle API keys are excluded.)")
                        .setPositiveButton("OK", null)
                        .setNeutralButton("View", (d, w) -> showTextPreviewDialog("Exported settings", res.json))
                        .show());
                } catch (Exception ex) {
                    runOnUiThread(() -> Ui.message(this, "Could not export settings: " + ex.getMessage()));
                }
            }, "mpvtv-export-settings").start();
            return true;
        });
        current.addPreference(exportSettings);

        Preference importSettings = new Preference(this);
        importSettings.setTitle("Import settings");
        importSettings.setSummary("Restore app preferences from an exported JSON backup");
        importSettings.setOnPreferenceClickListener(p -> { showImportSettingsDialog(); return true; });
        current.addPreference(importSettings);

        category(screen, "Diagnostics");
        CheckBoxPreference diagLog = new CheckBoxPreference(this);
        diagLog.setKey(io.github.kvelzer.mpvtv.core.DiagnosticLog.PREF_KEY);
        diagLog.setTitle("Detailed diagnostic logging");
        diagLog.setSummary("Capture mpv, decoder, GPU, and crash logs (scrubbed on export)");
        diagLog.setDefaultValue(false);
        diagLog.setOnPreferenceChangeListener((p, v) -> {
            boolean enabled = Boolean.TRUE.equals(v);
            preferences.edit().putBoolean(io.github.kvelzer.mpvtv.core.DiagnosticLog.PREF_KEY, enabled).apply();
            if (enabled) {
                io.github.kvelzer.mpvtv.core.DiagnosticLog.installCrashHandler(this);
                io.github.kvelzer.mpvtv.core.DiagnosticLog.event(this, "Settings", "Detailed diagnostic logging enabled");
            }
            return true;
        });
        current.addPreference(diagLog);
        Preference exportLog = new Preference(this);
        exportLog.setTitle("Export diagnostic logs");
        exportLog.setSummary("Save scrubbed report to Downloads/mpvTV-Logs (or app logs folder)");
        exportLog.setOnPreferenceClickListener(p -> {
            Ui.message(this, "Exporting diagnostic logs...");
            new Thread(() -> {
                try {
                    java.io.File saved = io.github.kvelzer.mpvtv.core.DiagnosticLog.exportReport(this);
                    runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("Diagnostic log saved")
                        .setMessage("Saved to:\n" + saved.getAbsolutePath())
                        .setPositiveButton("OK", null)
                        .setNeutralButton("View", (d, w) -> showDiagnosticLogDialog())
                        .show());
                } catch (Exception ex) {
                    runOnUiThread(() -> Ui.message(this, "Could not export logs: " + ex.getMessage()));
                }
            }, "mpvtv-export-log").start();
            return true;
        });
        current.addPreference(exportLog);
        Preference viewLog = new Preference(this);
        viewLog.setTitle("View latest diagnostic log");
        viewLog.setSummary("Inspect device info, crash reasons, and recent mpv/app log tail");
        viewLog.setOnPreferenceClickListener(p -> { showDiagnosticLogDialog(); return true; });
        current.addPreference(viewLog);
        Preference clearLog = new Preference(this);
        clearLog.setTitle("Clear diagnostic logs");
        clearLog.setSummary("Delete cached diagnostic log files");
        clearLog.setOnPreferenceClickListener(p -> {
            Ui.message(this, io.github.kvelzer.mpvtv.core.DiagnosticLog.clear(this)
                ? "Diagnostic logs cleared" : "Could not clear all diagnostic logs");
            return true;
        });
        current.addPreference(clearLog);

        category(screen, "Cache & Reset");
        Preference clearThumbs = new Preference(this);
        clearThumbs.setTitle("Clear thumbnail cache");
        clearThumbs.setSummary("Remove cached video preview thumbnails");
        clearThumbs.setOnPreferenceClickListener(p -> {
            io.github.kvelzer.mpvtv.core.ThumbnailRepository.get(this).clear();
            deleteRecursive(new java.io.File(getCacheDir(), "thumbnails"));
            Ui.message(this, "Thumbnail cache cleared");
            return true;
        });
        current.addPreference(clearThumbs);
        Preference clearFonts = new Preference(this);
        clearFonts.setTitle("Clear subtitle font cache");
        clearFonts.setSummary("Re-extract bundled fallback fonts on next playback");
        clearFonts.setOnPreferenceClickListener(p -> {
            Ui.message(this, SubtitleAppearance.clearBundledFonts(this)
                ? "Subtitle font cache cleared" : "Could not clear all subtitle fonts");
            return true;
        });
        current.addPreference(clearFonts);
        Preference clear = new Preference(this); clear.setTitle("Clear search, URL and playback history");
        clear.setOnPreferenceClickListener(p -> {
            new AlertDialog.Builder(this).setTitle("Clear history?").setMessage("Clear saved positions, per-video settings, subtitle selections and history? Global settings and files are kept. Active playback continues; its settings will not be saved until the video is reopened.")
                .setPositiveButton("Clear", (dialog, which) -> { if(!store.clearHistory())Ui.message(this,"Unable to clear all history"); })
                .setNegativeButton("Cancel", null).show(); return true;
        }); current.addPreference(clear);
        Preference reset = new Preference(this); reset.setTitle("Reset settings to defaults");
        reset.setSummary("Restore playback, gesture, subtitle, and library preferences");
        reset.setOnPreferenceClickListener(p -> {
            new AlertDialog.Builder(this).setTitle("Reset settings?")
                .setMessage("Restore all player settings to defaults? Your media files and playback history are kept.")
                .setPositiveButton("Reset", (dialog, which) -> {
                    SharedPreferences.Editor ed = preferences.edit();
                    for (String k : preferences.getAll().keySet()) {
                        if (!k.equals("search_history") && !k.equals("url_history") && !k.equals("recent_media")
                                && !k.equals("last_media_uri") && !k.equals("last_media_title")
                                && !k.startsWith("media_title:") && !k.equals("document_trees")) {
                            ed.remove(k);
                        }
                    }
                    ed.apply();
                    Ui.message(this, "Settings reset to defaults");
                    recreate();
                })
                .setNegativeButton("Cancel", null).show();
            return true;
        }); current.addPreference(reset);

        category(screen, "About");
        String appVersion = "1.0.4";
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) appVersion = pi.versionName;
        } catch (Exception ignored) { }
        Preference version = new Preference(this); version.setTitle("mpvTV " + appVersion);
        version.setSummary("Copyright (C) 2026 kvelzer and contributors. Unofficial Android & Android TV video player powered by libmpv. Licensed under GPL-3.0-or-later; comes with ABSOLUTELY NO WARRANTY.");
        version.setSelectable(false); current.addPreference(version);
        Preference licenses = new Preference(this); licenses.setTitle("Open source licenses");
        licenses.setSummary("View GNU GPLv3 and third-party dependency notices");
        licenses.setOnPreferenceClickListener(p -> {
            startActivity(new android.content.Intent(this, LicenseActivity.class)); return true;
        }); current.addPreference(licenses);
        java.io.File crashFile = new java.io.File(getFilesDir(), "last-crash.txt");
        if (crashFile.isFile() && crashFile.length() > 0) {
            Preference crashLog = new Preference(this);
            crashLog.setTitle("Last crash log");
            crashLog.setSummary("Tap to inspect the most recent uncaught error");
            crashLog.setOnPreferenceClickListener(p -> {
                String content = "";
                try (java.io.FileInputStream fis = new java.io.FileInputStream(crashFile)) {
                    byte[] buf = new byte[(int) Math.min(65536, crashFile.length())];
                    int n = fis.read(buf);
                    if (n > 0) content = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
                } catch (Exception ex) { content = ex.toString(); }
                android.widget.ScrollView sc = new android.widget.ScrollView(this);
                android.widget.TextView tvLog = Ui.text(this, content, 12, Ui.textBody(this));
                tvLog.setTextIsSelectable(!Ui.isTelevision(this));
                tvLog.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
                sc.addView(tvLog);
                new AlertDialog.Builder(this).setTitle("Last crash log").setView(sc)
                    .setPositiveButton("Close", null)
                    .setNeutralButton("Clear", (d, w) -> { crashFile.delete(); recreate(); })
                    .show();
                return true;
            });
            current.addPreference(crashLog);
        }
    }

    private static Preference findPreference(PreferenceScreen screen, String key) {
        return screen.findPreference(key);
    }

    private void lockModePreference() {
        String[] labels = {"Lock", "Touch lock", "Touch lock + visual effects"};
        Preference item = new Preference(this); item.setKey("lock_mode");
        item.setTitle("Lock mode");
        int cur = Math.max(0, Math.min(2, store.integerPreference("lock_mode", 0)));
        item.setSummary(labels[cur]);
        item.setOnPreferenceClickListener(p -> {
            int sel = Math.max(0, Math.min(2, store.integerPreference("lock_mode", 0)));
            new AlertDialog.Builder(this).setTitle("Lock mode")
                .setSingleChoiceItems(labels, sel, (dialog, which) -> {
                    preferences.edit().putInt("lock_mode", which).apply();
                    item.setSummary(labels[which]);
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null).show();
            return true;
        });
        current.addPreference(item);
    }
    private static void deleteRecursive(java.io.File target) {
        if (target == null || !target.exists()) return;
        java.io.File[] children = target.listFiles();
        if (children != null) {
            for (java.io.File child : children) deleteRecursive(child);
        }
        target.delete();
    }
    private void deinterlacerPreference() {
        String[] labels = {"None", "Yadif", "W3fdif"};
        Preference item = new Preference(this); item.setKey("default_deinterlacer");
        item.setTitle("Default deinterlacing (SW decoder)");
        item.setSummary(labels[io.github.kvelzer.mpvtv.core.VideoProcessing.defaultProcessing(store.integerPreference("default_deinterlacer", 0))]);
        item.setOnPreferenceClickListener(p -> {
            new AlertDialog.Builder(this).setTitle("Default deinterlacing (SW decoder)")
                .setSingleChoiceItems(labels, io.github.kvelzer.mpvtv.core.VideoProcessing.defaultProcessing(store.integerPreference("default_deinterlacer", 0)),
                    (dialog, which) -> { preferences.edit().putInt("default_deinterlacer", which).apply();
                        item.setSummary(labels[which]); dialog.dismiss(); })
                .setNegativeButton("Cancel", null).show(); return true;
        }); current.addPreference(item);
    }
    private void category(PreferenceScreen screen, String title) {
        current = new PreferenceCategory(this); current.setTitle(title); screen.addPreference(current);
    }
    private void toggle(String key, String title, boolean value) {
        CheckBoxPreference item = new CheckBoxPreference(this); item.setKey(key); item.setTitle(title); item.setDefaultValue(value); current.addPreference(item);
    }
    private void choice(String key, String title, String value, String[] labels, String[] values) {
        // Old stores and external imports can contain integers. ListPreference
        // reads a String as soon as it is attached to the screen.
        Object raw = preferences.getAll().get(key);
        if (raw != null && !(raw instanceof String)) {
            String normalized = raw instanceof Number ? String.valueOf(((Number) raw).intValue()) : value;
            preferences.edit().putString(key, normalized).apply();
        }
        ListPreference item = new ListPreference(this); item.setKey(key); item.setTitle(title); item.setEntries(labels); item.setEntryValues(values); item.setDefaultValue(value);
        item.setSummary("%s"); current.addPreference(item);
    }
    private void integer(String key, String title, int fallback, int minimum, int maximum) {
        Preference item = new Preference(this); item.setKey(key); item.setTitle(title); item.setSummary(Integer.toString(store.integerPreference(key, fallback)));
        item.setOnPreferenceClickListener(p -> {
            Ui.input(this, title, Integer.toString(store.integerPreference(key, fallback)), InputType.TYPE_CLASS_NUMBER,
                input -> { try {
                    int value = Integer.parseInt(input.trim());
                    if (value < minimum || value > maximum) { Ui.message(this, "Enter a value from " + minimum + " to " + maximum); return; }
                    preferences.edit().putInt(key, value).apply(); item.setSummary(Integer.toString(value));
                } catch (NumberFormatException e) { Ui.message(this, "Enter a whole number"); } }); return true;
        }); current.addPreference(item);
    }
    private void decimal(String key, String title, float fallback, float minimum, float maximum) {
        Preference item = new Preference(this); item.setKey(key); item.setTitle(title); item.setSummary(Float.toString(store.floatPreference(key, fallback)));
        item.setOnPreferenceClickListener(p -> {
            Ui.input(this, title, Float.toString(store.floatPreference(key, fallback)), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED,
                input -> { try {
                    float value = Float.parseFloat(input.trim());
                    if (Float.isNaN(value) || Float.isInfinite(value) || value < minimum || value > maximum) { Ui.message(this, "Enter a value from " + minimum + " to " + maximum); return; }
                    preferences.edit().putFloat(key, value).apply(); item.setSummary(Float.toString(value));
                } catch (NumberFormatException e) { Ui.message(this, "Enter a number"); } }); return true;
        }); current.addPreference(item);
    }
    private interface TextChangeCallback {
        void onChanged(String previous, String next);
    }
    private Preference textWithPaste(final String key, final String title, final String fallback,
                                     final boolean secret, final String emptySummary, final boolean uriInput,
                                     final TextChangeCallback onChanged) {
        final Preference item = new Preference(this);
        item.setKey(key);
        item.setTitle(title);
        final boolean preserveEdgeSpaces = "subtitle_provider_password".equals(key);
        final Runnable refreshSummary = () -> {
            String v = preferences.getString(key, fallback);
            boolean empty = v == null || (preserveEdgeSpaces ? v.isEmpty() : v.trim().isEmpty());
            if (empty) item.setSummary(emptySummary);
            else item.setSummary(secret ? "Saved (tap to edit or paste)" : v.trim());
        };
        refreshSummary.run();
        item.setOnPreferenceClickListener(p -> {
            final String existing = preferences.getString(key, fallback);
            int inputType = secret
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : uriInput
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI)
                    : InputType.TYPE_CLASS_TEXT;
            final android.widget.EditText field = Ui.inputField(this, existing == null ? "" : existing, inputType);
            field.setSingleLine(true);
            field.setSelection(field.getText().length());
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = Ui.dp(this, 20);
            box.setPadding(pad, Ui.dp(this, 10), pad, 0);
            box.addView(field, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.END);
            actions.setPadding(0, Ui.dp(this, 8), 0, 0);
            android.widget.Button pasteBtn = new android.widget.Button(this);
            pasteBtn.setText("Paste");
            pasteBtn.setOnClickListener(v -> {
                try {
                    android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm == null || !cm.hasPrimaryClip()) {
                        Ui.message(this, "Clipboard is empty");
                        return;
                    }
                    android.content.ClipData clip = cm.getPrimaryClip();
                    if (clip == null || clip.getItemCount() == 0) {
                        Ui.message(this, "Clipboard is empty");
                        return;
                    }
                    CharSequence raw = clip.getItemAt(0).coerceToText(this);
                    String pasted = raw == null ? "" : raw.toString();
                    pasted = preserveEdgeSpaces
                        ? pasted.replace("\r", "").replace("\n", "")
                        : pasted.trim();
                    if (pasted.isEmpty()) {
                        Ui.message(this, "Clipboard is empty");
                        return;
                    }
                    field.setText(pasted);
                    field.setSelection(field.getText().length());
                    field.requestFocus();
                    if (android.os.Build.VERSION.SDK_INT < 31) Ui.message(this, "Pasted from clipboard");
                } catch (RuntimeException ex) {
                    Ui.message(this, "Unable to read clipboard");
                }
            });
            android.widget.Button clearBtn = new android.widget.Button(this);
            clearBtn.setText("Clear");
            clearBtn.setOnClickListener(v -> {
                field.setText("");
                field.requestFocus();
            });
            actions.addView(pasteBtn);
            actions.addView(clearBtn);
            box.addView(actions, new LinearLayout.LayoutParams(-1, -2));
            new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("OK", (d, w) -> {
                    String val = field.getText().toString();
                    if (!preserveEdgeSpaces) val = val.trim();
                    preferences.edit().putString(key, val).apply();
                    refreshSummary.run();
                    if (onChanged != null) onChanged.onChanged(existing == null ? "" : existing, val);
                })
                .setNegativeButton("Cancel", null)
                .show();
            return true;
        });
        return item;
    }
    private void text(String key, String title, String value, boolean secret, String summary) {
        EditTextPreference item = new EditTextPreference(this); item.setKey(key); item.setTitle(title); item.setDefaultValue(value);
        item.getEditText().setSingleLine(true);
        item.getEditText().setInputType(secret ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_CLASS_TEXT);
        if(key.equals("subtitle_folder"))item.setOnPreferenceChangeListener((preference,next) -> {
            synchronized(DirectoryRenameJournal.LOCK) {
                if(new DirectoryMutationGuard(this).blocksPathPreference(key)){Ui.message(this,"Finish folder recovery before changing folders");return false;}
                // Persist inside the gate; returning false prevents a second framework write afterward.
                item.setText(next.toString());return false;
            }
        });
        item.setSummary(summary); current.addPreference(item);
    }
    private void styleFlag(String title, int flag) {
        CheckBoxPreference item = new CheckBoxPreference(this); item.setTitle(title); item.setPersistent(false);
        item.setChecked((store.integerPreference("subtitle_typeface_style", Typeface.BOLD) & flag) != 0);
        item.setOnPreferenceChangeListener((p, value) -> {
            int style = store.integerPreference("subtitle_typeface_style", Typeface.BOLD);
            preferences.edit().putInt("subtitle_typeface_style", (Boolean) value ? style | flag : style & ~flag).apply(); return true;
        }); current.addPreference(item);
    }
    private void subtitleAlignment() {
        ListPreference item = new ListPreference(this); item.setTitle("Plain subtitle alignment"); item.setPersistent(false);
        item.setEntries(new String[]{"Left", "Center", "Right"}); item.setEntryValues(new String[]{"left", "center", "right"});
        int alignment = store.integerPreference("subtitle_alignment", android.view.Gravity.CENTER_HORIZONTAL);
        item.setValue(alignment == android.view.Gravity.LEFT ? "left" : alignment == android.view.Gravity.RIGHT ? "right" : "center");
        item.setSummary("%s"); item.setOnPreferenceChangeListener((p, value) -> {
            preferences.edit().putInt("subtitle_alignment", "left".equals(value) ? android.view.Gravity.LEFT
                : "right".equals(value) ? android.view.Gravity.RIGHT : android.view.Gravity.CENTER_HORIZONTAL).apply(); return true;
        }); current.addPreference(item);
    }
    private void color(String key, String title, int fallback) {
        Preference item = new Preference(this); item.setKey(key); item.setTitle(title);
        item.setSummary(SubtitleAppearance.colorString(store.integerPreference(key, fallback)));
        item.setOnPreferenceClickListener(p -> {
            final String[] names = {"White", "Yellow", "Green", "Cyan", "Pink", "Black", "Custom color"};
            final int[] colors = {Color.WHITE, Color.YELLOW, Color.GREEN, Color.CYAN, 0xFFFF80AB, Color.BLACK};
            new AlertDialog.Builder(this).setTitle(title).setItems(names, (dialog, index) -> {
                if (index < colors.length) {
                    preferences.edit().putInt(key, colors[index]).apply(); item.setSummary(SubtitleAppearance.colorString(colors[index]));
                } else Ui.input(this, "Color (#RRGGBB or #AARRGGBB)", SubtitleAppearance.colorString(store.integerPreference(key, fallback)), InputType.TYPE_CLASS_TEXT,
                    input -> { try {
                        int selected = Color.parseColor(input); preferences.edit().putInt(key, selected).apply(); item.setSummary(SubtitleAppearance.colorString(selected));
                    } catch (IllegalArgumentException e) { Ui.message(this, "Enter a color such as #FFFFFF or #88000000"); } });
            }).setNegativeButton("Cancel", null).show(); return true;
        }); current.addPreference(item);
    }
    private void outlineThickness() {
        Preference item = new Preference(this); item.setTitle("Subtitle outline thickness (%)");
        item.setSummary(Float.toString(store.floatPreference("subtitle_border_thickness", 0.08f) * 100));
        item.setOnPreferenceClickListener(p -> {
            Ui.input(this, "Subtitle outline thickness (%)", Float.toString(store.floatPreference("subtitle_border_thickness", 0.08f) * 100),
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, input -> { try {
                    float value = Float.parseFloat(input);
                    if (Float.isNaN(value) || Float.isInfinite(value) || value < 5 || value > 30) { Ui.message(this, "Enter a value from 5 to 30"); return; }
                    preferences.edit().putFloat("subtitle_border_thickness", value / 100).apply(); item.setSummary(Float.toString(value));
                } catch (NumberFormatException e) { Ui.message(this, "Enter a number"); } }); return true;
        }); current.addPreference(item);
    }
    private void fields() {
        MultiSelectListPreference item = new MultiSelectListPreference(this); item.setKey("library_fields"); item.setTitle("Visible video information");
        item.setEntries(new String[]{"Duration", "Size", "Resolution", "Date", "Type", "Watched state"});
        item.setEntryValues(new String[]{"duration", "size", "resolution", "date", "type", "state"});
        item.setDefaultValue(new HashSet<>(java.util.Arrays.asList("duration", "size"))); current.addPreference(item);
    }
    private void managedFolders(String key, String title, boolean grants) {
        Preference item = new Preference(this); item.setTitle(title); item.setSummary("Tap a folder to remove it from this list");
        item.setOnPreferenceClickListener(p -> {
            ArrayList<String> values = new ArrayList<>(preferences.getStringSet(key, Collections.<String>emptySet()));
            if (values.isEmpty()) { Ui.message(this, "No folders configured"); return true; }
            new AlertDialog.Builder(this).setTitle(title).setItems(values.toArray(new String[0]), (dialog, index) -> {
                synchronized(DirectoryRenameJournal.LOCK) {
                if(new DirectoryMutationGuard(this).blocksPathPreference(key)){Ui.message(this,"Finish folder recovery before changing folders");return;}
                String removed = values.get(index); Set<String> remaining = new HashSet<>(values); remaining.remove(removed);
                preferences.edit().putStringSet(key, remaining).apply();
                if (grants) try { getContentResolver().releasePersistableUriPermission(Uri.parse(removed), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION); }
                catch (SecurityException ignored) { }
                Ui.message(this, "Folder removed");
                }
            }).setNegativeButton("Cancel", null).show(); return true;
        }); current.addPreference(item);
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_IMPORT_SETTINGS && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri picked = data.getData();
            new AlertDialog.Builder(this)
                .setTitle("Import settings?")
                .setMessage("Replace current app settings with the selected backup?\n\nYour media files and playback history are kept.")
                .setPositiveButton("Import", (d, w) -> {
                    try {
                        int count = SettingsBackup.importFromUri(this, picked);
                        Ui.message(this, "Imported " + count + " settings");
                        recreate();
                    } catch (Exception ex) {
                        Ui.message(this, "Could not import settings: " + ex.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
        }
    }

    private void showTextPreviewDialog(String title, String text) {
        TextView body = Ui.text(this, text == null ? "" : text, 12, Ui.dialogTextColor(this));
        body.setTypeface(Typeface.MONOSPACE);
        body.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFocusable(true);
        scroll.addView(body);
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show();
    }

    private void showImportSettingsDialog() {
        java.util.List<java.io.File> backups = SettingsBackup.listLocalBackups(this);
        android.content.Intent picker = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE)
            .setType("*/*");
        boolean canPick = picker.resolveActivity(getPackageManager()) != null;
        if (backups.isEmpty()) {
            if (canPick) {
                startActivityForResult(picker, REQUEST_IMPORT_SETTINGS);
            } else {
                new AlertDialog.Builder(this)
                    .setTitle("No backups found")
                    .setMessage("Place an mpvTV settings .json file in Downloads/mpvTV-Settings/ first.")
                    .setPositiveButton("OK", null)
                    .show();
            }
            return;
        }
        java.util.List<String> labels = new ArrayList<>();
        for (java.io.File f : backups) labels.add(f.getName());
        if (canPick) labels.add("Choose another file…");
        new AlertDialog.Builder(this)
            .setTitle("Import settings")
            .setItems(labels.toArray(new String[0]), (d, which) -> {
                if (which < backups.size()) {
                    confirmAndImportFile(backups.get(which));
                } else {
                    startActivityForResult(picker, REQUEST_IMPORT_SETTINGS);
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void confirmAndImportFile(java.io.File file) {
        new AlertDialog.Builder(this)
            .setTitle("Import settings?")
            .setMessage("Replace current app settings with:\n" + file.getName()
                + "\n\nYour media files and playback history are kept.")
            .setPositiveButton("Import", (d, w) -> {
                try {
                    int count = SettingsBackup.importFromFile(this, file);
                    Ui.message(this, "Imported " + count + " settings");
                    recreate();
                } catch (Exception ex) {
                    Ui.message(this, "Could not import settings: " + ex.getMessage());
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showDiagnosticLogDialog() {
        new Thread(() -> {
            String full = io.github.kvelzer.mpvtv.core.DiagnosticLog.buildReport(this);
            final String preview = full.length() > 32768
                ? "[... showing last 32 KiB ...]\n" + full.substring(full.length() - 32768)
                : full;
            runOnUiThread(() -> {
                android.widget.ScrollView scroll = new android.widget.ScrollView(this);
                android.widget.TextView body = new android.widget.TextView(this);
                body.setTypeface(android.graphics.Typeface.MONOSPACE);
                body.setTextSize(11);
                body.setTextColor(Ui.dialogTextColor(this));
                body.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
                body.setText(preview);
                body.setTextIsSelectable(true);
                scroll.addView(body);
                new AlertDialog.Builder(this)
                    .setTitle("Diagnostic log")
                    .setView(scroll)
                    .setPositiveButton("Close", null)
                    .show();
            });
        }, "mpvtv-view-log").start();
    }
}
