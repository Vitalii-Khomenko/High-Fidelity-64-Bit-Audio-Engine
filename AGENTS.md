# Agent instructions

Shared rules for every coding agent working in this repository: Claude Code
(reads `CLAUDE.md`, which imports this file) and Gemini 4 Neon in Antigravity
(reads `GEMINI.md`, likewise). Keep project knowledge here, not in the agent
files.

## The project

HiFi Player: an Android music player (Kotlin, Jetpack Compose) with its own
64-bit audio engine in C++ (header-only, `src/`), played through Oboe or the
app's own USB Audio Class driver. Used by two people; no store release.

| Path | What |
|---|---|
| `src/core`, `src/output`, `src/dsp` | Engine: `AudioPlayer` (decode thread), `OboeOutput` (lock-free ring, callback), resampler, EQ, limiter, time-stretch |
| `src/decoders` | Own decoders (dr_flac / dr_wav / dr_mp3 with `HiFi Player:` patches, DSD, WavPack, APE, TTA, Opus, Vorbis), MediaCodec bridge, CUE ranges |
| `src/usb` | Own UAC1/UAC2 driver over usbfs |
| `src/jni` | JNI bridge (`AudioEngine.kt` on the Kotlin side) |
| `src/third_party` | Vendored libraries. Local changes are listed in each one's notes (`libtta/CHANGES`: LGPL requires it) |
| `app/src/main/java/com/aiproject/musicplayer` | `playback/` (PlaybackService owns all state), `radio/`, `podcast/`, `net/`, `library/`, `dlna/`, `ui/` (renders `PlayerState`, calls `PlayerCommands`) |
| `tests/native` | Host tests for the engine and the USB driver (ASan + UBSan, optional TSan) |
| `tests/fuzz` | libFuzzer targets and the inputs that once crashed or hung |
| `docs/` | `ARCHITECTURE.md`, `AUDIO_ENGINE.md`, `BUILDING.md`, `TESTING.md`, `ROADMAP.md` |
| `dist/` | Exactly one APK: the latest signed audit build |

## Environment (Linux only)

- JDK 21: `export JAVA_HOME=/usr/lib/jvm/java-21-openjdk` before `./gradlew`. Gradle 9.9, AGP 9.5 (built-in Kotlin), Kotlin 2.5, KSP for Room, compileSdk 37.1.
- SDK `~/Android/Sdk` (in `local.properties`), NDK 28.2.13676358, CMake 3.22.1.
- adb is not on PATH: `~/Android/Sdk/platform-tools/adb`.
- Host tools: clang (with libFuzzer), sox, flac, lame, ffmpeg.

## Rules

- **Git:** work and commit on `main`. Commit in logical steps, and push when a piece of work is done and tested. Extra branches and PRs are fine for checks (CI on a risky change, Dependabot updates): merge them into `main` once green, then delete them.
- **Never commit** keystores, `signing/`, `local.properties` or anything with a password.
- **CPU:** builds and tests run on all threads under `nice -n 10`. Long runs in the background (fuzzing, soak tests) use at most 7 of the 8 threads so the machine stays usable.
- **Debug first:** build and test the debug variant on the phone before building signed APKs.
- **Versions:** every change bumps `versionCode` and `versionName` in `app/build.gradle.kts` (`versionCode` = major·10000 + minor·100 + patch·10, e.g. 0.20.0 → 2000). Fixes are a patch step, features a minor step.
- **Tests:** after changes under `src/`, run `bash tests/native/run.sh`. After changes under `app/`, run `./gradlew testDebugUnitTest lintDebug`. Lint must have 0 errors.
- **Engine:** no locks, allocation, logging or I/O in `OboeOutput::onAudioReady` or the USB packet thread. `AudioPlayer` queries never wait for decoding or I/O.
- **Untrusted input:** files, tags, CUE sheets, DLNA responses and USB descriptors come from outside. Bound every read (`library/BoundedRead.kt`), never trust a size field, and keep the fuzzer happy. A decoder fix gets its input copied into `tests/fuzz/regressions/file/`.
- **Vendored code:** mark every change in `src/decoders/dr_*.h` with `HiFi Player:` and add a line to the library's change list (`src/decoders/DR_LIBS_CHANGES.md`, `src/third_party/*/CHANGES`).
- **App state:** playback state belongs to `PlaybackService`. The UI only renders `PlayerState` and calls `PlayerCommands`. No I/O on the main thread.
- **Docs:** update `CHANGELOG.md` and `docs/` when behaviour changes. The README is in English and Russian (`README.ru.md`): change both.
- **GitHub checks:** after every push, check the results and fix what fails on `main`. Use `gh run list -L 5`, then `gh run view <id> --log-failed` for a red run. Also check open alerts: `gh api repos/{owner}/{repo}/code-scanning/alerts?state=open` (CodeQL), `.../dependabot/alerts?state=open` and `.../secret-scanning/alerts?state=open`. Workflows: `ci.yml` (native tests incl. TSan, unit tests, lint, debug APK), `codeql.yml` (Kotlin and C++), `fuzz.yml` (weekly), and Dependabot (weekly update PRs: let CI pass, check the changelog of the dependency, merge into `main`). An alert in vendored code (`src/third_party`, `dr_*.h`) is either fixed like our own code or dismissed with a reason.
- **Release:** after a version bump, run `./gradlew assembleAudit`. Copy it to `dist/HiFi-Player-audit.apk` (replacing the old one), put the version and SHA-256 in `dist/README.md`, and commit them with the code. Then publish it on GitHub Releases (`vX.Y.Z`, release skill): Releases hold exactly two versions, the new one and the one before; delete older ones with their tags.

## Commands

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
nice -n 10 bash tests/native/run.sh                 # engine, decoders, USB driver, fuzz regressions (~2 min)
TSAN=1 nice -n 10 bash tests/native/run.sh          # + ThreadSanitizer
nice -n 10 ./gradlew testDebugUnitTest lintDebug assembleDebug
~/Android/Sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
nice -n 10 bash tests/fuzz/run.sh 600               # 10 min of fuzzing on 7 threads
nice -n 10 ./gradlew assembleAudit                  # signed audit APK (keys in signing/)
bash scripts/android-debug.sh                       # start the app waiting for a debugger (VS Code attach, port 8700)
```

## Testing on the phone

A Samsung Galaxy A55 (Android 17) is usually connected over USB. In the app,
*Settings → Keep screen on* stops the phone locking while you test without
the user. Procedures for installing, opening files, tapping through
uiautomator and spotting crashes are in `.claude/skills/device-test/SKILL.md`.
The app logs crashes, failed tracks (with the engine's reason), DLNA and USB
failures to `/sdcard/Android/data/com.aiproject.musicplayer/files/logs` (see
the device-test skill): read it after every session on the phone.
Known limitation: Samsung has no ALAC decoder in MediaCodec, so ALAC `.m4a`
files fail on that phone.

## Working together

Claude and Gemini Neon may review each other's work. Claude calls Gemini with
`agy -p "<prompt>" --mode plan` (read-only). A finding from the other agent
is a lead: check it against the code before changing anything.
