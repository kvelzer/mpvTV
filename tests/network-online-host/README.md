# Network and online-provider host tests

Run with `tests/network-online-host/run.sh`.

These are controlled host checks covering:

- Declared streaming protocols (`RTSP`, `RTP`, `RTMP`, `UDP`, `MMS`, `FTP`) and
  `NetworkRequest` header/origin preparation.
- Online subtitle search and download (`SubtitleSearchProvider`) against
  controlled loopback generic JSON and OpenSubtitles-shaped REST endpoints,
  including credential handling, gzip download, committed cache writes, and
  error/cancellation cases (offline, HTTP 401/429, malformed JSON, empty
  results, write failure).
- Standalone host compilation of `PlaybackSession` and `PlaybackService`
  against minimal platform stubs.
- `test_fixture_server.py` exercising search, gzip, HEAD, 403, 429, 404, and
  byte-range responses on the generated fixture server.
