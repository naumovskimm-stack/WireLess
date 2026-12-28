# WireLess protocol, version 1

Status: **frozen 2026-12-22**, after TLS passed on the TV. Only the architect changes this file. IPv4 only in version 1. Optional additions since then, version still 1: `kind` (M3), `set_name` and `original_name` (device names), `set_rumble` and `rumble`.

Two channels between one TV (server) and one paired PC (client):

| Channel | Port | Content |
|---|---|---|
| Data | TCP 3240 | Standard USB/IP v1.1.1, unencrypted, one connection per attached device |
| Control | TCP 47320 | JSON over TLS 1.3, one persistent connection opened by the PC |

## 1. Discovery

The TV advertises mDNS `_wireless-usb._tcp` on the control port. TXT: `v=1`, `id=<tv_id>`, `name=<TV name>`. Discovery is only a hint; identity comes from the pinned certificate. The PC also accepts a manually typed IP address and remembers the last one that worked. If discovery finds the paired `id` at a new address, the PC tries it; the pinned certificate decides.

### TLS rules

- TLS 1.3 only, no session resumption, no 0-RTT. Both sides must present a certificate (EC P-256, self-signed). Ignore names, issuer and expiry: identity is the SHA-256 of the certificate in DER form.
- Accepting an unknown certificate never means skipping the handshake signature. **Both sides must verify that the peer holds the private key.** A custom certificate check that returns "ok" for the signature is a critical fault.
- When paired, the PC compares the TV fingerprint before it sends anything. A different one is shown as "this is not the paired TV"; it never pairs again by itself.
- `hello` fields are for display only. Trust comes from the certificate, never from `device_id` or `paired`.

## 2. Control framing

- Frame: 4-byte big-endian length, then that many bytes of UTF-8 JSON. Length 1 to 65536; anything else closes the connection. From a peer that is not paired, the limit is 4096.
- At most 4 connections without a paired certificate at a time. They close after 5 s without `hello`, and after 10 s if pairing is not open.
- One paired connection at a time. **A new paired connection replaces the old one**, so a PC that crashed can return at once.
- Every message has `type`. Requests carry `id` (integer, unique per sender per connection); replies carry the same value in `re`.
- Unknown fields are ignored. Unknown types get `error/unknown_type`. Invalid JSON closes the connection.
- First message each way is `hello`, within 5 s. A different `v` gets `error/version`, then close.
- Send `ping` every 5 s; reply `pong` at once. No frame received for 15 s means the connection is dead.

## 3. Messages

| Type | Direction | Fields |
|---|---|---|
| `hello` | both | `v`, `device_id`, `name`, `app_version`, `paired` (TV only) |
| `pair_request` | PC to TV | `commit` |
| `pair_nonce` | TV to PC | `nonce` |
| `pair_reveal` | PC to TV | `nonce` |
| `pair_confirm` | PC to TV | none; the user typed the right code |
| `pair_result` | TV to PC | `ok`, `reason?` |
| `device_list` | TV to PC | `rev`, `devices[]` (full replacement) |
| `device_changed` | TV to PC | `re?`, `rev`, `change`, `device` |
| `attach_result` | PC to TV | `key`, `busid`, `ok`, `reason?` |
| `detach_request` | TV to PC | `id`, `key`, `busid` |
| `detach_result` | PC to TV | `re`, `ok`, `reason?` |
| `set_enabled` | PC to TV | `id`, `key`, `busid`, `enabled` |
| `set_name` | PC to TV | `id`, `key`, `busid`, `name` (text, or `null` for the original name) |
| `set_rumble` | PC to TV | `id`, `key`, `busid`, `on` (true or false) |
| `ping` / `pong` | both | none |
| `error` | both | `re?`, `code`, `message` |

Additions to the brief: `detach_request`/`detach_result` make "PC detaches first" explicit, and `set_enabled` is needed because the PC UI has switches too.

`change` is `plugged`, `unplugged`, `enabled`, `disabled` or `state`. `rev` increases by 1 on every change; if the PC sees a gap, it reconnects and gets a fresh `device_list`.

