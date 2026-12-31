# Network subtitle switching

This optional integration test runs the patched mpv CLI against a generated
Matroska file on a throttled loopback HTTP server. The regular Java host tests
can run without a host build of the playback engine.

After the native build has prepared the patched source, use Meson and Ninja
with host development libraries for FFmpeg 7, libass and libplacebo.
The fixture generator needs an ffmpeg executable with libx264.

```sh
meson setup work/subtitle-host work/engine/derived/mpv-embed-sub-overlay \
    -Dauto_features=disabled -Dgl=disabled -Dvulkan=disabled
ninja -C work/subtitle-host mpv
python3 tests/network-subtitles/run.py work/subtitle-host/mpv
```

The RAM and disk cases check primary and secondary text, promotion, ASS,
a cached seek, paused playback, a long cue and a gap. Each switch must keep
the video buffer and avoid a new HTTP request. After a backward seek, both
cases check that selecting an indexed track between cues keeps the buffer
filling, the next cue appears, and a second rewind resumes playback.

The overlap case starts with subtitles disabled and checks that enabling a
track with an uncached active cue still fetches it. The limited case deliberately
exhausts the inactive subtitle budget and checks that playback and the
secondary cue recover through the normal refresh.

The early and late cases rewind behind the initial range, then select ASS
before or after the ranges join. They check exact cues across the reused
interval, repeated seeks, a secondary track and promotion. The disk playback
case samples subtitles while playing through the join without another seek.
The direct case returns to an older range before it joins. The resize case
shrinks and restores the back buffer while two ranges exist. The missing
case exhausts the inactive budget in only the old range and verifies that
the reader continues sequentially when that range lacks the selected cues.

To isolate a case, append `--mode early-ram` or `--mode late-disk` to the
test command. Repeat the flag to run multiple cases.

## Bitmap subtitles and alternate audio

The additional suite requires a C compiler, pkg-config, FFmpeg development
headers and the JDK used by the PGS fixture test. Run from the project root.

```sh
python3 tests/network-subtitles/tracks.py work/subtitle-host/mpv
```

These cases switch a secondary PGS track to primary, select the thirteenth
PGS track, switch through DVD and DVB subtitles, then check clearing and
replay. They also exercise MP4 timed text, AAC and AC-3 changes in both
directions, a rewind across ranges and a forced audio cache miss. The
checks cover decoded cue times, HTTP requests, forward cache, playback
progress and audio sync with null outputs. Real hardware audio output and
passthrough still need device tests.

The budget-audio and budget-pgs cases fully read a two-minute file before
switching tracks with 10 MiB of back cache. They check a 192 kbit/s
alternate audio track and 13 bitmap streams with 90 cue cycles each.
Both must retain playback without a new range request. Genuine gaps and
the forced small-budget tests must still take the safe refresh path.
