# Development status

Updated: 2026-12-21

## Completed

### Native v0.1

- Protocol v1 document and fixed ports
- Shared Java core: TLS identity, 6-digit pairing, mutual trust, path safety,
  streaming transfer, SHA-256, resume offsets, automatic reconnect retry
- Desktop Compose UI and Android Compose UI
- Gradle wrapper, GitHub Actions release workflow, v0.1.0 release
- Android real-device debugging confirmed by the project owner

### Web entry v0.2 (implementation steps 1-6)

- `docs/web-entry.md` — HTTPS 5443 API, one-time token flow, sessions,
  uploads, Range downloads and security rules
- Shared `core/.../web` server: HTTPS, static page, host approval, HttpOnly
  session cookie, CSRF header, upload manager, session-scoped share registry
- Embedded responsive web UI: file/folder picker, folder drag/drop, chunk-free
  raw upload with progress/cancel/retry, host-shared downloads
- Desktop native UI: web entry dialog, QR code, pending browser approval,
  connected browser list, share files/folders, upload progress
- Android native UI: same web entry management with QR code and SAF pickers
- ZXing QR generation in shared core; assets embedded in both app packages

## Automated verification

`.\gradlew.bat :core:test` passes 15 tests:

- 14 native tests from v0.1
- Web entry end-to-end test: unauthenticated rejection, CSRF rejection,
  one-time token, host approval and Secure cookie, state, Unicode upload,
  zero-byte upload, path traversal rejection, partial-file resume,
  full and Range download, session revocation, QR matrix generation

## Manual and browser verification completed

- Windows development run and packaged `Xsend.exe` start
- Windows file chooser adds a file to the pending list
- Headless Edge connected through the HTTPS self-signed certificate, performed
  token login and host approval, rendered the app page and host-shared file
- Headless Edge set a local file through the real file input, clicked send,
  observed 100% progress and verified the server-side upload state as `DONE`
- Android debug and release APK builds succeed; web assets are present in the
  APK; APK v2 signature verifies

## Remaining before v0.2.0 release (steps 7-8)

1. Run full web entry test matrix on physical Android and a second Windows PC.
2. Verify the native QR/web dialog visually on Windows and Android after the
   latest build (Computer Use was stopped by the user during the final UI check).
3. Add remaining edge-case tests from the step 7 checklist (e.g. explicit
   Content-Length mismatch, invalid Range, session logout cookie clearing).
4. Update release notes/version and publish v0.2.0 after review and commit.