**Reply to `set_enabled`:** always exactly one, either `device_changed` with `re`, or `error` with `re` and code `unknown_device`. `busid` picks the device, so two devices with the same key can be told apart; if its current `key` is not the one sent, or it is unplugged before the answer, the answer is `unknown_device`. If nothing changed, the TV still sends `device_changed` with `re`, the current device and the next `rev`. Switching on answers as soon as the new state is known (often `needs_permission`), not after the prompt. Switching off answers after the release, so it can take over 5 s; the PC waits 10 s.

A key can change from provisional to final after permission. Within one connection the PC therefore matches `device_changed` by `busid`, not by `key`.

**Reply to `set_name`:** always exactly one, at once; the PC waits 10 s.

| Answer | When |
|---|---|
| `device_changed` with `re`, `change: "state"`, the next `rev` and the current device | Stored or cleared. Also when nothing changed |
| `error/unknown_device` | Same rule as for `set_enabled`: `busid` picks the device and its current `key` must match |
| `error/cannot_rename` | The device has no `original_name` now, or the name could not be saved |
| `error/bad_name` | `name` is missing or is neither text nor `null` |

If several fit, the first in this order counts: `bad_name`, `unknown_device`, `cannot_rename`. A missing `key` or `busid` is `unknown_device`; a missing `id` is ignored, as for `set_enabled`. Renaming never changes a device's state, claim or data session. The rules for names are below the device object.

### Device object

```json
{
  "key": "054c:0ce6:SERIAL123",
  "busid": "1-4",
  "name": "Red controller",
  "original_name": "Wireless Controller",
  "vid": "054c",
  "pid": "0ce6",
  "kind": "controller",
  "state": "enabled",
  "reason": null
}
```

- **`busid`** is temporary. Android numbers it from bus and device number, so it changes on every replug. Never store it.
- **`key`** is the stable identity the TV stores: `vid:pid:serial`, or `vid:pid:-` with no readable serial. If two connected devices share a key, neither is enabled automatically; the TV asks.
- Reading a serial may need USB permission first. Until then the key is provisional (`vid:pid:?`) and must not be stored.
- **`kind`** is optional and only picks an icon: `controller`, `keyboard`, `drive`, `serial` or `other`. Missing or unknown means `other`. Added in M3; older programs ignore it, so the version stays 1.
- **`name`** is what both screens show: the user's name if there is one, else the original.
- **`original_name`** is optional: the name the device gives itself. It is sent only while the device can be renamed, also when no other name is set. The PC offers renaming only when it is there and never sends `set_name` without it.

- **`rumble`** is optional: `true` or `false`, sent only while vibration can be switched for this device. The PC shows the switch only when it is there.

### Rumble switch

- **Reply to `set_rumble`:** always exactly one: `device_changed` with `re`, or `error` with `re` and `unknown_device` (same rule as for `set_enabled`) or `cannot_rumble`.
- Offered only for a wired Xbox 360 style interface (FF/5D/01) with a usable serial. On by default. Stored on the TV by vendor ID plus serial.
- When off, the TV sets the motor strengths in the vibration message to zero and changes nothing else. At the moment of switching off, it also sends the device one vibration message with both strengths at zero, if the PC sent one before, so a running vibration stops. It never changes a device's state, claim or data session.
- An older TV sends no `rumble`, so the PC shows no switch. An older PC ignores it.

### Device names

1. **Stored on the TV only**, by vendor ID plus serial (`2dc8:SERIAL`), not by `key`: a controller may change its product ID between off and on. Names survive switching off, replugging, a TV restart and pairing another PC. At most 100; the one set longest ago goes first.
2. **Who can be renamed:** a listed device with a final key and a real serial, in any state. Not with a provisional key (`:?`), no serial (`:-`), or a serial with a control character.
3. **Twins:** if two listed devices have the same vendor and serial, neither can be renamed and both show the original name while both are there. A stored name is kept.
4. **After a replug or wake** the serial is unreadable until the user approves the USB prompt. Until then the original name is sent. The TV must not guess which controller it is.
5. **Cleaning, done by the TV** even if the PC did it: turn each run of whitespace, including tabs and line breaks, into one space; remove Unicode categories Cc, Cf, Cs, Co, Cn; trim; keep the first 40 code points; trim again. An empty result, or one equal to the original name, clears the stored name.
6. **The receiver still trusts nothing.** The PC cleans `name` and `original_name` again, limits them to 64 characters and shows them only as text, never as HTML. A name never becomes part of a command, path or identity.
7. **Two devices may have the same name.** It is only a label.

