// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import io.github.kvelzer.mpvtv.core.Cancellation;
import io.github.kvelzer.mpvtv.core.NetworkBrowseCoordinator;
import io.github.kvelzer.mpvtv.core.NetworkShareStore;
import io.github.kvelzer.mpvtv.core.Smb2Client;
import io.github.kvelzer.mpvtv.core.SubtitleRepository;
import io.github.kvelzer.mpvtv.core.WebDavClient;
import io.github.kvelzer.mpvtv.player.SmbStreamProxy;

/** D-pad and touch browser for user-configured SMB (v2/v3) and WebDAV network shares. */
public final class NetworkSharesUi {
  private static final NetworkBrowseCoordinator COORDINATOR = new NetworkBrowseCoordinator();

  private NetworkSharesUi() {}

  public static void show(final Activity activity, final SharedPreferences prefs) {
    if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
    final List<NetworkShareStore.Share> shares = NetworkShareStore.load(prefs);
    AlertDialog.Builder builder = new AlertDialog.Builder(activity)
        .setTitle("Network shares (SMB / WebDAV)")
        .setPositiveButton("Add SMB", (d, w) -> showEditor(activity, prefs, NetworkShareStore.PROTO_SMB, null))
        .setNeutralButton("Add WebDAV", (d, w) -> showEditor(activity, prefs, NetworkShareStore.PROTO_WEBDAV, null))
        .setNegativeButton("Close", null);
    if (shares.isEmpty()) {
      builder.setMessage("No SMB or WebDAV shares added yet.\n\nAdd a local NAS, PC share, or WebDAV server to browse and stream directly.");
    } else {
      String[] labels = new String[shares.size() + 1];
      for (int i = 0; i < shares.size(); i++) {
        NetworkShareStore.Share s = shares.get(i);
        labels[i] = s.name + "\n" + s.summary();
      }
      labels[shares.size()] = "⚙ Edit or remove a share…";
      builder.setItems(labels, (d, which) -> {
        if (which == shares.size()) {
          showManageShares(activity, prefs, shares);
        } else {
          openShare(activity, prefs, shares.get(which));
        }
      });
    }
    builder.show();
  }

  private static void showManageShares(final Activity activity, final SharedPreferences prefs,
                                       final List<NetworkShareStore.Share> shares) {
    String[] labels = new String[shares.size()];
    for (int i = 0; i < shares.size(); i++) labels[i] = shares.get(i).name + " (" + shares.get(i).protocol + ")";
    new AlertDialog.Builder(activity)
        .setTitle("Edit or remove share")
        .setItems(labels, (d, which) -> {
          final NetworkShareStore.Share chosen = shares.get(which);
          new AlertDialog.Builder(activity)
              .setTitle(chosen.name)
              .setItems(new String[] {"Edit", "Remove"}, (d2, act) -> {
                if (act == 0) {
                  showEditor(activity, prefs, chosen.protocol, chosen);
                } else {
                  NetworkShareStore.remove(prefs, chosen.id);
                  Ui.message(activity, "Removed " + chosen.name);
                  show(activity, prefs);
                }
              })
              .setNegativeButton("Cancel", null)
              .show();
        })
        .setNegativeButton("Back", (d, w) -> show(activity, prefs))
        .show();
  }

