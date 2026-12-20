<div align="center">

<img src="docs/banner.svg" alt="TouchLink — Android second screen and touch controller for PC" width="100%" />

<img src="docs/icon.png" width="96" height="96" alt="TouchLink app icon" />

# TouchLink

**Turn an Android tablet or phone into a low-latency second screen and a fully remappable touch controller for a PC game or emulator.**

[![Latest release](https://img.shields.io/github/v/release/Samy335/TouchLink?style=flat-square&label=release)](https://github.com/Samy335/TouchLink/releases/latest)
[![License](https://img.shields.io/github/license/Samy335/TouchLink?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20Android-3B82F6?style=flat-square)](#requirements)
[![.NET](https://img.shields.io/badge/.NET-8.0-512BD4?style=flat-square&logo=dotnet&logoColor=white)](#windows-host)
[![Android](https://img.shields.io/badge/Android-Kotlin-3DDC84?style=flat-square&logo=android&logoColor=white)](#android-client)

[Features](#features) · [Architecture](#architecture) · [Quick start](#quick-start) · [Build from source](#build-from-source) · [Network ports](#network-ports) · [Layout sync](#layout-sync-format) · [Project structure](#project-structure)

</div>

---

TouchLink streams your PC's screen and audio to an Android device over the LAN, then turns touches on that
device into real multi-touch input pushed back into the emulator. It was built with games such as **Wild Rift**
in mind and ships with a fully editable, per-game on-screen controller layout.

## Features

- 🎥 **Live screen + audio streaming** from a selected emulator/game window to Android.
- 👆 **True multi-touch injection** back into the emulator through a lightweight ADB shell agent.
- 🎮 **On-screen controller editor** on both PC and Android:
  - Move, add, remove, duplicate, rename, resize, recolor and reshape buttons.
  - Button shapes: `CIRCLE`, `JOYSTICK`, `RECT_ZONE`.
  - Multiple **per-game profiles** with a switchable active profile.
- 🎯 **Independent phone placement** — put each button anywhere on the phone/tablet screen while it still
  presses the exact position you mapped for the game on the PC. Joystick and skillshot drags are translated
  automatically, so the layout stays comfortable without breaking the emulator mapping.
- 🔁 **Layout sync** between PC and Android over TCP using a shared JSON document.
- 🪟 **Semi-transparent, click-through, always-on-top overlay** on the PC that sits over the emulator and shows
  exactly where every mapped button will land — perfect for aligning the pad with the in-game HUD.
- 🔌 Automatic ADB reverse-port setup, firewall rules and LAN discovery.

### Two placements per button

Each button stores two independent placements:

| Placement | Fields | Edited on | Meaning |
| --- | --- | --- | --- |
| **PC / emulator target** | `nx`, `ny`, `r` | PC editor + emulator overlay | Where the button presses inside the game window. |
| **Phone placement** | `phoneNx`, `phoneNy`, `phoneR` | Android layout editor | Where the button is drawn on the phone/tablet. |

When you press a phone button, TouchLink sends the **PC target** to the emulator. Dragging is scaled by
`target radius / phone radius`, so joysticks and skillshots behave the same even if the button is much larger
or smaller on the phone. Older layouts without phone fields automatically use the target for both, so
nothing changes until you move a button on the phone.

In **Edit Layout** mode on Android, tap **✓ Done** in the fixed edit header (or use the Back gesture) to
return to play mode — the session stays connected.

## Architecture

```mermaid
flowchart LR
    subgraph PC["🖥️ Windows PC"]
        HOST["TouchLink Host<br/>WPF · .NET 8"]
        EMU["Emulator / Game window"]
        AGENT["ADB input agent"]
        EMU -->|video frames + audio| HOST
        HOST -->|touch events| AGENT
        AGENT -->|input injection| EMU
    end
    subgraph NET["📶 LAN"]
        PORTS(["TCP / UDP<br/>27183 – 27190"])
    end
    subgraph PHONE["📱 Android device"]
        CLIENT["TouchLink Client<br/>Kotlin"]
    end
    HOST <-->|stream + control| PORTS
    PORTS <-->|video · audio · touch| CLIENT
```

## Components

| Project | Platform | Responsibility |
| --- | --- | --- |
| [`TouchLinkHost/`](TouchLinkHost) | Windows · WPF · .NET 8 | Captures and streams the target window, sends audio, receives touch, injects input, manages the button layout and the sync server. |
| [`TouchLinkClient/`](TouchLinkClient) | Android · Kotlin | Receives the video/audio stream, renders the on-screen controller, sends touches, edits and syncs layouts. |
| [`TouchLinkAgent/`](TouchLinkAgent) | Android · Java (via ADB) | Lightweight on-device multi-touch/key injector, compiled to `touchlink-agent.dex` and run with `app_process` over ADB. |

## Requirements

- Windows 10/11 with the **.NET 8 SDK** (to build the host).
- **Android Studio / Android SDK** + **JDK 17** (to build the client).
- **ADB** on your `PATH` (bundled with Android SDK platform-tools).
- An Android device on the same LAN as the PC, or connected over USB with ADB debugging enabled.

## Quick start

1. Download the latest **Windows host** and **Android APK** from the [Releases](https://github.com/Samy335/TouchLink/releases/latest) page.
2. Run `TouchLinkHost.exe`, choose the emulator/game window and start streaming.
3. Allow the Windows firewall rule when prompted (or run `Allow_Firewall.bat` as **Administrator**).
4. Install and open the Android app, then connect to the PC (auto-discovery or manual IP).
5. Use **🎮 Button Layout** on the host, or the layout editor in the Android app, to design the pad.
   Tick **Show overlay on emulator** to preview button positions over the game.

## Build from source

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

When connecting over USB, ADB reverse forwards **27183**, **27185**, **27188** and **27190**.

## Layout sync format

Frames are `LAY1` + a 4-byte big-endian length + UTF-8 JSON. Requests are `{ "cmd": "get" | "put", "layout": ... }`
and replies are `{ "ok": true, "adopted": true, "layout": ... }`. Both apps use matching camelCase keys.
Each control carries both placements (`nx`/`ny`/`r` and `phoneNx`/`phoneNy`/`phoneR`), so a sync never loses
either side's edits.

The host persists the layout to `%LOCALAPPDATA%\TouchLink\layout.json`; the Android app stores it in
`SharedPreferences` and migrates older `layout_v1` data automatically.

## Project structure

```
TouchLinkHost/        WPF Windows host (streaming, touch bridge, layout editor, sync server)
TouchLinkClient/      Android app (receiver, controller overlay, layout editor + sync client)
TouchLinkAgent/       Java ADB input-injection agent (+ prebuilt dex)
docs/                 Banner and documentation assets
Host/                 Published host output (generated, not committed)
```

## Contributing

Issues and pull requests are welcome. Please keep changes focused, match the existing style, and describe how
you tested on both the Windows host and an Android device.

## License

Released under the [MIT License](LICENSE).
