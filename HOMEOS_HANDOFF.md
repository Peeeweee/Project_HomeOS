# `HomeOS TV` (`com.homeos.tv`) — Complete Project Handoff & Context Guide

> **How to use this file in a new chat:** Open `c:\Users\Paulo\Documents\Project_HomeOSTV` (or attach this file) and say:  
> *"Read `c:\Users\Paulo\Documents\Project_HomeOSTV\HOMEOS_HANDOFF.md` so we can continue building HomeOS TV from v4.0."*

---

## 1. Project Identity & Current State
- **App Name:** `HomeOS` (`HomeOS TV`, currently **v4.0.0**)
- **Package Name:** `com.homeos.tv`
- **Project Folder:** `c:\Users\Paulo\Documents\Project_HomeOSTV`
- **Signed APK Output:** `c:\Users\Paulo\Documents\Project_HomeOSTV\dist\HomeOS-TV-1.0.0.apk`
- **GitHub Status:** Not yet pushed to a GitHub repository (separate from `Brave TV` which lives in `c:\Users\Paulo\Documents\Project_BraveTV` → `https://github.com/Peeeweee/Project_Brave_TV.git`).
- **Live Status on TV:** Installed, verified, and **currently active as the TV's physical `HOME` button launcher**.

---

## 2. Target Hardware & TV Environment
- **Device:** TCL Smart TV Pro (`Smart TV Pro`)
- **OS:** Android TV 11 (API 30), `armeabi-v7a` (32-bit ARM)
- **Display:** `1920×1080` @ `320 dpi` (CSS viewport is `960×540` dp)
- **RAM / Storage:** 2 GB RAM (~500–590 MB free), ~2.7 GB free internal storage
- **WebView Engine:** Android System WebView (Chromium 159)
- **Wi-Fi ADB Address:** `192.168.100.4:5555`
- **Remote Control:** Paired Bluetooth voice remote (`TCL_RC902V_M6`)
- **Location:** Davao City, Philippines (`lat=7.1907`, `lon=125.4553`)
- **System-Wide Private DNS:** Active (`dns.adguard-dns.com` via `settings global private_dns_mode=hostname`)

### Port Allocation Across User's Custom TV Apps (Zero Conflicts)
| App | Package | Port(s) | Purpose |
| :--- | :--- | :--- | :--- |
| `aura kpd` | `com.aura.tv` | `:3848` | Existing custom TV app (also uses `MENU` key via `AuraRemoteKeyService`) |
| `Brave TV` | `com.bravetv.apple` | `:3849` | Custom ad-blocking Android TV WebView browser + iPhone Remote |
| `HomeOS TV` | `com.homeos.tv` | **`:3850`** | 24/7 Always-On Family Board, Phone/Laptop Remote & File Dropzone |
| `HomeOS TV` | `com.homeos.tv` | **`:3851` + UDP `1900`** | Zero-Cloud Local Amazon Alexa Echo Dot Bridge (Philips Hue / UPnP SSDP) |

---

## 3. Build Pipeline, ADB & Launcher Commands

### Build & Deploy (Pure PowerShell — Zero Gradle, Compiles in ~3 Seconds)
- **Local Toolchain:** Java 21 + Android SDK at `C:\Users\Paulo\AppData\Local\Android\Sdk` (`build-tools\36.1.0`, `platforms\android-36\android.jar`, `platform-tools\adb.exe`).
- **Build + Install + Relaunch via `HOME` button:**
  ```powershell
  Set-Location "c:\Users\Paulo\Documents\Project_HomeOSTV"
  .\build-apk.ps1
  $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
  & $adb connect 192.168.100.4:5555
  & $adb -s 192.168.100.4:5555 install -r "dist\HomeOS-TV-1.0.0.apk"
  & $adb -s 192.168.100.4:5555 shell am force-stop com.homeos.tv
  & $adb -s 192.168.100.4:5555 shell input keyevent 3
  ```
- **ADB Quirks to Remember:**
  - Always run `adb connect 192.168.100.4:5555` at the start of a new PowerShell session.
  - `adb install -r` prints a harmless `Incremental installation not allowed` Java stack trace on Android TV 11 before automatically falling back to `Performing Streamed Install -> Success`.
  - PowerShell 5.1 is used (no `&&` or `||`; use `;` and `$LASTEXITCODE`).

### Home Launcher & Permissions State on TV
- **Overlay Permission Granted:** `adb shell appops set com.homeos.tv SYSTEM_ALERT_WINDOW allow` (enables TV-wide Family Alert banners on top of Netflix/YouTube/Brave).
- **Physical `HOME` Button Active:** Google TV's built-in launchers were paused (NOT deleted) for user 0 so `com.homeos.tv/.MainActivity` owns `KEYCODE_HOME`:
  - `pm disable-user --user 0 com.google.android.apps.tv.launcherx`
  - `pm disable-user --user 0 com.google.android.tungsten.setupwraith`
  - `cmd package set-home-activity com.homeos.tv/.MainActivity`
