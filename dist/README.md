# Latest signed test build

`HiFi-Player-audit.apk` is the newest signed build of the *audit* variant
(`com.aiproject.musicplayer.audit`, signed with the local audit test key).
It installs next to the main app and is meant for quick testing and handing out.
This folder always holds exactly one APK: the current one.

| | |
|---|---|
| Version | 0.22.0 (2200) |
| SHA-256 | `e28424df5198100771d18f11edb6b3c402af70157117ec1b2140fa11e90f5d09` |

Install: `adb install -r dist/HiFi-Player-audit.apk`

From 0.20.0 the APK is signed with a new key (the old one was lost). An
installed 0.19.x cannot be updated: uninstall it once, then install this one.
Signing certificate SHA-256: `e165ffd9a0f285506feb8c2568e2bc0b21172bf977e88377a437d9c84d44f332`.
