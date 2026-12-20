# Xsend protocol v1

Xsend is an intentionally small, LocalSend-inspired LAN transfer protocol. It is **not compatible** with LocalSend. All traffic stays on the local network; there is no account, cloud relay, telemetry, or automatic updater.

## 1. Scope and ports

- Transport: TLS over TCP, IPv4.
- Discovery: UDP broadcast, every 2 seconds; peers expire after 8 seconds without an announcement.
- Discovery port: **UDP 49321** (fixed).
- Transfer port: **TCP 49322** (fixed).
- Manual-IP fallback: connect directly to `https://<ip>:49322` and send a `probe`.
- TLS 1.2 and TLS 1.3 are accepted; plaintext is never supported.
- All multi-byte integers in frames are big-endian.

## 2. Device identity

On first launch the app generates an ECDSA P-256 key pair and a self-signed X.509 certificate. The certificate's SHA-256 fingerprint (lowercase hex, 64 characters) is the device's stable ID:

```text
fingerprint = hex(SHA-256(certificate DER))
```

The private key never leaves the device. The identity is stored in the app's private data directory. If the identity file is lost, the device gets a new fingerprint and paired peers must pair again.

The device display name is informational only. Trust is always keyed by fingerprint, never by name or IP address.

## 3. Discovery

An announcement is one UTF-8 JSON datagram:

```json
{"v":1,"name":"Windows PC","fingerprint":"<64 hex>","port":49322}
```

- Sent to `255.255.255.255` and each non-loopback IPv4 interface's broadcast address.
- Receivers ignore their own fingerprint.
- A device that is not currently receiving can still be discovered if its UDP listener is active.
- Manual IP is always available when broadcasts are filtered by the network or firewall.

## 4. TLS and application handshake

The receiver runs an `SSLServerSocket` with its per-device certificate. The sender accepts the self-signed certificate **only long enough to authenticate it** using a pinned fingerprint or the pairing security code. No application data is sent before that check.

A client always verifies that the fingerprint in `challenge` equals the SHA-256 fingerprint of the certificate actually presented by the TLS session.

### 4.1 Probe (manual IP)

```text
C -> S  hello      {type:"hello", v:1, mode:"probe"}
S -> C  info       {type:"info", v:1, name, fingerprint}
S closes
```

The client records the certificate fingerprint from the TLS session, checks it equals `info.fingerprint`, and may then pair or send to it.

### 4.2 Pairing (first connection)

`cert` is the client's self-signed certificate encoded as Base64 DER. Nonces are 32 random bytes encoded as Base64 without padding.

```text
C -> S  hello      {type:"hello", v:1, mode:"pair", name, cert, nonce}
S -> C  challenge  {type:"challenge", v:1, name, fingerprint, nonce}
C -> S  auth       {type:"auth", signature}
S -> C  pair_result{type:"pair_result", accepted:true, signature}
C closes
```

`auth.signature` is an ECDSA/SHA-256 signature by the client's identity key over this UTF-8 text:

```text
Xsend/v1/auth\n
pair\n
<server-fingerprint>\n
<client-fingerprint>\n
<server-nonce>\n
<client-nonce>
```

The server recomputes the client fingerprint from `cert`, verifies the certificate's public key against the signature, and then asks its local user to confirm the pairing.

The 6-digit security code shown on both screens is derived as follows:

```text
digest = SHA-256("Xsend/v1/sas\n" + server-fingerprint + "\n" + client-fingerprint + "\n" + server-nonce + "\n" + client-nonce)
code   = decimal(digest[0..7] as unsigned big-endian) mod 1_000_000, zero padded to 6 digits
```

The user compares the two screens. The server sends `pair_result` only after its user accepts. Its signature covers:

```text
Xsend/v1/pair-accept\n
<server-fingerprint>\n
<client-fingerprint>\n
<server-nonce>\n
<client-nonce>
```

The client verifies this signature with the TLS server certificate. Both sides then persist the other fingerprint and display name as a mutually trusted device. Any later certificate with a different fingerprint is rejected and must be paired again.

### 4.3 Trusted connection

```text
C -> S  hello      {type:"hello", v:1, mode:"trusted", name, cert, nonce}
S -> C  challenge  {type:"challenge", v:1, name, fingerprint, nonce}
C -> S  auth       {type:"auth", signature}
S -> C  trusted_ok {type:"trusted_ok"}
```

