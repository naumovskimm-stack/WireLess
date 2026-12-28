# WireLess TV app (Milestone 3)

Shares a USB device plugged into the TV with one paired Windows PC over USB/IP.

**USB data is not encrypted.** Someone on the same network could read it. Pairing and the control
channel (port 47320) use TLS 1.3 with a certificate on both sides; the device traffic (port 3240)
does not. Only the address of the paired PC's live control connection may use port 3240.

Pairing: choose **Pair a PC** on the TV and **Pair a TV** in the PC app, type the TV's six digits on
the PC, then choose **Allow** on the TV. The PC app is in `../pc-app`.

The screen is drawn by `ui/.../Screen.kt` from the `Sharing` interface; `Look.kt` holds its colours,
background, icons and the Inter font (4.1, OFL-1.1, licence in `ui/src/main/assets`). `:ui:testDebugUnitTest`
drives it with a fake and saves pictures in `ui/build/screens`. `:ui:assemblePreview` builds the
same screen with example data as `wireless.tv.preview` (no service, USB or network); channel up and
down step through the examples.

Modules: `usb` (devices and USB/IP), `control` (TLS, pairing, messages), `ui` (screen and service).

The build needs Java 17 or later, set with `JAVA_HOME`. The one bundled with Android Studio works
(`C:\Program Files\Android\Android Studio\jbr`); Java 8 fails.

```
./gradlew :usb:testDebugUnitTest :control:testDebugUnitTest :ui:testDebugUnitTest :usb:lintDebug :control:lintDebug :ui:lintDebug :ui:assembleDebug
adb install -r ui/build/outputs/apk/debug/ui-debug.apk
adb shell cat /sdcard/Android/data/wireless.tv/files/wireless.log
```

## TLS check on a TV

Proves that the TV serves TLS 1.3 with an Android Keystore key and requires a client certificate.
It uses its own package, opens no screen and is removed afterwards.

```
./gradlew :control:assembleDebugAndroidTest
adb install control/build/outputs/apk/androidTest/debug/control-debug-androidTest.apk
adb shell am instrument -w -r wireless.control.test/wireless.control.TlsProbe
java tools/TlsProbeClient.java <tv address> control/src/test/resources     (in a second window)
adb uninstall wireless.control.test
```

The keys in `control/src/test/resources` are throwaway test keys.