  private static void showEditor(final Activity activity, final SharedPreferences prefs,
                                 final String protocol, final NetworkShareStore.Share existing) {
    final boolean isDav = NetworkShareStore.PROTO_WEBDAV.equals(protocol);
    LinearLayout panel = new LinearLayout(activity);
    panel.setOrientation(LinearLayout.VERTICAL);
    int pad = Ui.dp(activity, 20);
    panel.setPadding(pad, Ui.dp(activity, 12), pad, Ui.dp(activity, 8));

    final EditText nameField = field(activity, panel, "Display name (optional)",
        existing == null ? "" : existing.name, InputType.TYPE_CLASS_TEXT);
    final EditText hostField = field(activity, panel, isDav ? "Host or IP (e.g. nas.local)" : "Host or IP (e.g. 192.168.1.10)",
        existing == null ? "" : existing.host, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    final CheckBox httpsBox = new CheckBox(activity);
    httpsBox.setText("Use HTTPS (TLS)");
    httpsBox.setChecked(existing != null ? existing.useHttps : true);
    if (isDav) panel.addView(httpsBox);
    final EditText portField = field(activity, panel,
        "Port (blank = " + NetworkShareStore.Share.defaultPort(protocol, httpsBox.isChecked()) + ")",
        existing == null ? "" : Integer.toString(existing.port), InputType.TYPE_CLASS_NUMBER);
    final EditText pathField = field(activity, panel,
        isDav ? "Base path (e.g. /dav/)" : "Share name (blank to list shares)",
        existing == null ? "" : existing.path, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    final EditText userField = field(activity, panel, "Username (blank for Guest/Anonymous)",
        existing == null ? "" : existing.username, InputType.TYPE_CLASS_TEXT);
    final EditText passField = field(activity, panel, "Password",
        existing == null ? "" : existing.password, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    final EditText domainField = isDav ? null : field(activity, panel, "Domain / Workgroup (optional)",
        existing == null ? "" : existing.domain, InputType.TYPE_CLASS_TEXT);

    ScrollView scroll = new ScrollView(activity);
    scroll.addView(panel);
    final AlertDialog dialog = new AlertDialog.Builder(activity)
        .setTitle((existing == null ? "Add " : "Edit ") + (isDav ? "WebDAV server" : "SMB share"))
        .setView(scroll)
        .setPositiveButton("Save", null)
        .setNegativeButton("Cancel", (d, w) -> show(activity, prefs))
        .create();
    dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
      String rawHost = hostField.getText().toString().trim();
      if (rawHost.isEmpty()) {
        hostField.setError("Enter host or IP");
        return;
      }
      boolean useHttps = isDav && httpsBox.isChecked();
      String pathVal = pathField.getText().toString().trim();
      // Convenience: if user pasted a full http(s):// or smb:// URL into host, split it cleanly.
      if (rawHost.startsWith("https://") || rawHost.startsWith("http://") || rawHost.startsWith("smb://")) {
        try {
          boolean parsedHttps = rawHost.startsWith("https://");
          String normalized = rawHost.startsWith("smb://") ? ("http://" + rawHost.substring(6)) : rawHost;
          java.net.URL parsed = new java.net.URL(normalized);
          rawHost = parsed.getHost();
          if (isDav) useHttps = parsedHttps;
          if (portField.getText().toString().trim().isEmpty() && parsed.getPort() > 0)
            portField.setText(Integer.toString(parsed.getPort()));
          if (pathVal.isEmpty() && parsed.getPath() != null && !parsed.getPath().isEmpty() && !"/".equals(parsed.getPath()))
            pathVal = parsed.getPath().replaceAll("^/+", "");
        } catch (Exception ignored) { }
      }
      int port = NetworkShareStore.Share.defaultPort(protocol, useHttps);
      String portText = portField.getText().toString().trim();
      if (!portText.isEmpty()) {
        try { port = Integer.parseInt(portText); }
        catch (NumberFormatException ex) { portField.setError("Invalid port"); return; }
      }
      NetworkShareStore.Share saved = new NetworkShareStore.Share(
          existing == null ? null : existing.id,
          nameField.getText().toString(),
          protocol,
          rawHost,
          port,
          pathVal,
          userField.getText().toString(),
          passField.getText().toString(),
          domainField == null ? "" : domainField.getText().toString(),
          useHttps);
      NetworkShareStore.upsert(prefs, saved);
      dialog.dismiss();
      openShare(activity, prefs, saved);
    }));
    dialog.show();
  }

  private static EditText field(Activity activity, LinearLayout parent, String hint, String value, int inputType) {
    EditText et = new EditText(activity);
    et.setSingleLine(true);
    et.setHint(hint);
    et.setText(value);
    et.setInputType(inputType);
    parent.addView(et, new LinearLayout.LayoutParams(-1, -2));
    return et;
  }

