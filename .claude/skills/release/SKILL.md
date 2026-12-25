---
name: release
description: Bump the version, build and sign the audit APK, publish it to dist/, update CHANGELOG and docs, commit and push to main. Use when a set of changes is tested and ready to ship.
---

# Release

1. Check that everything passes:
   ```bash
   export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
   nice -n 10 bash tests/native/run.sh
   nice -n 10 ./gradlew testDebugUnitTest lintDebug assembleDebug
   ```
   Then test the debug build on the phone (device-test skill).
2. Version in `app/build.gradle.kts`: `versionName` x.y.z, `versionCode` = x·10000 + y·100 + z·10.
3. Add a `CHANGELOG.md` entry at the top: `## x.y.z — YYYY-MM-DD`, one bold lead per item, saying what the user notices and why. Update `docs/` and both READMEs (`README.md`, `README.ru.md`) if behaviour changed.
4. Build the signed audit APK:
   ```bash
   nice -n 10 ./gradlew assembleAudit
   cp app/build/outputs/apk/audit/app-audit.apk dist/HiFi-Player-audit.apk
   sha256sum dist/HiFi-Player-audit.apk
   ```
   Put the version and the SHA-256 in `dist/README.md`. `dist/` holds only this one APK.
5. Install it on the phone (`adb install -r dist/HiFi-Player-audit.apk`) and play a track.
6. Commit to `main` (never a branch) and push.
7. When the GitHub checks are green, publish the same APK. Releases hold exactly two versions, the new one and the one before:
   ```bash
   cp dist/HiFi-Player-audit.apk <scratch>/HiFi-Player-x.y.z.apk
   gh release create vx.y.z <scratch>/HiFi-Player-x.y.z.apk --target "$(git rev-parse HEAD)" --title "HiFi Player x.y.z" --notes-file <changelog entry + SHA-256> --latest
   gh release list                                  # more than two? delete the oldest:
   gh release delete v<oldest> --cleanup-tag --yes
   ```

## Keys

`signing/hifi-player.jks` (release, alias `hifi`) and `signing/hifi-audit.jks` (alias `hifi-audit`) were created on 2026-12-17. Their passwords are in `local.properties` (`KEYSTORE_*`, `AUDIT_*`). Both files are gitignored and must never be committed or printed. Android only installs updates signed with the same key: if these keys are lost, users have to uninstall and install again.
