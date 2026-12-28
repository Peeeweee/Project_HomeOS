# HomeOS TV — Amazon Alexa Voice Control Manual

A complete, beginner-friendly manual explaining **how your Amazon Echo Dot is connected to your TCL Smart TV (`HomeOS TV`)**, how to configure or reconnect it anytime, and **every voice command & custom Alexa Routine** you can use.

---

## 1. How Alexa Connects to Your TV (What We Built)

### Why Local Philips Hue Emulation Wasn't Enough
Initially, `HomeOS TV` tried pretending to be a local Philips Hue light hub on Wi-Fi port `:3851`. When we checked your live TV logs, we discovered:
- Your Echo Dot (`192.168.100.8`) **did** reach your TV (`192.168.100.4:3851`) and downloaded `/description.xml`.
- However, modern Echo Dot firmware **forces the next step onto Port `80`** (standard web port).
- On an unrooted Android TV 11, Android's OS security rule (`ip_unprivileged_port_start = 1024`) **blocks normal apps from opening ports below `1024`** — think of ports below `1024` as "staff-only doors" reserved for the TV's operating system.

### The Upgrade: Native 24/7 Smart TV via Sinric Pro
Instead of faking smart lights on Port 80 (or needing your Windows PC running as a relay), we built a **native Sinric Pro WebSocket client directly inside `HomeOS TV`**:
1. **Always-On Tunnel (`wss://ws.sinric.pro:443`):** Your TV's 24/7 background service (`HomeOSDaemonService`) opens a lightweight, encrypted **WebSocket** connection (like an always-open phone line) directly to Sinric Pro over standard secure port `443`.
2. **Instant Voice Routing:** When you speak to your Echo Dot, Amazon Alexa sends the command to the **Sinric Pro** skill → Sinric Pro pushes it down that open tunnel straight to your TV in milliseconds.
3. **Signed Receipts (`HMAC-SHA256` + `clientId`):** After your TV executes the command (like muting audio or opening Netflix), `HomeOS TV` echoes back the exact incoming `clientId` (`"alexa-skill"`) and `replyToken` signed with your **App Secret** so Alexa knows it succeeded and replies **"OK"** instead of *"not responding."*
4. **Works 24/7 Without Your PC:** Even if your Windows PC is turned off, your TV stays connected to Alexa on its own and automatically reconnects if your Wi-Fi restarts.

---

## 2. Where Everything Lives in the Code

| File | What It Does |
| :--- | :--- |
| `src/com/homeos/tv/SinricProClient.java` | Pure-Java TLS WebSocket client (`wss://ws.sinric.pro:443`), automatic reconnect + 30s keepalive pings, HMAC-SHA256 signing, and command/response parsing. |
| `src/com/homeos/tv/HomeOSDaemonService.java` | Runs 24/7 in the background; maps all incoming Alexa TV commands (`Power`, `Volume`, `Mute`, `Media`, `Inputs`, `Channels 1–23`, and optional `Movie Night` / `Ambient Wall` switches) to real Android TV actions. |
| `src/com/homeos/tv/HomeStore.java` | Saves your Sinric Pro credentials (`appKey`, `appSecret`, and Device IDs) privately on the TV using `SharedPreferences`. |
| `src/com/homeos/tv/HomeServer.java` | Exposes `GET/POST /api/alexa/config` on port `:3850` so your phone remote can configure and check live status. |
| `assets/family_remote.html` | Adds the **Alexa Smart TV (Sinric Pro 24/7)** setup card and quick command cheat sheet inside the **`Wi-Fi`** tab (`http://192.168.100.4:3850`). |
| `assets/home.html` | Shows **`Alexa: Sinric Live`** in the top glance strip of the `Apps` tab on your TV when connected. |

---

## 3. Setup / Reconnect Guide (If You Ever Reset or Add Switches)

