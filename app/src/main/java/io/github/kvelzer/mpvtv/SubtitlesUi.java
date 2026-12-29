// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import io.github.kvelzer.mpvtv.core.Cancellation;
import io.github.kvelzer.mpvtv.core.PlaybackStateStore;
import io.github.kvelzer.mpvtv.core.SubtitleRepository;
import io.github.kvelzer.mpvtv.core.SubtitleSearchProvider;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Online subtitle UI with caller-owned lifecycle; local playback does not depend on this helper. */
public final class SubtitlesUi {
    public interface Callback { void onSubtitle(Uri uri); }
    private SubtitlesUi() { }
    public static Session show(Activity activity, Uri mediaUri, String title, Callback callback) {
        Session session = new Session(activity, mediaUri, callback); session.showQuery(title); return session;
    }
    private static void showDialog(AlertDialog dialog) {
        dialog.show();
        if (dialog.getWindow() != null)
            Ui.applySystemBarInsets(dialog.getWindow().getDecorView(), false, false, true);
    }
    public static final class Session implements AutoCloseable {
        private final WeakReference<Activity> activity;
        private final Context context;
        private final Uri mediaUri;
        private final PlaybackStateStore store;
        private volatile Callback callback;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private volatile Cancellation active = new Cancellation();
        private volatile Future<?> task;
        private volatile boolean closed;
        private AlertDialog queryDialog, resultsDialog, progressDialog;
        Session(Activity activity, Uri mediaUri, Callback callback) {
            this.activity = new WeakReference<>(activity); this.context = activity.getApplicationContext();
            this.mediaUri = mediaUri; this.callback = callback; this.store = new PlaybackStateStore(context);
        }
        private Activity liveActivity() {
            Activity current = activity.get();
            return closed || current == null || current.isFinishing() || current.isDestroyed() ? null : current;
        }
        private static void openSubtitleSettings(Activity current) {
            if (current instanceof PlayerActivity) {
                ((PlayerActivity) current).openSettings("Subtitles");
            } else {
                current.startActivity(new Intent(current, SettingsActivity.class).putExtra("section", "Subtitles"));
            }
        }
        private void showQuery(String title) {
            Activity current = liveActivity(); if (current == null) { cancel(); return; }
            SharedPreferences preferences = store.preferences();
            String kindName = preferences.getString("subtitle_provider_kind", "OPENSUBTITLES_REST");
            boolean openSubtitles = "OPENSUBTITLES_REST".equals(kindName);
            boolean missingConfig = openSubtitles
                    ? preferences.getString("subtitle_provider_api_key", "").trim().isEmpty()
                    : preferences.getString("subtitle_provider_url", "").trim().isEmpty();
            if (missingConfig) {
                queryDialog = new AlertDialog.Builder(current).setTitle("Online subtitles")
                        .setMessage(openSubtitles
                                ? "Enter your OpenSubtitles REST API key (and optional account login) in Settings."
                                : "Choose your subtitle service and account details in Settings.")
                        .setPositiveButton("Settings", (dialog, which) -> { openSubtitleSettings(current); cancel(); })
                        .setNegativeButton("Cancel", (dialog, which) -> cancel()).setOnCancelListener(dialog -> cancel()).create();
                showDialog(queryDialog); return;
            }
            LinearLayout panel = new LinearLayout(current); panel.setOrientation(LinearLayout.VERTICAL);
            int padding = Ui.dp(current, 20); panel.setPadding(padding, padding / 2, padding, 0);
            final EditText query = new EditText(current); query.setSingleLine(true); query.setHint("Video title");
            query.setText(cleanTitle(title)); panel.addView(query);
            final EditText language = new EditText(current); language.setSingleLine(true); language.setHint("Languages (en,es)");
            language.setText(preferences.getString("subtitle_provider_language", Locale.getDefault().getLanguage())); panel.addView(language);
            queryDialog = new AlertDialog.Builder(current).setTitle("Search subtitles").setView(panel)
                    .setPositiveButton("Search", null).setNeutralButton("Recent searches", null)
                    .setNegativeButton("Cancel", (dialog, which) -> cancel()).setOnCancelListener(dialog -> cancel()).create();
            queryDialog.setOnShowListener(dialog -> {
                queryDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                    String text = query.getText().toString().trim();
                    if (text.isEmpty()) { query.setError("Enter a title"); return; }
                    String languages = language.getText().toString().trim();
                    store.recordHistory("subtitle_query_history", text);
                    preferences.edit().putString("subtitle_provider_language", languages).apply();
                    queryDialog.dismiss(); search(text, languages);
                });
                queryDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                    List<String> recent = store.history("subtitle_query_history");
                    if (recent.isEmpty()) { Ui.message(current, "No recent searches"); return; }
                    showDialog(new AlertDialog.Builder(current).setTitle("Recent searches").setItems(recent.toArray(new String[0]),
                            (d, index) -> query.setText(recent.get(index))).setNegativeButton("Cancel", null).create());
                });
            }); showDialog(queryDialog);
        }
        private SubtitleSearchProvider.Config config() {
            final SharedPreferences prefs = store.preferences(); SubtitleSearchProvider.Config config = new SubtitleSearchProvider.Config();
            try { config.kind = SubtitleSearchProvider.Kind.valueOf(prefs.getString("subtitle_provider_kind", "OPENSUBTITLES_REST")); }
            catch (IllegalArgumentException ignored) { config.kind = SubtitleSearchProvider.Kind.OPENSUBTITLES_REST; }
            config.endpoint = prefs.getString("subtitle_provider_url", "").trim();
            if (config.endpoint.isEmpty() && config.kind == SubtitleSearchProvider.Kind.OPENSUBTITLES_REST)
                config.endpoint = SubtitleSearchProvider.DEFAULT_OPENSUBTITLES_ENDPOINT;
            config.apiKey = prefs.getString("subtitle_provider_api_key", "").trim();
            config.bearerToken = prefs.getString("subtitle_provider_token", "").trim();
            config.username = prefs.getString("subtitle_provider_username", "").trim();
            config.password = prefs.getString("subtitle_provider_password", "");
            config.baseUrl = prefs.getString("subtitle_provider_base_url", "").trim();
            config.anonymousDownloads = prefs.getBoolean("subtitle_provider_anonymous", false);
            config.apiKeyHeader = prefs.getString("subtitle_provider_key_header", "Api-Key");
            config.sessionListener = session -> {
                SharedPreferences.Editor edit = prefs.edit().putString("subtitle_provider_token", session.token);
                if (session.baseUrl != null && !session.baseUrl.isEmpty())
                    edit.putString("subtitle_provider_base_url", session.baseUrl);
                else
                    edit.remove("subtitle_provider_base_url");
                edit.apply();
            };
            config.downloadDir = new File(context.getFilesDir(), "downloaded-subtitles"); return config;
        }
        private void search(String query, String language) {
            showProgress("Searching subtitles…");
            final Cancellation token = active = new Cancellation();
            final SubtitleSearchProvider provider = new SubtitleSearchProvider(config());
            task = worker.submit(() -> {
                try {
                    String hash = null; long size = 0;
                    if (mediaUri != null && "file".equals(mediaUri.getScheme())) {
                        File file = new File(mediaUri.getPath()); size = file.length();
                        try { if (file.isFile()) hash = SubtitleSearchProvider.movieHash(file, token); }
                        catch (java.io.IOException ignored) { token.check(); }
                    }
                    List<SubtitleSearchProvider.Result> results = provider.search(query, language, hash, size, token);
                    main.post(() -> { if (liveActivity() == null || token.isCancelled()) return; dismissProgress(); results(provider, results); });
                } catch (Exception e) { error(token, e); }
            });
        }
        private void results(SubtitleSearchProvider provider, List<SubtitleSearchProvider.Result> results) {
            Activity current = liveActivity(); if (current == null) return;
            if (results.isEmpty()) { Ui.message(current, "No matching subtitles found"); cancel(); return; }
            String[] labels = new String[results.size()];
            for (int i = 0; i < labels.length; i++) {
                SubtitleSearchProvider.Result result = results.get(i);
                labels[i] = result.toString() + (result.hashMatch ? " · file match" : "") + (result.hearingImpaired ? " · hearing impaired" : "");
            }
            resultsDialog = new AlertDialog.Builder(current).setTitle("Choose subtitle").setItems(labels,
                    (dialog, which) -> download(provider, results.get(which))).setNegativeButton("Cancel", (dialog, which) -> cancel())
                    .setOnCancelListener(dialog -> cancel()).create();
            showDialog(resultsDialog);
        }
        private void download(SubtitleSearchProvider provider, SubtitleSearchProvider.Result result) {
            showProgress("Downloading subtitle…"); final Cancellation token = active = new Cancellation();
            task = worker.submit(() -> {
                try {
                    File file = provider.download(result, token);
                    // Validate independent text formats before attaching; native format dispatch remains engine-owned.
                    try { new SubtitleRepository(context).read(Uri.fromFile(file), store.preferences().getString("subtitle_encoding", ""), 25, token); }
                    catch (Exception e) { file.delete(); throw e; }
                    main.post(() -> {
                        if (liveActivity() == null || token.isCancelled()) return;
                        dismissProgress(); Callback complete = callback;
                        if (complete != null) complete.onSubtitle(Uri.fromFile(file)); cancel();
                    });
                } catch (Exception e) { error(token, e); }
            });
        }
        private void showProgress(String message) {
            Activity current = liveActivity(); if (current == null) return;
            dismissProgress(); LinearLayout panel = new LinearLayout(current); panel.setOrientation(LinearLayout.HORIZONTAL);
            panel.setGravity(android.view.Gravity.CENTER_VERTICAL); int padding = Ui.dp(current, 20); panel.setPadding(padding, padding, padding, padding);
            panel.addView(new ProgressBar(current), new LinearLayout.LayoutParams(Ui.dp(current, 40), Ui.dp(current, 40)));
            TextView label = Ui.text(current, message, 16, Ui.dialogTextColor(current)); label.setPadding(padding, 0, 0, 0); panel.addView(label);
            progressDialog = new AlertDialog.Builder(current).setView(panel).setNegativeButton("Cancel", (dialog, which) -> cancel())
                    .setOnCancelListener(dialog -> cancel()).create();
            showDialog(progressDialog); progressDialog.setCanceledOnTouchOutside(false);
        }
        private void dismissProgress() { if (progressDialog != null) { progressDialog.dismiss(); progressDialog = null; } }
        private void error(Cancellation token, Exception error) {
            main.post(() -> {
                Activity current = liveActivity(); if (current == null || token.isCancelled()) return;
                dismissProgress(); String message;
                if (error instanceof SubtitleSearchProvider.ProviderException) {
                    SubtitleSearchProvider.ProviderException provider = (SubtitleSearchProvider.ProviderException) error;
                    switch (provider.error) {
                        case CONFIGURATION: message = "Check your subtitle service URL, provider type and API key in Settings."; break;
                        case AUTHORIZATION: {
                            boolean anon = store.preferences().getBoolean("subtitle_provider_anonymous", false)
                                && "OPENSUBTITLES_REST".equals(store.preferences().getString("subtitle_provider_kind", "OPENSUBTITLES_REST"));
                            message = anon
                                ? "Anonymous request was rejected. Check your API key, enable 'Allow anonymous downloads' or 'Under dev' on your OpenSubtitles API consumer, or turn off Anonymous mode and sign in."
                                : "The service did not accept your API key or account credentials. Check your API key and sign in under Settings.";
                            break;
                        }
                        case LIMIT: message = "The subtitle service download or request limit has been reached."; break;
                        case NOT_FOUND: message = "This subtitle is no longer available."; break;
                        case WRITE: message = "The downloaded subtitle could not be saved."; break;
                        case CANCELLED: cancel(); return;
                        case RESPONSE: message = "The subtitle service returned an unsupported response."; break;
                        default: message = "Subtitle service connection failed. Local playback and subtitles remain available.";
                    }
                } else message = error.getMessage() == null ? "Unable to open downloaded subtitle" : error.getMessage();
                resultsDialog = new AlertDialog.Builder(current).setTitle("Subtitle search").setMessage(message)
                        .setPositiveButton("OK", (dialog, which) -> cancel()).setNeutralButton("Settings", (dialog, which) -> { openSubtitleSettings(current); cancel(); })
                        .setOnCancelListener(dialog -> cancel()).create();
                showDialog(resultsDialog); worker.shutdown();
            });
        }
        public void cancel() {
            if (closed) return; closed = true; active.cancel(); Future<?> current = task; if (current != null) current.cancel(true); worker.shutdownNow(); callback = null;
            main.post(() -> { dismissProgress(); if (queryDialog != null) { queryDialog.dismiss(); queryDialog = null; }
                if (resultsDialog != null) { resultsDialog.dismiss(); resultsDialog = null; } });
        }
        @Override public void close() { cancel(); }
    }
    static String cleanTitle(String title) {
        if (title == null) return "";
        int dot = title.lastIndexOf('.');
        if (dot > 0 && title.length() - dot <= 5) title = title.substring(0, dot);
        return title.replace('_', ' ').replace('.', ' ').trim();
    }
}
