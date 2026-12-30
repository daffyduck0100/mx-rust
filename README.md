# MX Rust

[English](README.md) | [العربية](README.ar.md) | [Русский](README.ru.md) | [فارسی](README.fa.md)

An MX Player-like Android video and music player with a **Rust core** — library grouping/sorting/search, theme generation, playback math (seek/zoom/speed/aspect), subtitle parsing/cleaning, codec/container naming, thumbnail demux + YUV conversion and i18n logic all run in Rust; Java is only the Android UI + Media3/MediaCodec glue.

MX Rust recreates the familiar MX Player experience — folder browsing, gesture
controls, subtitle tools and decoder modes — while moving the logic core to
Rust (`libmxcore`): Matroska/WebM demuxing for thumbnails, subtitle parsing
(SRT/VTT/ASS), subtitle sync/speed math, gesture classification, fuzzy search
and resume handling. Honestly: codec decoding itself is done by Android
MediaCodec and FFmpeg (via NextLib), not rewritten in Rust.

## Features

- **MX Player-like UI** — video/music folders, search, resume button
- **Random theme change** — tap the empty top area of the home screen for a new color theme
- **Decoder modes** — HW, HW+ and SW, with automatic fallback
- **Wide codec support** — HEVC Main10, VP9, H.264 Hi10P, DTS/DTS-HD, TrueHD, AC3/E-AC3, FLAC, Opus and more via FFmpeg
- **Fast thumbnails** — Rust Matroska/WebM demuxer feeds frames directly to the decoder, even for 10-bit HEVC
- **Broken-file friendly** — malformed Matroska Cues and timestamp offsets are handled; long (14-hour) videos seek correctly
- **Gestures** — swipe to seek, volume (left) and brightness (right), double-tap pause, long-press 2.0X speed, pinch zoom 50–250%
- **Subtitles** — open, personalize (size, color, background, margins, drag position), sync and speed adjustment
- **Playback speed** — 0.25x to 4x with slider, +/- and manual entry
- **Lock mode** — only the lock icon stays; everything else is locked
- **Background music** — playback continues with a notification (play/pause, next/prev, seek)
- **Selection mode** — multi-select move, copy, rename, delete, info
- **File info** — container, codecs, resolution, tracks, bitrate
- **Resume** — continue from where you stopped, with restart option
- **4 languages** — English, Arabic, Russian, Persian (RTL supported)

## Download

Get the latest APK from the [Releases](../../releases) page.

## Build

Requirements: Android SDK/NDK, Rust with Android targets
(`aarch64-linux-android`, `armv7-linux-androideabi`), Gradle.

```sh
./build-rust.sh   # builds libmxcore.so into app/src/main/jniLibs
./build-apk.sh    # builds the APK
```

## License

GPL-3.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE). Bundled FFmpeg
decoders come from NextLib media3ext (GPL-3.0); Media3 is Apache-2.0.

## Disclaimer

MX Rust is an independent open-source project and is not affiliated with
MX Player or its developers.

#android #video-player #rust #mx-player #media3 #exoplayer #ffmpeg #matroska #mkv #subtitle #music-player #open-source #hevc #vp9

## Internet permission

The app requests internet access only to count installs: on first launch it sends one anonymous ping (app version, Android version, language) so we can see how many installs there are. No personal data is collected, and playback works fully offline.