### Step A — Sinric Pro Portal
1. Sign in at **[portal.sinric.pro](https://portal.sinric.pro)** (free tier gives **3 devices**).
2. Your primary device is **`Living Room TV`** (Device Type: **TV**).
   - *(Optional: you still have 2 free slots if you ever want standalone **Switch** devices like `Movie Night` and `Ambient Wall`.)*
3. Grab your **App Key** & **App Secret** from **Credentials**, and your **TV Device ID** from **Devices**.

### Step B — Save on Your TV via Phone Remote
1. Open **`http://192.168.100.4:3850`** on your phone or PC.
2. Tap the **`Wi-Fi`** tab.
3. Under **Alexa Smart TV (Sinric Pro 24/7)**, paste your **App Key**, **App Secret**, and **TV Device ID** (plus optional Movie Night / Ambient Wall IDs).
4. Tap **Save & Connect**.
   - Within ~2 seconds, the badge turns green: **`Connected (1 device)`**
   - On your TV's `Apps` screen top bar, it shows: **`Alexa: Sinric Live`**

### Step C — Link in the Amazon Alexa App
1. Open the **Amazon Alexa** app → **More** → **Skills & Games**.
2. Search **`Sinric Pro`** → tap **Enable to Use** → sign in with your Sinric Pro account.
3. Alexa automatically discovers **`Living Room TV`**.

---

## 4. Built-In Voice Commands (Work Out of the Box)

### Core TV Controls (Natural Speech)
| Say to Alexa | What Happens on Your TV |
| :--- | :--- |
| **"Alexa, set Living Room TV volume to 25"** | Sets TV speaker volume to 25% (0–100%) |
| **"Alexa, turn up / turn down Living Room TV volume"** | Raises or lowers TV volume |
| **"Alexa, mute Living Room TV"** | Mutes TV audio |
| **"Alexa, unmute Living Room TV"** | Unmutes TV audio |
| **"Alexa, pause Living Room TV"** | Pauses Netflix, YouTube, Spotify, etc. |
| **"Alexa, play Living Room TV"** | Resumes playback |
| **"Alexa, next on Living Room TV"** | Skips to next track / episode |
| **"Alexa, previous on Living Room TV"** | Goes to previous track |
| **"Alexa, turn off Living Room TV"** | Activates `HomeOS` Blackout Sleep mode |
| **"Alexa, turn on Living Room TV"** | Wakes the TV and brings `HomeOS` to the front |

---

### Complete 23-Command App & Smart Action Map
All 23 commands live inside your **single** `Living Room TV` device. You can say them directly using **Channel** or **Input** (e.g., *"Alexa, change channel to 5 on Living Room TV"* or *"Alexa, change input to TV on Living Room TV"*), **or** bind them to short custom phrases using **Alexa Routines** (see Section 5).

#### Installed TV Apps
| Channel # | Input Name | Launches on TV | Package Name |
| :---: | :--- | :--- | :--- |
| **1** | `HDMI 1` | **Netflix** | `com.netflix.ninja` |
| **2** | `HDMI 2` | **YouTube** | `com.google.android.youtube.tv` |
| **3** | `HDMI 3` | **Brave TV** | `com.bravetv.apple` |
| **4** | `HDMI 4` | **Spotify** | `com.spotify.tv.android` |
| **5** | `HDMI 5` | **Disney+** | `com.disneyplus.ph` |
| **6** | `HDMI 6` | **Max / HBO** | `com.wbd.stream` / `com.hbo.asia.androidtv` |
| **7** | `HDMI 7` | **Apple TV** | `com.apple.atve.androidtv.appletv` |
| **8** | `HDMI 8` | **Crunchyroll** | `com.crunchyroll.crunchyroid` |
| **9** | `HDMI 9` | **iQIYI** | `com.iqiyi.i18n.tv` |
| **10** | `HDMI 10` | **WeTV** | `com.tencent.qqlivei18n` |
| **11** | `AUX 1` | **YouTube Kids** | `com.google.android.youtube.tvkids` |
| **12** | `AUX 2` | **VLC Media Player** | `org.videolan.vlc` |
| **13** | *(Home)* | **HomeOS Home Screen** | `com.homeos.tv` |
| **23** | `TV` | **Live TV (TCL Tuner/Cable)** | `com.tcl.tv` |

#### Smart Routines, System Tools & Family Alerts
| Channel # | Input Name | What Happens on TV |
| :---: | :--- | :--- |
| **14** | `AUX 3` | **Ambient Wall** — opens your living-room photo frame |
| **15** | `AUX 4` | **Movie Night** — boosts RAM, sets volume to 40%, launches Netflix/Brave |
| **16** | `AUX 5` | **Bedtime Routine** — lowers volume to 15%, sets 15-min sleep timer, activates Blackout |
| **17** | `AUX 6` | **Boost TV RAM** — clears background apps and flashes freed MB banner |
| **18** | `AUX 7` | **30-Min Sleep Timer** — starts a 30-minute countdown to sleep |
| **19** | — | **60-Min Sleep Timer** — starts a 60-minute countdown to sleep |
| **20** | — | **Family Alert: `"Dinner is ready!"`** — flashes a TV-wide banner over any app |
| **21** | — | **Cancel Sleep Timer** — turns off any active sleep timer |
| **22** | — | **Morning Routine** — wakes TV and brings `HomeOS` to the front |

---

## 5. How to Teach Alexa Short Custom Phrases (Alexa Routines)

Instead of saying *"Alexa, change channel to 5 on Living Room TV"*, create quick **Alexa Routines** so you can say natural phrases like *"Alexa, open Disney Plus"* or *"Alexa, dinner is ready"*:

1. Open the **Amazon Alexa** app on your phone.
2. Tap **More** (bottom-right) → **Routines** → **`+`** (top-right).
3. Tap **When this happens** → **Voice** → type your custom phrase.
4. Tap **Add action** → **Smart Home** → **Living Room TV** → pick the **Input** or **Channel** from the table above.
5. Tap **Save**.

### Recommended Starter Routines
| Custom Phrase You Say | Alexa Routine Action on `Living Room TV` |
| :--- | :--- |
| **"Alexa, open Netflix"** | Change Input → `HDMI 1` *(or Channel `1`)* |
| **"Alexa, open YouTube"** | Change Input → `HDMI 2` *(or Channel `2`)* |
| **"Alexa, open Brave"** | Change Input → `HDMI 3` *(or Channel `3`)* |
| **"Alexa, open Spotify"** | Change Input → `HDMI 4` *(or Channel `4`)* |
| **"Alexa, open Disney Plus"** | Change Input → `HDMI 5` *(or Channel `5`)* |
| **"Alexa, open Live TV"** | Change Input → `TV` *(or Channel `23`)* |
| **"Alexa, go home"** | Change Channel → `13` |
| **"Alexa, movie night"** | Change Input → `AUX 4` *(or Channel `15`)* |
| **"Alexa, boost TV"** | Change Input → `AUX 6` *(or Channel `17`)* |
| **"Alexa, dinner is ready"** | Change Channel → `20` |
| **"Alexa, goodnight TV"** | Change Input → `AUX 5` *(or Power → `Off`)* |

---

## 6. Quick Troubleshooting

- **Check TV status bar:** Look at the top info strip on your TV's `Apps` tab — it should read **`Alexa: Sinric Live`**.
- **Check phone remote:** Open `http://192.168.100.4:3850` → **`Wi-Fi`** tab → confirm the status badge says **`Connected (1 device)`**.
- **Check live logs from Windows PC (PowerShell):**
  ```powershell
  $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
  & $adb connect 192.168.100.4:5555
  & $adb -s 192.168.100.4:5555 logcat -d -s HomeOS-Sinric
  ```
  You should see `Connected to wss://ws.sinric.pro with 1 device(s)` and a log line for every voice command + response sent.