**Older programs:** an older TV sends no `original_name`, so the PC offers no renaming. An older PC ignores the field and simply shows `name`. If `set_name` reaches an older TV anyway, it answers `unknown_type` and nothing breaks.

### Device states

| State | Meaning |
|---|---|
| `available` | Visible, switch off |
| `needs_permission` | Switch on, waiting for the Android prompt |
| `enabled` | Claimed and ready to import |
| `attached` | A data session is open **and** the PC confirmed with `attach_result ok`. Losing the session returns it to `enabled` |
| `error` | See `reason` |
| `unsupported` | Has an isochronous endpoint (v1 rejects the whole device) |

Reasons: `permission_denied`, `claim_failed`, `storage_mounted`, `duplicate_key`, `device_gone`, `refused`, `timeout`, `driver_missing`, `driver_error`, `network`, `usb_stuck`.

**After `attach_result` with `ok: false`** the PC sends one of `refused`, `timeout`, `driver_missing`, `driver_error`, `network` (anything else is read as `driver_error`). The TV shows `error` with that reason, but keeps the device claimed and importable. The PC keeps retrying with the backoff in section 5, and a later `attach_result ok` makes it `attached`. A device in `error` with any other reason cannot be imported, and the PC does not try.

**A receiver whose controller is off** (for example `2dc8:301c` **with the product name `IDLE`**; the ID alone is not enough) is not listed: it is `unplugged` for the PC until the controller wakes.

Devices Android hides (boot keyboards and mice, hubs) cannot be reported. The TV shows a general "device not showing up?" help card.

## 4. Pairing

Each side creates a long-lived self-signed certificate. The PC presents its certificate too, so both sides are authenticated later.

1. The user picks "Pair a PC" on the TV. Pairing is open for 2 minutes, one PC at a time.
2. PC sends `commit = SHA256(pc_nonce)`; `pc_nonce` is 32 random bytes.
3. TV sends `pair_nonce` (32 random bytes). PC sends `pair_reveal`. The TV checks the commit.
4. Both compute `code = first 4 bytes of SHA256("wireless-pair-v1" | tv_cert_sha256 | pc_cert_sha256 | tv_nonce | pc_nonce) as big-endian integer, mod 1000000`, shown as 6 digits.
5. The TV shows its code. The user types it on the PC, **which compares it with its own code**. The code is never sent.
6. Only after a match does the PC send `pair_confirm` and say "Now choose Allow on the TV". Then the TV shows the PC's name and `Allow` / `Deny`, with `Deny` focused.
7. On `Allow`, the TV pins the PC's fingerprint, stores it, then sends `pair_result ok`. The PC pins the TV only after that message, and only if step 5 matched. Both then continue on the same connection as paired.

`pair_confirm` only controls when the TV shows its question. It is not proof: a fake PC could send it. The TV screen therefore keeps its code visible next to `Allow` and asks whether the PC accepted that code.

A mismatch, timeout, `Deny` or bad commit ends the attempt. On a mismatch the PC closes the connection. The TV counts every attempt that ends after `pair_nonce` without `Allow` as a failure. Three failures close pairing mode. Pairing a new PC replaces the old one after a warning.

**Encoding:** `commit` and `nonce` are exactly 64 lowercase hex characters. Both hashes use the decoded 32 raw bytes, never the hex text. The certificate hashes are also raw bytes.

**Failure:** `pair_result` with `ok: false` and one `reason`, then the TV closes the connection. A new attempt needs a new connection and new nonces on both sides.

| `reason` | When | Counts as a failure |
|---|---|---|
| `closed` | Pairing is not open | no |
| `busy` | Another PC is pairing | no |
| `bad_commit` | Commit mismatch, or a malformed `commit` or `nonce` | if after `pair_nonce` |
| `denied` | The user chose Deny | yes |
| `timeout` | The 2 minutes ended | if after `pair_nonce` |

A `pair_*` message out of order closes the connection, and also counts if it comes after `pair_nonce`.

**Test values** (each input is one byte repeated 32 times):

| tv_cert | pc_cert | tv_nonce | pc_nonce | commit starts with | code |
|---|---|---|---|---|---|
| `11` | `22` | `33` | `44` | `bb391415` | `366641` |
| `00` | `ff` | `01` | `02` | `75877bb4` | `274831` |
| `aa` | `bb` | `cc` | `dd` | `2b26816b` | `904934` |

