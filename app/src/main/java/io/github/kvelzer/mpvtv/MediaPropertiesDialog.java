// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;
import java.text.NumberFormat;
import java.util.Locale;
import io.github.kvelzer.mpvtv.core.MediaDetails;
import io.github.kvelzer.mpvtv.core.MediaItem;
import io.github.kvelzer.mpvtv.core.PlaybackStateStore;

/** Shared, read-only presentation of immutable metadata; performs no media I/O. */
final class MediaPropertiesDialog {
    private static final String UNKNOWN = "Unknown";
    private static int surfaceColor(Context c) { return Ui.isDarkTheme(c) ? 0xff13101d : 0xffffffff; }
    private static int buttonBgColor(Context c) { return Ui.isDarkTheme(c) ? 0xff251b3d : 0xffede9fe; }
    private static int headingColor(Context c) { return Ui.accentTextColor(c); }
    private static int labelColor(Context c) { return Ui.textSecondary(c); }
    private static int valueColor(Context c) { return Ui.textPrimary(c); }

    static AlertDialog create(Activity context, MediaItem item, MediaDetails details,
            PlaybackStateStore.State state, io.github.kvelzer.mpvtv.core.LibraryFileSnapshot localHeader) {
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(0,Ui.dp(context,8),0,Ui.dp(context,8));
        TableLayout file = section(context, panel, "File");
        MediaDetails.FileInfo info=details.fileInfo;
        String localPath=info!=null?info.path:localHeader!=null?localHeader.path:null;
        if (localPath != null) {
            java.io.File observed=new java.io.File(localPath);
            row(context, file, "File", observed.getName());
            row(context, file, "Location", observed.getParent());
        } else {
            row(context, file, "File", item.name);
            row(context, file, "Path", item.uri.toString());
        }
        long size=info!=null?info.size:localHeader!=null?localHeader.size:item.size;
        long modified=info!=null?info.modifiedMs:localHeader!=null?localHeader.modifiedMs:item.modifiedMs;
        String exact = NumberFormat.getIntegerInstance().format(size) + " bytes";
        row(context, file, "Size", localPath!=null || size>0 ? (size < 1024 ? exact : Formatter.formatShortFileSize(context,size) + " (" + exact + ")") : UNKNOWN);
        row(context, file, "Date", modified > 0 ? DateUtils.formatDateTime(context,modified,21) : UNKNOWN);
        boolean embedded = false;
        for (MediaDetails.Stream stream : details.streams) if ("sub".equals(stream.type)) embedded = true;
        if (embedded) row(context, file, "Subtitle", "Embedded subtitle");
        String[][] tags = {{"description","Description"},{"artist","Artist"},{"album","Album"},{"album_artist","Album artist"},
            {"composer","Composer"},{"performer","Conductor"},{"genre","Genre"},{"date","Year"},
            {"publisher","Publisher"},{"copyright","Copyright"},{"encoded_by","Encoded by"},{"encoder","Encoder"}};
        boolean hasMedia = details.format != null || details.durationMs > 0 || !details.tags.isEmpty()
            || !details.streams.isEmpty() || details.truncated;
        TableLayout media = hasMedia ? section(context, panel, "Media") : null;
        if (media != null) {
            tag(context, media, details, "title", "Title");
            row(context, media, "Format", format(details.format));
            MediaDetails.Stream video = null;
            for (MediaDetails.Stream stream : details.streams) if ("video".equals(stream.type)) { video = stream; break; }
            row(context, media, "Resolution", video != null && video.width > 0 && video.height > 0 ? video.width + " x " + video.height : UNKNOWN);
            row(context, media, "Length", details.durationMs > 0 ? Ui.time(details.durationMs) : UNKNOWN);
            for (String[] tag : tags) tag(context, media, details, tag[0], tag[1]);
        }
        if (state != null) {
            TableLayout history = section(context, panel, "Playback history");
            row(context, history, "Finished", state.finishedMs > 0 ? "Finished" : "Not finished");
            row(context, history, "Last playback time", state.lastWatchMs > 0 ? DateUtils.formatDateTime(context,state.lastWatchMs,21) : "None");
            row(context, history, "Last position", state.positionMs > 0 ? Ui.time(state.positionMs) : "None");
        }
        int index = 0;
        for (MediaDetails.Stream stream : details.streams) {
            TableLayout table = section(context, panel, "Stream #" + (++index));
            row(context, table, "Type", "video".equals(stream.type) ? "Video" : "audio".equals(stream.type) ? "Audio" : "Subtitle");
            if (stream.title != null) row(context, table, "Title", stream.title);
            row(context, table, "Codec", stream.description != null ? stream.description : stream.codec);
            if (!"sub".equals(stream.type) && stream.profile != null && !stream.profile.equalsIgnoreCase("unknown")) row(context, table, "Profile", stream.profile);
            if ("video".equals(stream.type)) {
                row(context, table, "Resolution", stream.width > 0 && stream.height > 0 ? stream.width + " x " + stream.height : UNKNOWN);
                row(context, table, "Frame rate", stream.frameRate > 0 ? decimal(stream.frameRate) : UNKNOWN);
            } else if ("audio".equals(stream.type)) {
                row(context, table, "Sample rate", stream.sampleRate > 0 ? stream.sampleRate + " Hz" : UNKNOWN);
                row(context, table, "Channels", channels(stream));
            }
            if (stream.bitRate > 0) row(context, table, "Bit rate", bitrate(stream.bitRate));
            if (stream.language != null) row(context, table, "Language", language(stream.language));
            for (String[] tag : tags) {
                String value = stream.tags.get(tag[0]);
                if (value != null) row(context, table, tag[1], value);
            }
        }
        if (media != null && details.streams.isEmpty()) row(context, media, "Streams", UNKNOWN);
        if (media != null && details.truncated) row(context, media, "Additional metadata", "Not all fields could be displayed");
        finishSection(context,(TableLayout)panel.getChildAt(panel.getChildCount()-1));
        ScrollView scroll = new ScrollView(context) {
            @Override protected void onMeasure(int width, int height) {
                int limit = Ui.dp(getContext(),440);
                if (View.MeasureSpec.getMode(height) != View.MeasureSpec.UNSPECIFIED)
                    limit = Math.min(limit,View.MeasureSpec.getSize(height));
                super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(limit,View.MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(panel);
        scroll.setFocusable(true);
        LinearLayout content = new LinearLayout(context) {
            @Override protected void onMeasure(int width, int height) {
                Rect visible = new Rect();
                context.getWindow().getDecorView().getWindowVisibleDisplayFrame(visible);
                int available = getResources().getDisplayMetrics().heightPixels;
                if (visible.height() > 0) available = Math.min(available,visible.height());
                int limit = Math.max(0,available - Ui.dp(getContext(),48));
                if (View.MeasureSpec.getMode(height) != View.MeasureSpec.UNSPECIFIED)
                    limit = Math.min(limit,View.MeasureSpec.getSize(height));
                super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(limit,View.MeasureSpec.AT_MOST));
            }
        };
        content.setOrientation(LinearLayout.VERTICAL);
        LinearLayout heading = new LinearLayout(context);
        heading.setPadding(Ui.dp(context,20),Ui.dp(context,18),Ui.dp(context,20),Ui.dp(context,12));
        String title = item.name;
        int extension = title.lastIndexOf('.');
        if (extension > 0) title = title.substring(0,extension);
        TextView titleView = Ui.text(context,title,20,valueColor(context));
        titleView.setTypeface(null,android.graphics.Typeface.BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        heading.addView(titleView,new LinearLayout.LayoutParams(-1,-2));
        content.addView(heading,new LinearLayout.LayoutParams(-1,-2));
        // A weighted body shrinks before the title and real dismiss button.
        LinearLayout.LayoutParams scrolling = new LinearLayout.LayoutParams(-1,0,1);
        scrolling.leftMargin = scrolling.rightMargin = Ui.dp(context,20);
        content.addView(scroll,scrolling);
        LinearLayout footer = new LinearLayout(context);
        footer.setGravity(Gravity.END);
        footer.setPadding(0,Ui.dp(context,8),Ui.dp(context,20),Ui.dp(context,12));
        content.addView(footer,new LinearLayout.LayoutParams(-1,-2));
        AlertDialog dialog = new AlertDialog.Builder(context).setPositiveButton("OK",null).create();
        dialog.setView(content,0,0,0,0);
        dialog.setOnShowListener(shown -> {
            Button okay = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            // Retain the real positive button and its normal dismiss/listener behavior.
            ViewGroup originalParent = (ViewGroup)okay.getParent();
            originalParent.removeView(okay);
            int buttonPanel = context.getResources().getIdentifier("buttonPanel","id","android");
            View nativePanel = dialog.findViewById(buttonPanel);
            if (nativePanel != null) nativePanel.setVisibility(View.GONE);
            okay.setAllCaps(false);
            okay.setTypeface(null,android.graphics.Typeface.BOLD);
            okay.setTextSize(16);
            okay.setLetterSpacing(0);
            okay.setTextColor(headingColor(context));
            okay.setMinWidth(0); okay.setMinimumWidth(0);
            okay.setMinHeight(Ui.dp(context,48));
            okay.setPadding(Ui.dp(context,10),Ui.dp(context,10),Ui.dp(context,10),Ui.dp(context,10));
            okay.setBackground(Ui.focusDrawable(context, 8, buttonBgColor(context)));
            footer.addView(okay,new LinearLayout.LayoutParams(-2,-2));
            GradientDrawable background = new GradientDrawable();
            background.setColor(surfaceColor(context));
            background.setCornerRadius(Ui.dp(context,20));
            dialog.getWindow().setBackgroundDrawable(new InsetDrawable(background,Ui.dp(context,12)));
            android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            int width = Math.min(metrics.widthPixels - Ui.dp(context,20),Ui.dp(context,560));
            dialog.getWindow().setLayout(width,WindowManager.LayoutParams.WRAP_CONTENT);
        });
        return dialog;
    }
    private static TableLayout section(Context context, LinearLayout panel, String title) {
        boolean first = panel.getChildCount() == 0;
        if (!first) finishSection(context,(TableLayout)panel.getChildAt(panel.getChildCount()-1));
        TextView caption = Ui.text(context,title,15,headingColor(context));
        caption.setTypeface(null,android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams label = new LinearLayout.LayoutParams(-1,-2);
        label.topMargin = first ? 0 : Ui.dp(context,12);
        label.bottomMargin = Ui.dp(context,8);
        panel.addView(caption,label);
        TableLayout table = new TableLayout(context);
        table.setColumnStretchable(1,true);
        table.setColumnShrinkable(1,true);
        panel.addView(table);
        return table;
    }
    private static void finishSection(Context context, TableLayout table) {
        if (table.getChildCount() > 0) {
            TableLayout.LayoutParams last = (TableLayout.LayoutParams)table.getChildAt(table.getChildCount()-1).getLayoutParams();
            last.bottomMargin = 0;
        }
    }
    private static void row(Context context, TableLayout table, String key, String value) {
        TableRow row = new TableRow(context);
        TextView caption = Ui.text(context,key,14,labelColor(context));
        TextView detail = Ui.text(context,value == null || value.isEmpty() ? UNKNOWN : value,14,valueColor(context));
        float lineSpacing = 2 * context.getResources().getDisplayMetrics().scaledDensity;
        caption.setLineSpacing(lineSpacing,1);
        detail.setLineSpacing(lineSpacing,1);
        detail.setTextIsSelectable(!Ui.isTelevision(context));
        row.addView(caption,new TableRow.LayoutParams(Ui.dp(context,106),-2));
        TableRow.LayoutParams valueLayout = new TableRow.LayoutParams(-2,-2);
        valueLayout.leftMargin = Ui.dp(context,12);
        row.addView(detail,valueLayout);
        TableLayout.LayoutParams rowLayout = new TableLayout.LayoutParams(-1,-2);
        rowLayout.bottomMargin = Ui.dp(context,10);
        table.addView(row,rowLayout);
    }
    private static void tag(Context context, TableLayout table, MediaDetails details, String key, String label) {
        String value = details.tags.get(key);
        if (value != null) row(context,table,label,value);
    }
    private static String format(String value) {
        if (value == null) return UNKNOWN;
        if (value.equals("mov,mp4,m4a,3gp,3g2,mj2") || value.equals("mp4")) return "MPEG-4";
        if (value.equals("mkv") || value.equals("matroska,webm") || value.equals("matroska") || value.equals("webm")) return "Matroska / WebM";
        return value;
    }
    private static String decimal(double value) {
        double rate = (float)value;
        long integer = Math.round(rate);
        return Math.abs(integer - rate) < .01 ? Long.toString(integer) : String.format(Locale.US,"%.5f",rate);
    }
    private static String bitrate(long value) {
        return value >= 1000000000L ? String.format(Locale.US,"%.1f Gbits/sec",value / 1e9)
            : value >= 1000000 ? String.format(Locale.US,"%.1f Mbits/sec",value / 1e6)
            : value >= 1000 ? String.format(Locale.US,"%.1f kbits/sec",value / 1e3) : value + " bits/sec";
    }
    private static String channels(MediaDetails.Stream stream) {
        if (stream.channels == 1) return "Mono";
        if (stream.channels == 2 && (stream.channelLayout == null || stream.channelLayout.equals("stereo"))) return "Stereo";
        if(stream.channelLayout!=null && !stream.channelLayout.startsWith("unknown"))return stream.channelLayout;
        return stream.channels > 0 ? stream.channels + " channels (layout unknown)" : UNKNOWN;
    }
    private static volatile java.util.Map<String, String> LANGUAGE_NAMES;
    private static java.util.Map<String, String> languageNames() {
        java.util.Map<String, String> map = LANGUAGE_NAMES;
        if (map != null) return map;
        java.util.HashMap<String, String> built = new java.util.HashMap<>(400);
        for (String code : Locale.getISOLanguages()) {
            Locale locale = new Locale(code);
            String display = locale.getDisplayLanguage();
            built.put(code.toLowerCase(Locale.US), display);
            try {
                String iso3 = locale.getISO3Language();
                if (iso3 != null && !iso3.isEmpty()) built.put(iso3.toLowerCase(Locale.US), display);
            } catch (Exception ignored) { }
        }
        LANGUAGE_NAMES = built;
        return built;
    }
    private static String language(String value) {
        if (value == null || value.isEmpty()) return value;
        String found = languageNames().get(value.toLowerCase(Locale.US));
        return found != null ? found : value;
    }
}
