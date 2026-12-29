# Third-party engine and font license notices

This directory preserves authentic upstream license documents and selected
embedded notices from the pinned sources used by mpvTV's native engine and
bundled fallback fonts. Each binary GitHub Release is additionally accompanied
by a complete matching GPL-3.0-or-later Corresponding Source archive.

`manifest.json` records each source revision, source and exported SHA-256,
exact byte spans for extracted comments, both configured engine licenses, and
the engine binary hashes to which the snapshot applies.

After fetching and building the pinned sources, regenerate or verify offline:

```sh
python3 scripts/native/export-notices.py
python3 scripts/native/export-notices.py --check
```

`ndk-headers/` contains authentic Android NDK toolchain and sysroot notices
retained conservatively because NDK headers can contribute inline code during
compilation. Similarly, libplacebo's Jinja, MarkupSafe, and Vulkan-Headers
notices and FreeType's dlg notice are retained as build/source inputs without
implying runtime inclusion.

See `docs/license-audit.md` in the source repository for license selections
and configuration details.