*Why not send the code or a hash of it:* a machine in the middle could try all one million codes instantly. The commit prevents that.

After pairing, a connection with any other certificate is limited to `hello`, `ping`, `pong` and `pair_*`. Any other type, known or not, gets `error/not_paired`, then close. `ping` does not extend the time limits in section 2. The TV never sends device data to an unpaired PC.

## 5. Attach and detach

```mermaid
sequenceDiagram
  participant U as User
  participant TV
  participant PC
  participant D as PC driver
  U->>TV: switch on
  TV->>TV: permission, claim device
  TV->>PC: device_changed enabled (busid)
  PC->>D: attach --once (TV address, busid)
  D->>TV: USB/IP IMPORT on 3240
  TV-->>D: device details
  PC->>TV: attach_result ok
  TV->>PC: device_changed state attached
```

**Switch off:** TV sends `detach_request`; PC detaches and replies `detach_result`; TV releases the device. After 5 s without a reply the TV closes the data connection and releases anyway.

**Reconnect:** WireLess owns retries, not the driver. After a drop the driver retries on its own using the old `busid`, first after 30 s, even when attached with `--once`. So on any detach, unplug or `busid` change the PC first runs `attach --stop` for the old address, then attaches again with the new one. Backoff: 1, 2, 5, 10, then every 30 s while the TV is reachable.

**On control connect:** TV sends `device_list`; PC compares it with the driver's `port` list, detaches leftovers, attaches everything `enabled` or importable in `error`, and re-sends `attach_result` for devices already attached. A driver port whose device the TV does not report as `attached` is a leftover: detach it and attach again.

**Only our own connections:** the PC detaches or stops retries only for the paired TV's addresses. Never use `attach --stop-all` or `detach --all`; the user may run other USB/IP links.

**Import refused after a PC crash:** the TV may still hold the old session for up to 15 s. The PC treats this as a normal failure and retries with the backoff above.

## 6. Data channel rules (TV)

1. Accept a connection only from the remote IP of the live, paired control connection. Close all others without a reply. The PC must pass the driver the exact IP literal its control connection uses, not a host name.
2. `OP_REQ_DEVLIST` returns only enabled devices.
3. `OP_REQ_IMPORT` succeeds only for an `enabled` device with no current session. `busid` must match `^[0-9]{1,3}-[0-9]{1,3}$`.
4. When control is lost, refuse new imports at once and keep existing sessions for 15 s, then close them.
5. Header time limit: 5 s for `OP_*`. At most 4 connections waiting for a request.
6. `transfer_buffer_length`: 0 to 1 MiB (tune in M1). Treat fields as signed 32-bit and check before allocating. At most 64 requests and 16 MiB in flight per device; when full, stop reading the socket.
7. Reject `number_of_packets` other than 0 or -1 (isochronous).
8. Check `devid` matches the imported device, and `direction` and `ep` match a real endpoint. Otherwise reply `-EPIPE` for an unknown endpoint; close for a malformed header.
9. `setup` is little-endian; everything else is big-endian. Read `wLength` as **unsigned**.
10. `SET_CONFIGURATION` and `SET_INTERFACE` go through the Android API, not the raw control path.
11. Status values are negative Linux errno: `0`, `-EPIPE` (-32) stall, `-EOVERFLOW` (-75), `-ESHUTDOWN` (-108) device gone, `-ECONNRESET` (-104) unlinked.
12. `UNLINK`: cancel the real USB request. Reply `-104` if cancelled, with no `RET_SUBMIT`; reply `0` if it had already completed. Exactly one of the two outcomes.
13. Replies may be out of order between endpoints, but stay in order within one endpoint. A waiting read never blocks another endpoint, control transfers or `UNLINK`.
14. A malformed packet closes that connection only. It must never crash the app.

USB data is not encrypted in version 1. Someone on the same network could read it. State this in the README.

## 7. Settled before freezing

| Question | Answer |
|---|---|
| Does USB permission survive replug and TV restart? | No, Android asks each time (M0) |
| Does the driver accept these limits with the main device? | Yes (M1) |
| Does TLS 1.3 with a client certificate work on this TV? | Yes (M2 task 1): `docs/decisions.md` |
