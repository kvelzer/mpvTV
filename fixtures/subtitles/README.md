These generators produce synthetic CC0-1.0 subtitle test fixtures for host
unit tests. The generator scripts/programs themselves are licensed under
GPL-3.0-or-later.

- `generate-pgs.py --output DIRECTORY` emits a synthetic raw PGS bitmap cue
  visible from 1 to 4 seconds.
- `generate-vobsub.c` emits an equivalent synthetic VobSub `.idx`/`.sub` pair
  using host FFmpeg development libraries (`clang`, `pkg-config`,
  `libavformat-dev`, `libavutil-dev`).
