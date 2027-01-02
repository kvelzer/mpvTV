# mpvTV licensing and legal notices

Copyright (C) 2026 kvelzer and contributors.

mpvTV is an independent, unofficial Android and Android TV video player
powered by libmpv. It is not affiliated with or endorsed by the mpv project.

## Project license

The mpvTV application, JNI adapter, native patch scripts, build scripts, and
test harnesses are licensed under the GNU General Public License, version 3,
or (at your option) any later version (SPDX: `GPL-3.0-or-later`), unless a
file specifies otherwise. See the bundled `LICENSE` (in APK:
`MPVTV-GPL-3.0.txt`).

This program is distributed in the hope that it will be useful, but WITHOUT
ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.

## Third-party components and fonts

Upstream native libraries retain their authentic copyright notices, licenses,
and exceptions (see `THIRD_PARTY_NOTICES.txt` and `manifest.json`). Generated
subtitle test fixtures under `fixtures/` are dedicated under `CC0-1.0`, while
the fixture generator scripts/programs remain `GPL-3.0-or-later`.

Bundled subtitle fallback font files (`assets/fonts/Rubik-*.ttf`) are static
instances derived from Google Fonts Rubik under the SIL Open Font License 1.1
(see `rubik/OFL.txt`) and are distributed as separate assets alongside the
application.

On 2026-12-31, mpvTV modified libplacebo to release OpenGL transfer fences
after completion. The source archive includes the patch generator in
`scripts/native/gl_fences.py`.

On 2027-01-02, mpvTV modified three libass AArch64 assembly files to fix
`.align` power-of-two constant alignment (`align=16` to `align=4`, 16-byte
alignment). The source archive includes the patch generator in
`scripts/native/libass_asm_align.py`.

## Binary distribution and patents

Every binary release is accompanied by its complete matching Corresponding
Source archive (including pinned upstream native sources, patch scripts, and
build scripts) under GPLv3 section 6.

Compiled builds include upstream FFmpeg software decoders and libplacebo HDR
metadata reshaping. mpvTV makes no warranty regarding third-party software
patents in any jurisdiction; users and redistributors are solely responsible
for compliance with applicable local laws.
