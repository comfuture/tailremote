<div align="center">

<br />

<img src="docs/assets/logo.png" width="88" height="88" alt="TailRemote" />

# TailRemote

**0.5 MB native remote desktop (win+mac), ultra-low-latency, butter smooth, built on Tailscale.**

**[Website](https://tailremote.com)** &nbsp;·&nbsp; **[Docs](https://tailremote.com/docs)** &nbsp;·&nbsp; **[SKILL.md](SKILL.md)** &nbsp;·&nbsp; **[Support](https://buymeacoffee.com/lewisorton)**

<sub>
<b>English</b> ·
<a href="docs/i18n/README.zh-CN.md">简体中文</a> ·
<a href="docs/i18n/README.zh-TW.md">繁體中文</a> ·
<a href="docs/i18n/README.ja.md">日本語</a> ·
<a href="docs/i18n/README.ko.md">한국어</a> ·
<a href="docs/i18n/README.de.md">Deutsch</a> ·
<a href="docs/i18n/README.fr.md">Français</a> ·
<a href="docs/i18n/README.es.md">Español</a> ·
<a href="docs/i18n/README.pt.md">Português</a>
</sub>

<br /><br />

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/hero-light.svg" />
  <img src="docs/assets/hero-dark.svg" width="900" alt="TailRemote: 0.5 MB native host streaming via P2P WebRTC to any browser" />
</picture>

</div>

<br />

> Every modern browser already decodes hardware HEVC over WebRTC. Your devices already share an encrypted WireGuard tunnel. Yet remote desktop software still demands 100 MB Electron clients, cloud accounts, and third-party relays.
>
> **TailRemote is the missing 0.5 MB native host.** Install it on macOS or Windows, open a link or scan a QR code on any desktop, iPad, or phone, and your screen is right there - at up to 120fps, peer-to-peer.

<br />

## Quick Start

Ask your agent to install it:

```text
Read https://tailremote.com/SKILL.md and install TailRemote on this machine.
```

Or, if you prefer the traditional way:

| Platform | Requirements | Direct Download |
| :--- | :--- | :--- |
| **macOS** | macOS 13.0+ (Apple Silicon) | [TailRemote-arm64.dmg](https://github.com/LewisOrton/tailremote/releases/latest/download/TailRemote-arm64.dmg) (0.46 MB) · [R2 Mirror](https://dl.tailremote.com/releases/latest/TailRemote-arm64.dmg) |
| **Windows** | Windows 10 / 11 (x64) | [TailRemote-windows-x64-setup.exe](https://github.com/LewisOrton/tailremote/releases/latest/download/TailRemote-windows-x64-setup.exe) (0.58 MB) · [Portable .zip](https://github.com/LewisOrton/tailremote/releases/latest/download/TailRemote-windows-x64.zip) · [R2 Mirror](https://dl.tailremote.com/releases/latest/TailRemote-windows-x64-setup.exe) |

1. **Install the host** on the machine you want to control - on macOS, drag **TailRemote.app** to `/Applications` and grant **Screen Recording** & **Accessibility**; on Windows, run the single-file installer (see [windows/README.md](windows/README.md)).
2. **Enable HTTPS Certificates** in your [Tailscale Admin Console](https://login.tailscale.com/admin/dns) - or switch TailRemote to **LAN / VPN** mode for local networks, Headscale, NetBird, ZeroTier, or custom WireGuard.
3. **Connect** by opening `https://<your-machine>.ts.net:7443` in any browser or scanning the QR code in TailRemote - no TailRemote viewer app needed (in Tailscale mode, your viewing device needs tailnet access; in LAN / VPN mode, open directly).

> **Restrictive Tailscale grants / firewalls:** the web UI uses `tcp:7443`, while WebRTC media uses ephemeral peer-to-peer UDP (`udp:*`). Allow both from viewer to host so ICE does not stall at `checking`.

<br />

## How It Compares

| | **TailRemote** | TeamViewer / AnyDesk | RustDesk | Parsec | Moonlight + Sunshine |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **Browser viewer (no viewer app)** | **Yes (any browser)** | Web (account / cloud) | Web (Pro / preview) | No | No |
| **Host package size** | **0.46 MB** macOS / **0.58 MB** Win | ~100-200 MB+ | ~20-40 MB | ~25-70 MB | ~40-100+ MB |
| **No vendor cloud & no paywall** | **Yes** (AGPL-3.0, Tailscale / LAN) | No (paid / popups) | Self-host or relay | Account / Warp paid | **Yes** (LAN / VPN) |
| **Hardware HEVC up to 120fps** | **Yes** | No (office FPS) | Partial | **Yes** | **Yes** |
| **Virtual display + Match screen** | **Yes** (native / 1-click VDD) | Limited / paid | Manual setup | Paid (Warp) | Manual setup |
| **Remote unlock (Lock / UAC)** | **Yes** (native helper) | **Yes** | **Yes** | Limited | **Yes** |
| **Scriptable `--json` CLI + `SKILL.md`** | **Yes** | No | No | No | No |
| **Ad-hoc support for non-tech users** | No (needs Tailscale or LAN/VPN) | **Yes** | **Yes** | Account | No (LAN / VPN) |
| **Linux host** | Planned | **Yes** | **Yes** | Client only | **Yes** |
| **HDR / 4:4:4 / Gamepad streaming** | No (4:2:0 SDR desktop focus) | No | No | **Yes** (4:4:4 paid) | **Yes** |

<br />

## Under the Hood

<div align="center">
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/arch-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/arch-light.svg" />
  <img src="docs/assets/arch-dark.svg" width="900" alt="TailRemote Zero-Relay P2P Architecture" />
</picture>
<br /><br />
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/stack-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/stack-light.svg" />
  <img src="docs/assets/stack-dark.svg" width="900" alt="TailRemote Zero-Framework Software Architecture" />
</picture>
</div>

<br />

- **Custom pure-C WebRTC engine (`TailRTC`)** - Replaces Google's multi-megabyte `libwebrtc` with a small C11 stack ([`tailrtc/`](tailrtc/README.md)) supporting hardware HEVC/H.264 video (`VideoToolbox`, NVENC, AMF, QuickSync), Opus audio, congestion control, and data channels. Brings the signed macOS `.dmg` down to **`0.46 MB`**.
- **Zero-framework native hosts** - Written directly against OS APIs: pure AppKit and `Network.framework` on macOS, and pure Win32/Direct2D and Winsock2 on Windows. No WebView, no FFmpeg, and no bundled runtime DLLs (`0.58 MB` Windows installer).
- **Built for desktop and touch** - Opens as a frameless desktop app window on macOS and Windows; on phones and tablets, adds a smooth local cursor, floating touch controls, OS-aware modifier keys (`⌘ ⌃ ⌥ ⇧` / `Ctrl Win Alt`), and drag-and-drop file transfer (**Downloads**, **Desktop**, **Clipboard**).
- **Virtual displays & remote unlock** - Creates native HiDPI virtual displays on headless Macs, offers a 1-click signed virtual display driver on Windows, and includes an optional local background helper so you can unlock the Lock Screen and answer UAC prompts remotely.

### `TailRTC` vs. `WebRTC M158` Benchmark

Measured on Apple M3 Pro (`swift test -c release --filter MediaTransportTests`), driving both `libwebrtc M158` and `TailRTC` against the same black-box `libwebrtc M158` receiver through a seeded UDP network-impairment proxy (full details in [tailrtc/README.md](tailrtc/README.md)):

| Scenario | `WebRTC M158` | `TailRTC` (Pure C11) |
| :--- | ---: | ---: |
| **HEVC 720p30 Clean LAN (p50 / p95)** | 14.9 / 118.0 ms | **16.8 / 25.6 ms (4.6× lower p95)** |
| **20 → 2 → 10 Mbps Congestion Step** | 17.3 fps · 148 drops | **24.5 fps (+42%) · 82 drops (-45%)** |
| **3% Loss + 80 ms RTT + Keyframe Burst** | 59 frames · 101 RTX | **62 frames · 74 RTX (-27%) · 0 PLI** |
| **79.8 KiB DataChannel Ordered Delivery** | 27.0 ms (`dcSCTP`) | **24.9 ms (pure C11 SCTP)** |
| **Full 7-Test Suite Wall Time** | 25.03 s | **20.76 s (-17%)** |
| **Signed macOS `.dmg` Footprint** | ~12 MB (`WebRTC.framework`) | **0.46 MB (474 KB total app)** |

### `TailHTTP` Benchmark (`Network.framework` & Pure Winsock2)

Both hosts replace third-party HTTP libraries (`FlyingFox` on macOS, `cpp-httplib` on Windows) with purpose-built RFC 9112 HTTP/1.1 servers (`TailHTTP`, ~520 LOC per platform) verified against black-box contract tests:

**macOS - `TailHTTP` vs. `FlyingFox 0.27.1` (Apple M3 Pro loopback):**

| Workload | `FlyingFox 0.27.1` | `TailHTTP` (`Network.framework`) | Result |
| :--- | ---: | ---: | :--- |
| **Stripped Binary** | 2.28 MiB | **1.47 MiB** | **-35.3%** |
| **256 MiB Download** | 1,163 MiB/s | **1,901 MiB/s** | **1.63× faster** |
| **256 MiB Download Peak RAM** | 267.8 MiB | **8.3 MiB** | **32.3× lower RAM** |
| **256 MiB Upload** | 528 MiB/s | **1,025 MiB/s** | **1.94× faster** |
| **64 MiB Chunked Upload (1 KiB)** | 121 MiB/s | **513 MiB/s** | **4.25× faster** |
| **Concurrent API + 256 MiB Transfer** | 30.9k req/s · 0.48 ms | **34.8k req/s · 0.34 ms** | **+12.8% · 25× lower RAM** |
| **32-Client Keep-Alive (p99)** | **1.12 ms** | 2.88 ms | FlyingFox tighter |

**Windows - `TailHTTP` vs. `cpp-httplib 0.20.1` (Intel Core i9-14900K, Windows 11 loopback):**

| Workload | `cpp-httplib 0.20.1` | `TailHTTP` (Winsock2) | Result |
| :--- | ---: | ---: | :--- |
| **256 MiB Download** | 387.7 MiB/s | **715.1 MiB/s** | **1.84× faster** |
| **256 MiB Download Peak RAM** | 283.4 MiB (+255.4 MiB) | **30.8 MiB (+0.09 MiB)** | **9.2× lower RAM** |
| **256 MiB Upload** | 568.4 MiB/s | **696.9 MiB/s** | **1.23× faster** |
| **64 MiB Chunked Upload (1 KiB)** | 202.8 MiB/s | **226.1 MiB/s** | **1.12× faster** |
| **Concurrent API + 256 MiB Download** | 1.57k req/s · 0.10 ms | **10.2k req/s · 0.09 ms** | **6.46× API · 10.5× lower RAM** |
| **32-Client Keep-Alive (p50 / p99)** | 14.7k req/s (2.07 / 5.81 ms) | **16.8k req/s (1.85 / 5.55 ms)** | **+14.7% req/s** |

<br />

## CLI & AI Agents

Both macOS and Windows ship a `tailremote` CLI with structured `--json` output (see [SKILL.md](SKILL.md) for AI agent instructions):

```sh
tailremote start --json                                    # Start host silently & print URL
tailremote status --json                                   # Displays, permissions, active sessions
tailremote devices --json                                  # List online TailRemote peers on your tailnet
tailremote display add --width 1920 --height 1080 --hidpi  # Create a 2x HiDPI virtual display (macOS)
tailremote stop
```

<details>
<summary><b>Build from source &amp; development</b></summary>

<br />

```sh
# macOS (Swift 5.10+ / Xcode Command Line Tools)
./macos/install.sh
open ~/Applications/TailRemote.app

# Windows (CMake 3.24+ / Visual Studio 2022 Build Tools)
.\windows\build.ps1 -Architecture x64

# Android host (JDK 17 / Android SDK + NDK) - see android/README.md
cd android && ./gradlew :app:assembleDebug
```

See **[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)** for Apple notarization (`macos/release.sh`), benchmark harness, and E2E test instructions.

</details>

<br />

## Philosophy

Linux host (Wayland PipeWire + X11, headless virtual display, `uinput`) is next.

TailRemote is an **opinionated, open-source** (not open-contribution) project. To keep the native hosts minimal and preserve strict architectural consistency across platforms, external pull requests are closed automatically. The best way to help is by opening an [Issue](https://github.com/LewisOrton/tailremote/issues) with bug reports (including `tailremote status --json` when relevant), edge cases, or workflow ideas.

<br />

## Support

If TailRemote replaced a paid remote desktop subscription or saved you a headache, consider supporting ongoing development:

[![Buy Me a Coffee](https://img.shields.io/badge/Buy%20Me%20a%20Coffee-Support%20TailRemote-FFDD00?style=for-the-badge&logo=buy-me-a-coffee&logoColor=000000)](https://buymeacoffee.com/lewisorton)

---

<div align="center">

<sub>
Licensed under <a href="LICENSE">AGPL-3.0</a> · <a href="SECURITY.md">Security</a> · <a href="THIRD_PARTY_LICENSES.md">Third-Party Licenses</a><br />
Built by <a href="https://x.com/mumblinglewis">@mumblinglewis</a> · <a href="https://buymeacoffee.com/lewisorton">Support</a>
</sub>

</div>
