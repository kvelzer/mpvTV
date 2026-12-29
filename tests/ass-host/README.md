# ASS/SSA authored host fixtures

Run from any directory:

```sh
tests/ass-host/run.sh
```

The command needs only Python 3. It validates two independently authored,
CC0-1.0 subtitle documents against the explicit `fixtures/oracle.json`:

- exact ASS and legacy SSA headers, style fields, event fields, raw text, and
  inline override declarations;
- half-open cue activity (`start <= t < end`) at exact boundaries, including
  two overlapping cues and preservation of declaration order;
- karaoke tag kinds, text spans, centisecond durations, and absolute windows;
- transform timing/acceleration and nested target declarations;
- every style/inline font reference against the bundled Rubik font, its exact
  byte hash, pinned public derivation, and authentic SIL OFL 1.1 text.

The checker writes `build/ass-host/result.json` and prints individual check and
fixture counts. `fixtures/provenance.json` is the source and font provenance;
`fixtures/CC0-1.0.txt` applies to the authored ASS/SSA text. Rubik is not CC0:
its separate license and upstream derivation are recorded in that manifest.

These are **input and oracle checks only**. They do not invoke libass, shape or
rasterize glyphs, or resolve font fallback. No production parser is executed.