  private static void openShare(Activity activity, SharedPreferences prefs, NetworkShareStore.Share share) {
    if (NetworkShareStore.PROTO_WEBDAV.equals(share.protocol)) {
      String base = WebDavClient.buildBaseUrl(share);
      browseWebDav(activity, prefs, share, base, share.name, new ArrayDeque<String>());
    } else {
      String cleanShare = share.path == null ? "" : share.path.replace('/', '\\').replaceAll("^\\\\+|\\\\+$", "");
      if (cleanShare.isEmpty()) {
        browseSmbShares(activity, prefs, share);
      } else {
        int slash = cleanShare.indexOf('\\');
        String shareName = slash >= 0 ? cleanShare.substring(0, slash) : cleanShare;
        String subPath = slash >= 0 ? cleanShare.substring(slash + 1) : "";
        browseSmbFolder(activity, prefs, share, shareName, subPath, false);
      }
    }
  }

  private static AlertDialog showLoading(Activity activity, String message, final Runnable onCancel) {
    LinearLayout panel = new LinearLayout(activity);
    panel.setOrientation(LinearLayout.HORIZONTAL);
    panel.setGravity(Gravity.CENTER_VERTICAL);
    int pad = Ui.dp(activity, 20);
    panel.setPadding(pad, pad, pad, pad);
    panel.addView(new ProgressBar(activity), new LinearLayout.LayoutParams(Ui.dp(activity, 36), Ui.dp(activity, 36)));
    TextView tv = Ui.text(activity, message, 15, Ui.dialogTextColor(activity));
    tv.setPadding(Ui.dp(activity, 16), 0, 0, 0);
    panel.addView(tv);
    AlertDialog d = new AlertDialog.Builder(activity).setView(panel).setCancelable(true).create();
    if (onCancel != null) {
      d.setOnCancelListener(dialog -> onCancel.run());
    }
    d.show();
    return d;
  }

  private static void dismissProgress(final Activity activity, final AlertDialog progress) {
    activity.runOnUiThread(() -> {
      if (progress.isShowing()) progress.dismiss();
    });
  }

