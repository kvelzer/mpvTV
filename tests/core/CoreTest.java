// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.net.Uri;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

/** Host tests exercise pure algorithms from the Android-independent branches. */
public final class CoreTest {
    private static int checks;
    private static void check(boolean condition, String message) { checks++; if (!condition) throw new AssertionError(message); }
    private static void seekTargets() {
        SeekTarget target = new SeekTarget();
        check(target.position(4500, false, 0) == 4500, "Unmodified decoder clock");
        target.queue(14500, 120000);
        check(target.position(4500, false, 100) == 14500, "Save and HUD see queued position");
        check(target.dispatch(120) == 14500 && !target.queued(), "Dispatch once");
        check(target.dispatch(130) < 0, "An old timer cannot redispatch the last command");
        long second = target.position(4500, false, 150) + 10000;
        check(target.queue(second, 120000) == 24500, "150 ms remote step uses the outstanding target");
        check(target.position(14500, false, 200) == 24500, "Late first result cannot undo a queued step");
        target.dispatch(270);
        check(target.position(14500, false, 400) == 24500, "In-flight step survives old observed frame");
        check(target.position(24417, false, 600) == 24417 && !target.active(),
                "One-frame rounding restores observed clock");
        target.queue(35000, 120000);
        target.dispatch(650);
        check(target.position(35500, true, 1000)==35500 && !target.active(),
                "Playing position can advance between polls");
        target.queue(20000, 0);
        target.dispatch(1200);
        check(target.position(35500, true, 1500)==20000, "Reverse step rejects stale high clock");
        check(target.position(35000, false, 6200)==35000 && !target.active(),
                "Failed seek cannot pin the UI indefinitely");
        check(target.queue(-500, 120000)==0 && target.queue(121000,120000)==120000,
                "Clamp both edges");
        target.clear();
        check(!target.active() && target.dispatch(6300)<0, "Stale timer after item change is inert");
        check(target.queueStep(100_000, 10_000, 7_200_000, false) == 110_000
                && !target.allowsKeyframe(), "Forward tap must not snap back to the current keyframe");
        target.dispatch(7_000, target.allowsKeyframe(), 100_000);
        check(target.position(106_500, true, 7_080) == 110_000 && target.active(),
                "Forward tap waits for the exact target past an earlier keyframe");
        check(target.position(110_010, true, 7_200) == 110_010 && !target.active(),
                "Forward tap settles at the requested time");
        target.queueStep(110_000, 10_000, 0, true);
        check(target.allowsKeyframe(), "Held forward can use fast seeking");
        target.queueStep(120_000, 10_000, 0, false);
        check(!target.allowsKeyframe(), "Fresh tap replaces pending hold precision");
        target.queueStep(130_000, -10_000, 0, false);
        check(target.allowsKeyframe(), "Backward tap keeps fast seeking");
        target.queue(110_000, 7_200_000);
        check(target.dispatch(10_000, true, 100_000) == 110_000, "Playing keyframe seek dispatches cleanly");
        check(target.position(100_100, true, 10_050) == 110_000 && target.active(),
                "Keyframe seek ignores stale pre-seek clock");
        check(target.position(106_500, true, 10_080) == 106_500 && !target.active(),
                "Keyframe seek settles immediately on nearest earlier keyframe");
        target.queue(90_000, 7_200_000);
        target.dispatch(11_000, true, 106_500);
        check(target.position(87_000, true, 11_060) == 87_000 && !target.active(),
                "Backward keyframe seek settles immediately once decoder jumps back");
        target.queue(95_000, 7_200_000);
        target.dispatch(12_000, true, 87_000);
        check(target.position(87_500, true, 13_600) == 87_500 && !target.active(),
                "Keyframe seek uses shorter 1.5s safety timeout if keyframe matches current GOP");
        check(SeekTarget.acceleratedStep(10_000, 0, 7_200_000) == 10_000, "Initial press keeps exact base step");
        check(SeekTarget.acceleratedStep(10_000, 599, 7_200_000) == 10_000, "Initial hold window keeps base step");
        check(SeekTarget.acceleratedStep(10_000, 600, 7_200_000) == 20_000, "0.6s hold steps to 2x");
        check(SeekTarget.acceleratedStep(10_000, 1_500, 7_200_000) == 30_000, "1.5s hold steps to 3x");
        check(SeekTarget.acceleratedStep(10_000, 2_600, 7_200_000) == 60_000, "2.6s hold steps to 6x");
        check(SeekTarget.acceleratedStep(10_000, 4_100, 7_200_000) == 120_000, "4.1s hold steps to 12x");
        check(SeekTarget.acceleratedStep(10_000, 5_600, 7_200_000) == 180_000, "5.6s hold steps to 18x");
        check(SeekTarget.acceleratedStep(10_000, 7_100, 7_200_000) == 300_000, "7.1s hold reaches 5m jump");
        check(SeekTarget.acceleratedStep(30_000, 15_000, 7_200_000) == 300_000, "Large base step caps at 5 minutes");
        check(SeekTarget.acceleratedStep(10_000, 15_000, 120_000) == 10_000, "Short video caps step proportionally");
        check(SeekTarget.acceleratedStep(10_000, 15_000, 900_000) == 60_000, "15-minute video caps at 1 minute");
        check(SeekTarget.formatStepDelta(10_000).equals("+10s")
                && SeekTarget.formatStepDelta(-30_000).equals("-30s")
                && SeekTarget.formatStepDelta(60_000).equals("+1m")
                && SeekTarget.formatStepDelta(-90_000).equals("-1m30s")
                && SeekTarget.formatStepDelta(300_000).equals("+5m"),
                "HUD delta formatting shows seconds and minutes cleanly");
    }

