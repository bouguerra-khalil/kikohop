# Self-ADB: feasibility notes

Goal: after a reboot, KikoHop reads YouTube's `cobalt` log lines with no prompt and no computer,
by connecting to the TV's own adbd (wireless debugging) as an authorised client and running
`logcat` through a `shell:` stream (shell user = no log-access consent prompt).

## Route chosen: (a) pure Java, no new dependencies

Everything the protocol needs is either in the platform or small enough to write:

| Piece | How | Source of truth |
|---|---|---|
| TLS 1.3 with a client certificate | Platform `SSLContext` (Conscrypt), custom `X509ExtendedKeyManager` (always offers our cert; adbd's CA list holds key hashes, so the default key manager would offer nothing) and a trust-all trust manager (adb itself does not check the device cert) | `adb/tls/tls_connection.cpp` |
| TLS keying-material exporter (pairing) | `android.net.ssl.SSLSockets.exportKeyingMaterial()` - public API since Android 10. Label `"adb-label\0"` (the NUL is part of the label), no context, 64 bytes | `tls_connection.cpp` |
| SPAKE2 (BoringSSL `spake25519`) | ~150 lines over `java.math.BigInteger` (Ed25519 extended coordinates). M and N points taken from the encoded constants in BoringSSL's source. Includes BoringSSL's "password scalar hack" and transcript hashing exactly as written | `boringssl/crypto/curve25519/spake25519.cc` |
| Pairing framing + PeerInfo | 6-byte header (version 1, type, BE length), SPAKE2 msg then 8192-byte PeerInfo encrypted with AES-128-GCM (HKDF-SHA256, info `"adb pairing_auth aes-128-gcm key"`, nonce = LE 64-bit counter) | `adb/pairing_connection/pairing_connection.cpp`, `pairing_auth/*.cpp` |
| RSA key + self-signed cert | `KeyPairGenerator("RSA", 2048)`; ~60-line DER writer for a minimal X.509 v3 cert, signed with `SHA256withRSA`. Key stored in app-private files only | `adb/crypto/x509_generator.cpp` |
| adb wire protocol | CNXN -> STLS -> TLS handshake -> CNXN, OPEN `shell:logcat ...`, WRTE/OKAY. ~200 lines | `adb/protocol.txt` |
| Port discovery | `NsdManager` for `_adb-tls-connect._tcp` (and `_adb-tls-pairing._tcp` during setup), filtered to this device's own addresses; connect over 127.0.0.1; remember the last port | adb mDNS |

Rejected:
- (b) vendored libadb-android + Conscrypt + native .so: several hundred KB plus native libs per ABI,
  for things the platform already gives us on Android 10+ (TLS 1.3 + exporter).
- Shizuku's adb module: SPAKE2 through native BoringSSL (JNI) - same native-lib problem.
- LADB: ships the real `adb` binary, GPL-3.0 (incompatible with this repo's license for inclusion).
- Re-using the Mac's already-paired `~/.android/adbkey` on the TV: would avoid pairing, but copies a
  computer's private key onto the TV; not acceptable as the product route.

Size: all new code is plain Java (no libraries, no native code); measured APK change in the final report.

License: the Java code is written from the protocol (reading AOSP adb and BoringSSL sources, both
Apache-2.0); no third-party source is copied, so the repo's own license is unaffected.

## Behaviour across reboots (from AOSP 14 source, `AdbService` / `AdbDebuggingManager`)

- **Wireless debugging is OFF after every reboot**: `AdbService.systemReady()` sets
  `adb_wifi_enabled` from `persist.adb.tls_server.enable`, which is `0` on this TV and only
  system/adbd can set. So KikoHop sets `Settings.Global.adb_wifi_enabled=1` itself
  (it holds `WRITE_SECURE_SETTINGS`).
- **Enabling needs a trusted Wi-Fi network**: `MSG_ADBDWIFI_ENABLE` resets the setting to 0 if the
  TV is not on Wi-Fi yet, and shows an "allow on this network?" dialog if the AP's BSSID is not in
  the trusted list. The test TV already trusted its home network (`dumpsys adb`).
  KikoHop therefore retries enabling when Wi-Fi comes up. A different AP (mesh node, new router)
  means one confirmation on the TV.
- **Paired keys persist** in `/data/misc/adb/adb_keys` + `adb_temp_keys.xml`, but expire if unused
  for `adb_allowed_connection_time` (default 7 days). Every KikoHop connection refreshes the
  timestamp (`MESSAGE_ADB_CONNECTED_KEY`), so this only bites if the TV is unused > 7 days. Setting
  `adb_allowed_connection_time=0` ("Disable adb authorization timeout" in Developer options) removes
  the expiry for all keys; that is the user's call, KikoHop does not change it.
- The adbd TLS port changes every time wireless debugging is switched on -> mDNS discovery.

## Risks

- A YouTube change to the `Navigated to` log line breaks this source like the others.
- Wireless debugging stays on while KikoHop runs (same as today when the relay is used); adbd
  only accepts paired keys.
- Re-pairing needed if the user revokes debugging authorisations, or after 7 idle days (see above).

## Verified on the TV (Chromecast with Google TV, Android 14), 2026-12-14

- `test/selfadb/run.sh vectors`: Ed25519 RFC 8032 vector, M/N decode to BoringSSL's coordinates,
  HKDF RFC 5869, SPAKE2/AES-GCM round trips.
- The real `adb pair` (BoringSSL, Mac) paired with our Java pairing server running on the TV via
  `app_process` (platform Conscrypt + `SSLSockets.exportKeyingMaterial`): SPAKE2 interop confirmed.
- `AdbConnection` from the Mac JVM, using the Mac's already-paired key, against the TV's adbd:
  TLS + CNXN + `shell:` stream works (uid 2000 shell).
- KikoHop paired with the TV's adbd in 0.2 s (`self-ADB: paired with adb-<serial>`).
  The first connect found the adbd port through the app's NsdManager discovery.
- After a reinstall (process restart + accessibility service rebind), self-ADB reconnected 0.28 s
  after service start (using the remembered port). The boot fallback did not open the status screen.
  With the in-app reader not running, a YouTube selection was detected:
  `self-ADB: saw 5XQPqwGJW7g` -> `log: selected 5XQPqwGJW7g` -> `-> SmartTube 5XQPqwGJW7g [log]`.
- APK: 320,151 -> 336,535 bytes (+16 KB), no native code.

### Google TV pairing-dialog behaviour

Google TV Settings cancels pairing as soon as another activity comes to the front (seen twice:
`am start` of KikoHop's screen, and KikoHop's auto-opened status screen). So pairing must run
in the background while the dialog stays in front: `SelfAdbPairReceiver` (adb broadcast, DUMP-protected)
or a caller of `SelfAdb.pair(Context, code, host, port)` such as an accessibility service reading the
dialog. The in-app "Pairing code" field cannot work on this TV (the dialog is gone once you are in KikoHop).

### Not yet verified

- A real reboot: wireless debugging off -> KikoHop switches it on -> mDNS finds the new port -> connects
  before the 20 s boot fallback (or within the 90 s grace that `SelfAdb.startingUp()` gives it).
  Watch for "self-ADB: switched wireless debugging on" and "self-ADB: connected" in the activity list.
- The 7-day key expiry path (re-pair needed if the TV is unused for more than 7 days).
