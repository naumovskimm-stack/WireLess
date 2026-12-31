# WireLess

Use USB controllers that are plugged into your Android TV as if they were plugged into your Windows PC.

WireLess has two parts: an app for the TV that shares the USB device, and an app for the PC that
connects to it over your home network.

> **USB data is not encrypted.** Someone on the same network could read it, including what you type on
> a shared keyboard. Use WireLess only on a home network you trust. Pairing and the control channel do
> use TLS 1.3, with a certificate on both sides.

## Screenshots

The device and computer names are examples.

**On the PC**

![PC app showing the devices plugged into the TV](docs/screenshots/pc-devices.png)

![PC app settings](docs/screenshots/pc-settings.png)

**On the TV**

![TV app showing shared devices](docs/screenshots/tv-devices.png)

![TV app showing the pairing code](docs/screenshots/tv-pairing.png)

## What it does

- Pairs one TV with one PC using a 6-digit code
- Connects shared devices automatically, and again after a controller wakes up
- Lets you rename devices, for example two identical controllers
- Turns a controller's rumble on or off
- Uses a controller as a mouse on the PC: hold Start for a second, and again to stop
- Runs in the PC's tray and can start when you sign in
- Checks GitHub for a newer version when you press the button in Settings

## What you need

- Windows 10 or 11, 64-bit
- Android TV 12 or newer, on the same network as the PC
- The free [usbip-win2](https://github.com/vadimgrn/usbip-win2) driver, version 0.9.8.1 (the PC setup installs it)

It has been tested only on Windows 11 with a Sony TV running Android 12, mainly with 8BitDo controllers.

## Install

**PC**

1. Save your work, then download `WireLess-Setup.exe` from [Releases](../../releases) and run it. It is not
   signed, so Windows may warn you: choose **More info**, then **Run anyway**.
2. If the PC does not have the USB driver yet, the setup asks to install it for you. USB devices, including
   mouse and keyboard, can stop for a few seconds meanwhile. Restart the PC when it asks.
3. Open WireLess from the Start menu. If Windows asks about network access, allow private networks.

To update, run the newer setup. Settings and pairing stay. To remove it, use **Installed apps** in Windows
Settings; the USB driver stays until you remove **USBip** there too.

**TV**

1. On the TV, install the **Downloader** app (by AFTVnews) from the app store and open it.
2. Type the code **8963421** and press Go. It downloads the newest `WireLess-TV.apk`
   (the same link as [aftv.news/8963421](https://aftv.news/8963421)).
3. Install it, and allow Downloader to install unknown apps when asked.

No Downloader? Copy `WireLess-TV.apk` from [Releases](../../releases) to a USB stick and open it with a
file manager app on the TV.

**Pair**

1. On the TV, choose **Pair a PC**. Pairing stays open for 2 minutes.
2. On the PC, open Connection, choose to pair a TV and pick yours. If it is not listed, type its IP address.
3. Type the TV's 6-digit code on the PC, then choose **Allow** on the TV.
4. Plug the controller or its dongle into the TV, switch it on in either app, and approve the pop-up on the TV.

## Good to know

- Android asks for approval again each time a controller is unplugged or wakes up. Apps cannot skip that.
- Android hides ordinary keyboards and mice from apps, so many of them cannot be shared.
- Audio devices, webcams and others that use isochronous transfers are not supported.
- Closing the PC window keeps WireLess running by the clock. Right-click its icon to quit.
- If your antivirus blocks "Start at sign-in", put a shortcut to WireLess in the folder that
  `shell:startup` opens.

## Build it yourself

| Part | Needs | Command |
|---|---|---|
| PC app | Rust with the MSVC build tools | `cargo build --release` in `pc-app` |
| PC setup | The same, and Tauri CLI 2.13.1 | `pc-app/installer/build.ps1` |
| TV app | Android SDK, NDK 28.2.13676358, Java 17 or later | `./gradlew :ui:assembleDebug` in `tv-app` |

More detail, including the tests, is in the [PC app](pc-app/README.md) and [TV app](tv-app/README.md)
notes. The [design](docs/design.md) and the [protocol](docs/protocol.md) explain how it works.

## Licence and credits

WireLess is released under the [MIT licence](LICENSE).

- [usbip-win2](https://github.com/vadimgrn/usbip-win2) is the Windows driver. It is a separate project
  with its own licence (BSD 2-Clause). The PC setup includes its official installer, unchanged.
- The [Inter](https://github.com/rsms/inter) font is included under the SIL Open Font License 1.1
  ([text](pc-app/src/fonts/Inter-LICENSE.txt)).