- **How to Restore Stock Google TV Anytime (100% Reversible):**
  ```powershell
  adb shell pm enable com.google.android.apps.tv.launcherx
  adb shell pm enable com.google.android.tungsten.setupwraith
  ```

---

## 4. Complete Codebase File Map (`c:\Users\Paulo\Documents\Project_HomeOSTV`)

### Native Android Java (`src\com\homeos\tv\`)
- **`MainActivity.java`** — Fullscreen hardware-accelerated `WebView` UI shell (`home.html`), starts `HomeOSDaemonService`, implements `UiListener` for live board/alert/ambient/sleep updates, handles `BACK`, `INFO`, and **Long-Press `OK`** (`repeatCount == 3`) for the App Action Sheet, exposes `HomeOSBridge` JS interface.
- **`HomeOSDaemonService.java`** — **24/7 Foreground Service (`START_STICKY`)** holding all core managers, `:3850` `HomeServer`, and `:3851` `AlexaBridgeService`. Implements:
  - `handlePower("wake" | "sleep" | "home")` (WakeLock + brings `HomeOS` to front or activates Blackout Sleep)
  - `handleVolume("up" | "down" | "mute" | "set:<pct>")` via `AudioManager`
  - `dispatchMediaKey("playpause" | "next" | "prev")` globally across Netflix/Spotify/YouTube
  - `handleAlexaCommand(deviceId, on, pct)` routing Alexa voice commands
  - `runRoutine("movie" | "morning" | "bedtime")` & `setSleepTimer(minutes)`
  - `showSystemOverlayBanner()` (`SYSTEM_ALERT_WINDOW` top toast over any app)
  - `boostMemorySync()` (`ActivityManager.killBackgroundProcesses()`, skipping `HomeOS` and `aura kpd`)
  - `exportFullBackupJson()` / `importFullBackupJson()`
- **`BootReceiver.java`** — Auto-starts `HomeOSDaemonService` on `BOOT_COMPLETED` / `QUICKBOOT_POWERON`.
- **`AlexaBridgeService.java`** — Zero-cloud local Philips Hue / UPnP SSDP emulator (UDP `239.255.255.250:1900` + HTTP `:3851`). Exposes 8 discoverable Alexa devices: `1: TV Volume (0-100%)`, `2: Netflix`, `3: YouTube`, `4: Brave`, `5: Spotify`, `6: Ambient Wall`, `7: Movie Night`, `8: Bedtime`.
- **`HomeServer.java`** — Local Wi-Fi pooled HTTP server on port `:3850` serving `family_remote.html` and REST APIs (`/api/board`, `/api/apps`, `/api/lan`, `/api/files`, `/api/backup`, `/api/restore`, `/api/grocery/*`, `/api/note/*`, `/api/countdown/*`, `/api/photo/*`, `/api/file/upload` streaming binary up to 80 MB, `/api/file/delete`, `/api/device/name`, `/api/theme`, `/api/alert`, `/api/tv/launch`, `/api/tv/open-url`, `/api/tv/volume`, `/api/tv/media`, `/api/tv/power`, `/api/routine`, `/api/sleep-timer`).
- **`HomeStore.java`** — Thread-safe `SharedPreferences("homeos_board")` storage for groceries, sticky notes, countdowns, custom Wi-Fi device names, accent theme (`emerald` / `ocean` / `amber` / `mono`), and up to 8 Ambient Wall JPEG photos on disk (`filesDir/photos/`).
- **`AppManagerBridge.java`** — Discovers Leanback + standard apps via `PackageManager`, caches 72×72 base64 PNG icons in memory (`iconCache`), manages pinned favorites & hidden apps, launches apps, opens URLs directly in `Brave TV` (`com.bravetv.apple`), opens Android App Details & System Settings, checks `isDefaultHomeLauncher()`.
- **`NetworkScanner.java`** — Live `WifiManager` signal strength (`dBm`, band `2.4/5 GHz`, link speed `Mbps`), TCP ping to Google `8.8.8.8:53`, Cloudflare `1.1.1.1:53`, and local router, plus parallel 32-thread LAN subnet scanner (`x.x.x.1–254`) merged with `/proc/net/arp` and custom family device names (flags unrecognized devices as `Unnamed`).
- **`TelemetryBridge.java`** — Reads live RAM (`ActivityManager`), CPU clock (`scaling_cur_freq` / `scaling_max_freq`), real-time network Rx/Tx (`TrafficStats`), Android Private DNS status (`Settings.Global`), runs real Cloudflare 5 MB download speed test (Mbps), and manages streaming binary files in `ExternalFilesDir("Dropzone")`.