The client must already have the server fingerprint pinned and abort if the TLS certificate or `challenge.fingerprint` differs. The server must find the client fingerprint in its trust store and verify `auth.signature` using the same transcript format with the literal `trusted` in place of `pair`.

Unknown clients receive `{"type":"error","code":"untrusted"}` and the connection is closed. There is no per-transfer prompt for a trusted device in v1. Transfer data is auto-saved inside the configured receive directory.

### 4.4 Errors

```json
{"type":"error","code":"untrusted","message":"Device is not paired"}
```

Common codes: `bad_message`, `protocol_version`, `not_paired`, `untrusted`, `pair_rejected`, `pair_timeout`, `invalid_path`, `checksum_mismatch`, `io_error`, `cancelled`.

## 5. Framing

Every message on an authenticated TCP connection is a frame:

```text
[4 bytes: frame length N][1 byte: kind][N-1 bytes: payload]
```

- `N` is between 1 and 4,194,304 (4 MiB).
- `kind = 0x01`: UTF-8 JSON control message.
- `kind = 0x02`: raw file data (at most 262,144 bytes of payload).
- Data frames are allowed only between `file_ready` and `file_end`, and are appended to the current `.part` file in order.
- A control frame larger than 4 MiB or a data frame larger than 256 KiB closes the connection with `bad_message`.

## 6. Transfer

Only one transfer task runs at a time. A task contains multiple files, transferred sequentially. Folder paths are preserved as relative paths with `/` separators.

```text
C -> S  offer      {type:"offer", transferId, files:[{id,path,size}]}
S -> C  accept     {type:"accept", files:[{id,offset,done,path?}]}
for each unfinished file:
  C -> S  file_begin {type:"file_begin", id}
  S -> C  file_ready {type:"file_ready", id, offset}
  C -> S  data*      (0x02 frames, from offset to end)
  C -> S  file_end   {type:"file_end", id, sha256}
  S -> C  file_result{type:"file_result", id, ok, path?, error?}
C -> S  complete   {type:"complete", transferId}
S -> C  transfer_done {type:"transfer_done", transferId, files:[{id,path,size}]}
```

- `transferId` and file `id` match `[A-Za-z0-9_-]{1,64}`. `transferId` should be a UUID.
- `size` is a non-negative 64-bit integer. File names and sizes are informational until `PathSafety` validates them.
- The receiver validates every file before accepting the offer: relative path only, no `.`/`..`, no absolute path or drive prefix, no NUL/control characters, no Windows reserved names, no symlink targets. Invalid offers are rejected with `invalid_path`.
- The receiver stores in-progress bytes under `receiveRoot/.xsend/incoming/<peer-id12>/<transferId>/<file-id>.part`.
- `accept.offset` is the number of bytes already present for a file. `done:true` means that file was completely committed by an earlier attempt of the same task and is skipped.
- `file_ready.offset` is authoritative. The sender seeks to this offset and seeds SHA-256 with the local prefix before sending the rest. The receiver seeds its own digest with the existing `.part` prefix.
- On `file_end`, the receiver compares total bytes and SHA-256. Only a matching file is committed atomically to the receive root. An existing destination gets a unique name such as `video (1).mp4`.
- A `*.done` marker records the completed destination path and size, keyed by the same transfer ID. Retrying the same `transferId` resumes unfinished files and skips completed ones. A new transfer ID never reuses old completed markers.
- A broken connection leaves `.part` files in place. The sender can reconnect, repeat `offer` with the same `transferId` and file IDs, and continue from the returned offsets. No file is ever exposed at its final path partially written.
- The sender may cancel by closing the connection. The receiver keeps partial data for resume.

### Path and file safety rules

- Only paths relative to the selected roots are sent.
- Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`-`COM9`, `LPT1`-`LPT9`) are rejected.
- Trailing spaces/dots are rejected; control characters and `<>:"|?*` are rejected on Windows-compatible paths.
- Destination resolution is checked against the canonical receive root; path traversal and symlink escape are rejected.
- Existing files are never overwritten; a unique suffix is chosen by the receiver.
- Received files are never auto-opened or executed.

## 7. Limits for v1

- IPv4 only; no mDNS, NAT traversal, relay, internet fallback, iOS/macOS/Linux clients, LocalSend compatibility, automatic updater, or background receiving.
- One task / one file at a time; no parallel chunks.
- No arbitrary file-size limit (64-bit sizes); practical limits are free disk space, foreground lifetime, and the network connection.
- The sender must keep the app in the foreground while transferring in v1. The UI keeps the screen awake; resumable partial files make an interruption cheap.
