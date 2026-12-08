# TailRemote for Android

A native TailRemote host for Android phones and tablets. It shares the device screen with the
same browser viewer the macOS and Windows hosts serve (`../web`) over the same in-tree WebRTC
engine (`../tailrtc`), and performs the viewer's mouse and keyboard on the device.

- **Screen**: `MediaProjection` renders a virtual display straight into a hardware H.264
  encoder (`MediaCodec` surface input). One encoder is shared by every viewer.
- **Audio** (Android 10+): `AudioPlaybackCapture` into the platform Opus encoder.
- **Input**: an accessibility service turns pointer events into real touches
  (`dispatchGesture`) and types through the input-method connection.
- **No dependencies**: no AndroidX, no third-party libraries. The APK is about 2 MB.

Requires Android 8.0 (API 26) or newer.

## Build

Requirements: JDK 17, Android SDK Platform 36, NDK 28.2.13676358 and CMake 3.22.1 (the last
three install from Android Studio's SDK Manager or `sdkmanager`).

```sh
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The first build downloads Mbed TLS 3.6.4 (checksum-verified) into `tailrtc/.deps/cache`, the
same cache the desktop builds use. The viewer in `../web` is copied into the APK's assets at
build time, and the version comes from `windows/CMakeLists.txt`, so there is nothing to keep
in sync by hand.

## Use

1. Open **TailRemote** and tap **Start sharing**, then accept the system screen-capture prompt.
2. To control the device, tap **Open accessibility settings** and enable **TailRemote remote control**.
   Without it viewers can watch but not interact.
3. To share sound, grant the audio permission.
4. Open one of the links the app lists from a browser on another device.

### Network

Android has no `tailscale serve`, so the app implements the hosts' **Direct Network** mode
only: plain HTTP on port `7444` on every interface, protected by a passcode. A link carries the
passcode once (`?token=...`) and the browser then keeps a cookie. Five wrong passcodes per
minute lock an address out. Rotating the passcode in the app also disconnects every viewer that
is connected at that moment.

With the Tailscale app connected, the `100.x` address listed as **VPN** is reachable from the
rest of the tailnet, and WireGuard already encrypts that traffic. On an ordinary LAN the page
and passcode travel unencrypted (the media itself is always DTLS-SRTP), so prefer the VPN link
on networks you do not trust.

### Input mapping

| Viewer | Device |
| --- | --- |
| Left button press / drag / release | One finger: tap, long-press, swipe |
| Right button | Back |
| Middle button | Home |
| Wheel / two-finger trackpad scroll | One-finger scroll |
| Trackpad pinch | Two-finger pinch |
| Typing, arrows, Backspace, Enter, shortcuts | Sent to the focused text field |
| Escape | Back |
| Meta (tap) | Home |
| Alt+Tab / Meta+Tab | Recents |
| Volume keys | Volume |

While the viewer's mouse moves, the device shows a translucent circle where a click would touch
(stronger while the button is held), and hides it a few seconds after the mouse stops. Turn it
off with **Show the viewer's mouse pointer on this screen** in the app. Android cannot exclude a
single window from screen capture, so the circle is also visible in the viewer's video.

`Cmd`+letter is sent as `Ctrl`+letter, so copy, paste and select-all work from a Mac.

On Android 13+ keys go through the accessibility input-method connection and behave like a
hardware keyboard inside text fields. On Android 8-12 the service edits the focused field
directly, which covers text, Backspace/Delete, Enter and cursor movement but not app
shortcuts.

## Languages

The default language is English (`res/values/strings.xml`), with Korean in
`res/values-ko/strings.xml`. The app follows the system language, and on Android 13+ it can be
set per app in the system settings (`res/xml/locales_config.xml`). To add a language, copy
`strings.xml` into `res/values-<code>/`, translate it, and list the code in `locales_config.xml`;
`./gradlew :app:lintDebug` fails on missing translations.

## Layout

```
app/src/main/cpp/            tailrtc build for the NDK + JNI bridge (tailrtc_jni.c)
app/src/main/java/com/tailremote/android/
  rtc/TailRtc.kt             Kotlin wrapper over one tailrtc peer
  net/HttpServer.kt          Small HTTP/1.1 server
  net/DirectNetwork.kt       Passcode, cookie, rate limit, interface listing
  media/ScreenStreamer.kt    MediaProjection -> VirtualDisplay -> H.264
  media/AudioStreamer.kt     Playback capture -> Opus
  input/InputService.kt      Accessibility service: pointer, wheel, pinch
  input/TouchInjector.kt     Continued-stroke gesture queue
  input/CursorOverlay.kt     On-screen circle at the viewer's mouse position
  input/KeyInjector.kt       Keys and text
  host/Host.kt               /api routes, same contract as the desktop hosts
  host/Session.kt            One viewer
  HostService.kt             Foreground service (mediaProjection)
  MainActivity.kt            Control panel
```

## Limitations

- H.264 only; display modes, virtual displays, remote unlock and the CLI are desktop-only.
- Android decides when capture ends: locking the screen stops it on Android 15+, and every
  start needs a fresh consent prompt.
- Windows marked secure (`FLAG_SECURE`), such as banking apps and DRM video, are black.
- Audio covers apps that allow playback capture; calls and protected media stay silent.
- Accessibility gestures cannot hover, and the system may reject touches on some protected
  system UI.
- Clipboard: the viewer can set the device clipboard at any time, but Android 10+ only lets
  the app read it while TailRemote is in the foreground.
- Files can only be received into `Downloads/TailRemote`; the viewer's Desktop and Clipboard
  drop targets are refused. Android 8-9 needs the storage permission the app asks for.
- One viewer controls at a time: whoever clicks or types takes over, and a viewer that
  disconnects mid-drag has its touch released.
- The stream is not constrained to the H.264 level a viewer advertises (browsers decode above
  it in practice); viewers that negotiate anything below High profile get Baseline.

## Verification status

Verified on an API 36 emulator and a Galaxy S24+ with Chrome as the viewer: authentication, video, audio packets,
late-joining viewers on a still screen, tap, drag, fling, scroll, pinch, Back, text and key
entry, file upload, control hand-over between two viewers, and passcode rotation. Not yet
exercised: rotation while streaming and the Android 8-12 keyboard and storage paths.
