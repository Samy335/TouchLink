# TouchLink

Turn an Android tablet or phone into a low-latency second screen + touch controller for a PC game/emulator.

TouchLink streams the PC's screen and audio to Android over the LAN, and turns touch input on the Android
device into real mouse/touch events pushed back into the emulator. It is built for games such as **Wild Rift**
and ships with a fully remappable, per-game on-screen controller layout.

## Components

| Project | Platform | What it does |
| --- | --- | --- |
| `TouchLinkHost/` | Windows (WPF, .NET 8) | Captures/streams the target window, sends audio, receives touch, injects input, manages the button layout + sync server. |
| `TouchLinkClient/` | Android (Kotlin) | Receives the video/audio stream, renders the on-screen controller, sends touches, edits/syncs layouts. |
| `TouchLinkAgent/` | Android (Java, run via ADB) | Lightweight on-device multitouch/key injector. Compiled to `touchlink-agent.dex`, pushed and run with `app_process` over ADB. |

## Features

- Live **screen + audio streaming** from a selected emulator/game window to Android.
- **Touch injection** back into the emulator through the ADB shell agent (true multi-touch).
- **On-screen controller layout editor** on both PC and Android:
  - Move, add, remove, rename, resize, recolor and reshape buttons.
  - Shapes: `CIRCLE`, `JOYSTICK`, `RECT_ZONE`.
  - Multiple **per-game profiles**, with one active profile.
- **Layout sync** between PC and Android over TCP, with a shared JSON document.
- **Semi-transparent, click-through, always-on-top overlay** on the PC that sits over the emulator and shows
  exactly where every mapped button will land — for aligning the pad against the in-game HUD.
- Automatic ADB reverse port setup, firewall rules and LAN discovery.

## Requirements

- Windows 10/11 with the **.NET 8 SDK** (to build the host).
- **Android Studio / Android SDK** + JDK 17 (to build the client).
- **ADB** available on `PATH` (bundled with the Android SDK platform-tools).
- An Android device on the same LAN as the PC (or connected over USB with ADB).

## Build

### Windows host

```powershell
dotnet publish TouchLinkHost/TouchLinkHost.csproj -c Release -o Host
```

The runnable app is produced at `Host/TouchLinkHost.exe`.

### Android client

```powershell
cd TouchLinkClient
./gradlew.bat assembleDebug
```

The APK is produced at `TouchLinkClient/app/build/outputs/apk/debug/TouchLink.apk`.

> `local.properties` (your SDK path) is machine-specific and is **not** committed.

### Input agent

`TouchLinkAgent/build/touchlink-agent.dex` is prebuilt and linked into the host output. If you change
`TouchLinkAgent/src/.../Main.java`, rebuild the dex with `d8` from the Android build-tools and replace that file.

## Running

1. Start `Host/TouchLinkHost.exe`, pick the emulator/game window, and start streaming.
2. Allow the Windows firewall rule when prompted (or run `Allow_Firewall.bat` as administrator).
3. Install and open the Android app, discover/enter the PC and connect.
4. Use **🎮 Button Layout** on the host (or the layout editor in the Android app) to design the pad.
   Tick **Show overlay on emulator** to preview button positions over the game.

## Network ports

| Port | Proto | Purpose |
| --- | --- | --- |
| 27183 | TCP | Video control |
| 27184 | UDP | Audio |
| 27185 | TCP | Touch input |
| 27186 | UDP | LAN discovery |
| 27187 | UDP | Video stream |
| 27188 | TCP | Layout sync (`LAY1` framing) |
| 27190 | — | ADB agent control |

ADB reverse forwards `27183`, `27185`, `27188` and `27190` when connecting over USB.

## Layout sync format

Frames are `LAY1` + a 4-byte big-endian length + UTF-8 JSON. Requests are `{ "cmd": "get" | "put", "layout": ... }`
and replies are `{ "ok": true, "adopted": true, "layout": ... }`. Both apps use matching camelCase keys.

The host persists the layout to `%LOCALAPPDATA%\TouchLink\layout.json`; the Android app stores it in
`SharedPreferences` and migrates older `layout_v1` data automatically.

## Project layout

```
TouchLinkHost/        WPF Windows host (streaming, touch bridge, layout editor, sync server)
TouchLinkClient/      Android app (receiver, controller overlay, layout editor + sync client)
TouchLinkAgent/       Java ADB input-injection agent (+ prebuilt dex)
Host/                 Published host output (generated, not committed)
```
