---
name: device-test
description: Install the debug build on the connected Android phone and test it there (formats, seeking, corrupt files, crashes, UI through uiautomator). Use after app or engine changes, before building signed APKs, or when asked to test on the phone.
---

# Testing on the connected phone

The phone is usually a Samsung Galaxy A55 (Android 17, API 37) on USB.

```bash
ADB=~/Android/Sdk/platform-tools/adb
$ADB devices                                   # must list one device
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
nice -n 10 ./gradlew assembleDebug && $ADB install -r app/build/outputs/apk/debug/app-debug.apk
$ADB shell pm grant com.aiproject.musicplayer android.permission.READ_MEDIA_AUDIO
$ADB shell pm grant com.aiproject.musicplayer android.permission.POST_NOTIFICATIONS
$ADB shell pm grant com.aiproject.musicplayer android.permission.BLUETOOTH_CONNECT
```

Packages: debug `com.aiproject.musicplayer`, audit `com.aiproject.musicplayer.audit`
(installs side by side, signed with the key in `signing/`).

## Keep the phone awake

In the app, turn on *Settings → Keep screen on* (or
`adb shell svc power stayon usb`). Otherwise the phone locks after the user's
timeout and every tap goes to the lock screen.

## Test files

Make them with sox, flac, lame and ffmpeg in the scratchpad, then
`adb push` them to `/sdcard/Music/<folder>`. Then
`adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Music/<folder>/<file>`
(or wait for MediaStore). Find each file's id with
`adb shell content query --uri content://media/external/audio/media --projection _id:_display_name`.
MediaStore doesn't index `.wv` and `.tta`: test those through the app's
folder library (SAF) instead.

Open one file directly:

```bash
$ADB shell am start -a android.intent.action.VIEW \
  -d content://media/external/audio/media/<id> -n com.aiproject.musicplayer/.MainActivity
```

## State and taps

- Playing or not: `$ADB shell dumpsys media_session | grep -A3 com.aiproject` (state=3 is playing).
- UI tree: `$ADB exec-out uiautomator dump /dev/tty`. Labels are upper case (`SETTINGS`, `ON`). Tap the centre of the node's `bounds` with `$ADB shell input tap x y`. The bottom tabs are PLAYER, LIBRARY, RADIO, PODCASTS, SOUND; Settings is the gear in the header. While something plays, the moving clock and spectrum make `uiautomator dump` fail ("could not get idle state"): pause first (`input keyevent 127`), or tap by coordinates.
- Screenshot: `$ADB exec-out screencap -p > shot.png`, then look at it.
- Media keys: `input keyevent 126` play, `127` pause, `87` next, `88` previous. Do not lock the phone (`keyevent 223`): only the user can unlock it.
- Engine log: `$ADB logcat -s AudioEngine`.

## Crashes

- The app's own error log comes first: `$ADB shell cat /sdcard/Android/data/com.aiproject.musicplayer/files/logs/errors.log` (crashes, earlier native crashes and ANRs reported by Android, tracks that failed and why, DLNA and USB failures). Native crash tombstones lie next to it as `exit-*-tombstone.pb`: `protoc --decode_raw`. `adb pull` the folder for a closer look.
- `$ADB logcat -b crash -d` (Java and native). A native crash also leaves a tombstone line `*** *** ***` in `$ADB logcat -d`.
- A missing pid on its own is not a crash. The first launch shows a permission dialog (*Nearby devices*), and with it the app process can disappear. Grant the permissions above first, and confirm a crash with a screenshot and the crash log.
- To stress decoders on the phone, push files from `tests/fuzz/regressions/file` with an audio extension, open each one, tap the seek bar in several places, and check the crash log.

## Known limits

- Samsung's MediaCodec has no ALAC decoder (the extractor reports `audio/unknown`), so ALAC `.m4a` files end with an error on this phone.
- In shared mode the stream runs at 48 kHz and the engine resamples. DSD is played as PCM at 88.2 kHz.
