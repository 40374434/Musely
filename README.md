# Musely

Android TV Emby / Jellyfin player. Playback experience and fast response first.

Current version: **1.9.41** (versionCode 71)

## Highlights

- Direct Play first, MPV + ExoPlayer (Media3) dual kernel, automatic fallback
- Netflix-style clean UI, smooth deterministic remote focus
- Danmaku, bilingual subtitles, subtitle styling / offset / calibration
- Continue watching, favorites, library filters, search, playback history
- Remote, keyboard and mouse support
- No ads, no analytics SDK, no default reporting; credentials stay on device

Package name `com.emily.musely`, minSdk 24 (Android 7.0), targetSdk 34.
The MPV kernel needs Android 8.0+; Android 7 devices use ExoPlayer only.

## Source layout

```
app/src/main/java/com/emily/musely/   player, UI, API, settings, logic
app/src/main/res/                     Android resources
manual/build-manual.sh                manual build (aapt2 / javac / d8 / apksigner)
tests/test_musely_logic.py            logic tests and source invariants
```

## Build

The manual build needs JDK 17, Android SDK build-tools 34 / platform 34,
and the dependency AAR/JAR files under `manual/deps/` (Media3 1.5.0,
jellyfin-media3 FFmpeg decoder, dev.jdtech.mpv:libmpv 1.1.0, ZXing core),
which are not committed to this repository.

```bash
MUSELY_FLAVOR=release bash manual/build-manual.sh
```

Release signing reads `MUSELY_KEYSTORE_PASSWORD` / `MUSELY_KEY_PASSWORD`
from the environment. Signing keys and personal preset files are never
committed. The `release` flavor ships with no preset danmaku/AI endpoints.

## Tests

```bash
python3 tests/test_musely_logic.py
```

## License

GPL-3.0. See [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md) for
third-party attribution.
