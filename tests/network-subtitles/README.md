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
the video buffer and avoid a new HTTP request. The limited case deliberately
exhausts the inactive subtitle budget and checks that playback and the
secondary cue recover through the normal refresh.
