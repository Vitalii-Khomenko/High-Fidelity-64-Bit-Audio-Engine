# Building

## Toolchain

| Component | Version |
|---|---|
| OS | Linux (the only supported development platform) |
| JDK | 21 (`JAVA_HOME=/usr/lib/jvm/java-21-openjdk`) |
| Gradle | 9.9.4 (wrapper) |
| Android Gradle Plugin | 9.5.3 (built-in Kotlin: the Kotlin plugin is only declared, not applied) |
| Kotlin | 2.5.0, Compose compiler plugin 2.5.0, KSP 2.3.16 (Room) |
| Compose BOM | 2026.12.00 (Material3 1.5) |
| compileSdk / targetSdk / minSdk | 37.1 / 35 / 24 |
| NDK | 28.2.13676358 (16 KiB page-size compatible) |
| CMake | 3.22.1 |
| Oboe | 1.9.3 (prefab) |

`local.properties` (ignored by git) must point to the SDK:

```properties
sdk.dir=/path/to/Android/Sdk
```

## Variants

| Command | Output | Package | Signing |
|---|---|---|---|
| `./gradlew assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk` | `com.aiproject.musicplayer` | debug key |
| `./gradlew assembleRelease` | `…/release/app-release.apk` | `com.aiproject.musicplayer` | your release key |
| `./gradlew assembleAudit` | `…/audit/app-audit.apk` | `com.aiproject.musicplayer.audit` | separate test key |

The latest signed audit APK is always published in [`dist/`](../dist/) (one file, replaced on every version bump), so it can be tested or shared without building.

The audit variant is the release build with its own application id and label
(*HiFi Player Audit*), so it installs next to the main app with separate data.

ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64`. The native library is always
compiled with `-O2` so DSD decimation and time-stretching keep up in debug
builds too.

## Signing

No production key is stored in the repository. Add the credentials to
`local.properties`:

```properties
KEYSTORE_FILE=../hifi-player.jks
KEYSTORE_PASSWORD=...
KEY_ALIAS=hifi
KEY_PASSWORD=...

# optional, for assembleAudit
AUDIT_KEYSTORE_FILE=../signing/hifi-audit.jks
AUDIT_KEYSTORE_PASSWORD=...
AUDIT_KEY_ALIAS=hifi-audit
AUDIT_KEY_PASSWORD=...
```

The current keys (created 2026-12-17, replacing lost ones) live in `signing/`,
which git ignores, and `local.properties` points to them:

```properties
KEYSTORE_FILE=../signing/hifi-player.jks
AUDIT_KEYSTORE_FILE=../signing/hifi-audit.jks
```

Create a key with:

```bash
keytool -genkeypair -keystore signing/hifi-player.jks -storetype PKCS12 -alias hifi -keyalg RSA -keysize 3072 -validity 10000
```

Keep the keystores and their passwords backed up: Android only accepts updates
signed with the same key. Builds from 0.20.0 on are signed with the new keys,
so they do not install over 0.19.x: uninstall the old app first.

## Installing

```bash
./gradlew installDebug
# or
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A debug build cannot update an installed release build (different key);
uninstall first or use the audit variant.

## Versioning

Every change bumps `versionCode` and `versionName` in `app/build.gradle.kts`
(see `AGENTS.md`, the rules for Claude and Gemini agents).
