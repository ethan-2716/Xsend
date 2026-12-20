# Development status

Updated: 2026-12-20

## Completed

- Protocol v1 document and fixed ports
- Shared Java core: TLS identity, 6-digit pairing, mutual trust, path safety,
  streaming transfer, SHA-256, resume offsets, automatic reconnect retry
- Desktop Compose UI: device list, manual IP, pairing dialogs, file/folder
  chooser, drag-and-drop target, progress, receive folder
- Android Compose UI: system share intent, file/folder pickers, manual IP,
  pairing dialogs, progress, open/share received files
- Gradle wrapper and GitHub Actions release workflow
- Packaging: Windows jpackage app image and Android release APK configuration

## Automated verification

`.\gradlew.bat :core:test` passes 14 tests:

- identity stable across loads
- path traversal / reserved-name / overwrite protection
- UDP discovery announcement handling
- pairing code match and rejected pairing
- trusted multi-file / folder transfer
- unknown device rejection
- 8 MB streaming transfer with partial-file resume
- retry after receiver restart
- checksum mismatch cleanup

## Manual verification completed on this machine

- Windows desktop development run and packaged `Xsend.exe` start
- Windows file chooser adds a file to the pending list
- Android `assembleDebug` and signed-with-debug-key `assembleRelease`
  succeed; APK verifies with APK Signature Scheme v2
- Android manifest has expected share intents, minSdk 29, cleartext disabled

## Still required before public v0.1 release

1. Install the Android APK on a real Android 10+ device and test against a
   second Windows PC.
2. Test router Wi-Fi, Windows hotspot, firewall prompt, AP-isolation failure,
   and manual-IP fallback on real hardware.
3. Test drag-and-drop from Explorer into the packaged Xsend window on a real
   desktop session.
4. Configure GitHub repository and optional Android release signing secrets.
5. Decide whether to add persistent outgoing-task metadata for resume after
   completely closing and reopening the sender app.
