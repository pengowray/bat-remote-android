# Bat Remote for Android

An Android app that shows the phone page of [batchi-chime](../batchi-chime) (remote.oversample.com)
and keeps the Bluetooth connection to a TASCAM Portacapture X8 while the phone's screen is
off or the app is in the background. In Chrome the page loses the connection each time it
is hidden.

The app is the page, with all four tabs, in a WebView. The page's Web Bluetooth is replaced
by a connection the app owns:

- The app connects to the X8's AK-BT1 adapter and holds the connection in a foreground
  service, shown as a notification with the connection's state, the recorder's state, and
  Record, Stop and Disconnect buttons. Record and Stop there do what the page's buttons do,
  with the location and headphones choice the page last sent.
- After a drop it connects again by itself until Disconnect is pressed, in the app or in
  the notification, and unlocks the X8 with the Remote code the page holds for it.
- While the page is hidden it gets no packets, and the detections and waterfall are turned
  off. When it is shown again it asks the X8 for every value once more.

Android 12 or later.

## Status: not yet run on a phone

Version 0.1 was built on 2026-12-10 with no phone attached and no X8.

Tested on the PC:

- The link code in plain Kotlin (`./gradlew :app:testDebugUnitTest`, 39 tests): framing and
  the Remote code's check against vectors made from the page's own JavaScript and the example
  in the firmware's `docs/BLUETOOTH.md`; credits; one send as one write; the unlock after each
  connect; a wrong code sent once; reconnecting for hours while the X8 is away; Bluetooth
  off and on; the packets that are never written; Record and Stop from the notification.
- The page's bridge script (`node --test tools/test_native.mjs`, 19 tests) with a stub of the app.
- The APK builds, is signed, and holds the page. Android lint reports no errors.

Not tested at all:

- Anything on a phone: installing, the WebView showing the page, permissions, the list of
  X8s, the notification, the connection log, location, the sound tabs' chimes.
- The bridge script together with the real tab in a browser (`tools/preview.mjs` is there
  for it).

Only a real X8 can show:

- Whether the 13 start-up requests, one write of 221 bytes, arrive. The app asks for a
  packet size (MTU) of 247 so that the write fits in one packet. If the adapter refuses,
  Android splits the write itself, and whether the adapter takes that is not known. The
  connection log shows the packet size the adapter gave.
- Whether Android asks to pair.
- How soon the adapter can be reached after a drop. The app tries three times, 15 s each,
  then waits up to 2 min for Android to connect when it hears the X8, and repeats with
  the wait doubling up to 10 min.
- Record and Stop from the notification, with the screen locked too.
- The reason for the app: the connection kept for 30 min with the screen off, and a
  reconnect with the unlock after walking out of range and back, screen off.
- How much battery the connection uses with the screen off. The X8 sends its status twice a
  second, and each packet wakes the phone.

When something goes wrong, the Connection log (the button at the bottom of the X8 Bluetooth
tab) has each try, drop, unlock and change of state. Copy log puts it on the clipboard.

## Build

Needs JDK 17, the Android SDK (platform 36) and node. `local.properties` holds
`sdk.dir=/path/to/Android/Sdk`. The page is copied from `../batchi-chime` at build time;
`chime.dir=/path` in `local.properties` names another folder. The build adds one script tag
to the copy of `index.html` and changes nothing in batchi-chime.

```bash
tools/release.sh
```

That runs both sets of tests and writes `dist/bat-remote-0.1.apk` and
`dist/bat-remote-0.1.aab`. The app has no native code, so the one APK runs on arm64 phones
and every other kind; the `.aab` is the bundle an app store takes.

The signing key is outside the repository: `~/.config/batchi-chime-android/release.keystore`,
with its password in `keystore.properties` beside it. Keep a copy of both. An update signed
with another key does not install over the app; the app has to be removed first, which
also removes the page's remembered X8s. Without the file the release build is unsigned.

## Install

With the phone on USB and USB debugging on:

```bash
adb install -r dist/bat-remote-0.1.apk
```

Or copy the APK to the phone and open it; Android asks once to allow installing from that app.

On the phone:

1. Open Bat Remote. It opens on the X8 Bluetooth tab. The remembered X8s of Chrome's page
   are not shared with the app, so add the X8 and its Remote code again, or press Get the
   code from the X8.
2. Press Connect to X8. Allow Nearby devices and notifications when asked, then choose the
   X8 from the list.
3. In Android's settings for the app, set battery use to Unrestricted. Some makers' battery
   savers stop apps in the background despite the notification.

For the X8's QR code to open the app in place of Chrome: Android's settings for the app,
Open by default, add remote.oversample.com.

## How it fits together

| Part | File |
|---|---|
| Framing, the Remote code's check, refused packets | `app/src/main/java/com/oversample/x8remote/link/Wire.kt` |
| Credits, write queue, unlock, reconnect | `link/LinkCore.kt` |
| Android's Bluetooth LE | `AndroidRadio.kt` |
| The one connection, its log, the wake lock | `LinkHub.kt` |
| Foreground service and notification | `LinkService.kt` |
| WebView, permissions, list of X8s, calls to and from the page | `MainActivity.kt` |
| Connection log screen | `LogActivity.kt` |
| The page's side: replaces `X8Bluetooth.connect` | `app/src/main/assets/page/x8_bt_native.js` |

The page's tab (`x8_bt_tab.js`) is unchanged, and `x8_bt_native.js` has three places that
depend on how the tab is written today. They are marked in that file:

- A press of the tab's button that neither starts a connection nor ends one is taken as
  Disconnect, because the tab calls nothing when Disconnect is pressed during a reconnect.
- A connection the app holds with no tab attached (after the page is loaded again) is
  attached by pressing the tab's button, and only while its label is "Connect to X8".
- The Remote codes are read from the `x8-devices` entry of the page's storage.

A hook in the tab for each of these would be sturdier; see Follow-ups.

Never written to an X8, whatever the page sends: payload commands 0x50 to 0x57 (upload and
firmware update) and a payload whose length field is not its real length, which covers the
0xFFF2 frame.

`tools/make_vectors.mjs` rewrites the Kotlin tests' vectors from the page's JavaScript.
`tools/preview.mjs` serves the page with `tools/fake_host.js` standing in for the app, at
`http://localhost:8745/?fake-x8=locked#x8bt`.

## Follow-ups

- Run it on a phone and with the X8, and fix what that shows.
- Hooks in `x8_bt_tab.js` for a host that owns the connection, replacing the three
  dependencies above.
- While the page is hidden, ask the X8 to stop sending (TASCAM's app does, with output off),
  if the battery use turns out high. The notification would then not follow the recorder.
- Update the bundled page from remote.oversample.com without a new APK.
- A Play Store release needs a developer account, a closed test with 12 testers for 14 days
  on a new personal account, a declaration and video for the connected-device foreground
  service, and a privacy policy.