  private static void browseSmbShares(final Activity activity, final SharedPreferences prefs,
                                      final NetworkShareStore.Share share) {
    final Smb2Client.CancelToken cancelToken = new Smb2Client.CancelToken();
    final AtomicReference<Smb2Client> activeClient = new AtomicReference<>();
    final NetworkBrowseCoordinator.BrowseHandle handle = COORDINATOR.begin(new Runnable() {
      @Override public void run() {
        cancelToken.cancel();
        Smb2Client c = activeClient.get();
        if (c != null) c.abort();
      }
    });
    final AlertDialog progress = showLoading(activity, "Connecting to " + share.host + "…",
        handle::cancelByDialog);
    COORDINATOR.submit(handle, () -> {
      try {
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        List<Smb2Client.Entry> found;
        try (Smb2Client client = Smb2Client.connect(share, cancelToken)) {
          activeClient.set(client);
          if (!handle.isCurrent()) { client.abort(); dismissProgress(activity, progress); return; }
          found = client.listShares();
        } finally {
          activeClient.set(null);
        }
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final List<Smb2Client.Entry> shares = found;
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (!handle.isCurrent() || activity.isFinishing() || activity.isDestroyed()) return;
          if (shares.isEmpty()) {
            Ui.message(activity, "No visible SMB shares found on " + share.host + ". Edit the share to enter a share name directly.");
            show(activity, prefs);
            return;
          }
          String[] labels = new String[shares.size() + 1];
          labels[0] = "⬆ .. (Servers)";
          for (int i = 0; i < shares.size(); i++) labels[i + 1] = "📁 " + shares.get(i).name;
          new AlertDialog.Builder(activity)
              .setTitle("SMB · " + share.name)
              .setItems(labels, (d, which) -> {
                if (which == 0) show(activity, prefs);
                else browseSmbFolder(activity, prefs, share, shares.get(which - 1).name, "", true);
              })
              .setNegativeButton("Close", null)
              .show();
        });
      } catch (Exception ex) {
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final String msg = ex.getMessage() == null ? "SMB connection failed" : ex.getMessage();
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (!handle.isCurrent() || activity.isFinishing() || activity.isDestroyed()) return;
          new AlertDialog.Builder(activity)
              .setTitle("SMB error")
              .setMessage(msg)
              .setPositiveButton("Edit share", (d, w) -> showEditor(activity, prefs, share.protocol, share))
              .setNegativeButton("Back", (d, w) -> show(activity, prefs))
              .show();
        });
      }
    }, () -> {
      if (progress.isShowing()) progress.dismiss();
      if (!activity.isFinishing() && !activity.isDestroyed())
        Ui.message(activity, "Too many pending share requests");
    }, () -> dismissProgress(activity, progress));
  }

  private static void browseSmbFolder(final Activity activity, final SharedPreferences prefs,
                                      final NetworkShareStore.Share share, final String shareName,
                                      final String subPath, final boolean canGoToShareList) {
    final Smb2Client.CancelToken cancelToken = new Smb2Client.CancelToken();
    final AtomicReference<Smb2Client> activeClient = new AtomicReference<>();
    final NetworkBrowseCoordinator.BrowseHandle handle = COORDINATOR.begin(new Runnable() {
      @Override public void run() {
        cancelToken.cancel();
        Smb2Client c = activeClient.get();
        if (c != null) c.abort();
      }
    });
    final AlertDialog progress = showLoading(activity, "Loading " + (subPath.isEmpty() ? shareName : subPath) + "…",
        handle::cancelByDialog);
    COORDINATOR.submit(handle, () -> {
      try {
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        List<Smb2Client.Entry> entries;
        try (Smb2Client client = Smb2Client.connect(share, cancelToken)) {
          activeClient.set(client);
          if (!handle.isCurrent()) { client.abort(); dismissProgress(activity, progress); return; }
          entries = client.listDirectory(shareName, subPath);
        } finally {
          activeClient.set(null);
        }
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final List<Smb2Client.Entry> all = entries;
        final List<Smb2Client.Entry> visible = new ArrayList<>();
        for (Smb2Client.Entry e : all) {
          if (e.name.startsWith(".")) continue;
          if (e.directory || isPlayableMedia(e.name)) visible.add(e);
        }
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (!handle.isCurrent() || activity.isFinishing() || activity.isDestroyed()) return;
          String[] labels = new String[visible.size() + 1];
          labels[0] = subPath.isEmpty() ? (canGoToShareList ? "⬆ .. (Shares)" : "⬆ .. (Servers)") : "⬆ ..";
          for (int i = 0; i < visible.size(); i++) {
            Smb2Client.Entry e = visible.get(i);
            labels[i + 1] = e.directory ? ("📁 " + e.name) : (e.name + (e.size > 0 ? "  (" + Ui.size(e.size) + ")" : ""));
          }
          String title = shareName + (subPath.isEmpty() ? "" : " / " + subPath.replace('\\', '/'));
          new AlertDialog.Builder(activity)
              .setTitle(title)
              .setItems(labels, (d, which) -> {
                if (which == 0) {
                  if (subPath.isEmpty()) {
                    if (canGoToShareList) browseSmbShares(activity, prefs, share);
                    else show(activity, prefs);
                  } else {
                    int sep = subPath.lastIndexOf('\\');
                    String parent = sep >= 0 ? subPath.substring(0, sep) : "";
                    browseSmbFolder(activity, prefs, share, shareName, parent, canGoToShareList);
                  }
                  return;
                }
                Smb2Client.Entry chosen = visible.get(which - 1);
                if (chosen.directory) {
                  browseSmbFolder(activity, prefs, share, shareName, chosen.path, canGoToShareList);
                } else {
                  playSmbFile(activity, share, shareName, chosen, all);
                }
              })
              .setNegativeButton("Close", null)
              .show();
        });
      } catch (Exception ex) {
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final String msg = ex.getMessage() == null ? "SMB error" : ex.getMessage();
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (!handle.isCurrent() || activity.isFinishing() || activity.isDestroyed()) return;
          new AlertDialog.Builder(activity)
              .setTitle("SMB error")
              .setMessage(msg)
              .setPositiveButton("Edit share", (d, w) -> showEditor(activity, prefs, share.protocol, share))
              .setNegativeButton("Back", (d, w) -> show(activity, prefs))
              .show();
        });
      }
    }, () -> {
      if (progress.isShowing()) progress.dismiss();
      if (!activity.isFinishing() && !activity.isDestroyed())
        Ui.message(activity, "Too many pending share requests");
    }, () -> dismissProgress(activity, progress));
  }

  private static void playSmbFile(final Activity activity, final NetworkShareStore.Share share,
                                  final String shareName, final Smb2Client.Entry file,
                                  final List<Smb2Client.Entry> siblings) {
    final NetworkBrowseCoordinator.BrowseHandle handle = COORDINATOR.begin(null);
    final AlertDialog progress = showLoading(activity, "Opening " + file.name + "…",
        handle::cancelByDialog);
    COORDINATOR.submit(handle, () -> {
      if (!handle.isCurrent() || activity.isFinishing() || activity.isDestroyed()) {
        dismissProgress(activity, progress);
        return;
      }
      SmbStreamProxy createdProxy = null;
      try {
        final SmbStreamProxy proxy = SmbStreamProxy.startForShareIfCurrent(
            share, shareName,
            () -> handle.isCurrent() && !activity.isFinishing() && !activity.isDestroyed());
        if (proxy == null) {
          dismissProgress(activity, progress);
          return;
        }
        createdProxy = proxy;
        String videoUrl = proxy.register(file.path, file.name);
        ArrayList<String> subUrls = new ArrayList<>();
        String mediaStem = stem(file.name);
        for (Smb2Client.Entry sib : siblings) {
          if (!sib.directory && SubtitleRepository.matches(mediaStem, sib.name)) {
            subUrls.add(proxy.register(sib.path, sib.name));
          }
        }
        final Intent intent = new Intent(activity, PlayerActivity.class)
            .setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse(videoUrl))
            .putExtra("title", file.name)
            .putExtra("decoder", "Auto");
        if (!subUrls.isEmpty()) intent.putExtra("subs", subUrls.toArray(new String[0]));
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (handle.isCurrent() && !activity.isFinishing() && !activity.isDestroyed()) {
            try {
              activity.startActivity(intent);
            } catch (RuntimeException ex) {
              SmbStreamProxy.stopIfActive(proxy);
              Ui.message(activity, "Could not open SMB file");
            }
          } else {
            SmbStreamProxy.stopIfActive(proxy);
          }
        });
      } catch (Exception ex) {
        if (createdProxy != null) SmbStreamProxy.stopIfActive(createdProxy);
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final String msg = ex.getMessage() == null ? "Could not open SMB file" : ex.getMessage();
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (handle.isCurrent() && !activity.isFinishing() && !activity.isDestroyed())
            Ui.message(activity, msg);
        });
      }
    }, () -> {
      if (progress.isShowing()) progress.dismiss();
      if (!activity.isFinishing() && !activity.isDestroyed())
        Ui.message(activity, "Too many pending share requests");
    }, () -> dismissProgress(activity, progress));
  }

  private static void browseWebDav(final Activity activity, final SharedPreferences prefs,
                                   final NetworkShareStore.Share share, final String dirUrl,
                                   final String title, final ArrayDeque<String> parentStack) {
    final Cancellation cancellation = new Cancellation();
    final NetworkBrowseCoordinator.BrowseHandle handle = COORDINATOR.begin(cancellation::cancel);
    final AlertDialog progress = showLoading(activity, "Loading " + title + "…",
        handle::cancelByDialog);
    COORDINATOR.submit(handle, () -> {
      try {
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final List<WebDavClient.Entry> all = WebDavClient.list(share, dirUrl, cancellation);
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final List<WebDavClient.Entry> visible = new ArrayList<>();
        for (WebDavClient.Entry e : all) {
          if (e.name.startsWith(".")) continue;
          if (e.directory || isPlayableMedia(e.name)) visible.add(e);
        }
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (!handle.isCurrent() || activity.isFinishing() || activity.isDestroyed()) return;
          String[] labels = new String[visible.size() + 1];
          labels[0] = parentStack.isEmpty() ? "⬆ .. (Servers)" : "⬆ ..";
          for (int i = 0; i < visible.size(); i++) {
            WebDavClient.Entry e = visible.get(i);
            labels[i + 1] = e.directory ? ("📁 " + e.name) : (e.name + (e.size > 0 ? "  (" + Ui.size(e.size) + ")" : ""));
          }
          new AlertDialog.Builder(activity)
              .setTitle("WebDAV · " + title)
              .setItems(labels, (d, which) -> {
                if (which == 0) {
                  if (parentStack.isEmpty()) {
                    show(activity, prefs);
                  } else {
                    ArrayDeque<String> next = new ArrayDeque<>(parentStack);
                    String prevUrl = next.pop();
                    browseWebDav(activity, prefs, share, prevUrl, share.name, next);
                  }
                  return;
                }
                WebDavClient.Entry chosen = visible.get(which - 1);
                if (chosen.directory) {
                  ArrayDeque<String> next = new ArrayDeque<>(parentStack);
                  next.push(dirUrl);
                  browseWebDav(activity, prefs, share, chosen.url, chosen.name, next);
                } else {
                  playWebDavFile(activity, share, chosen, all);
                }
              })
              .setNegativeButton("Close", null)
              .show();
        });
      } catch (Exception ex) {
        if (!handle.isCurrent()) { dismissProgress(activity, progress); return; }
        final String msg = ex.getMessage() == null ? "WebDAV error" : ex.getMessage();
        activity.runOnUiThread(() -> {
          if (progress.isShowing()) progress.dismiss();
          if (!handle.isCurrent() || activity.isFinishing() || activity.isDestroyed()) return;
          new AlertDialog.Builder(activity)
              .setTitle("WebDAV error")
              .setMessage(msg)
              .setPositiveButton("Edit share", (d, w) -> showEditor(activity, prefs, share.protocol, share))
              .setNegativeButton("Back", (d, w) -> show(activity, prefs))
              .show();
        });
      }
    }, () -> {
      if (progress.isShowing()) progress.dismiss();
      if (!activity.isFinishing() && !activity.isDestroyed())
        Ui.message(activity, "Too many pending share requests");
    }, () -> dismissProgress(activity, progress));
  }

  private static void playWebDavFile(Activity activity, NetworkShareStore.Share share,
                                     WebDavClient.Entry file, List<WebDavClient.Entry> siblings) {
    Intent intent = new Intent(activity, PlayerActivity.class)
        .setAction(Intent.ACTION_VIEW)
        .setData(Uri.parse(file.url))
        .putExtra("title", file.name)
        .putExtra("decoder", "Auto");
    String[] headers = WebDavClient.playbackHeaders(share, file.url);
    if (headers != null) intent.putExtra("headers", headers);
    // RemoteSubtitle fetches sidecar HTTP URLs without custom auth headers; attach only for open WebDAV shares.
    if (headers == null) {
      ArrayList<String> subUrls = new ArrayList<>();
      String mediaStem = stem(file.name);
      for (WebDavClient.Entry sib : siblings) {
        if (!sib.directory && SubtitleRepository.matches(mediaStem, sib.name)) {
          subUrls.add(sib.url);
        }
      }
      if (!subUrls.isEmpty()) intent.putExtra("subs", subUrls.toArray(new String[0]));
    }
    activity.startActivity(intent);
  }

  private static boolean isPlayableMedia(String name) {
    if (name == null) return false;
    int dot = name.lastIndexOf('.');
    if (dot < 0 || dot + 1 >= name.length()) return false;
    String ext = name.substring(dot + 1).toLowerCase(Locale.US);
    return "|mp4|mkv|webm|avi|mov|m4v|ts|m2ts|mts|mpg|mpeg|flv|wmv|3gp|3g2|ogv|vob|rm|rmvb|asf|mxf|divx|mp3|m4a|aac|flac|ogg|opus|wav|ac3|eac3|dts|mka|m3u8|mpd|"
        .contains("|" + ext + "|");
  }

  private static String stem(String name) {
    int dot = name == null ? -1 : name.lastIndexOf('.');
    return name == null ? "" : (dot > 0 ? name.substring(0, dot) : name);
  }
}