    public static void main(String[] args) throws Exception {
        seekTargets();
        DocumentFolders.Builder directories=new DocumentFolders.Builder();
        directories.add("root:opaqueZ",null,"Root label");directories.add("node:Q/7","root:opaqueZ","Child label");directories.add("unrelated-id","node:Q/7","Grand label");
        DocumentFolders directorySnapshot=directories.build();
        check(directorySnapshot.label("root:opaqueZ").equals("Root label"),"Directory names come from provider metadata, not identity text");
        check(directorySnapshot.label("node:Q/7").equals("Child label"),"Slash inside an opaque ID does not become a display label");
        check(directorySnapshot.child("root:opaqueZ","node:Q/7").equals("node:Q/7"),"Observed direct directory edge");
        check(directorySnapshot.child("root:opaqueZ","unrelated-id").equals("node:Q/7"),"Observed ancestor chain returns immediate child");
        check(directorySnapshot.child("node:Q/7","unrelated-id").equals("unrelated-id"),"Grandchild uses recorded parent");
        check(directorySnapshot.child("root:opaqueZ","root:opaqueZ")==null,"Current directory is not its own child");
        check(directorySnapshot.child("root:opaqueZ","root:opaqueZ/fake")==null,"Path-like unobserved IDs never invent ancestry");
        check(directorySnapshot.child("unrelated-root","unrelated-id")==null,"Unobserved root never acquires another directory");
        check(directorySnapshot.label("unknown:secret-id").equals("Chosen folder"),"Unavailable metadata does not expose opaque ID syntax");
        directories.add("later","root:opaqueZ","Later");check(directorySnapshot.child("root:opaqueZ","later")==null,"Published directory graph is an immutable snapshot");
        directories.add("node:Q/7",null,"Wrong replacement");check(directories.build().label("node:Q/7").equals("Child label"),"Repeated provider identity retains first traversed ownership");
        directories.add("cycle-a","cycle-b","A");directories.add("cycle-b","cycle-a","B");check(directories.build().child("root:opaqueZ","cycle-a")==null,"Malformed provider cycle cannot hang ancestry walk");
        check(LibrarySearch.matches("MXQAlpha Clip2.mp4","mxqalpha"),"Search ignores character case");
        check(LibrarySearch.matches("MXQAlpha Clip2.mp4","Alpha Clip2"),"Search matches a contiguous basename including spaces");
        check(!LibrarySearch.matches("MXQAlpha Other Clip2.mp4","Alpha Clip2"),"Search does not AND separate words");
        check(!LibrarySearch.matches("MXQAlpha Clip2.mp4"," Alpha Clip2 "),"Surrounding query spaces remain significant");
        check(!LibrarySearch.matches("MXQAlpha Clip2.mp4","Alpha  Clip2"),"Repeated spaces remain significant");
        check(LibrarySearch.matches("MXQAlpha Clip2.mp4",".MP4"),"Filename extension is searchable");
        check(LibrarySearch.matches("aaab.mp4","aab"),"Replacement deliberately retains robust overlapping substring matching");
        check(LibrarySearch.matches("any","") && !LibrarySearch.canSubmit(" \t "),"Empty filter matches all while blank manual submit is rejected");
        check(LibrarySearch.suggestion("lower name.mp4").equals("Lower name.mp4") && LibrarySearch.suggestion("MXQAlpha.mp4").equals("MXQAlpha.mp4"),"Suggestion capitalization retains existing uppercase names");
        long markerNow = 1700000000000L, day = 86400000L;
        LibraryMarkers.Snapshot marker = LibraryMarkers.apply(LibraryMarkers.Marker.LAST_PLAYED, 10, 20, 30, markerNow);
        check(marker.lastWatchMs == markerNow && marker.finishedMs == 20 && marker.fileTimeOverrideMs == 30 && marker.watched, "Last played preserves finish and date override");
        marker = LibraryMarkers.apply(LibraryMarkers.Marker.FINISHED, 10, 20, 30, markerNow);
        check(marker.lastWatchMs == 10 && marker.finishedMs == markerNow && marker.fileTimeOverrideMs == 30 && marker.watched, "Manual finish preserves watch time and date override");
        marker = LibraryMarkers.apply(LibraryMarkers.Marker.NEW, 10, 20, 30, markerNow);
        check(marker.lastWatchMs == 0 && marker.finishedMs == 0 && marker.fileTimeOverrideMs == markerNow && !marker.watched, "New clears watch/finish markers and overrides age");
        marker = LibraryMarkers.apply(LibraryMarkers.Marker.NONE, 10, 20, 30, markerNow);
        check(marker.lastWatchMs == 0 && marker.finishedMs == 0 && marker.fileTimeOverrideMs == 1 && !marker.watched, "None clears markers with explicit new-badge suppression");
        check(LibraryMarkers.isNew(false,0,0,markerNow,markerNow-100*day,7,markerNow), "Manual New tags an old file");
        check(!LibraryMarkers.isNew(false,0,0,1,markerNow,7,markerNow), "Manual None suppresses a fresh file badge");
        check(!LibraryMarkers.isNew(false,0,0,0,markerNow-8*day,7,markerNow), "Old file has no new badge");
        check(!LibraryMarkers.isNew(false,0,0,0,markerNow-7*day,7,markerNow), "New badge expires exactly at age boundary");
        check(LibraryMarkers.isNew(false,0,0,0,markerNow-7*day+1,7,markerNow), "Pre-boundary file retains its new badge");
        check(!LibraryMarkers.isNew(false,0,0,0,markerNow,0,markerNow), "Disabled new period hides badge");
        check(!LibraryMarkers.isNew(true,0,0,0,markerNow,7,markerNow), "Legacy watched marker suppresses badge");
        check(!LibraryMarkers.isNew(false,markerNow,0,0,markerNow,7,markerNow), "Partial playback watch timestamp suppresses badge");
        check(!LibraryMarkers.isNew(false,0,markerNow,0,markerNow,7,markerNow), "Finish timestamp suppresses badge independently");
        check(LibraryMarkers.isNew(false,0,0,0,Long.MAX_VALUE,7,markerNow), "Future date avoids overflowing an age sum");
        check(LibraryMarkers.isNew(false,0,0,0,markerNow-3650*day,Integer.MAX_VALUE,markerNow), "Large day period stays in long arithmetic");
        check(!LibraryMarkers.isNew(false,0,0,0,0,7,markerNow), "Unknown modification time does not imply new");
        check(LibraryMarkers.badgeThreshold(20,10)==20, "Watch after finish restores last-played badge");
        check(LibraryMarkers.badgeThreshold(20,20)==Long.MIN_VALUE && LibraryMarkers.badgeThreshold(10,20)==Long.MIN_VALUE, "Completion hides badge without deleting candidate watch time");
        check(LibraryMarkers.badgeThreshold(0,0)==Long.MIN_VALUE, "No watch timestamp has no last-played badge");
        check(LibraryMarkers.flags(true,20,10,0,0,7,markerNow,20)==5, "Replayed finished item keeps independent last/finished flags");
        check(LibraryMarkers.flags(false,0,0,markerNow,0,7,markerNow,Long.MIN_VALUE)==2, "New flag uses overridden file age");
        check(LibraryMarkers.flags(false,0,0,1,markerNow,7,markerNow,Long.MIN_VALUE)==0, "None marker has no status flags");
        int[] statusOrder={1,5,2,0,4};
        for(int i=0;i<statusOrder.length;i++)for(int j=0;j<statusOrder.length;j++)
            check(Integer.signum(LibraryMarkers.compareStatus(statusOrder[i],statusOrder[j]))==Integer.signum(i-j), "Independent status ordering "+i+":"+j);
        String[] collisionInput={"clip.mp4","clip.en.srt","plain",".hidden","name.","clip(1).mp4"};
        String[] collisionExpected={"clip(1).mp4","clip.en(1).srt","plain(1)","(1).hidden","name(1).","clip(1)(1).mp4"};
        for(int i=0;i<collisionInput.length;i++)check(CopyNames.numbered(collisionInput[i],1).equals(collisionExpected[i]),"Observed collision name "+collisionInput[i]);
        check(CopyNames.numbered("字幕 🎬.mkv",12).equals("字幕 🎬(12).mkv"),"Collision preserves Unicode and higher counters");
        try{CopyNames.numbered("a.mp4",0);throw new AssertionError("Zero collision number accepted");}catch(IllegalArgumentException expected){checks++;}
        NetworkPlayback network = new NetworkPlayback(30000, 30000); network.begin(1000);
        check(network.update(30999,false,false,false,"")==NetworkPlayback.Phase.OPENING, "Opening budget admits pre-deadline preparation");
        check(network.update(31000,false,false,false,"")==NetworkPlayback.Phase.FAILED, "Opening expires at monotonic deadline");
        check(network.update(31001,true,false,true,"")==NetworkPlayback.Phase.FAILED, "Late ready state cannot revive a failed request");
        network.begin(40000); check(network.update(40001,true,false,true,"")==NetworkPlayback.Phase.PLAYABLE, "Explicit new attempt clears failure");
        check(network.update(41000,true,true,true,"")==NetworkPlayback.Phase.BUFFERING, "Native cache pause starts buffering");
        check(network.update(70999,true,true,true,"")==NetworkPlayback.Phase.BUFFERING, "Pre-deadline stall is retained");
        check(network.update(71000,true,true,true,"")==NetworkPlayback.Phase.FAILED, "Continuous active stall expires");
        network.begin(80000); network.update(81000,true,true,true,"");
        check(network.update(100000,true,true,false,"")==NetworkPlayback.Phase.PLAYABLE, "User pause resets stall budget");
        check(network.update(120000,true,true,true,"")==NetworkPlayback.Phase.BUFFERING, "Resumed waiting starts a fresh stall budget");
        check(network.update(120001,true,false,true,"")==NetworkPlayback.Phase.PLAYABLE, "Buffer recovery restores playable state");
        check(network.update(120002,true,false,true,"read failed")==NetworkPlayback.Phase.FAILED && network.failure().equals("read failed"), "Native failure preserves its reason");
        NetworkRequest request = NetworkRequest.create("http://user:pass@example.test/movie|x-test=pipe+value&Bad&Empty=", new String[]{"X-Test", "intent", "user-agent", "custom"}, " configured ");
        check(request.url.equals("http://user:pass@example.test/movie") && request.headers.get("x-test").equals("pipe value"), "Pipe suffix strips from URL and overrides case-insensitive intent header");
        check(request.headers.get("User-Agent").equals("custom") && request.headers.get("Authorization").equals("Basic dXNlcjpwYXNz"), "Intent UA override and default Basic auth");
        check(NetworkRequest.create("https://example.test", new String[]{"X-Test"}, " ").headers.get("User-Agent").equals(NetworkRequest.DEFAULT_AGENT), "Odd header array ignored and blank UA uses app identity");
        check(NetworkRequest.create("file:///local|name", null, null).url.equals("file:///local|name") && NetworkRequest.create("file:///local", null, null).headers.isEmpty(), "Local filenames never parse network suffixes or receive headers");
        check(NetworkRequest.create("http://u:p@example.test", new String[]{"authorization", "override"}, null).headers.get("Authorization").equals("override"), "Explicit auth overrides URI credentials");
        check(NetworkRequest.mpvHeaders(NetworkRequest.create("http://example.test", new String[]{"X-Test", "a,b\\"}, null).headers).contains("X-Test: a\\,b\\ "), "Native comma escaping preserves trailing backslash before delimiter");
        check(NetworkRequest.create("http://a", new String[]{"x", "v"}, null).equals(NetworkRequest.create("http://a", new String[]{"X", "v"}, null)) && NetworkRequest.create("http://a", new String[]{"x", "v"}, null).hashCode()==NetworkRequest.create("http://a", new String[]{"X", "v"}, null).hashCode(), "Request identity ignores header-name case with consistent hash");
        for (String[] invalid : new String[][]{{"Bad:Name","value"},{"X","one\r\nInjected: yes"},{"X",null},{null,"x"},{"X","one\u0000two"}}) {
            try { NetworkRequest.create("http://a", invalid, null); throw new AssertionError("Invalid network headers accepted"); }
            catch (IllegalArgumentException expected) { checks++; }
        }
        try { NetworkRequest.create("http://a|X=%0D%0Ainjected", null, null); throw new AssertionError("Encoded header injection accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        try { request.headers.put("X", "v"); throw new AssertionError("Network headers mutable"); }
        catch (UnsupportedOperationException expected) { checks++; }
        check(NetworkRequest.create("http://%C3%A9:p@example.test", null, null).headers.get("Authorization").equals("Basic w6k6cA=="), "Percent-encoded Unicode credentials use UTF8 with correct Base64 padding");
        String[] tooManyHeaders = new String[126];
        for (int i=0;i<tooManyHeaders.length;i+=2) { tooManyHeaders[i]="X-"+i; tooManyHeaders[i+1]="v"; }
        try { NetworkRequest.create("http://a", tooManyHeaders, null); throw new AssertionError("Header count limit missing"); }
        catch (IllegalArgumentException expected) { checks++; }
        String largeValue = new String(new char[20000]).replace('\0', 'a');
        try { NetworkRequest.create("http://a", new String[]{"X-A",largeValue,"X-B",largeValue}, null); throw new AssertionError("Aggregate header limit missing"); }
        catch (IllegalArgumentException expected) { checks++; }
        check(NetworkRequest.httpOrigin("https://u:p@EXAMPLE.test/path?token=secret").equals("https://example.test:443"), "HTTP scope strips path query and credentials and normalizes host/port");
        check(NetworkRequest.httpOrigin("http://[::1]:19881/video").equals("http://[::1]:19881"), "IPv6 request origin preserves brackets and explicit port");
        check(NetworkRequest.httpOrigin("file:///local").isEmpty(), "NonHTTP sources have no HTTP origin");
        try { NetworkRequest.httpOrigin("http://bad host/video"); throw new AssertionError("Invalid scope host accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        try { NetworkRequest.create("http://a", new String[]{"X-A",largeValue+largeValue}, null); throw new AssertionError("Individual header limit missing"); }
        catch (IllegalArgumentException expected) { checks++; }
        check(VideoProcessing.toggle(4, VideoProcessing.YADIF) == 5, "Yadif preserves unrelated processing bits");
        check(VideoProcessing.toggle(5, VideoProcessing.W3FDIF) == 6, "Changing deinterlacer clears the old choice");
        check(VideoProcessing.toggle(6, VideoProcessing.W3FDIF) == 4, "Clicking active deinterlacer turns it off");
        check(VideoProcessing.toggle(7, VideoProcessing.YADIF) == 4, "Recovered ambiguous low bits toggle the selected bit off");
        check(VideoProcessing.algorithm(7) == VideoProcessing.NONE, "Invalid simultaneous algorithms never create a mixed graph");
        check(VideoProcessing.defaultProcessing(2) == VideoProcessing.W3FDIF, "Global W3fdif default");
        try { VideoProcessing.toggle(4, 3); throw new AssertionError("Unknown deinterlacer accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        List<SubtitleCue> srt = SubtitleParser.parse("\uFEFF1\r\n00:00:01,000 --> 00:00:03,000\r\nFirst\r\nline\r\n\r\n2\r\n00:00:02,000 --> 00:00:04,000\r\n<b>Second</b>\r\n", "srt", 25);
        check(srt.size() == 2 && srt.get(0).text.equals("First\nline"), "SRT BOM/newline/multiline");
        check(SubtitleParser.active(srt, 2500, 0, 1).size() == 2, "Overlapping cues must both render");
        check(SubtitleParser.active(srt, 3000, 0, 1).size() == 1, "Half-open cue end");
        check(SubtitleParser.active(srt, 2500, 1000, 1).size() == 1, "Positive synchronization delays display");
        check(SubtitleParser.subtitleTime(3000, -1000, .5) == 2000, "Negative sync plus independent subtitle speed");
        check(SubtitleParser.playerTime(2000, -1000, .5) == 3000, "Inverse subtitle clock");
        check(SubtitleParser.adjacentCue(srt, 1600, 500, 1, true) == 2500, "Next cue returns player timestamp");
        check(SubtitleParser.adjacentCue(srt, 2900, 500, 1, false) == 2500, "Previous cue across overlap");
        check(SubtitleParser.adjacentCue(srt, 9000, 0, 1, true) == -1, "No next cue sentinel");
        SubtitleCue firstCaption = new SubtitleCue(17000, 32000, "ALPHA FIRST", "");
        SubtitleCue secondCaption = new SubtitleCue(48000, 119000, "ALPHA SECOND", "");
        List<SubtitleCue> firstActive = Arrays.asList(firstCaption, secondCaption);
        check(SubtitleParser.adjacentCue(firstActive, 27500, 10000, 1.5, false) == -1,
                "Previous skips the sole active first cue");
        check(SubtitleParser.adjacentCue(Arrays.asList(
                new SubtitleCue(3000, 16000, "ALPHA PRIOR", ""), firstCaption, secondCaption),
                27500, 10000, 1.5, false) == 12000, "Previous reaches a distinct earlier cue");
        check(SubtitleParser.adjacentCue(firstActive, 33000, 10000, 1.5, false) == 21334,
                "Previous can reach the first cue after it has ended");
        float portraitPadding = SubtitlePadding.pixelsPerDp(720, 1184, 2, true);
        float landscapePadding = SubtitlePadding.pixelsPerDp(1280, 672, 2, false);
        check(Math.round(8 * portraitPadding) == 26 && Math.round(24 * portraitPadding) == 79,
                "Portrait caption padding uses the app display aspect ratio");
        check(Math.round(8 * landscapePadding) == 16 && Math.round(24 * landscapePadding) == 48,
                "Landscape caption padding uses density directly");
        check(SubtitlePadding.maximumDp(720, 1184, 2) == 140,
                "Maximum caption padding rounds down in ten-dp steps");
        check(SubtitlePadding.leftPaddingPx(SubtitlePadding.ALIGN_LEFT, 2) == 0
                && SubtitlePadding.rightPaddingPx(SubtitlePadding.ALIGN_LEFT, 2) == 72,
                "Left-aligned captions keep zero left padding and 36 dp right margin");
        check(SubtitlePadding.leftPaddingPx(SubtitlePadding.ALIGN_CENTER, 2) == 72
                && SubtitlePadding.rightPaddingPx(SubtitlePadding.ALIGN_CENTER, 2) == 72,
                "Centered captions apply 36 dp horizontal padding on both sides");
        check(SubtitlePadding.leftPaddingPx(SubtitlePadding.ALIGN_RIGHT, 2) == 72
                && SubtitlePadding.rightPaddingPx(SubtitlePadding.ALIGN_RIGHT, 2) == 0,
                "Right-aligned captions keep 36 dp left margin and zero right padding");
        check(Math.abs(SubtitlePadding.gestureOnsetPx(320) - 37.7953f) < 0.01f,
                "Shared caption and video drag onset matches 3 mm at 320 dpi");
        check(SubtitlePadding.bottomPaddingPx(79, 0) == 79
                && SubtitlePadding.bottomPaddingPx(79, 120) == 0
                && SubtitlePadding.bottomPaddingPx(160, 120) == 40,
                "Bottom clearance stays inside caption padding when controls are hidden and clears visible controls");
        check(!SubtitleParser.hasActiveCueWithEarlierOverlap(srt, 1500)
                && SubtitleParser.hasActiveCueWithEarlierOverlap(srt, 2500)
                && SubtitleParser.hasActiveCueWithEarlierOverlap(srt, 3500)
                && !SubtitleParser.hasActiveCueWithEarlierOverlap(srt, 4000),
                "Raised cue eligibility follows the later overlapping cue through its own end");
        check(SubtitleParser.subtitleTime(1000, 0, Double.NaN) == 1000, "Invalid speed cannot poison clock");
        List<SubtitleCue> edge = SubtitleParser.parse("[0][1]Zero\n[1][2]Next", "mpl", 25);
        check(!SubtitleParser.hasActiveCueWithEarlierOverlap(edge, 100),
                "Touching cue boundaries do not reserve raised caption space");
        check(SubtitleParser.active(edge, 499, 500, .5).isEmpty()
                && SubtitleParser.active(edge, 500, 500, .5).get(0).text.equals("Zero"),
                "A positive offset keeps a zero-start cue hidden before its exact onset");
        check(SubtitleParser.active(edge, 699, 500, .5).get(0).text.equals("Zero")
                && SubtitleParser.active(edge, 700, 500, .5).get(0).text.equals("Next"),
                "An adjacent cue replaces its predecessor at the exact half-open boundary");
        check(SubtitleParser.adjacentCue(edge, 66, 0, 1.5, true) == 67
                && SubtitleParser.active(edge, 67, 0, 1.5).get(0).text.equals("Next"),
                "Seeking into a fractional onset lands on the first visible player millisecond");
        check(SubtitleParser.adjacentCue(edge, 67, 0, 1.5, false) == 0,
                "A previous-cue action from its rounded onset advances to the prior cue");
        check(SubtitleParser.adjacentCue(edge, 0, -200, 1, false) == -1,
                "Cues shifted before playback do not seek back to the current zero position");

        List<SubtitleCue> vtt = SubtitleParser.parse("WEBVTT\n\nNOTE test\n00:00:01.000 --> 00:00:02.000\nIgnore\n\ncue-id\n00:01.250 --> 00:02.750 align:start position:10%\nHello <i>world</i>\n", "vtt", 25);
        check(vtt.size() == 1 && vtt.get(0).startMs == 1250, "VTT note excluded and short timestamp");
        check(vtt.get(0).settings.equals("align:start position:10%"), "VTT cue settings preserved");
        List<SubtitleCue> frames = SubtitleParser.parse("{1}{1}24.0\n{48}{72}Line one -->|Line two\n", "sub", 25);
        check(frames.size() == 1 && frames.get(0).startMs == 2000 && frames.get(0).endMs == 3000, "MicroDVD declared frame rate");
        check(frames.get(0).text.equals("Line one -->\nLine two"), "MicroDVD line splitting and literal arrow");
        List<SubtitleCue> mpl = SubtitleParser.parse("[15][30]MPL2 -->\n[50][40]Invalid\n", "mpl", 25);
        check(mpl.size() == 1 && mpl.get(0).startMs == 1500 && mpl.get(0).text.equals("MPL2 -->"),
                "MPL2 units, literal arrow and rejected reversed interval");
        String plainMpl = "[20][50]Later\n[10][40]Earlier -->|Second line\n[90][60]Bad";
        List<SubtitleCue> plainMplCues = SubtitleParser.parse(plainMpl, "mpl", 25);
        check(SubtitleParser.canComposePlainText(plainMpl, "mpl", plainMplCues)
                && SubtitleParser.active(plainMplCues, 2200, 0, 1).get(0).text.equals("Earlier -->\nSecond line")
                && SubtitleParser.active(plainMplCues, 4000, 0, 1).get(0).text.equals("Later"),
                "Plain MPL2 preserves chronological overlap, literal arrows and the half-open exit");
        String plainSrt = "1\n00:00:01,000 --> 00:00:03,000\nCaption -->\n";
        check(SubtitleParser.canComposePlainText(plainSrt, "srt", SubtitleParser.parse(plainSrt, "srt", 25)),
                "Plain SubRip is eligible for chronological composition");
        for (String styled : Arrays.asList("<i>Italic</i>", "One &amp; two", "{\\an8}Top")) {
            String text = plainSrt.replace("Caption -->", styled);
            check(!SubtitleParser.canComposePlainText(text, "srt", SubtitleParser.parse(text, "srt", 25)),
                    "SubRip markup remains eligible for native rendering: " + styled);
        }
        for (String special : Arrays.asList("[70][]Unspecified end", "[70][80]/Italic")) {
            String text = plainMpl + "\n" + special;
            check(!SubtitleParser.canComposePlainText(text, "mpl", SubtitleParser.parse(text, "mpl", 25)),
                    "MPL2 variants that require native interpretation stay in that path: " + special);
        }
        String mplNative = "[15][30]/Italic|\\Bold\r\n[50][40]Invalid\r\n[80][]Open end\r\n";
        check(SubtitleParser.prepareMpl2ForNative(mplNative)
                .equals("[15][30]/Italic|\\Bold\n[80][]Open end\n\n"),
                "Native MPL2 input drops reversed intervals and preserves original markup and open ends");
        check(SubtitleParser.prepareMpl2ForNative("[15][30]Only cue").equals("[15][30]Only cue\n[0][0]\n\n"),
                "One-cue MPL2 has an empty probe record");
        List<SubtitleCue> viewer = SubtitleParser.parse("[SUBTITLE]\n00:00:01.50,00:00:02.75\nA -->[br]B\n\n", "sub", 25);
        check(viewer.size() == 1 && viewer.get(0).startMs == 1500 && viewer.get(0).text.equals("A -->\nB"),
                "SubViewer fallback, literal arrow and line breaks");
        List<SubtitleCue> tm = SubtitleParser.parse("0:00:01:One -->\n0:00:04:Two\n", "txt", 25);
        check(tm.get(0).text.equals("One -->"), "TMPlayer literal arrow");
        List<SubtitleCue> sniffed = SubtitleParser.parse("1\n00:00:01,000 --> 00:00:02,000\nCaption\n", "txt", 25);
        check(sniffed.size() == 1 && sniffed.get(0).startMs == 1000 && sniffed.get(0).text.equals("Caption"),
                "SubRip with a generic extension is detected from a timing line");
        List<SubtitleCue> psb = SubtitleParser.parse(
                "{0:00:02}{0:00:04}Second\r\n{0:00:01}{0:00:03}Café --> line|Another line\r\n"
                + "{0:60:00}{1:00:01}Invalid\n{0:00:05}{0:00:04}Reversed\n{0}{25}Wrong format\n",
                "PSB", 25);
        check(psb.size() == 2 && psb.get(0).startMs == 1000 && psb.get(0).endMs == 3000
                && psb.get(0).text.equals("Café --> line\nAnother line"), "PowerDivX timing and text");
        check(SubtitleParser.active(psb, 2500, 0, 1).size() == 2
                && SubtitleParser.active(psb, 3000, 0, 1).size() == 1, "PowerDivX overlap and end");
        try { SubtitleParser.parse("{0:00:01}{0:99:00}Invalid", "psb", 25); throw new AssertionError("Malformed PowerDivX accepted"); }
        catch (IOException expected) { checks++; }
        check(tm.get(0).endMs == 4000 && tm.get(1).endMs == 7000, "TMPlayer next-start and declared fallback end");
        String badClock = "00:00:60,000 --> 00:01:03,000\nMalformed cue\n\n";
        String validClock = "00:00:01,000 --> 00:00:04,000\n&lt;Tag&gt; &amp; <i>Emphasis</i> -->\n";
        List<SubtitleCue> recoveredSrt = SubtitleParser.parse("1\n" + badClock + "2\n" + validClock, "srt", 25);
        check(recoveredSrt.size() == 1 && recoveredSrt.get(0).startMs == 1000
                && recoveredSrt.get(0).text.equals("&lt;Tag&gt; &amp; <i>Emphasis</i> -->"),
                "SubRip recovers a later cue and preserves escaped and styled text for the decoder");
        List<SubtitleCue> recoveredVtt = SubtitleParser.parse("WEBVTT\n\n"
                + badClock.replace(',', '.') + validClock.replace(',', '.'), "vtt", 25);
        check(recoveredVtt.size() == 1 && recoveredVtt.get(0).text.equals(recoveredSrt.get(0).text),
                "WebVTT skips a bad clock without changing escaped text");
        String invalidFrames = "999999999999999999999";
        String overflowingMpl = "[15][30]/Valid\n[" + invalidFrames + "][40]Bad\n"
                + "[" + invalidFrames + "][]Bad open end\n[40][]Valid open end\n";
        check(SubtitleParser.parse(overflowingMpl, "mpl", 25).size() == 1
                && SubtitleParser.prepareMpl2ForNative(overflowingMpl).equals("[15][30]/Valid\n[40][]Valid open end\n\n"),
                "Both explicit and open-ended overflowing MPL2 records are discarded without damaging valid records");
        List<SubtitleCue> recoveredMicro = SubtitleParser.parse("{1}{1}24.0\n{" + invalidFrames
                + "}{6}Bad\n{24}{72}Valid -->|Next line\n", "sub", 25);
        check(recoveredMicro.size() == 1 && recoveredMicro.get(0).startMs == 1000
                && recoveredMicro.get(0).text.equals("Valid -->\nNext line"),
                "MicroDVD skips overflow and keeps the declared frame rate and line syntax");
        String microNative = "{1}{1}24.0\r\n{" + invalidFrames + "}{6}Bad\r\n"
                + "{90}{10}Reversed\r\n{" + invalidFrames + "}{}Bad open end\r\n{24}{}Open|Line\r\n";
        check(SubtitleParser.prepareMicroDvdForNative(microNative, "sub").equals("{1}{1}24.0\n{24}{}Open|Line\n"),
                "MicroDVD native input keeps declarations, open ends and text while removing unsafe records");
        check(SubtitleParser.prepareMicroDvdForNative("{90}{10}Reversed", "sub").isEmpty()
                && SubtitleParser.prepareMicroDvdForNative("{1}{1}25.0\r\n{12}{24}/Marked\r\n", "sub")
                        .equals("{1}{1}25.0\r\n{12}{24}/Marked\r\n"),
                "An invalid-only MicroDVD file becomes empty and valid native bytes stay intact");
        List<SubtitleCue> recoveredViewer = SubtitleParser.parse("[SUBTITLE]\n00:00:60.00,00:01:03.00\nBad\n\n"
                + "00:00:01.00,00:00:03.00\nOne[br]Two\n", "sub", 25);
        check(recoveredViewer.size() == 1 && recoveredViewer.get(0).text.equals("One\nTwo"),
                "SubViewer skips a bad clock and keeps its line marker");
        String viewerLiteralFrames = "[SUBTITLE]\r\n00:00:01.00,00:00:03.00\r\n{90}{10} literal[br]Two\r\n";
        check(SubtitleParser.prepareMicroDvdForNative(viewerLiteralFrames, "sub").equals(viewerLiteralFrames),
                "SubViewer text resembling a reversed frame record preserves decoder input bytes");
        check(SubtitleParser.prepareMicroDvdForNative("# Header\n{90}{10}Reversed\n{24}{48}Valid\n", "microdvd")
                .equals("# Header\n{24}{48}Valid\n"),
                "Explicit MicroDVD format also prepares files with a leading comment");
        List<SubtitleCue> recoveredTm = SubtitleParser.parse("0:00:01:One\n0:00:99:Bad\n0:00:04:Two\n", "txt", 25);
        check(recoveredTm.size() == 2 && recoveredTm.get(0).endMs == 4000,
                "Invalid TMPlayer starts do not truncate the preceding valid cue");
        try { SubtitleParser.parse(badClock, "srt", 25); throw new AssertionError("Bad-only subtitle accepted"); }
        catch (IOException expected) { checks++; }
        List<SubtitleCue> playbackSrt = SubtitleParser.parseForPlayback(badClock, "srt", 25);
        check(playbackSrt.size() == 1 && playbackSrt.get(0).startMs == 60000
                && playbackSrt.get(0).endMs == 63000 && playbackSrt.get(0).text.equals("Malformed cue"),
                "Playback admits a SubRip cue with two-digit seconds carry");
        List<SubtitleCue> playbackVtt = SubtitleParser.parseForPlayback("WEBVTT\n\n"
                + "00:00:60.250 --> 00:01:03.000 align:start\n&lt;Word&gt;\n", "vtt", 25);
        check(playbackVtt.size() == 1 && playbackVtt.get(0).startMs == 60250
                && playbackVtt.get(0).settings.equals("align:start") && playbackVtt.get(0).text.equals("&lt;Word&gt;"),
                "WebVTT playback carries seconds and retains cue settings and escape syntax");
        List<SubtitleCue> playbackViewer = SubtitleParser.parseForPlayback(
                "[INFORMATION]\n[END INFORMATION]\n[SUBTITLE]\n"
                        + "00:00:60.00,00:01:03.00\nOne[br]Two\n", "sub", 25);
        check(playbackViewer.size() == 1 && playbackViewer.get(0).startMs == 60000
                && playbackViewer.get(0).text.equals("One\nTwo"),
                "SubViewer playback detects the admitted header and normalizes the seconds field");
        List<SubtitleCue> playbackTm = SubtitleParser.parseForPlayback(
                "0:00:99:Normalized\n0:00:06:First\n0:00:18:Second\n0:00:24:\n0:01:44:Later\n", "txt", 25);
        check(playbackTm.size() == 4 && playbackTm.get(0).endMs == 18000
                && playbackTm.get(1).endMs == 24000 && playbackTm.get(2).startMs == 99000
                && playbackTm.get(2).endMs == 104000
                && SubtitleParser.adjacentCue(playbackTm, 20500, 0, 1, true) == 99000,
                "TMPlayer playback sorts carried starts and keeps closing markers and cue navigation");
        check(SubtitleParser.adjacentCue(playbackTm, 104667, 0, 1, false) == 99000,
                "Previous from the later active cue reaches the normalized cue");
        List<SubtitleCue> playbackTmOnly = SubtitleParser.parseForPlayback("0:00:99:Normalized\n", "txt", 25);
        check(playbackTmOnly.size() == 1 && playbackTmOnly.get(0).startMs == 99000,
                "TMPlayer playback admits a standalone carried cue");
        try {
            SubtitleParser.parseForPlayback("00:60:00,000 --> 01:00:03,000\nBad minute", "srt", 25);
            throw new AssertionError("Unqualified minute carry accepted");
        } catch (IOException expected) { checks++; }
        check(SubtitleParser.parse("", "srt", 25).isEmpty(), "Empty subtitle is empty track");
        try { SubtitleParser.timestamp("00:60:00.000"); throw new AssertionError("Bad minute accepted"); }
        catch (IOException expected) { checks++; }
        try { SubtitleParser.parse("Not a subtitle", "srt", 25); throw new AssertionError("Malformed input accepted"); }
        catch (IOException expected) { checks++; }
        check(SubtitleParser.timestamp("123:02:03.125") == 442923125L, "Large timestamps without int overflow");

        byte[] utf16 = "1\n00:00:01,000 --> 00:00:02,000\n世界\n".getBytes(Charset.forName("UTF-16LE"));
        byte[] bom = new byte[utf16.length + 2]; bom[0] = (byte) 255; bom[1] = (byte) 254; System.arraycopy(utf16, 0, bom, 2, utf16.length);
        SubtitleRepository.Decoded decoded = SubtitleRepository.decode(bom, "windows-1252");
        check(decoded.charset.equals("UTF-16LE") && decoded.text.contains("世界"), "BOM precedes manual charset");
        check(SubtitleRepository.decode(new byte[]{(byte) 233}, null).text.equals("é"), "Automatic windows1252 fallback");
        try { SubtitleRepository.decode(new byte[]{(byte) 233}, "UTF-8"); throw new AssertionError("Wrong explicit charset accepted"); }
        catch (IOException expected) { checks++; }
        String cyrillicSource = "1\n00:00:00,000 --> 00:00:24,000\nПривет, мир! Ёжик — проверка.\n";
        SubtitleRepository.Decoded cyrillic = SubtitleRepository.decode(
                cyrillicSource.getBytes(Charset.forName("windows-1251")), "windows-1251");
        check(cyrillic.charset.equals("windows-1251") && cyrillic.text.equals(cyrillicSource),
                "Authored windows-1251 fixture decodes exactly under its manual charset");
        List<SubtitleCue> cyrillicCues = SubtitleParser.parseForPlayback(cyrillic.text, "srt", 25);
        check(cyrillicCues.size() == 1 && cyrillicCues.get(0).startMs == 0
                && cyrillicCues.get(0).endMs == 24000
                && cyrillicCues.get(0).text.equals("Привет, мир! Ёжик — проверка."),
                "Decoded Cyrillic fixture retains its cue text and timing");
        String japaneseSource = "1\n00:00:00,000 --> 00:00:24,000\n日本語の字幕、テストです。\n";
        SubtitleRepository.Decoded japanese = SubtitleRepository.decode(
                japaneseSource.getBytes(Charset.forName("Shift_JIS")), "Shift_JIS");
        check(japanese.charset.equals("Shift_JIS") && japanese.text.equals(japaneseSource),
                "Authored Shift_JIS fixture decodes exactly under its manual charset");
        List<SubtitleCue> japaneseCues = SubtitleParser.parseForPlayback(japanese.text, "srt", 25);
        check(japaneseCues.size() == 1 && japaneseCues.get(0).startMs == 0
                && japaneseCues.get(0).endMs == 24000
                && japaneseCues.get(0).text.equals("日本語の字幕、テストです。"),
                "Decoded Japanese fixture retains its cue text and timing");
        String unicodeSource = "1\n00:00:00,000 --> 00:00:24,000\nEmoji 🐈 and café — unchanged text\n";
        byte[] unicodeBytes = unicodeSource.getBytes(Charset.forName("UTF-8"));
        byte[] utf8Bom = new byte[unicodeBytes.length + 3];
        utf8Bom[0] = (byte) 239; utf8Bom[1] = (byte) 187; utf8Bom[2] = (byte) 191;
        System.arraycopy(unicodeBytes, 0, utf8Bom, 3, unicodeBytes.length);
        SubtitleRepository.Decoded decodedUtf8Bom = SubtitleRepository.decode(utf8Bom, "UTF-16LE");
        check(decodedUtf8Bom.charset.equals("UTF-8") && decodedUtf8Bom.text.equals(unicodeSource),
                "UTF-8 BOM overrides a conflicting manual charset and is removed");
        byte[] unicodeUtf16Be = unicodeSource.getBytes(Charset.forName("UTF-16BE"));
        byte[] utf16BeBom = new byte[unicodeUtf16Be.length + 2];
        utf16BeBom[0] = (byte) 254; utf16BeBom[1] = (byte) 255;
        System.arraycopy(unicodeUtf16Be, 0, utf16BeBom, 2, unicodeUtf16Be.length);
        SubtitleRepository.Decoded decodedUtf16Be = SubtitleRepository.decode(utf16BeBom, "Shift_JIS");
        check(decodedUtf16Be.charset.equals("UTF-16BE") && decodedUtf16Be.text.equals(unicodeSource),
                "UTF-16BE BOM overrides a conflicting manual charset and is removed");
        String unicodeText = "שלום 日本 e\u0301 🐈";
        SubtitleRepository.Decoded automaticUnicode = SubtitleRepository.decode(
                unicodeText.getBytes(Charset.forName("UTF-8")), " \t ");
        check(automaticUnicode.charset.equals("UTF-8") && automaticUnicode.text.equals(unicodeText),
                "Blank automatic charset preserves Unicode text without making shaping claims");
        SubtitleRepository.Decoded malformedAutomatic = SubtitleRepository.decode(
                new byte[]{'O', 'K', ' ', (byte) 195, '(', ' ', (byte) 233}, null);
        check(malformedAutomatic.charset.equals("windows-1252")
                && malformedAutomatic.text.equals("OK Ã( é"),
                "Malformed automatic UTF-8 falls back deterministically to windows-1252 bytes");
        try {
            SubtitleRepository.decode(new byte[]{(byte) 239, (byte) 187, (byte) 191, (byte) 195, '('},
                    "windows-1252");
            throw new AssertionError("Malformed BOM-selected UTF-8 silently changed charset");
        } catch (IOException expected) { checks++; }
        try {
            SubtitleRepository.decode(new byte[]{(byte) 130, ' '}, "Shift_JIS");
            throw new AssertionError("Malformed explicit Shift_JIS accepted");
        } catch (IOException expected) { checks++; }
        try {
            SubtitleRepository.decode(new byte[0], "mpvtv-not-a-charset");
            throw new AssertionError("Unsupported explicit charset accepted");
        } catch (IOException expected) { checks++; }
        String bomRecoveredSource = badClock + validClock.replace(
                "&lt;Tag&gt; &amp; <i>Emphasis</i> -->", "日本語の字幕");
        byte[] bomRecoveredBytes = bomRecoveredSource.getBytes(Charset.forName("UTF-8"));
        byte[] bomRecoveredInput = new byte[bomRecoveredBytes.length + 3];
        bomRecoveredInput[0] = (byte) 239; bomRecoveredInput[1] = (byte) 187; bomRecoveredInput[2] = (byte) 191;
        System.arraycopy(bomRecoveredBytes, 0, bomRecoveredInput, 3, bomRecoveredBytes.length);
        List<SubtitleCue> bomRecovered = SubtitleParser.parse(
                SubtitleRepository.decode(bomRecoveredInput, "UTF-16LE").text, "srt", 25);
        check(bomRecovered.size() == 1 && bomRecovered.get(0).startMs == 1000
                && bomRecovered.get(0).endMs == 4000 && bomRecovered.get(0).text.equals("日本語の字幕"),
                "BOM decoding and malformed-clock recovery preserve the later Japanese cue");
        check(SubtitleParser.active(bomRecovered, 1500, 0, 1).size() == 1
                && SubtitleParser.active(bomRecovered, 4000, 0, 1).isEmpty(),
                "Recovered Unicode cue retains its half-open active interval");
        check(SubtitleRepository.matches("Movie", "movie.EN.srt"), "Dotted language sidecar");
        check(!SubtitleRepository.matches("Movie", "Movie2.srt"), "Prefix must not attach different media");
        check(!SubtitleRepository.isSubtitle("movie.exe") && SubtitleRepository.isSubtitle("movie.ASS"), "Subtitle extension filter");
        check(MediaRepository.naturalCompare("video2.mkv", "video10.mkv") < 0, "Natural numeric ordering");
        check(MediaRepository.naturalCompare("video9999999999999999999999999", "video10000000000000000000000000") < 0, "No numeric sort overflow");
        check(MediaRepository.naturalCompare("Video02", "video2") < 0, "Original equal-magnitude titles retain written leading-zero order");
        check(MediaRepository.isVideo("sample.MKV") && !MediaRepository.isVideo("sample.srt"), "Video extension filter");

        Cancellation cancellation = new Cancellation(); cancellation.cancel();
        try { cancellation.check(); throw new AssertionError("Cancelled work continued"); }
        catch (InterruptedIOException expected) { checks++; }
        final int[] actions = {0};
        Cancellation resource = new Cancellation();
        Cancellation.Registration removed = resource.onCancel(new Runnable() { @Override public void run() { actions[0] += 100; } });
        removed.close();
        resource.onCancel(new Runnable() { @Override public void run() { actions[0]++; } });
        resource.cancel(); resource.cancel();
        check(actions[0] == 1, "Cancellation cleanup runs once and unregisters released resources");
        resource.onCancel(new Runnable() { @Override public void run() { actions[0]++; } });
        check(actions[0] == 2, "Late cleanup registration immediately cancels resource");
        File hashFile = File.createTempFile("mpvtv-hash", ".bin");
        try {
            byte[] bytes = new byte[196608];
            for (int i = 0; i < 65536; i += 8) { bytes[i] = 1; bytes[131072 + i] = 2; }
            try (FileOutputStream output = new FileOutputStream(hashFile)) { output.write(bytes); }
            check(SubtitleSearchProvider.movieHash(hashFile, new Cancellation()).equals("0000000000036000"), "Known head/tail LE64 hash");
            try { SubtitleSearchProvider.movieHash(hashFile, cancellation); throw new AssertionError("Hash ignored cancellation"); }
            catch (InterruptedIOException expected) { checks++; }
        } finally { hashFile.delete(); }
        File scanRoot = new File(System.getProperty("java.io.tmpdir"), "mpvtv-discovery-" + System.nanoTime());
        check(scanRoot.mkdir(), "Create isolated discovery root");
        try {
            MediaRepository.Config scan = new MediaRepository.Config(); scan.fileRoots.add(scanRoot);
            File parent = new File(scanRoot,"gone"); check(parent.mkdir(), "Create indexed parent");
            File indexed = new File(parent,"Clip.mp4"); check(indexed.createNewFile(), "Create indexed file");
            check(!MediaRepository.indexedFileMissing(indexed,scan), "Existing indexed file remains eligible");
            check(indexed.delete() && MediaRepository.indexedFileMissing(indexed,scan), "Readable parent proves single indexed file missing");
            check(parent.delete() && MediaRepository.indexedFileMissing(indexed,scan), "Readable configured ancestor proves deleted parent missing");
            scan.fileRoots.clear();
            check(!MediaRepository.indexedFileMissing(indexed,scan), "Unknown missing-parent root remains inconclusive");
            scan.fileRoots.add(new File(scanRoot,"unavailable"));
            check(!MediaRepository.indexedFileMissing(new File(scanRoot,"unavailable/gone/Clip.mp4"),scan), "Unavailable configured root does not prove indexed file deleted");
        } finally { scanRoot.delete(); }
        AudioEffects.State effects = new AudioEffects.State();
        check(AudioEffects.filters(effects, false, false).isEmpty(), "Effects default off with normal stereo");
        effects.setBand(0, 600); effects.enabled = true; effects.stereo = 2;
        String combined = AudioEffects.filters(effects, false, false);
        check(combined.contains("equalizer=f=60") && combined.contains("pan=stereo|c0=c1|c1=c0"), "EQ and reverse coexist");
        effects.enabled = false;
        check(!AudioEffects.filters(effects, false, false).contains("equalizer")
            && AudioEffects.filters(effects, false, false).contains("pan="), "Master bypass preserves independent stereo");
        check(AudioEffects.filters(effects, false, false, 1).isEmpty()
            && effects.stereo == 2, "Mono input bypasses routing without discarding saved reverse mode");
        effects.stereo = 1;
        check(AudioEffects.filters(effects, false, false, 1).isEmpty(), "Mono input is not halved by stereo mono routing");
        effects.stereo = 2;
        check(effects.bands[0] == 600, "Bypass retains saved curve");
        effects.selectPreset(3); effects.selectPreset(0);
        check(effects.bands[0] == 600, "Custom curve survives named preset selection");
        effects.selectPreset(2); effects.setBand(1, -400);
        check(effects.preset == 0 && effects.custom[0] == 600 && effects.custom[1] == -400, "Editing preset captures entire live custom curve");
        effects.setBand(2, 99999); effects.setBand(3, -99999);
        check(effects.bands[2] == 1500 && effects.bands[3] == -1500, "Band input clamps safely");
        effects.stereo = 3;
        check(AudioEffects.effectiveStereo(3, true, false) == 2
            && AudioEffects.effectiveStereo(3, true, true) == 0
            && AudioEffects.effectiveStereo(3, false, false) == 0, "Auto reverse respects wired headset and orientation");
        effects.enabled = true; effects.bass = 500; effects.virtualizer = 500; effects.reverb = 6;
        check(AudioEffects.filters(effects, true, false).contains("bass=g=6.000")
            && AudioEffects.filters(effects, true, false).contains("extrastereo=")
            && AudioEffects.filters(effects, true, false).contains("aecho="), "All software effects compose");
        String monoEffects = AudioEffects.filters(effects, true, false, 1);
        check(monoEffects.contains("equalizer=") && monoEffects.contains("aecho=")
            && !monoEffects.contains("pan="), "Mono routing bypass retains the independent effect graph");
        AudioEffects.State duplicate = effects.copy(); duplicate.setBand(0, -500);
        check(effects.bands[0] == 600 && effects.custom[0] == 600, "Draft mutation does not alter accepted state");
        ControlAutoHide hiding = new ControlAutoHide();
        check(!hiding.due(1000, 2000, 0, true, true, true, true, false), "Playing controls begin a fresh deadline");
        check(!hiding.due(2999, 2000, 0, true, true, true, true, false)
            && hiding.due(3000, 2000, 0, true, true, true, true, false), "Controls hide at configured monotonic deadline");
        hiding.interaction(2500, 2000);
        check(!hiding.due(4000, 2000, 0, true, true, true, true, false)
            && hiding.due(4500, 2000, 0, true, true, true, true, false), "Interaction postpones deadline");
        check(!hiding.due(5000, 2000, 0, true, false, true, true, false), "Pause cancels pending hide");
        check(!hiding.due(9000, 2000, 0, true, true, true, true, false), "Resume gets a new full delay");
        check(!hiding.due(12000, 2000, 0, true, true, true, true, true)
            && !hiding.due(15000, 2000, 0, true, true, true, true, false), "Dialog or drag suppression resets deadline on release");
        check(!hiding.due(18000, 2000, 0, false, true, true, true, false), "Disabled preference preserves visible controls");
        check(!hiding.due(20000, 2000, 0, true, true, false, true, false), "Audio-only playback does not schedule video controls");
        hiding.interaction(21000, 2000);
        check(!hiding.due(23000, 2000, 24750, true, true, true, true, false)
            && hiding.due(24750, 2000, 24750, true, true, true, true, false), "System volume overlay extends deadline");
        java.util.List<String> family=java.util.Arrays.asList("Clip.mp4","Clip.mkv","Clip.en.srt","Clip.en.forced.srt","Clip.idx","Clip.sub");
        java.util.Map<String,String> coherent=FamilyCopyNames.choose("Clip.mp4",family,java.util.Collections.emptySet());
        check(coherent.get("Clip.mp4").equals("Clip.mp4")&&coherent.get("Clip.en.srt").equals("Clip.en.srt"),"Unused family basename preserves original names");
        coherent=FamilyCopyNames.choose("Clip.mp4",family,java.util.Collections.singleton("Clip.en.srt"));
        check(coherent.get("Clip.mp4").equals("Clip(1).mp4")&&coherent.get("Clip.mkv").equals("Clip(1).mkv"),"A subtitle-only collision advances both shared-owner media names coherently");
        check(coherent.get("Clip.en.forced.srt").equals("Clip(1).en.forced.srt")&&coherent.get("Clip.idx").equals("Clip(1).idx")&&coherent.get("Clip.sub").equals("Clip(1).sub"),"Whole-family alternate retains language/forced suffixes and bitmap pair basename");
        coherent=FamilyCopyNames.choose("Clip.mp4",family,java.util.Arrays.asList("clip.MP4","CLIP(1).IDX"));
        check(coherent.get("Clip.mp4").equals("Clip(2).mp4"),"Case-insensitive collision in any family member advances the shared basename");
        coherent=FamilyCopyNames.choose("clip(1).mp4",java.util.Arrays.asList("clip(1).mp4","clip(1).en.srt"),java.util.Collections.singleton("clip(1).mp4"));
        check(coherent.get("clip(1).en.srt").equals("clip(1)(1).en.srt"),"Existing numeric suffix is retained rather than incremented independently");
        coherent=FamilyCopyNames.choose("İ.mp4",java.util.Arrays.asList("İ.mp4","i\u0307.en.srt"),java.util.Collections.singleton("İ.mp4"));
        check(coherent.get("i\u0307.en.srt").equals("İ(1).en.srt"),"Unicode lowercase expansion respects original subtitle dot boundary");
        coherent=FamilyCopyNames.choose("name.",java.util.Arrays.asList("name.","name.en.srt"),java.util.Collections.singleton("name."));
        check(coherent.get("name.en.srt").equals("name(1).en.srt"),"Trailing media dot preserves coherent family stem");
        coherent=FamilyCopyNames.choose(".hidden",java.util.Arrays.asList(".hidden",".hidden.en.srt"),java.util.Collections.singleton(".hidden"));
        check(coherent.get(".hidden").equals("(1).hidden")&&coherent.get(".hidden.en.srt").equals("(1).hidden.en.srt"),"Leading-dot collision retains observed numbering and complete family prefix");
        boolean invalidFamily=false;try{FamilyCopyNames.choose("Clip.mp4",java.util.Arrays.asList("Clip.mp4","ClipExtra.srt"),java.util.Collections.emptySet());}catch(IllegalArgumentException expected){invalidFamily=true;}check(invalidFamily,"Unrelated filename cannot enter a basename family plan");
        invalidFamily=false;try{FamilyCopyNames.choose("Clip.mp4",java.util.Arrays.asList("Clip.mp4","Clip.srt","clip.srt"),java.util.Collections.emptySet());}catch(IllegalArgumentException expected){invalidFamily=true;}check(invalidFamily,"Ambiguous duplicate family destination names are rejected");
        invalidFamily=false;try{FamilyCopyNames.choose("Clip.mp4",java.util.Arrays.asList("Clip.mp4","Clip/other.srt"),java.util.Collections.emptySet());}catch(IllegalArgumentException expected){invalidFamily=true;}check(invalidFamily,"A path cannot become a destination filename");
        boolean immutableFamily=false;try{coherent.put("other","other");}catch(UnsupportedOperationException expected){immutableFamily=true;}check(immutableFamily,"Chosen family destination map is immutable");
        FilesystemFolders fsFolders=new FilesystemFolders(java.util.Arrays.asList(
            "/Movies/Root","/Movies/Root/A2","/Movies/Root/A2/Grand","/Movies/Root/A10","/Movies/Root/A2"));
        check(fsFolders.commonParent().equals("/Movies/Root"),"Filesystem view starts at the common media parent");
        check(fsFolders.description("/Movies/Root",true).equals("1 video, 2 folders"),"Folder description separates direct media and immediate populated children");
        check(fsFolders.description("/Movies/Root/A2",true).equals("2 videos, 1 folder"),"Repeated media parents count videos without duplicating child folders");
        check(fsFolders.description("/Movies/Root/A2/Grand",true).equals("1 video"),"Leaf folder uses singular direct-video count");
        check(fsFolders.description("/Movies/Root",false).equals("1 video"),"Flat folder count excludes descendant media");
        check(fsFolders.description("/Movies",true).equals("1 folder"),"Intermediate directory with no direct video counts only its populated child");
        check(new FilesystemFolders(java.util.Arrays.asList("/Movies/a","/MoviesExtra/b")).commonParent().equals("/"),"Common parent respects directory separators instead of string prefixes");
        check(new FilesystemFolders(java.util.Arrays.asList("/Movies/a","/Movies/a")).commonParent().equals("/Movies/a"),"Single-directory library can show direct files at its common root");
        check(new FilesystemFolders(java.util.Arrays.asList("content://provider/opaque/a","Media",null)).commonParent()==null,"Opaque document and synthetic parents never become filesystem hierarchy");
        check(new FilesystemFolders(java.util.Arrays.asList("content://provider/opaque/a","/Movies/a")).commonParent().equals("/Movies/a"),"Mixed providers cannot alter the filesystem common root");
        check(fsFolders.description("/absent",true).equals("0 videos"),"Unrepresented folders have no invented descendants");
        check("es".equals(SubtitleLanguage.canonicalLanguage("spa"))
            && "fr".equals(SubtitleLanguage.canonicalLanguage("fre"))
            && "de".equals(SubtitleLanguage.canonicalLanguage("ger"))
            && "zh".equals(SubtitleLanguage.canonicalLanguage("chi"))
            && "id".equals(SubtitleLanguage.canonicalLanguage("in"))
            && "he".equals(SubtitleLanguage.canonicalLanguage("iw")),
            "ISO 639-2 bibliographic/terminological and legacy codes normalize to canonical ISO 639-1");
        java.util.List<java.util.Locale> prefList = SubtitleLanguage.parsePreferred("de, spa", java.util.Locale.US);
        check(prefList.size() == 4
            && "de".equals(prefList.get(0).getLanguage())
            && "es".equals(prefList.get(1).getLanguage())
            && "en".equals(prefList.get(2).getLanguage()) && "US".equals(prefList.get(2).getCountry())
            && "en".equals(prefList.get(3).getLanguage()) && prefList.get(3).getCountry().isEmpty(),
            "Preferred language list appends region and language-only system fallback");
        check(SubtitleLanguage.matches(new java.util.Locale("es"), SubtitleLanguage.fromSidecarName("captions.mp4", "captions.spa.srt"))
            && SubtitleLanguage.matches(new java.util.Locale("en", "US"), SubtitleLanguage.fromSidecarName("captions.mp4", "captions.en-US.srt"))
            && SubtitleLanguage.fromSidecarName("captions.mp4", "captions.srt") == null
            && SubtitleLanguage.fromSidecarName("captions.mp4", "captions.alpha.srt") == null
            && SubtitleLanguage.fromSidecarName("captions.mp4", "captions.en.forced.srt") == null
            && SubtitleLanguage.fromSidecarName("captions.mp4", "other.es.srt") == null,
            "Sidecar filename locale extraction recognizes ISO language tags and leaves untagged/descriptor names null");
        check(SubtitleLanguage.matches(new java.util.Locale("fr"), SubtitleLanguage.fromTrackLanguage("fre"))
            && SubtitleLanguage.matches(new java.util.Locale("es"), SubtitleLanguage.fromTrackLanguage("spa,eng"))
            && SubtitleLanguage.fromTrackLanguage("und") == null
            && SubtitleLanguage.fromTrackLanguage("") == null,
            "Embedded track language parsing handles ISO 639-2, comma lists, and undetermined tags");
        check("ext:es".equals(SubtitleLanguage.selectDefaultKey(java.util.Arrays.asList(
            new SubtitleLanguage.Candidate("ext:fr", true, new java.util.Locale("fr"), 3),
            new SubtitleLanguage.Candidate("ext:es", true, new java.util.Locale("es"), 3),
            new SubtitleLanguage.Candidate("ext:en", true, new java.util.Locale("en"), 3)),
            SubtitleLanguage.parsePreferred("es", java.util.Locale.US))),
            "Preferred external language beats earlier directory entries");
        check("ext:extra_ass".equals(SubtitleLanguage.selectDefaultKey(java.util.Arrays.asList(
            new SubtitleLanguage.Candidate("ext:media_srt", true, new java.util.Locale("es"), SubtitleLanguage.externalFormatPriority("captions.es.srt")),
            new SubtitleLanguage.Candidate("ext:extra_ass", true, new java.util.Locale("es"), SubtitleLanguage.externalFormatPriority("captions.es.ass"))),
            SubtitleLanguage.parsePreferred("es", java.util.Locale.US))),
            "ASS external format priority beats earlier SRT of the same preferred language");
        check("ext:media_es".equals(SubtitleLanguage.selectDefaultKey(java.util.Arrays.asList(
            new SubtitleLanguage.Candidate("ext:media_es", true, new java.util.Locale("es"), 3),
            new SubtitleLanguage.Candidate("ext:extra_es", true, new java.util.Locale("es"), 3)),
            SubtitleLanguage.parsePreferred("es", java.util.Locale.US))),
            "Equal language and format priority preserves media-before-extra discovery order");
        check("ext:untagged".equals(SubtitleLanguage.selectDefaultKey(java.util.Arrays.asList(
            new SubtitleLanguage.Candidate("ext:fr", true, new java.util.Locale("fr"), 3),
            new SubtitleLanguage.Candidate("ext:untagged", true, null, 3),
            new SubtitleLanguage.Candidate("emb:es", false, new java.util.Locale("es"), 3)),
            SubtitleLanguage.parsePreferred("es", java.util.Locale.US))),
            "Untagged external track beats foreign external and preferred embedded tracks");
        check("emb:es".equals(SubtitleLanguage.selectDefaultKey(java.util.Arrays.asList(
            new SubtitleLanguage.Candidate("ext:de", true, new java.util.Locale("de"), 3),
            new SubtitleLanguage.Candidate("emb:fr", false, new java.util.Locale("fr"), 3),
            new SubtitleLanguage.Candidate("emb:es", false, new java.util.Locale("es"), 3)),
            SubtitleLanguage.parsePreferred("es", java.util.Locale.US))),
            "Preferred embedded track beats non-matching foreign external track");
        check("ext:fr".equals(SubtitleLanguage.selectDefaultKey(java.util.Arrays.asList(
            new SubtitleLanguage.Candidate("emb:de", false, new java.util.Locale("de"), 3),
            new SubtitleLanguage.Candidate("ext:fr", true, new java.util.Locale("fr"), 3)),
            SubtitleLanguage.parsePreferred("ja", java.util.Locale.FRANCE))),
            "System locale fallback matches French when configured preference is absent");
        check("emb:forced_es".equals(SubtitleLanguage.selectDefaultKey(java.util.Arrays.asList(
            new SubtitleLanguage.Candidate("emb:normal_es", false, new java.util.Locale("es"), SubtitleLanguage.embeddedTrackPriority(false, "subrip")),
            new SubtitleLanguage.Candidate("emb:forced_es", false, new java.util.Locale("es"), SubtitleLanguage.embeddedTrackPriority(true, "subrip"))),
            SubtitleLanguage.parsePreferred("es", java.util.Locale.US))),
            "Forced embedded track beats non-forced embedded track of the same language");
        HostContext hostContext = new HostContext();
        MemoryPreferences hostPreferences = hostContext.preferences("player-preferences");
        check(PlaybackStateStore.seekStepMs(hostPreferences) == 10000L,
            "Remote seek defaults to ten seconds without a stored preference");
        for (String seconds : new String[] {"5", "10", "15", "20", "30"}) {
            hostPreferences.edit().putString("seek_step_seconds", seconds).commit();
            check(PlaybackStateStore.seekStepMs(hostPreferences) == Long.parseLong(seconds) * 1000
                    && seconds.equals(hostPreferences.getString("seek_step_seconds", null)),
                "Remote and media-session seek read the " + seconds + " second list choice without migration");
        }
        hostPreferences.edit().putInt("seek_step_seconds", 20).commit();
        check(PlaybackStateStore.seekStepMs(hostPreferences) == 20000L,
            "Legacy numeric seek steps remain readable");
        hostPreferences.edit().putString("seek_step_seconds", "broken").commit();
        check(PlaybackStateStore.seekStepMs(hostPreferences) == 10000L,
            "Malformed seek step falls back to ten seconds");
        hostPreferences.edit().putString("seek_step_seconds", "0").commit();
        check(PlaybackStateStore.seekStepMs(hostPreferences) == 1000L,
            "Remote seek interval cannot disable movement");
        hostPreferences.edit().putString("seek_step_seconds", "2147483647").commit();
        check(PlaybackStateStore.seekStepMs(hostPreferences) == 300000L,
            "Remote seek interval is bounded before conversion to milliseconds");
        hostPreferences.edit().remove("seek_step_seconds").commit();
        hostPreferences.edit().putString("default_playback_speed", "broken")
            .putString("subtitle_default_sync", "NaN").putString("video_zoom", "3")
            .putBoolean("default_deinterlacer", true).putString("unrelated_choice", "keep")
            .putBoolean("unrelated_flag", true).putInt("unrelated_number", 42).commit();
        PlaybackStateStore.State migrated = new PlaybackStateStore(hostContext).freshState();
        check(migrated.playbackSpeed == 1 && migrated.subtitleSyncMs == 0 && migrated.zoomMode == 3
                && migrated.videoProcessing == VideoProcessing.NONE,
            "Malformed development preference values fall back while valid legacy strings migrate");
        check(hostPreferences.getInt("default_playback_speed", -1) == 100
                && hostPreferences.getFloat("subtitle_default_sync", -1) == 0
                && hostPreferences.getInt("default_deinterlacer", -1) == 0
                && hostPreferences.getInt("video_zoom", -1) == 3,
            "Preference migration writes the declared runtime types");
        check(hostPreferences.getString("unrelated_choice", "").equals("keep")
                && hostPreferences.getBoolean("unrelated_flag", false)
                && hostPreferences.getInt("unrelated_number", 0) == 42,
            "Malformed preference recovery preserves unrelated choices exactly");
        hostPreferences.putRaw("subtitle_default_sync", Double.valueOf(1.25));
        PlaybackStateStore.State recreatedSettings = new PlaybackStateStore(hostContext).freshState();
        check(recreatedSettings.subtitleSyncMs == 1250
                && hostPreferences.getFloat("subtitle_default_sync", 0) == 1.25f
                && recreatedSettings.zoomMode == 3
                && hostPreferences.getString("unrelated_choice", "").equals("keep"),
            "A finite development numeric value migrates once and survives store recreation");
        Uri expiredRemoteUri = Uri.parse("https://example.invalid/expired-playback");
        String expiredRemoteKey = "uri:" + expiredRemoteUri;
        MemoryPreferences remoteStates = hostContext.preferences("media-state-v1");
        remoteStates.edit().putString(expiredRemoteKey,
            "{\"positionMs\":32000,\"expiresMs\":1,\"panX\":77,\"zoomWidth\":1250}").commit();
        PlaybackStateStore remoteStore = new PlaybackStateStore(hostContext);
        PlaybackStateStore.State expiredRemote = remoteStore.read(expiredRemoteUri);
        check(expiredRemote.positionMs == 0 && expiredRemote.panX == 0 && expiredRemote.zoomWidth == 0,
            "Expired remote playback state resets before a new session");
        check(remoteStore.save(expiredRemoteUri, expiredRemote),
            "Fresh playback saves immediately after expired-state removal");
        check(remoteStates.contains(expiredRemoteKey)
                && new PlaybackStateStore(hostContext).read(expiredRemoteUri).expiresMs > System.currentTimeMillis(),
            "Expiry removal cannot erase the subsequent durable playback save");

        java.util.Map<String,Object> fingerprintStates = new java.util.LinkedHashMap<>();
        fingerprintStates.put("history-generation", 7L);
        fingerprintStates.put("uri-generation:file:///clip.mp4", 4L);
        java.util.Map<String,Object> fingerprintPreferences = new java.util.LinkedHashMap<>();
        fingerprintPreferences.put("repeat", "none"); fingerprintPreferences.put("video_zoom", 1);
        String stableFingerprint = DirectoryRenameMetadata.fingerprint("mpvtv-core-host-v1", "state-and-queue",
            fingerprintStates, fingerprintPreferences, java.util.Collections.<String,String>emptyMap());
        check(stableFingerprint.equals("549dd3299b421436989de9c9487a1c7f445f2e356533c265f56cbd82822ace79"),
            "Typed state/preference snapshot has a fixed process-independent digest");
        java.util.Map<String,Object> reversedStates = new java.util.LinkedHashMap<>();
        reversedStates.put("uri-generation:file:///clip.mp4", 4L); reversedStates.put("history-generation", 7L);
        java.util.Map<String,Object> reversedPreferences = new java.util.LinkedHashMap<>();
        reversedPreferences.put("video_zoom", 1); reversedPreferences.put("repeat", "none");
        check(stableFingerprint.equals(DirectoryRenameMetadata.fingerprint("mpvtv-core-host-v1", "state-and-queue",
                reversedStates, reversedPreferences, java.util.Collections.<String,String>emptyMap())),
            "Snapshot digest is independent of map enumeration order");
        reversedStates.put("history-generation", 8L);
        check(!stableFingerprint.equals(DirectoryRenameMetadata.fingerprint("mpvtv-core-host-v1", "state-and-queue",
                reversedStates, reversedPreferences, java.util.Collections.<String,String>emptyMap())),
            "A stale history generation cannot confirm the original snapshot");
        reversedStates.put("history-generation", 7L); reversedStates.put("uri-generation:file:///clip.mp4", Integer.valueOf(4));
        check(!stableFingerprint.equals(DirectoryRenameMetadata.fingerprint("mpvtv-core-host-v1", "state-and-queue",
                reversedStates, reversedPreferences, java.util.Collections.<String,String>emptyMap())),
            "Numerically equal but malformed generation types have distinct snapshot identity");
        reversedStates.put("uri-generation:file:///clip.mp4", 4L); reversedPreferences.put("unrelated_choice", "changed");
        check(!stableFingerprint.equals(DirectoryRenameMetadata.fingerprint("mpvtv-core-host-v1", "state-and-queue",
                reversedStates, reversedPreferences, java.util.Collections.<String,String>emptyMap())),
            "An unrelated preference edit invalidates stale whole-snapshot confirmation");
        reversedPreferences.remove("unrelated_choice"); reversedPreferences.put("bad", Double.valueOf(1));
        try {
            DirectoryRenameMetadata.fingerprint("mpvtv-core-host-v1", "state-and-queue",
                fingerprintStates, reversedPreferences, java.util.Collections.<String,String>emptyMap());
            throw new AssertionError("Unsupported development preference type accepted");
        } catch (IOException expected) { checks++; }

        Uri queuedDocument = Uri.parse("content://fixture.documents/document/first");
        Uri queuedFile = Uri.parse("file:///queue/second.mp4");
        Uri unqueuedDocument = Uri.parse("content://fixture.documents/document/unrelated");
        String documentParent = "content://fixture.documents/document/folder";
        java.util.List<MediaItem> queueMedia = Arrays.asList(
            new MediaItem(queuedDocument, "First", "video/mp4", documentParent, 0, 0, 0, 0, 0, null),
            new MediaItem(queuedFile, "Second", "video/mp4", "/queue", 0, 0, 0, 0, 0, null),
            new MediaItem(unqueuedDocument, "Unrelated", "video/mp4", documentParent, 0, 0, 0, 0, 0, null));
        java.util.ArrayList<String> selectedQueue = new java.util.ArrayList<>(Arrays.asList(
            queuedFile.toString(), queuedDocument.toString(), queuedFile.toString()));
        PlaybackContext queueContext = PlaybackContext.fromMedia(queueMedia, selectedQueue);
        selectedQueue.clear();
        android.content.Intent launched = queueContext.apply(new android.content.Intent(), queuedDocument);
        java.util.List<String> expectedQueue = Arrays.asList(
            queuedFile.toString(), queuedDocument.toString(), queuedFile.toString());
        check(launched.getStringArrayListExtra("queue").equals(expectedQueue),
            "Selected playback queue preserves display order and duplicate identities after caller mutation");
        android.os.Bundle launchHints = launched.getBundleExtra("queue_parent_contexts");
        check(documentParent.equals(launchHints.getString(queuedDocument.toString()))
                && !launchHints.keySet().contains(unqueuedDocument.toString())
                && documentParent.equals(launched.getBundleExtra("media_context").getString("parent")),
            "Only the queued document contributes its scanned parent and current target descriptor");
        PlaybackContext recreatedQueue = new PlaybackContext(); recreatedQueue.accept(launched, queuedDocument);
        launched.getStringArrayListExtra("queue").clear();
        check(queueContext.apply(new android.content.Intent(), queuedDocument).getStringArrayListExtra("queue").equals(expectedQueue)
                && recreatedQueue.apply(new android.content.Intent(), queuedDocument).getStringArrayListExtra("queue").equals(expectedQueue),
            "Queue handoff defensively copies both outbound and inbound mutable lists");
        java.util.ArrayList<String> replacementQueue = new java.util.ArrayList<>(java.util.Collections.singletonList(queuedDocument.toString()));
        android.content.Intent replacement = new android.content.Intent().putStringArrayListExtra("queue", replacementQueue);
        android.os.Bundle replacementHints = new android.os.Bundle();
        replacementHints.putString(queuedDocument.toString(), documentParent);
        replacementHints.putString(unqueuedDocument.toString(), documentParent);
        replacement.putExtra("queue_parent_contexts", replacementHints);
        recreatedQueue.accept(replacement, queuedDocument);
        android.content.Intent replaced = recreatedQueue.apply(new android.content.Intent(), queuedDocument);
        check(replaced.getStringArrayListExtra("queue").equals(replacementQueue)
                && !replaced.getBundleExtra("queue_parent_contexts").keySet().contains(unqueuedDocument.toString()),
            "A supplied replacement queue cannot admit hints for unrelated media");
        PlaybackContext currentOnly = PlaybackContext.fromMedia(queueMedia, new java.util.ArrayList<String>(), queuedDocument);
        android.content.Intent currentLaunch = currentOnly.apply(new android.content.Intent(), queuedDocument);
        check(currentLaunch.getStringArrayListExtra("queue").isEmpty()
                && documentParent.equals(currentLaunch.getBundleExtra("media_context").getString("parent")),
            "Resume-current handoff retains its scanned parent without inventing queue entries");
        android.content.Intent reattachLaunch = queueContext.apply(new android.content.Intent(), queuedDocument);
        PlaybackContext reattachedQueue = new PlaybackContext();
        reattachedQueue.accept(reattachLaunch, queuedDocument);
        reattachedQueue.accept(new android.content.Intent(), queuedDocument);
        android.content.Intent reattached = reattachedQueue.apply(new android.content.Intent(), queuedDocument);
        check(reattached.getStringArrayListExtra("queue").equals(expectedQueue)
                && documentParent.equals(reattached.getBundleExtra("media_context").getString("parent")),
            "Reattachment without replacement extras retains the complete queue and current parent");
        android.os.Bundle staleDescriptor = new android.os.Bundle();
        staleDescriptor.putString("uri", queuedDocument.toString());
        staleDescriptor.putString("parent", documentParent);
        android.content.Intent fileTarget = queueContext.apply(
            new android.content.Intent().putExtra("media_context", staleDescriptor), queuedFile);
        check(fileTarget.getBundleExtra("media_context") == null
                && fileTarget.getStringArrayListExtra("queue").equals(expectedQueue),
            "A file queue target cannot inherit the preceding document descriptor");
        PlaybackContext nullQueue = PlaybackContext.fromMedia(queueMedia, null, queuedDocument);
        android.content.Intent nullQueueLaunch = nullQueue.apply(new android.content.Intent(), queuedDocument);
        check(nullQueueLaunch.getStringArrayListExtra("queue").isEmpty()
                && documentParent.equals(nullQueueLaunch.getBundleExtra("media_context").getString("parent")),
            "A null selected queue is an empty handoff rather than an implicit library queue");

        String[] repeatModes = {"none", "one", "all", "shuffle"};
        for (String repeatMode : repeatModes) {
            hostPreferences.edit().putString("repeat", repeatMode).commit();
            check(new PlaybackStateStore(hostContext).preferences().getString("repeat", "").equals(repeatMode),
                "Repeat mode survives playback-store recreation: " + repeatMode);
        }
        PlaybackStateStore navigationStore = new PlaybackStateStore(hostContext);
        Uri abUri = Uri.parse("file:///queue/ab-loop.mp4");
        PlaybackStateStore.State abLive = navigationStore.read(abUri);
        abLive.positionMs = 4321; abLive.repeatA = 0; abLive.repeatB = 2500;
        abLive.audioTrack = 2; abLive.subtitleSpeed = 1.5;
        check(navigationStore.save(abUri, abLive), "Save a zero-based A/B boundary with per-media settings");
        PlaybackStateStore.State abRestored = new PlaybackStateStore(hostContext).read(abUri);
        check(abRestored.positionMs == 4321 && abRestored.repeatA == 0 && abRestored.repeatB == 2500,
            "A equals zero and the exact B boundary survive process-independent state restoration");
        check(abRestored.audioTrack == 2 && abRestored.subtitleSpeed == 1.5,
            "A/B persistence does not disturb independent media selections");
        Uri otherQueueUri = Uri.parse("file:///queue/other.mp4");
        PlaybackStateStore.State otherQueueState = navigationStore.read(otherQueueUri);
        check(otherQueueState.positionMs == 0 && otherQueueState.repeatA == -1 && otherQueueState.repeatB == -1
                && otherQueueState.audioTrack == -1,
            "Queue items do not inherit another URI's resume, A/B or track state");
        check(navigationStore.clearPosition(abUri), "Clear resume for the A/B fixture");
        abRestored = navigationStore.read(abUri);
        check(abRestored.positionMs == 0 && abRestored.repeatA == -1 && abRestored.repeatB == -1
                && abRestored.audioTrack == 2 && abRestored.subtitleSpeed == 1.5,
            "Start-over clears position and both A/B points while retaining media selections");
        abLive = navigationStore.read(abUri);
        abLive.positionMs = 5000; abLive.repeatA = 1000; abLive.repeatB = 2000;
        check(navigationStore.save(abUri, abLive), "Prepare manual-finish A/B state");
        check(navigationStore.markAs(abUri, LibraryMarkers.Marker.FINISHED), "Apply a library-only Finished marker");
        abRestored = navigationStore.read(abUri);
        check(abRestored.positionMs == 5000 && abRestored.repeatA == 1000 && abRestored.repeatB == 2000
                && abRestored.finishedMs > 0,
            "A manual Finished library marker does not end playback or clear live A/B resume state");
        check(navigationStore.markWatched(abUri, true, false), "Watch without finishing the A/B fixture");
        abRestored = navigationStore.read(abUri);
        check(abRestored.positionMs == 5000 && abRestored.repeatA == 1000 && abRestored.repeatB == 2000
                && abRestored.watched,
            "Watch-only state preserves resume and A/B boundaries");
        check(navigationStore.markWatched(abUri, true, true), "Finish the A/B fixture through the watched-state path");
        abRestored = navigationStore.read(abUri);
        check(abRestored.positionMs == 0 && abRestored.repeatA == -1 && abRestored.repeatB == -1
                && abRestored.audioTrack == 2 && abRestored.watched
                && abRestored.finishedMs == abRestored.lastWatchMs,
            "Finished watched-state reset clears resume and A/B while retaining selections and markers");

        Uri completionUri = Uri.parse("content://fixture.documents/document/completion");
        PlaybackStateStore.State completionLive = navigationStore.read(completionUri);
        completionLive.positionMs = 4444; completionLive.repeatA = 1000; completionLive.repeatB = 2000;
        completionLive.audioTrack = 4; completionLive.fileTimeOverrideMs = 1;
        completionLive.subtitleSelectionSet = true; completionLive.selectedSubtitleKeys.add("embedded:1");
        check(navigationStore.save(completionUri, completionLive), "Prepare remembered EOF completion state");
        hostPreferences.edit().putBoolean("remember_selections", true).putString("repeat", "one").commit();
        check(navigationStore.saveCompleted(completionUri, completionLive), "Persist an EOF cycle under repeat-one");
        PlaybackStateStore.State completed = new PlaybackStateStore(hostContext).read(completionUri);
        check(completed.lastWatchMs > 0 && completed.lastWatchMs == completed.finishedMs
                && completed.watched && completed.fileTimeOverrideMs == 1,
            "EOF completion records matching watch/finish markers and preserves the latest age override");
        check(completed.positionMs == 0 && completed.repeatA == -1 && completed.repeatB == -1,
            "Every EOF cycle stores zero resume and disabled A/B markers even under repeat-one");
        check(completed.audioTrack == 4 && completed.subtitleSelectionSet
                && completed.selectedSubtitleKeys.equals(java.util.Collections.singletonList("embedded:1")),
            "Remembered EOF completion retains per-media audio and subtitle selections");
        check(completionLive.positionMs == 4444 && completionLive.repeatA == 1000 && completionLive.repeatB == 2000,
            "Stored EOF state is independent of the continuing live repeat-one or A/B loop");
        check(navigationStore.preferences().getString("repeat", "").equals("one"),
            "Per-URI EOF completion does not overwrite the global repeat mode");
        long firstCompletion = completed.finishedMs;
        check(navigationStore.saveCompleted(completionUri, completionLive), "Persist a successive repeat-one EOF cycle");
        completed = navigationStore.read(completionUri);
        check(completed.finishedMs >= firstCompletion && completed.lastWatchMs == completed.finishedMs
                && completed.positionMs == 0 && completed.repeatA == -1 && completed.repeatB == -1,
            "Successive EOF cycles retain completed stored state rather than restoring live loop fields");
        hostPreferences.edit().putBoolean("remember_selections", false).commit();
        check(navigationStore.saveCompleted(completionUri, completionLive), "Persist EOF without remembered selections");
        completed = navigationStore.read(completionUri);
        check(completed.audioTrack == -1 && !completed.subtitleSelectionSet
                && completed.selectedSubtitleKeys.isEmpty() && completed.playbackSpeed == 1
                && completed.zoomMode == 3,
            "Unremembered EOF restores current global defaults instead of retaining per-media selections");
        check(completed.positionMs == 0 && completed.repeatA == -1 && completed.repeatB == -1
                && completed.fileTimeOverrideMs == 1 && completed.watched
                && completed.lastWatchMs == completed.finishedMs,
            "Unremembered EOF still resets loop state and preserves independent library markers");

        Uri removedQueueUri = Uri.parse("file:///queue/removed-before-eof.mp4");
        PlaybackStateStore.State staleCompletion = navigationStore.read(removedQueueUri);
        staleCompletion.positionMs = 7000; staleCompletion.repeatA = 1000; staleCompletion.repeatB = 2000;
        check(navigationStore.save(removedQueueUri, staleCompletion), "Prepare a removed queue item with a live EOF snapshot");
        check(navigationStore.remove(removedQueueUri), "Remove the queue item before its stale EOF write");
        PlaybackStateStore recreatedNavigationStore = new PlaybackStateStore(hostContext);
        check(!recreatedNavigationStore.saveCompleted(removedQueueUri, staleCompletion)
                && !hostContext.preferences("media-state-v1").contains("uri:" + removedQueueUri),
            "A stale EOF completion cannot recreate a removed queue item");
        check(navigationStore.read(abUri).audioTrack == 2,
            "Rejecting one queue item's stale EOF write leaves other media state intact");

        VideoTransformGesture transformGesture = new VideoTransformGesture();
        transformGesture.begin(1, 10, -5, 100, 200, true);
        check(transformGesture.update(125, 180, 2)
                && transformGesture.zoom() == 2 && transformGesture.panX() == 35 && transformGesture.panY() == -25,
            "Two-finger focus delta composes exact pan with pinch zoom");
        check(transformGesture.update(150, 160, 1)
                && transformGesture.panX() == 60 && transformGesture.panY() == -45,
            "Successive focus deltas accumulate without resetting the existing pan");
        transformGesture.update(150, 160, 4);
        check(transformGesture.zoom() == 5, "Pinch zoom clamps at five");
        transformGesture.update(150, 160, .01f);
        check(transformGesture.zoom() == .25f, "Pinch zoom clamps at one quarter");
        transformGesture.finish();
        check(!transformGesture.update(300, 400, 2)
                && transformGesture.panX() == 60 && transformGesture.panY() == -45,
            "A finished gesture cannot alter pan or zoom");
        transformGesture.begin(transformGesture.zoom(), transformGesture.panX(), transformGesture.panY(), 300, 400, false);
        check(!transformGesture.update(350, 450, 2)
                && transformGesture.panX() == 60 && transformGesture.panY() == -45,
            "Disabled gestures preserve pan and zoom exactly");
        transformGesture.begin(1.5f, 60, -45, 300, 400, true);
        transformGesture.update(300, 400, 1);
        check(transformGesture.panX() == 60 && transformGesture.panY() == -45
                && transformGesture.zoom() == 1.5f,
            "A new gesture preserves prior pan while resetting the focus reference");

        java.util.List<String> labels = SubtitleLanguage.disambiguateLabels(
            java.util.Arrays.asList("captions.fr.srt", "captions.es.srt", "captions.es.srt"),
            java.util.Arrays.asList("/media/captions.fr.srt", "/media/captions.es.srt", "/extra/captions.es.srt"));
        check("captions.fr.srt".equals(labels.get(0))
            && "captions.es.srt (/media/captions.es.srt)".equals(labels.get(1))
            && "captions.es.srt (/extra/captions.es.srt)".equals(labels.get(2)),
            "Duplicate external subtitle names disambiguate with source paths while unique names stay concise");

        BufferPolicy.Plan disk32 = BufferPolicy.forNetwork(1024, false, false, 4096, 20000);
        check(disk32.cacheOnDisk && disk32.diskLimitMb == 1024 && disk32.totalRamMb() == 128
            && disk32.forwardMb == 109 && disk32.backMb == 19 && disk32.backPercent == 15,
            "32-bit 1GB streaming buffer spills to disk while keeping total RAM budget <= 128MiB (85/15 split)");
        BufferPolicy.Plan disk32Max = BufferPolicy.forNetwork(2048, false, false, 4096, 20000);
        check(disk32Max.cacheOnDisk && disk32Max.diskLimitMb == 2048 && disk32Max.totalRamMb() == 128,
            "32-bit 2GB streaming buffer uses disk cache up to 2GB");
        BufferPolicy.Plan disk32LowRam = BufferPolicy.forNetwork(1024, false, true, 512, 20000);
        check(disk32LowRam.cacheOnDisk && disk32LowRam.diskLimitMb == 1024 && disk32LowRam.totalRamMb() == 64
            && disk32LowRam.forwardMb == 54 && disk32LowRam.backMb == 10,
            "32-bit low-RAM disk cache still honors 64MiB total RAM ceiling");
        check(!BufferPolicy.forNetwork(1024, true, false, 1024, 1024).cacheOnDisk,
            "Network disk cache honors storage headroom");
        BufferPolicy.Plan diskClamped = BufferPolicy.forNetwork(2048, false, false, 4096, 2048);
        check(diskClamped.cacheOnDisk && diskClamped.diskLimitMb == 1280,
            "Disk cache clamps below 2GB to preserve 768MiB free storage");
        String options = NetworkRequest.streamOptions(true, "https://h:443");
        check(options.endsWith("reconnect_on_http_error=[429,500,502,503,504],reconnect_delay_max=5,mpvtv_headers_origin=https://h:443")
                && NetworkRequest.streamOptions(false, "").isEmpty(), "mpv receives bracketed retry list and separate delay and origin");
        BufferPolicy.Plan p64 = BufferPolicy.compute(5120, true, false, 4096, 20000);
        check(p64.cacheOnDisk && p64.diskLimitMb == BufferPolicy.MAX_BUFFER_MB
            && p64.totalRamMb() == BufferPolicy.RAM_MAX_MB_64BIT
            && p64.forwardMb == 218 && p64.backMb == 38 && p64.readaheadSecs == 7200,
            "64-bit buffer caps at 2GB disk cache while keeping total RAM strictly bounded");
        BufferPolicy.Plan p64Ram = BufferPolicy.compute(256, true, false, 4096, 20000);
        check(!p64Ram.cacheOnDisk && p64Ram.totalRamMb() == 256 && p64Ram.forwardMb == 218 && p64Ram.backMb == 38
            && p64Ram.diskLimitMb == 0 && p64Ram.readaheadSecs == 600,
            "64-bit 256MiB buffer stays in RAM with 85/15 forward/back split");
        BufferPolicy.Plan p32 = BufferPolicy.compute(5120, false, false, 2048, 20000);
        check(p32.cacheOnDisk && p32.diskLimitMb == BufferPolicy.MAX_BUFFER_MB
            && p32.totalRamMb() <= BufferPolicy.RAM_MAX_MB_32BIT
            && (p32.forwardMb + p32.backMb) < 256,
            "32-bit ABI caps disk cache at 2GB and keeps RAM well below 32-bit limits");
        BufferPolicy.Plan pLowStorageLowRam = BufferPolicy.compute(2048, true, true, 512, 200);
        check(!pLowStorageLowRam.cacheOnDisk && pLowStorageLowRam.totalRamMb() <= BufferPolicy.LOW_RAM_MAX_MB
            && pLowStorageLowRam.backMb == 10 && pLowStorageLowRam.forwardMb == 54,
            "Low-storage low-RAM fallback avoids 512MiB RAM OOM");
        BufferPolicy.Plan pLowRam = BufferPolicy.compute(128, true, true, 256, 20000);
        check(!pLowRam.cacheOnDisk && pLowRam.totalRamMb() == BufferPolicy.LOW_RAM_MAX_MB,
            "Low-RAM devices clamp in-memory buffer safely");
        BufferPolicy.Plan pDefault = BufferPolicy.compute(64, false, false, 1024, 20000);
        check(!pDefault.cacheOnDisk && pDefault.totalRamMb() == 64 && pDefault.forwardMb == 54 && pDefault.backMb == 10
            && pDefault.readaheadSecs == 300,
            "Default 64MiB buffer stays in-memory with 15% backward share");
        BufferPolicy.Plan tv4g512 = BufferPolicy.forNetwork(512, false, false, 3841, 1800, 20000);
        check(!tv4g512.cacheOnDisk && tv4g512.totalRamMb() == 512 && tv4g512.forwardMb == 435 && tv4g512.backMb == 77
            && tv4g512.readaheadSecs == 1200,
            "4GB 32-bit Android TV supports 512MB RAM-only sliding ring buffer with 85/15 split and 1200s readahead");
        BufferPolicy.Plan tv4gTight = BufferPolicy.forNetwork(512, false, false, 3841, 600, 20000);
        check(!tv4gTight.cacheOnDisk && tv4gTight.totalRamMb() == 300 && tv4gTight.forwardMb == 255 && tv4gTight.backMb == 45,
            "4GB TV clamps total RAM buffer safely when available RAM is tight");
        BufferPolicy.Plan tv4gDisk = BufferPolicy.forNetwork(2048, false, false, 3841, 1800, 20000);
        check(tv4gDisk.cacheOnDisk && tv4gDisk.diskLimitMb == 2048 && tv4gDisk.totalRamMb() == 128
            && tv4gDisk.forwardMb == 109 && tv4gDisk.backMb == 19,
            "4GB 32-bit TV spills 2GB target to disk while keeping RAM packet-header cap lean at 128MB");

        // Configurable backward seek buffer share + clamping + 4 MiB floor + live disk limit checks
        check(BufferPolicy.clampBackPercent(0) == 5 && BufferPolicy.clampBackPercent(80) == 50
            && BufferPolicy.clampBackPercent(25) == 25,
            "Backward buffer percentage clamps strictly to [5, 50]");
        BufferPolicy.Plan p25 = BufferPolicy.forNetwork(512, 25, false, false, 3841, 1800, 20000);
        check(!p25.cacheOnDisk && p25.totalRamMb() == 512 && p25.forwardMb == 384 && p25.backMb == 128
            && p25.backPercent == 25 && p25.readaheadSecs == 1200,
            "25% backward share splits 512MB RAM cleanly to 384MB ahead / 128MB back");
        BufferPolicy.Plan p50 = BufferPolicy.forNetwork(128, 50, false, false, 1024, 1024, 20000);
        check(!p50.cacheOnDisk && p50.totalRamMb() == 128 && p50.forwardMb == 64 && p50.backMb == 64
            && p50.readaheadSecs == 600,
            "50% backward share splits 128MB RAM 64/64 while keeping 600s readahead tier");
        BufferPolicy.Plan pTiny = BufferPolicy.forNetwork(8, 5, false, false, 1024, 1024, 20000);
        check(pTiny.totalRamMb() == 8 && pTiny.forwardMb == 4 && pTiny.backMb == 4,
            "8MB minimum buffer honors 4MiB floor for both forward and backward shares");
        long MiB = 1024L * 1024L;
        check(BufferPolicy.computeLiveDiskLimitBytes(1024, 0L, 1024L * MiB, 128) == 0L,
            "Fresh live disk cache requires > 1024 MiB usable storage");
        check(BufferPolicy.computeLiveDiskLimitBytes(1024, 0L, 2048L * MiB, 128) == 1024L * MiB,
            "Fresh live disk cache accepts 1GB when 2GB usable storage leaves >= 768 MiB reserve");
        check(BufferPolicy.computeLiveDiskLimitBytes(2048, 0L, 2048L * MiB, 128) == 1280L * MiB,
            "Fresh live disk cache clamps to usableDisk - 768 MiB reserve");
        check(BufferPolicy.computeLiveDiskLimitBytes(2048, 600L * MiB, 1024L * MiB, 128) == 856L * MiB,
            "Active live disk cache accounts for existing file bytes plus remaining reserve headroom");
        check(BufferPolicy.computeLiveDiskLimitBytes(2048, 0L, 850L * MiB, 128) == 0L,
            "Live disk cache returns 0 when headroom cannot exceed RAM cap");

        String secret = "FixtureMarker";
        for (String line : new String[] {
                "Cookie: a=value; b=" + secret, "Set-Cookie: x=1, b=" + secret,
                "Authorization: Bearer " + secret, "https://example.invalid/x?k=" + secret,
                "smb://user:" + secret + "@example.invalid/share",
                "webdavs://user:a)" + secret + "@example.invalid/path"}) {
            String clean = DiagnosticLog.scrub(line + "\nNext event");
            check(!clean.contains(secret) && clean.endsWith("\nNext event"),
                    "Scrub complete secret without consuming next event");
        }
        java.io.File tail = java.io.File.createTempFile("report-tail", ".log");
        try {
            for (String end : new String[]{"", "\n", "\nNext event"}) {
                try (java.io.FileOutputStream stream = new java.io.FileOutputStream(tail)) {
                    stream.write(("Cookie: " + secret + end).getBytes("UTF-8"));
                }
                StringBuilder report = new StringBuilder();
                DiagnosticLog.appendFileTail(report, "fixture", tail, secret.length() + end.length());
                check(report.indexOf(secret) < 0 && (end.length() < 2 || report.indexOf("Next event") >= 0),
                        "Discard truncated first line of report tail");
            }
        } finally {
            tail.delete();
        }

        java.util.Map<String, Object> samplePrefs = new java.util.LinkedHashMap<>();
        samplePrefs.put("tv_mode", true);
        samplePrefs.put("network_buffer_mb", "512");
        samplePrefs.put("subtitle_position", 92);
        samplePrefs.put("custom_long", 123456789012L);
        samplePrefs.put("player_fast_speed", 2.25f);
        samplePrefs.put("excluded_paths", new java.util.HashSet<>(Arrays.asList("/a", "/b")));
        samplePrefs.put("search_history", "secret-query");
        samplePrefs.put("document_trees", new java.util.HashSet<>(Arrays.asList("content://tree")));
        samplePrefs.put("subtitle_provider_url", "https://api.opensubtitles.com/api/v1");
        samplePrefs.put("subtitle_provider_key_header", "X-Custom-Key");
        samplePrefs.put("subtitle_provider_api_key", "super-secret-key");
        samplePrefs.put("subtitle_provider_token", "super-secret-token");
        samplePrefs.put("subtitle_provider_username", "secret-user");
        samplePrefs.put("subtitle_provider_password", "secret-pass");
        samplePrefs.put("subtitle_provider_base_url", "https://vip-api.opensubtitles.com/api/v1");
        samplePrefs.put(NetworkShareStore.PREF_KEY, "[{\"host\":\"192.168.1.5\",\"password\":\"nas-secret\"}]");
        samplePrefs.put("media_title:file:///movie.mkv", "Movie");
        String exportedJson = SettingsBackup.toJson(samplePrefs);
        check(!exportedJson.contains("super-secret-key") && !exportedJson.contains("super-secret-token")
                && !exportedJson.contains("secret-user") && !exportedJson.contains("secret-pass")
                && !exportedJson.contains("vip-api.opensubtitles.com")
                && !exportedJson.contains("api.opensubtitles.com")
                && !exportedJson.contains("X-Custom-Key")
                && !exportedJson.contains("nas-secret")
                && !exportedJson.contains("secret-query") && !exportedJson.contains("content://tree")
                && !exportedJson.contains("media_title:"),
            "Settings export excludes secrets, provider URLs, history, and device-local SAF grants");
        java.util.Map<String, Object> restored = SettingsBackup.fromJson(exportedJson);
        check(Boolean.TRUE.equals(restored.get("tv_mode"))
                && "512".equals(restored.get("network_buffer_mb"))
                && Integer.valueOf(92).equals(restored.get("subtitle_position"))
                && Long.valueOf(123456789012L).equals(restored.get("custom_long"))
                && Math.abs(((Float) restored.get("player_fast_speed")) - 2.25f) < 0.001f
                && restored.get("excluded_paths").equals(new java.util.HashSet<>(Arrays.asList("/a", "/b")))
                && restored.size() == 6,
            "Settings backup round-trips all SharedPreferences value types cleanly");
        boolean rejectedBad = false;
        try { SettingsBackup.fromJson("{\"format\":\"other\",\"settings\":{}}"); }
        catch (IOException expected) { rejectedBad = true; }
        check(rejectedBad, "Settings import rejects unsupported format");

        IdleDimmer dimmer = new IdleDimmer();
        check(!dimmer.update(0L, 300_000L, false, true), "Idle dimmer stays off while playing");
        check(!dimmer.update(10_000L, 300_000L, true, true), "Idle dimmer does not trigger immediately on pause");
        check(!dimmer.update(309_999L, 300_000L, true, true), "Idle dimmer waits full timeout before dimming");
        check(dimmer.update(310_000L, 300_000L, true, true) && dimmer.isDimmed(),
            "Idle dimmer activates after 5 minutes of paused inactivity");
        dimmer.activity(315_000L);
        check(!dimmer.isDimmed() && !dimmer.update(315_100L, 300_000L, true, true),
            "User activity immediately wakes screen and restarts idle countdown");
        check(dimmer.update(615_000L, 300_000L, true, true),
            "Idle dimmer re-activates after another 5 idle minutes");
        check(!dimmer.update(616_000L, 300_000L, false, true) && !dimmer.isDimmed(),
            "Resuming playback clears idle dimmer");
        check(!dimmer.update(1_000_000L, 0L, true, true), "Zero timeout disables idle dimmer");

        // Night mode (dialogue boost) AudioEffects verification
        AudioEffects.State night = new AudioEffects.State();
        check(!night.nightMode && AudioEffects.filters(night, false, false).isEmpty(),
            "Night mode is off by default with zero filter overhead");
        night.nightMode = true;
        String nightFilter = AudioEffects.filters(night, false, false);
        check(nightFilter.contains("dynaudnorm="), "Night mode enables dynaudnorm independently of EQ");
        AudioEffects.State nightCopy = night.copy();
        check(nightCopy.nightMode, "AudioEffects.State.copy preserves nightMode");

        // NetworkShareStore JSON round-trip
        NetworkShareStore.Share smbShare = new NetworkShareStore.Share(
            "id-1", "Living Room NAS", NetworkShareStore.PROTO_SMB, "192.168.1.20", 0, "Movies", "alice", "pw", "WORKGROUP", false);
        NetworkShareStore.Share davShare = new NetworkShareStore.Share(
            "id-2", "Cloud DAV", NetworkShareStore.PROTO_WEBDAV, "nas.example", 0, "/dav", "bob", "pw2", "", true);
        List<NetworkShareStore.Share> sharesRoundTrip = NetworkShareStore.fromJson(
            NetworkShareStore.toJson(Arrays.asList(smbShare, davShare)));
        check(sharesRoundTrip.size() == 2 && sharesRoundTrip.get(0).port == 445
                && "Movies".equals(sharesRoundTrip.get(0).path)
                && sharesRoundTrip.get(1).port == 443 && sharesRoundTrip.get(1).useHttps
                && "https://nas.example/dav/".equals(WebDavClient.buildBaseUrl(sharesRoundTrip.get(1))),
            "NetworkShareStore round-trips SMB & WebDAV shares with protocol default ports");

        // WebDAV PROPFIND XML parsing + loopback HTTP PROPFIND server test
        String sampleDavXml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\">"
            + "<d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>"
            + "<d:response><d:href>/dav/Show%20One/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>"
            + "<d:response><d:href>/dav/Movie.4K.mkv</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>4294967296</d:getcontentlength></d:prop></d:propstat></d:response>"
            + "</d:multistatus>";
        List<WebDavClient.Entry> davEntries = WebDavClient.parsePropfindXml(
            new java.net.URL("https://nas.example/dav/"), sampleDavXml);
        check(davEntries.size() == 2 && davEntries.get(0).directory && "Show One".equals(davEntries.get(0).name)
                && !davEntries.get(1).directory && "Movie.4K.mkv".equals(davEntries.get(1).name)
                && davEntries.get(1).size == 4294967296L,
            "WebDavClient skips self entry, sorts directories first, and decodes names & 64-bit sizes");
        check("Basic Ym9iOnB3Mg==".equals(WebDavClient.basicAuthHeader("bob", "pw2")),
            "WebDavClient encodes HTTP Basic Authorization header");
        NetworkShareStore.Share spacedDav = new NetworkShareStore.Share(
            "id-3", "Spaced", NetworkShareStore.PROTO_WEBDAV, "nas.example", 443, "/My Videos/4K%20HDR", "", "", "", true);
        check("https://nas.example/My%20Videos/4K%20HDR/".equals(WebDavClient.buildBaseUrl(spacedDav)),
            "WebDavClient percent-encodes spaces in base path while preserving existing %XX escapes");
        try (java.net.ServerSocket davServer = new java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
            final int davPort = davServer.getLocalPort();
            final String[] seenMethod = new String[1];
            Thread srv = new Thread(() -> {
                try (java.net.Socket s = davServer.accept()) {
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream()));
                    seenMethod[0] = br.readLine();
                    String l;
                    while ((l = br.readLine()) != null && !l.isEmpty()) { }
                    byte[] body = sampleDavXml.getBytes("UTF-8");
                    java.io.OutputStream o = s.getOutputStream();
                    o.write(("HTTP/1.1 207 Multi-Status\r\nContent-Type: application/xml\r\nContent-Length: "
                        + body.length + "\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1"));
                    o.write(body);
                    o.flush();
                } catch (Exception ignored) { }
            });
            srv.start();
            List<WebDavClient.Entry> liveDav = WebDavClient.list("http://127.0.0.1:" + davPort + "/dav/", "bob", "pw2");
            srv.join(3000);
            check(seenMethod[0] != null && seenMethod[0].startsWith("PROPFIND /dav/ HTTP/1.1") && liveDav.size() == 2,
                "WebDavClient executes raw HTTP PROPFIND Depth:1 cleanly over loopback");
        }

        // Smb2Client RFC 1320 MD4 & RFC 4493 AES-128-CMAC known cryptographic test vectors
        check("31d6cfe0d16ae931b73c59d7e0c089c0".equals(hex(Smb2Client.md4(new byte[0])))
                && "a448017aaf21d8525fc10ae87aa6729d".equals(hex(Smb2Client.md4("abc".getBytes("US-ASCII"))))
                && "a4f49c406510bdcab6824ee7c30fd852".equals(hex(Smb2Client.md4("Password".getBytes("UTF-16LE")))),
            "Smb2Client pure-Java MD4 matches RFC 1320 and NTLMv2 NT-hash vectors");
        byte[] cmacKey = {0x2b, 0x7e, 0x15, 0x16, 0x28, (byte) 0xae, (byte) 0xd2, (byte) 0xa6,
            (byte) 0xab, (byte) 0xf7, 0x15, (byte) 0x88, 0x09, (byte) 0xcf, 0x4f, 0x3c};
        check("bb1d6929e95937287fa37d129b756746".equals(hex(Smb2Client.aes128Cmac(cmacKey, new byte[0]))),
            "Smb2Client AES-128-CMAC matches RFC 4493 test vector");

        HostContext transferGuardContext = new HostContext();
        DirectoryMutationGuard transferGuard = new DirectoryMutationGuard(transferGuardContext);
        check(!transferGuard.pending() && !FolderTransfer.recoveryPending(transferGuardContext),
            "Clean host context reports no pending FolderTransfer journal");
        java.io.File tfFile = FolderTransfer.journalFile(transferGuardContext);
        tfFile.getParentFile().mkdirs();
        java.io.File tfBak = new java.io.File(tfFile.getPath() + ".bak");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(tfBak)) {
            out.write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        check(FolderTransfer.recoveryPending(transferGuardContext) && transferGuard.pending()
            && transferGuard.blocks("file:///media/a.mp4", null),
            "Backup-only .bak FolderTransfer journal activates recoveryPending and DirectoryMutationGuard");
        tfBak.delete();
        check(!FolderTransfer.recoveryPending(transferGuardContext) && !transferGuard.pending(),
            "Removing FolderTransfer journal releases DirectoryMutationGuard");

        check("https://media.example/video.mp4".equals(
                NetworkRequest.scrubForStorage("https://alice:s3cr3t@media.example/video.mp4|Authorization=Bearer+tok")),
            "scrubForStorage strips userinfo credentials and pipe headers");
        check("file:///sdcard/a@b/clip.mp4".equals(
                NetworkRequest.scrubForStorage("file:///sdcard/a@b/clip.mp4")),
            "scrubForStorage leaves local file URIs untouched");
        check(NetworkRequest.isAllowedScheme("https") && NetworkRequest.isAllowedScheme("rtmp")
                && NetworkRequest.isAllowedScheme("mmsh") && !NetworkRequest.isAllowedScheme("lavfi")
                && !NetworkRequest.isAllowedScheme("edl") && !NetworkRequest.isAllowedScheme("memory"),
            "isAllowedScheme allows verified media protocols and blocks mpv meta-schemes");
        java.lang.reflect.Constructor<FolderTransfer.Result> transferResultConstructor =
            FolderTransfer.Result.class.getDeclaredConstructor(Uri.class, int.class, boolean.class, boolean.class, List.class);
        transferResultConstructor.setAccessible(true);
        Uri transferDestination = Uri.parse("content://fixture.documents/tree/destination");
        List<String> keptWarning = java.util.Collections.singletonList("KEPT clip.mp4");
        FolderTransfer.Result moveWithKept = transferResultConstructor.newInstance(transferDestination, 1, true, false, keptWarning);
        FolderTransfer.Result recoveredMoveWithKept = transferResultConstructor.newInstance(transferDestination, 1, true, true, keptWarning);
        FolderTransfer.Result cleanMove = transferResultConstructor.newInstance(transferDestination, 1, true, false, java.util.Collections.<String>emptyList());
        FolderTransfer.Result copyWithKept = transferResultConstructor.newInstance(transferDestination, 1, false, false, keptWarning);
        check(moveWithKept.needsReview(), "Move with a KEPT warning requires review");
        check(recoveredMoveWithKept.needsReview(), "Recovered Move with a KEPT warning requires review");
        check(!cleanMove.needsReview(), "Clean Move does not require review");
        check(!copyWithKept.needsReview(), "Copy with a KEPT warning does not require Move review");

        HostContext credCtx = new HostContext();
        PlaybackStateStore credStore = new PlaybackStateStore(credCtx);
        credStore.rememberUrl("https://user:pass@stream.example/live.m3u8|Cookie=sid=1");
        check("https://stream.example/live.m3u8".equals(credStore.preferences().getString("last_url", ""))
                && credStore.history("url_history").size() == 1
                && "https://stream.example/live.m3u8".equals(credStore.history("url_history").get(0)),
            "rememberUrl persists only scrubbed URL without credentials or headers");
        check(credStore.preferences().edit()
                .putString("media_title:https://stream.example/live.m3u8", "Live stream")
                .putString("media_title:file:///media/movie.mp4", "Movie")
                .putString("unrelated_choice", "keep").commit(),
            "Seed per-media titles and an unrelated preference before clearing history");
        credStore.clearHistory();
        check(credStore.preferences().getString("last_url", null) == null
                && credStore.history("url_history").isEmpty(),
            "clearHistory removes last_url and url_history");
        check(!credStore.preferences().contains("media_title:https://stream.example/live.m3u8")
                && !credStore.preferences().contains("media_title:file:///media/movie.mp4")
                && "keep".equals(credStore.preferences().getString("unrelated_choice", "")),
            "clearHistory removes every per-media title while preserving unrelated preferences");

        check("movie".equals(LocalSubtitleRename.editableStem("movie.mp4"))
                && "renamed.mp4".equals(LocalSubtitleRename.preserveExtension("movie.mp4", "renamed"))
                && "renamed.mp4".equals(LocalSubtitleRename.preserveExtension("movie.mp4", "renamed."))
                && "renamed.mkv".equals(LocalSubtitleRename.preserveExtension("movie.mp4", "renamed.mkv")),
            "LocalSubtitleRename preserves original file extension when user edits stem");
        check("New.mp4".equals(LocalSubtitleRename.preserveExtension("Movie.mp4", "New..."))
                && "New.mkv".equals(LocalSubtitleRename.preserveExtension("Movie.mp4", "New.mkv")),
            "Repeated trailing dots preserve the media extension while an explicit override stays unchanged");
        File localFamilyRoot = new File(System.getProperty("java.io.tmpdir"), "mpvtv-local-family-" + System.nanoTime());
        check(localFamilyRoot.mkdir(), "Create isolated local family root");
        try {
            File videoFile = new File(localFamilyRoot, "Song.mp4");
            File attachedAudio = new File(localFamilyRoot, "Song.ac3");
            File unattachedAudio = new File(localFamilyRoot, "Song.mp3");
            File unrelatedAudio = new File(localFamilyRoot, "Other.ac3");
            check(videoFile.createNewFile() && attachedAudio.createNewFile()
                    && unattachedAudio.createNewFile() && unrelatedAudio.createNewFile(),
                "Create local video, attached audio, unattached matching audio and unrelated audio fixtures");
            MediaItem localVideo = new MediaItem(Uri.fromFile(videoFile), videoFile.getName(), "video/mp4",
                localFamilyRoot.getPath(), 0, 0, 0, 0, 0, videoFile);
            LocalSubtitleRename.Plan audioPlan = LocalSubtitleRename.plan(localVideo, "New.mp4",
                Uri.fromFile(attachedAudio).toString());
            check(audioPlan.subtitles.size() == 1
                    && audioPlan.subtitles.get(0).source.file.equals(attachedAudio)
                    && audioPlan.subtitles.get(0).targetName.equals("New.ac3"),
                "Exact attached file URI renames Song.ac3 to New.ac3; Song.mp3 and Other.ac3 stay excluded");
        } finally {
            File[] localFamilyFiles = localFamilyRoot.listFiles();
            if (localFamilyFiles != null) for (File fixture : localFamilyFiles) fixture.delete();
            localFamilyRoot.delete();
        }

        check(SubtitleRepository.availableCharsets().length >= 30,
            "SubtitleRepository exposes at least 30 supported charsets for the settings picker");
        byte[] sjisBytes = "1\r\n00:00:01,000 --> 00:00:03,000\r\nこんにちは世界、これは字幕テストです。\r\n".getBytes("Shift_JIS");
        SubtitleRepository.Decoded sjisDecoded = SubtitleRepository.decode(sjisBytes, "");
        check("Shift_JIS".equals(sjisDecoded.charset) && sjisDecoded.text.contains("こんにちは世界"),
            "Auto charset detection recognizes Shift_JIS Japanese subtitles");
        byte[] euckrBytes = "1\r\n00:00:01,000 --> 00:00:03,000\r\n안녕하세요 한국어 자막 테스트입니다.\r\n".getBytes("EUC-KR");
        SubtitleRepository.Decoded euckrDecoded = SubtitleRepository.decode(euckrBytes, "");
        check("EUC-KR".equals(euckrDecoded.charset) && euckrDecoded.text.contains("안녕하세요"),
            "Auto charset detection recognizes EUC-KR Korean subtitles");
        byte[] gbBytes = "1\r\n00:00:01,000 --> 00:00:03,000\r\n这是一段简体中文字幕自动检测测试内容。\r\n".getBytes("GB18030");
        SubtitleRepository.Decoded gbDecoded = SubtitleRepository.decode(gbBytes, "");
        check("GB18030".equals(gbDecoded.charset) && gbDecoded.text.contains("简体中文字幕"),
            "Auto charset detection recognizes GB18030 Simplified Chinese subtitles");
        byte[] cp1251Bytes = "1\r\n00:00:01,000 --> 00:00:03,000\r\nПривет мир, это тест субтитров на русском языке.\r\n".getBytes("windows-1251");
        SubtitleRepository.Decoded cp1251Decoded = SubtitleRepository.decode(cp1251Bytes, "");
        check("windows-1251".equals(cp1251Decoded.charset) && cp1251Decoded.text.contains("Привет мир"),
            "Auto charset detection recognizes windows-1251 Cyrillic subtitles");

        testSubtitleAutoSync();
        testSingleFileMoveIntegrity();
        testFolderMoveDestinationIntegrity();
        System.out.println("Core algorithms: " + checks + " checks passed");
    }

    private static void testSubtitleAutoSync() {
        check(SubtitleAutoSync.SPEED_PRESETS.length >= 5
                && Math.abs(SubtitleAutoSync.SPEED_PRESETS[0].speed - 1.0) < 1e-9,
            "SubtitleAutoSync exposes FPS drift presets starting with 100% reset");
        long offLate = SubtitleAutoSync.offsetForHeardCue(125_400L, 121_000L, 1.0);
        check(offLate == 4400L && SubtitleParser.playerTime(121_000L, offLate, 1.0) == 125_400L,
            "offsetForHeardCue delays early subtitles to the heard position");
        long offEarly = SubtitleAutoSync.offsetForHeardCue(90_000L, 102_500L, 1.0);
        check(offEarly == -12_500L && SubtitleParser.playerTime(102_500L, offEarly, 1.0) == 90_000L,
            "offsetForHeardCue advances late subtitles to the heard position");
        double palSpeed = SubtitleAutoSync.FPS_25 / SubtitleAutoSync.FPS_23_976;
        long offScaled = SubtitleAutoSync.offsetForHeardCue(600_000L, 625_625L, palSpeed);
        check(Math.abs(SubtitleParser.playerTime(625_625L, offScaled, palSpeed) - 600_000L) <= 1L,
            "offsetForHeardCue accounts for non-100% subtitle speed");

        // Constant positive offset (+3750 ms) with deterministic jitter and missing/extra cues.
        long[] posGaps = {3100, 9400, 2700, 14200, 5800, 3900, 11700, 4400, 8600, 2300,
            16500, 5200, 7300, 3600, 12900, 4800, 6100, 10400, 2900, 13800,
            4500, 8100, 3300, 15100, 5700, 6900, 2600, 11200, 4100, 9800};
        long[] refPos = new long[30];
        long[] tgtPos = new long[34];
        long posAcc = 12_000L;
        for (int i = 0; i < 30; i++) {
            posAcc += posGaps[i];
            refPos[i] = posAcc;
        }
        for (int i = 0; i < 30; i++) {
            long jitter = ((i % 5) - 2) * 18L;
            tgtPos[i] = refPos[i] - 3750L + jitter;
        }
        tgtPos[30] = 5_000L; tgtPos[31] = 260_000L; tgtPos[32] = 275_000L; tgtPos[33] = 290_000L;
        SubtitleAutoSync.Alignment posAlign = SubtitleAutoSync.align(tgtPos, refPos);
        check(posAlign != null && Math.abs(posAlign.offsetMs - 3750L) <= 35L
                && Math.abs(posAlign.speed - 1.0) < 1e-6 && posAlign.matchedCues >= 28,
            "Auto-sync recovers positive constant offset with jitter and extra cues");

        // Constant negative offset (-14200 ms) with a sparse, genuinely non-periodic reference track.
        long[] nonPeriodicGaps = {4200, 11800, 3100, 7900, 15400, 2800, 6300, 19200, 5100, 8700,
            3400, 13600, 4900, 9500, 2600, 14100, 7200, 3800, 11300, 6100};
        long[] tgtNeg = new long[nonPeriodicGaps.length];
        long acc = 35_000L;
        for (int i = 0; i < nonPeriodicGaps.length; i++) {
            acc += nonPeriodicGaps[i];
            tgtNeg[i] = acc;
        }
        long[] refNeg = new long[12];
        for (int i = 0; i < 12; i++) refNeg[i] = tgtNeg[i + 3] - 14_200L + ((i % 3) - 1) * 20L;
        SubtitleAutoSync.Alignment negAlign = SubtitleAutoSync.align(tgtNeg, refNeg);
        check(negAlign != null && Math.abs(negAlign.offsetMs + 14_200L) <= 35L
                && Math.abs(negAlign.speed - 1.0) < 1e-6 && negAlign.matchedCues == 12,
            "Auto-sync recovers negative constant offset from a sparse non-periodic reference track");

        // Strictly periodic timelines have identical competing peaks and must be rejected as ambiguous.
        long[] periodicTgt = new long[20];
        long[] periodicRef = new long[12];
        for (int i = 0; i < 20; i++) periodicTgt[i] = 40_000L + i * 9_000L;
        for (int i = 0; i < 12; i++) periodicRef[i] = periodicTgt[i + 3] - 14_200L;
        check(SubtitleAutoSync.align(periodicTgt, periodicRef) == null,
            "Auto-sync rejects ambiguous periodic timelines with tied competing peaks");

        // Monotonic 1-to-1 matching prevents 3 clustered ref cues from matching a single target cue.
        check(SubtitleAutoSync.align(new long[] {10_000L, 50_000L, 90_000L},
                new long[] {10_000L, 10_200L, 10_400L}) == null,
            "Auto-sync enforces 1-to-1 matching so clustered cues cannot inflate confidence");

        // Unrelated dense timelines must not produce spurious low-coverage alignments.
        long[] denseTgt = new long[200];
        long[] unrelatedRef = new long[40];
        long tCursor = 1_000L;
        for (int i = 0; i < denseTgt.length; i++) {
            tCursor += 2_100L + ((i * 37) % 11) * 230L;
            denseTgt[i] = tCursor;
        }
        long rCursor = 12_345L;
        for (int i = 0; i < unrelatedRef.length; i++) {
            rCursor += 11_111L + ((i * 19) % 7) * 977L;
            unrelatedRef[i] = rCursor;
        }
        check(SubtitleAutoSync.align(denseTgt, unrelatedRef) == null,
            "Auto-sync rejects unrelated timelines instead of accepting random matches");

        // 23.976 -> 25 fps drift + 1500 ms constant shift over 20 minutes.
        // Target cue at t displays at player time t / palSpeed + 1500 = ref.
        long[] refDrift = new long[40];
        long[] tgtDrift = new long[40];
        long dAcc = 20_000L;
        for (int i = 0; i < 40; i++) {
            dAcc += 22_000L + ((i * 13) % 7) * 3_100L;
            refDrift[i] = dAcc;
            long jitter = ((i % 3) - 1) * 15L;
            tgtDrift[i] = Math.round((refDrift[i] - 1500L) * palSpeed) + jitter;
        }
        SubtitleAutoSync.Alignment driftAlign = SubtitleAutoSync.align(tgtDrift, refDrift);
        check(driftAlign != null && Math.abs(driftAlign.speed - palSpeed) < 1e-4
                && Math.abs(driftAlign.offsetMs - 1500L) <= 50L && driftAlign.matchedCues >= 38,
            "Auto-sync detects 23.976->25 fps speed drift together with constant offset");

        // 24 -> 25 fps drift over a 45-minute span (ranked cleanly against 23.976->25 fps).
        double pal24Speed = SubtitleAutoSync.FPS_25 / SubtitleAutoSync.FPS_24;
        long[] ref24 = new long[50];
        long[] tgt24 = new long[50];
        long d24 = 30_000L;
        for (int i = 0; i < 50; i++) {
            d24 += 45_000L + ((i * 17) % 9) * 2_900L;
            ref24[i] = d24;
            tgt24[i] = Math.round((ref24[i] + 2200L) * pal24Speed);
        }
        SubtitleAutoSync.Alignment drift24 = SubtitleAutoSync.align(tgt24, ref24);
        check(drift24 != null && Math.abs(drift24.speed - pal24Speed) < 1e-4
                && Math.abs(drift24.offsetMs + 2200L) <= 50L && drift24.matchedCues >= 48,
            "Auto-sync detects 24->25 fps drift distinctly from 23.976->25 fps");

        Cancellation preCancelled = new Cancellation();
        preCancelled.cancel();
        check(SubtitleAutoSync.align(tgtPos, refPos, preCancelled) == null,
            "Auto-sync aborts immediately when cancellation token is cancelled");

        check(SubtitleAutoSync.align(new long[] {1000L, 5000L}, new long[] {1000L, 5000L}) == null,
            "Auto-sync rejects inputs with fewer than 3 cues");
        check(SubtitleAutoSync.align(new long[] {1000L, 5000L, 9000L},
                new long[] {500_000L, 600_000L, 700_000L}) == null,
            "Auto-sync returns null when tracks are outside alignment window");
    }

    private static void testSingleFileMoveIntegrity() throws Exception {
        File root = new File(System.getProperty("java.io.tmpdir"), "mpvtv-single-move-" + System.nanoTime());
        check(root.mkdirs(), "Create single-file Move integrity fixtures");
        byte[] payload = "verified-move-payload".getBytes("UTF-8");
        try {
            File shortSource = new File(root, "short-source.mp4"), shortOutput = new File(root, "short-output");
            write(shortSource, payload); check(shortOutput.mkdir(), "Create short-read destination");
            boolean shortReadFailed = false;
            try {
                MediaRepository.copyVerifiedFile(shortOutput, "movie.mp4", true, true, payload.length,
                    () -> new ByteArrayInputStream(Arrays.copyOf(payload, payload.length - 3)),
                    new Cancellation(), null, target -> { if (!shortSource.delete()) throw new IOException("Source deletion failed"); });
            } catch (IOException expected) { shortReadFailed = true; }
            check(shortReadFailed && shortSource.isFile() && shortOutput.list().length == 0,
                "Early-EOF Move keeps its source and removes unverified output");

            File unknownSource = new File(root, "unknown-source.mp4"), unknownOutput = new File(root, "unknown-output");
            write(unknownSource, payload); check(unknownOutput.mkdir(), "Create unknown-size destination");
            boolean unknownSizeFailed = false;
            try {
                MediaRepository.copyVerifiedFile(unknownOutput, "movie.mp4", true, true, -1,
                    () -> new FileInputStream(unknownSource), new Cancellation(), null,
                    target -> { if (!unknownSource.delete()) throw new IOException("Source deletion failed"); });
            } catch (IOException expected) { unknownSizeFailed = true; }
            check(unknownSizeFailed && unknownSource.isFile() && unknownOutput.list().length == 0,
                "Unknown-size Move keeps its source and removes unverified output");

            File copySource = new File(root, "copy-source.mp4"), copyOutput = new File(root, "copy-output");
            write(copySource, payload); check(copyOutput.mkdir(), "Create short-copy destination");
            boolean shortCopyFailed = false;
            try {
                MediaRepository.copyVerifiedFile(copyOutput, "movie.mp4", true, false, payload.length,
                    () -> new ByteArrayInputStream(Arrays.copyOf(payload, 2)), new Cancellation(), null,
                    target -> { throw new IOException("Unexpected completion"); });
            } catch (IOException expected) { shortCopyFailed = true; }
            check(shortCopyFailed && copySource.isFile() && copyOutput.list().length == 0,
                "Known-size Copy also rejects an early EOF and cleans partial output");

            File validSource = new File(root, "valid-source.mp4"), validOutput = new File(root, "valid-output");
            write(validSource, payload); check(validOutput.mkdir(), "Create verified Move destination");
            Uri moved = MediaRepository.copyVerifiedFile(validOutput, "movie.mp4", true, true, validSource.length(),
                () -> new FileInputStream(validSource), new Cancellation(), null,
                target -> { if (!validSource.delete()) throw new IOException("Source deletion failed"); });
            check(!validSource.exists() && Arrays.equals(payload, readBytes(new File(moved.getPath())))
                    && sha256(payload).equals(sha256(readBytes(new File(moved.getPath())))),
                "Matching source size and target SHA-256 allow Move completion");
        } finally { deleteTree(root); }
    }

    private static void testFolderMoveDestinationIntegrity() throws Exception {
        File root = new File(System.getProperty("java.io.tmpdir"), "mpvtv-folder-move-" + System.nanoTime());
        File sourceRoot = new File(root, "source");
        check(sourceRoot.mkdirs(), "Create folder Move integrity fixtures");
        HostContext context = new HostContext();
        byte[] original = "complete-folder-move".getBytes("UTF-8");
        File source = new File(sourceRoot, "movie.mp4"), destination = new File(root, "published.mp4");
        write(source, original);
        // The journal still describes the verified copy, but the live output was truncated afterwards.
        write(destination, Arrays.copyOf(original, original.length - 4));
        try {
            Class<?> recordClass = Class.forName("io.github.kvelzer.mpvtv.core.FolderTransfer$Record");
            Class<?> entryClass = Class.forName("io.github.kvelzer.mpvtv.core.FolderTransfer$Entry");
            Class<?> verifierClass = Class.forName("io.github.kvelzer.mpvtv.core.FolderTransfer$DestinationVerifier");
            java.lang.reflect.Constructor<?> recordConstructor = recordClass.getDeclaredConstructor();
            java.lang.reflect.Constructor<?> entryConstructor = entryClass.getDeclaredConstructor();
            recordConstructor.setAccessible(true); entryConstructor.setAccessible(true);
            Object record = recordConstructor.newInstance(), entry = entryConstructor.newInstance();
            setField(record, "id", java.util.UUID.randomUUID().toString());
            setField(record, "source", sourceRoot.getCanonicalPath());
            setField(record, "tree", "content://fixture.documents/tree/root");
            setField(record, "phase", "CLEANING_SOURCE"); setField(record, "move", true);
            setField(entry, "relative", source.getName()); setField(entry, "size", (long) original.length);
            setField(entry, "sha256", sha256(original)); setField(entry, "status", "COPIED");
            setField(entry, "destination", Uri.fromFile(destination).toString());
            @SuppressWarnings("unchecked") List<Object> entries = (List<Object>) getField(record, "entries");
            entries.add(entry);
            Object verifier = Proxy.newProxyInstance(CoreTest.class.getClassLoader(), new Class<?>[] {verifierClass},
                (proxy, method, args) -> {
                    if (!"matches".equals(method.getName())) throw new UnsupportedOperationException(method.getName());
                    Uri uri = Uri.parse((String) args[0]); long expectedSize = (Long) args[1];
                    String expectedDigest = (String) args[2]; ((Cancellation) args[3]).check();
                    File live = new File(uri.getPath());
                    return live.isFile() && live.length() == expectedSize && expectedDigest.equals(sha256(readBytes(live)));
                });
            Method clean = FolderTransfer.class.getDeclaredMethod("cleanMovedSources", android.content.Context.class,
                recordClass, Cancellation.class, FolderTransfer.Progress.class, verifierClass);
            clean.setAccessible(true);
            Throwable failure = null;
            try { clean.invoke(null, context, record, new Cancellation(), null, verifier); }
            catch (InvocationTargetException expected) { failure = expected.getCause(); }
            check(failure instanceof IOException && source.isFile() && "KEPT".equals(getField(entry, "status")),
                "Truncated destination keeps the source with KEPT status instead of unlinking it");
            check(FolderTransfer.recoveryPending(context), "Destination mismatch retains the recovery journal");
            String journal = new String(readBytes(FolderTransfer.journalFile(context)), "UTF-8");
            check(journal.contains("\"status\":\"KEPT\"") && journal.contains("Destination changed or unreadable"),
                "Recovery journal persists KEPT status and destination verification warning");
            write(destination, original);
            long previousTime = source.lastModified();
            byte[] updated = original.clone();
            updated[0] ^= 1;
            write(source, updated);
            check(source.setLastModified(previousTime), "Restore source timestamp after same-length edit");
            setField(entry, "status", "COPIED");
            clean.invoke(null, context, record, new Cancellation(), null, verifier);
            check("KEPT".equals(getField(entry, "status")) && Arrays.equals(readBytes(source), updated)
                    && getField(record, "warnings").toString().contains("Source changed or unreadable"),
                "Recovered Move rejects a same-size in-place edit even with the original timestamp");
            boolean unknown = false;
            try { MediaRepository.requireMoveSize(-1); } catch (IOException expected) { unknown = true; }
            check(unknown, "Deferred deletion also requires known source size before copying");
        } finally {
            deleteTree(context.getFilesDir().getParentFile());
            deleteTree(root);
        }
    }

    private static Object getField(Object target, String name) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); return field.get(target);
    }
    private static void setField(Object target, String name, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true); field.set(target, value);
    }
    private static void write(File file, byte[] bytes) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(bytes); }
    }
    private static byte[] readBytes(File file) throws IOException {
        try (InputStream input = new FileInputStream(file); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) >= 0) if (count > 0) output.write(buffer, 0, count);
            return output.toByteArray();
        }
    }
    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes)
            value.append(String.format(java.util.Locale.US, "%02x", item & 255));
        return value.toString();
    }
    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder value = new StringBuilder();
        for (byte item : MessageDigest.getInstance("SHA-256").digest(bytes))
            value.append(String.format(java.util.Locale.US, "%02x", item & 255));
        return value.toString();
    }
    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
