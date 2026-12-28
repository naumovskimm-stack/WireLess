# WireLess PC app (Milestone 3)

Makes the USB devices shared by the paired TV appear on this Windows PC.

**USB data is not encrypted.** Someone on the same network could read it, including what you type on
a shared keyboard. Pairing and the control channel use TLS 1.3 with a certificate on both sides; the
device traffic (TV port 3240) does not.

Needs the usbip-win2 driver 0.9.8.1 in its default folder.

```
wireless discover            find TVs on this network
wireless pair [ip[:port]]    pair with the TV (choose "Pair a PC" on the TV first)
wireless run                 connect the TV's devices (stop with Ctrl+C)
wireless status              paired TV, attached devices, log location
wireless unpair              forget the TV
wireless autostart on|off    run when you sign in to Windows (this user only)
```

`run` options: `--background` (no window), `--low-latency` (driver receive mode).

Settings, the protected key and `wireless.log` are in `%LOCALAPPDATA%\WireLess`
(`WIRELESS_CONFIG_DIR` overrides it).

## Build and test

```
cargo build --release
cargo test
cargo clippy --all-targets
```

The program is `target\release\wireless.exe`. `core` holds the logic, `cli` the commands.

Tests that need this PC or the TV app are skipped by default. The interop test runs the real Kotlin
server with fake devices against this client, with a fake driver. In `..\tv-app` run
`gradlew :control:testDebugUnitTest`, then here, with `JAVA_HOME` set:

```
cargo test -p wireless-cli -- --ignored --nocapture
cargo test -p wireless-core -- --ignored the_installed_driver
```

## Window app (Milestone 3)

`cargo build --release -p wireless-app` makes `wireless-app.exe`: a window with a tray icon
(`--background` starts it in the tray only).
Settings has a **Check for updates** button, which asks GitHub for the newest release when pressed. It uses the same settings folder as the commands.
`app` holds its logic, `src-tauri` the window shell and `src` the screen. The window draws its own
title area (no Windows title bar) and has one dark look (`../docs/m3-look.md`). The font is Inter 4.1
(OFL-1.1), bundled in `src/fonts` with its licence.

Open `src\index.html?scenario=devices` through any local web server to see it with
example data (`src\fake.js` lists the scenarios).
