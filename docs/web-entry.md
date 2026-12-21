# Xsend web entry (v0.2)

The web entry is a local HTTPS client for an already-running Windows or Android Xsend host. It is not a browser-to-browser protocol: a browser connects to one native host, uploads files into that host's `Downloads\\Xsend\\Web` area, and downloads files the host explicitly shares. No cloud service, external script, CDN, or internet connection is used.

## Ports

| Purpose | Transport | Port |
|---|---|---|
| Native discovery | UDP broadcast | 49321 |
| Native Xsend protocol | TLS/TCP | 49322 |
| Web entry | HTTPS/TCP | 5443 |

The web listener is **off by default**. Enabling it generates a short-lived entry token. Disabling it closes the listener and invalidates every web session.

## Browser authentication

1. The native host shows a QR code containing `https://<lan-ip>:5443/#t=<entry-token>`.
2. The page reads the token from the URL fragment and sends it to `POST /api/session/request` with a random browser nonce. The token never appears in an HTTP request line.
3. The host shows a pending request with a six-digit code. The browser shows the same code.
4. The host user explicitly approves or rejects the request.
5. After approval, the browser polls `POST /api/session/poll` and receives a random session cookie:

   ```text
   Set-Cookie: xsend_web=<token>; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=7200
   ```

The entry token is single-use and expires after 120 seconds. A pending request expires after 120 seconds. Web sessions expire after 30 minutes idle or 2 hours absolute lifetime. They are not stored in the native trusted-device list and can be revoked from the host UI.

TLS uses the host's existing self-signed Xsend identity certificate. A browser will show the normal untrusted-certificate warning on first access; the user must confirm it before using the page. The cookie is `Secure` because the page is served over HTTPS.

All state-changing requests require the session cookie and the custom header `X-Xsend-Web: 1`. Cookies are `SameSite=Strict` and there is no CORS allowance.

## HTTP API

All API responses are JSON. Errors have this shape:

```json
{"error":"code","message":"human readable text"}
```

### Unauthenticated

- `GET /`, `/app.js`, `/style.css` — embedded static page.
- `POST /api/session/request`

  ```json
  {"token":"<entry-token>","clientNonce":"<base64url random>"}
  ```

  Response: `{"requestId":"...","secret":"...","code":"482913","hostName":"..."}`.
  The secret is used only for polling this pending request.

- `POST /api/session/poll`

  ```json
  {"requestId":"...","secret":"..."}
  ```

  Response: `{"status":"pending"}` or `{"status":"approved"}` with a `Set-Cookie`. A rejected/expired/unknown request returns `403` or `410`.

### Authenticated

- `GET /api/state` — host name, shared files, active uploads and current session.
- `POST /api/session/logout` — revoke the current session and clear the cookie.
- `POST /api/upload/begin`

  ```json
  {"taskId":"<uuid>","files":[{"id":"file-id","path":"album/2026/video.mp4","size":123456789}]}
  ```

  Response lists each file's existing offset and whether it is already complete.

- `PUT /api/upload/file/<taskId>/<fileId>?offset=<bytes>` — raw `application/octet-stream` body containing the remaining bytes of the file. `Content-Length` must equal `file.size - offset`. The server streams into a `.part` file, verifies total size, and atomically commits it to:

  ```text
  receiveRoot/Web/<taskId>/<relative-path>
  ```

- `GET /api/download/<shareId>` — stream a file the native host user explicitly shared. Supports a single byte range (`Range: bytes=start-end`, 206 response) and `Content-Disposition` with UTF-8 filenames.

## Upload and resume rules

- File paths are validated with the same `PathSafety` rules as native transfers: relative only, no `.`/`..`, no absolute paths or drive prefixes, no control characters, no Windows reserved names, no symlink/path escape.
- Existing final files are never overwritten. The receiver chooses a unique name such as `video (1).mp4`.
- Temporary bytes live under `receiveRoot/.xsend/web/<sessionId>/<taskId>/`; final paths appear only after the declared size is received and written.
- A broken upload leaves `.part` bytes in place. Repeating `/api/upload/begin` with the same session, task ID, and file IDs returns the current offset and lets the browser continue with `File.slice(offset)`.
- The browser sends `File.slice(offset)` as the request body and uses `XMLHttpRequest.upload` for progress and cancellation. No multipart encoding is used and the browser does not read a multi-GB file into JS memory.
- A new upload task uses a new `taskId`. Completed markers are scoped to the task so old files are never skipped by a later upload.

## Download rules

- Only entries explicitly placed in the host-side share registry are downloadable.
- The server streams from `SourceFile.open()` in bounded chunks; range downloads skip the requested prefix without loading the whole file in memory.
- Sharing is cleared when the native host clears it or disables the web entry.

## Limits in v0.2

- One upload file at a time per browser session.
- Native host must stay in the foreground; closing the Android app or the desktop process stops the web listener.
- Browser clients do not discover devices and cannot send directly to another native peer. To pass a file onward, the host can use its normal native send UI after receiving the upload.
- Desktop Chromium supports folder selection (`webkitdirectory`) and folder drag/drop best. Mobile browsers generally support multi-file selection; folder selection depends on the browser.
- The web page is embedded in the native binary and needs no PWA install or service worker.
