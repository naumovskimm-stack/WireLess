# WireLess design

Use a USB device plugged into the TV on the Windows PC as if it were plugged into the PC.

## Parts

| Part | Choice |
|---|---|
| TV app (`tv-app`) | Kotlin, Compose for TV, small C layer (NDK) for USB transfers |
| TV identity storage | Android Keystore for the key, DataStore for settings |
| PC app (`pc-app`) | Rust core, a command-line client, and a Tauri 2 window over the same core. Runs as a normal user |
| PC driver | usbip-win2, unmodified and installed separately, called through `usbip.exe` behind a Rust trait |
| Protocol | [protocol.md](protocol.md) |

No Windows service is needed: the driver lets normal users attach and detach.

## Stored data

Live device state is never stored; it is rebuilt at start.

**TV**
```text
identity      device_id, name, certificate (private key in Android Keystore)
paired_pc     pc_id, name, cert_sha256, paired_at            (0 or 1)
devices[]     key, name, enabled, last_seen_at
names[]       vendor:serial, name (typed by the user)
```

**PC** (`%LOCALAPPDATA%\WireLess\config.json`, written atomically; private key protected by Windows DPAPI)
```text
identity      device_id, name, certificate, protected_key
paired_tv     tv_id, name, cert_sha256, last_address          (0 or 1)
settings      auto_attach_new, start_at_login
devices[]     key, auto_attach
```

A damaged file is renamed and reported; the app never pairs again silently.

## State flow

```mermaid
stateDiagram-v2
  [*] --> available: plugged in
  [*] --> unsupported: isochronous
  available --> needs_permission: switch on
  available --> enabled: switch on, already permitted
  needs_permission --> enabled: allowed and claimed
  needs_permission --> error: denied
  enabled --> attached: session open and attach_result ok
  attached --> enabled: connection lost
  attached --> available: switch off, PC detaches first
  enabled --> available: switch off
  enabled --> error: claim or attach failed
  error --> available: switch off
```

Unplugging leaves any state. A device whose key is stored as `enabled` starts as if its switch was just turned on. The TV owns device state; the PC and both UIs only display it.

## Key edge cases

| Case | Required behaviour |
|---|---|
| Android asks again after every replug | Cannot be bypassed. Show the prompt at once; report `needs_permission` to the PC. |
| Flash drive mounted by the TV | Do not share until ejected on the TV or the claim is confirmed safe. Never both writing. |
| Unplug mid-transfer | Finish or cancel requests, close the session, neither app crashes. |
| Replug gives a new bus ID | Match by `key`, stop the driver's own retry for the old ID, attach the new one. |
| Wireless dongle changes identity | A sleeping or out-of-range controller makes its dongle return as another product ID (seen: `2dc8:301c`, "IDLE"). The same ID with the controller's real name is an awake controller in D-input mode, not an idle one. Show it as "controller off", keep the switch on, and attach when the real ID returns. |
| Two identical devices without serials | Ask on the TV; do not guess. They cannot be renamed. |
| Renamed controller just woke up | Original name until the USB prompt is approved; the serial is not readable before. |
| TV standby or restart | PC shows "TV offline" and keeps trying; the TV service starts after boot. |
| PC app is closed or crashes | Devices detach after 15 s. The app must run while a device is in use. |
| PC app started twice | The second one says so and exits. |
| TV app reinstalled | It has a new identity. The PC says so and asks to pair again; it never does so by itself. |
| PC changes network or IP | Old data sessions end after 15 s; reconnect from the new address. |
| PC also has a VPN | Use the address of the live control connection for data. |
| Driver missing or a different version | PC shows a setup step, not a generic failure. |
| Keyboard or mouse not listed | Help card explains that Android hides it. |