### Web UI & Assets (`assets\` & `res\`)
- **`assets\home.html`** — The 4-tab TV Dashboard (`Apps`, `Family Board`, `Radar`, `System`) + Glance Utility Strip (`Davao 6h Rain`, `USD/PHP`, `AdGuard DNS`, `Alexa: 8 devices`, `Dropzone`) + App Context Action Sheet + Ambient Living-Room Wall + Blackout Sleep Overlay + Live Family Alert Banner (with Web Audio chime).
- **`assets\family_remote.html`** — 4-tab mobile-first Phone/Laptop Companion PWA on `:3850` (`Board`, `Remote`, `Media` [Dropzone + Ambient Photos], `Wi-Fi` [Device Naming + Theme + Alexa Guide + JSON Backup/Restore]).
- **`assets\qrcode.js`** — Offline SVG QR code generator (`qrcode-generator@1.4.4`, 56 KB).
- **`res\drawable\icon.png` & `banner.png`** — Matte obsidian + Emerald 2×2 grid app icon & Leanback banner (generated by `generate-assets.ps1`).
- **`AndroidManifest.xml`** — Declares `HOME` + `DEFAULT` + `LEANBACK_LAUNCHER`, `HomeOSDaemonService`, `BootReceiver`, and permissions (`INTERNET`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `QUERY_ALL_PACKAGES`, `KILL_BACKGROUND_PROCESSES`, `FOREGROUND_SERVICE`, `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`, `SYSTEM_ALERT_WINDOW`).

---

## 5. Design System & Hard-Won Technical Rules (Must Preserve)
1. **Anti-AI-Slop UI (`antislop-ui`):**
   - Matte obsidian base (`#111317`), surface (`#1A1D24`), border (`#2A2F3B`), single restrained dynamic accent (`emerald` `#10B981`, `ocean` `#38BDF8`, `amber` `#F59E0B`, or `mono` `#E2E8F0` — user currently likes `Mono` / `Emerald`).
   - **No** generic purple/blue gradients, **no** glassmorphism/glow spam, **no** decorative emojis, **no** nested boxes, **no** fake filler data.
2. **Official 5% Android TV Overscan Safe Zone:**
   - `.shell` MUST keep `padding: max(27px, 5vh) max(48px, 5vw)` (`48dp` H / `27dp` V at `960×540`) so outer tiles never get clipped by the TCL TV bezel.
3. **Zero Desktop Scrollbars & Clean Scroll-to-Top:**
   - `.content` is `overflow: hidden`; `Family Board`, `Radar`, and `System` are viewport-locked.
   - Only `#panel-apps` scrolls vertically, with scrollbars hidden (`scrollbar-width: none` / `::-webkit-scrollbar { display: none }`) and programmatic `scrollContainerToShow()` resetting to `top: 0` on Row 0 or `inTabBar = true`.
4. **Hardware Realities on Android TV 11:**
   - `/sys/class/thermal/thermal_zone0/temp` is SELinux-blocked (`Permission denied`); use `/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq` and `TrafficStats` instead.
   - Non-root Android apps cannot bind ports `< 1024`, so the Alexa Hue Bridge uses port `:3851` advertised via SSDP `LOCATION`.
   - File Dropzone uploads MUST stream directly from `InputStream` to `FileOutputStream` in 16 KB chunks (never base64 in RAM) to protect the TV's 2 GB RAM.

---

## 6. User Preferences & Suggested Next Steps
- **Communication Rules:** Always cite exact clickable file paths & line numbers when explaining changes; explain technical terms in plain, beginner-friendly language or analogies.
- **Great Next Steps for the New `HomeOS TV` Chat:**
  1. **Push `Project_HomeOSTV` to GitHub** (create a dedicated repo + clean `README.md`).
  2. **Test & tune Amazon Alexa Echo Dot discovery** (verify if the Echo Dot discovers `:3851` cleanly or needs any SSDP/port tweak).
  3. **Install Dropped `.apk`s directly from TV** (add a `Dropzone` viewer in `System` with `FileProvider` + `REQUEST_INSTALL_PACKAGES` to install sideloaded APKs sent from `:3850` in 1 click).
  4. **Background Mindanao M5.5+ Quake Watcher** (quiet 5-minute check in `HomeOSDaemonService` that pops a TV-wide overlay warning if a strong earthquake hits near Davao).
  5. **Wake-on-LAN (WoL) for PC** (fire UDP port 9 Magic Packet from TV or `:3850` to turn on Paulo's PC from the couch).
