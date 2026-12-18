# Latest signed test build

`HiFi-Player-audit.apk` is the newest signed build of the *audit* variant
(`com.aiproject.musicplayer.audit`, signed with the local audit test key).
It installs next to the main app and is meant for quick testing and handing out.
This folder always holds exactly one APK: the current one.

| | |
|---|---|
| Version | 0.21.0 (2100) |
| SHA-256 | `0dcfa7c124aa95b56dc5e84c07d8c2d3c2ec5aa1a7a1944d765b5ead4ff3eeb4` |

Install: `adb install -r dist/HiFi-Player-audit.apk`

From 0.20.0 the APK is signed with a new key (the old one was lost). An
installed 0.19.x cannot be updated: uninstall it once, then install this one.
Signing certificate SHA-256: `e165ffd9a0f285506feb8c2568e2bc0b21172bf977e88377a437d9c84d44f332`.
