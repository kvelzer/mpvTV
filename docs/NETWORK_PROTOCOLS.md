# mpvTV network protocol support

mpvTV supports local playback and network streaming through its source-built
libmpv/FFmpeg engine and pure-Java network share clients.

| Protocol / Scheme | Support | Notes |
| --- | --- | --- |
| `http`, `https` | Supported | Range seeks, redirects, HLS/DASH, custom headers scoped strictly to their configured origin (`mpvtv_headers_origin`), system CA bundle TLS verification. |
| `rtsp` | Supported | FFmpeg/mpv RTSP demuxer. |
| `rtp` | Supported | Direct FFmpeg RTP demuxer routing (`scripts/native/rtp-input.py`). |
| `udp` | Supported | MPEG-TS / UDP datagram streams. |
| `ftp` | Supported | Passive FTP streaming via FFmpeg. |
| `smb` (SMB2 / SMB3) | Supported | Built-in zero-dependency Java SMB2/3 client (NTLMv2 + Guest, signing, share discovery) served to libmpv over a loopback-only (`127.0.0.1`) HTTP Range proxy with random per-session path token (`NetworkSharesUi`). |
| `webdav` (`http`/`https`) | Supported | Built-in RFC 4918 `PROPFIND` (`Depth: 1`) browser with optional Basic Auth and direct libmpv HTTP/HTTPS streaming (`NetworkSharesUi`). |
| `file`, `content` | Supported | Local storage, MediaStore, and Android SAF (`DocumentsProvider`) descriptors. |

## External-player Intent interoperability

mpvTV handles `ACTION_VIEW` intents for local and network media URIs and
accepts common external-player extras (`title`, `position`, `headers`, `subs`,
`subs.enable`, `return_result`, `secure_uri`, `sticky`, `decode_mode`). When
`return_result=true` is requested, mpvTV returns `RESULT_OK` with action
`io.github.kvelzer.mpvtv.intent.result.VIEW` and `position`, `duration`, and
`end_by` extras.
