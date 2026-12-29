// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.widget.*;
import java.io.*;
import java.util.*;

/** Offline access to authentic project and dependency notices packaged with the app. */
public final class LicenseActivity extends Activity {
  private static final String ROOT = "licenses";
  private static final String STATE_PATH = "license_document_path";
  private static final String STATE_LIST_POSITION = "license_list_position";
  private static final String STATE_LIST_TOP = "license_list_top";
  private static final String STATE_SCROLL_Y = "license_scroll_y";
  private String current = ROOT;
  private ListView directoryList;
  private ScrollView documentScroll;
  private int restoreListPosition = -1, restoreListTop, restoreScrollY = -1;
  private final ArrayDeque<Integer> listPositions = new ArrayDeque<>();

  @Override
  public void onCreate(Bundle saved) {
    Ui.applyAppTheme(this);
    super.onCreate(saved);
    if (saved != null) {
      String restored = saved.getString(STATE_PATH, "");
      if (isRestorablePath(restored)) {
        current = restored;
        restoreListPosition = saved.getInt(STATE_LIST_POSITION, -1);
        restoreListTop = saved.getInt(STATE_LIST_TOP, 0);
        restoreScrollY = saved.getInt(STATE_SCROLL_Y, -1);
      }
    }
    showDirectory(current);
  }
  private boolean isRestorablePath(String path) {
    if (path == null || path.isEmpty() || path.startsWith("/")
        || !(path.equals(ROOT) || path.startsWith(ROOT + "/"))) return false;
    for (String segment : path.split("/", -1))
      if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) return false;
    try {
      String[] files = getAssets().list(path);
      if (files != null && files.length > 0) return true;
      try (InputStream input = getAssets().open(path)) {
        return true;
      }
    } catch (IOException ex) {
      return false;
    }
  }
  private void showDirectory(String path) {
    try {
      String[] files = getAssets().list(path);
      if (files == null || files.length == 0) {
        showText(path);
        return;
      }
      Arrays.sort(files);
      boolean tv = Ui.isTelevision(this);
      LinearLayout panel = new LinearLayout(this);
      panel.setOrientation(LinearLayout.VERTICAL);
      panel.setBackgroundColor(Ui.bgColor(this));
      if (tv) panel.setPadding(Ui.tvOverscanH(this), Ui.tvOverscanV(this), Ui.tvOverscanH(this), Ui.tvOverscanV(this));
      TextView title = Ui.text(this, "Open source licenses", 20, Ui.textPrimary(this));
      title.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
      panel.addView(title);
      ListView list = new ListView(this);
      if (tv) {
        list.setSelector(Ui.focusDrawable(this, 6, 0x00000000));
        list.setDrawSelectorOnTop(true);
      }
      list.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, files));
      list.setOnItemClickListener((parent, view, position, id) -> {
        listPositions.push(position);
        showDirectory(path + "/" + files[position]);
      });
      panel.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
      setContentView(panel);
      Ui.applySystemBarInsets(panel, true, true, true);
      current = path;
      directoryList = list;
      documentScroll = null;
      if (restoreListPosition >= 0) {
        final int position = restoreListPosition, top = restoreListTop;
        restoreListPosition = -1;
        list.post(() -> {
          if (directoryList == list && path.equals(current)) {
            list.setSelectionFromTop(position, top);
            list.requestFocus();
          }
        });
      } else {
        list.post(list::requestFocus);
      }
    } catch (IOException ex) {
      Ui.message(this, "License document is unavailable");
    }
  }
  private void showText(String path) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (InputStream input = getAssets().open(path)) {
      byte[] buffer = new byte[8192];
      int count;
      while ((count = input.read(buffer)) >= 0) {
        if (bytes.size() + count > 4 * 1024 * 1024)
          throw new IOException("Document size limit");
        bytes.write(buffer, 0, count);
      }
    }
    boolean tv = Ui.isTelevision(this);
    ScrollView scroll = new ScrollView(this);
    scroll.setBackgroundColor(Ui.bgColor(this));
    scroll.setFocusable(true);
    if (tv) scroll.setPadding(Ui.tvOverscanH(this), Ui.tvOverscanV(this), Ui.tvOverscanH(this), Ui.tvOverscanV(this));
    TextView text = Ui.text(this, bytes.toString("UTF-8"), 14, Ui.textPrimary(this));
    text.setTextIsSelectable(!tv);
    text.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
    scroll.addView(text);
    setContentView(scroll);
    Ui.applySystemBarInsets(scroll, true, true, true);
    current = path;
    directoryList = null;
    documentScroll = scroll;
    if (restoreScrollY >= 0) {
      final int scrollY = restoreScrollY;
      restoreScrollY = -1;
      scroll.post(() -> {
        if (documentScroll == scroll && path.equals(current)) scroll.scrollTo(0, scrollY);
        scroll.requestFocus();
      });
    } else {
      scroll.post(scroll::requestFocus);
    }
  }
  @Override
  public void onSaveInstanceState(Bundle out) {
    out.putString(STATE_PATH, current);
    if (directoryList != null) {
      out.putInt(STATE_LIST_POSITION, directoryList.getFirstVisiblePosition());
      android.view.View first = directoryList.getChildAt(0);
      out.putInt(STATE_LIST_TOP, first == null ? 0 : first.getTop());
    }
    if (documentScroll != null) out.putInt(STATE_SCROLL_Y, documentScroll.getScrollY());
    super.onSaveInstanceState(out);
  }
  @Override
  public void onBackPressed() {
    if (current == null || current.isEmpty() || ROOT.equals(current)) {
      super.onBackPressed();
      return;
    }
    int parent = current.lastIndexOf('/');
    if (!listPositions.isEmpty()) {
      restoreListPosition = listPositions.pop();
      restoreListTop = 0;
    }
    showDirectory(parent > 0 ? current.substring(0, parent) : ROOT);
  }
}
