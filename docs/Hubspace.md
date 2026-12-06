# 🏠 HubSpace Integration for Hubitat

### Native Direct-to-Cloud HubSpace Device Integration for Hubitat (No Bridge Required)

![Groovy](https://img.shields.io/badge/Groovy-4298B8?logo=apachegroovy&logoColor=white) ![Hubitat](https://img.shields.io/badge/Hubitat-Compatible-orange) ![License: AGPL-3.0](https://img.shields.io/badge/License-AGPL--3.0-blue)

🌟 **Connect your Hubitat hub directly to HubSpace cloud devices — no external bridge server required!**  
Control lights, ceiling fans, exhaust fans, switches, blinds, thermostats, portable ACs, dehumidifiers, humidifiers, locks, valves, and security systems natively from Hubitat using direct OAuth PKCE authentication, two-step OTP verification, automatic refresh-token rotation, and non-blocking async batch polling.

---

## 📋 Table of Contents

| Section | Description |
|---------|-------------|
| 🏗️ [System Architecture](#-system-architecture) | Direct Hubitat-to-HubSpace cloud architecture |
| ✨ [Features](#-features) | Key capabilities and supported device types |
| 🚀 [Installation & Deployment](#-installation--deployment) | HPM, manual Hubitat UI, and developer CLI deploy |
| ⚙️ [Configuration & Upgrading](#-configuration--upgrading) | App settings, OTP/token auth, and upgrading from v0.3.x |
| 🔧 [Troubleshooting](#-troubleshooting) | Common issues, debug logging, and hub load tips |
| 🛠️ [Development](#-development) | Repo structure, linting, and testing |

---

## 🏗️ System Architecture

```
┌───────────────────────────┐        ┌──────────────────────────────┐
│        Hubitat Hub        │◄──────►│        HubSpace Cloud        │
│                           │ HTTPS  │                              │
│  ┌─────────────────────┐  │        │  ┌────────────────────────┐  │
│  │  HubSpace Device    │  │        │  │ accounts.hubspace...   │  │
│  │  Manager (App)      │  │        │  │ (OAuth PKCE / OTP /    │  │
│  │  + 13 Child Drivers │  │        │  │  Refresh Tokens)       │  │
│  └─────────────────────┘  │        │  └────────────────────────┘  │
│                           │        │  ┌────────────────────────┐  │
│                           │        │  │ api2 / semantics2      │  │
│                           │        │  │ .afero.net             │  │
│                           │        │  │ (Devices, State, Cmds) │  │
│                           │        │  └────────────────────────┘  │
└───────────────────────────┘        └──────────────────────────────┘
```

**Data Flow:**
1. **HubSpace Device Manager** authenticates directly with `accounts.hubspaceconnect.com` via PKCE S256 (with two-step OTP support) and persists the `refreshToken` (clearing the account password immediately after login).
2. Hubitat proactively refreshes and rotates tokens automatically before expiry and retries on `401`.
3. Background polling uses a **single non-blocking `asynchttpGet`** request to `semantics2.afero.net` to refresh all devices at once, with RAM-backed event deduplication to keep hub load minimal.
4. Device commands send atomic `PUT` updates directly to `semantics2.afero.net` followed by a 2-second async state refresh.

---

## ✨ Features

| Feature | Description |
|---------|-------------|
| 🔐 **Native OAuth PKCE + OTP** | Direct Hubitat authentication with `accounts.hubspaceconnect.com` and two-step 2FA support |
| 🔄 **Automatic Token Refresh** | Persists & rotates `refreshToken`, clears stored password after login, optional manual token paste fallback |
| ⚡ **Low-Load Async Polling** | Single-request `asynchttpGet` batch polling + in-memory event/metadata deduplication |
| 🏠 **Zero External Dependencies** | Runs 100% on your Hubitat hub — no Raspberry Pi, Docker container, or Node server needed |
| 📱 **13 Device Drivers** | Lights, fans, exhaust fans, switches, blinds, thermostats, portable AC, dehumidifiers, humidifiers, locks, valves, security systems & sensors |
| 📊 **Dashboard & Rule Machine Ready** | Full compatibility with Hubitat dashboards, Room Lighting, and automations |

### Supported Device Types

| Device Type | Capabilities | Driver |
|-------------|--------------|--------|
| **Smart Lights** | On/Off, Dimming, Preset Brightness, Color, Color Temp, Night Light Mode, Effects (`-mcu`), Dual-Channel RGB+WW | `HubSpace Light` |
| **Ceiling Fans** | Speed Control, Direction, Auto-Off Timer | `HubSpace Fan` |
| **Exhaust Fans** | Auto-Off Timer, Motion Action, Humidity Sensitivity | `HubSpace Exhaust Fan` |
| **Smart Switches & Outlets** | On/Off Control (switches, outlets, landscape transformers) | `HubSpace Switch` |
| **Portable AC** | Power Switch, Cooling Setpoint, Modes, Fan Speed, Sleep, Continuous Fan, Timer, Error Alerts | `HubSpace Portable AC` |
| **Thermostats** | Heating/Cooling Setpoints, Modes, Fan Mode, Safety Temps | `HubSpace Thermostat` |
| **Dehumidifiers** | Power, Current/Target Humidity, Mode, Fan Speed, Pump, Timer, Error Alerts | `HubSpace Dehumidifier` |
| **Humidifiers** | Power, Current/Target Humidity, Mode, Mist Level, Wellness/Plant-Care Targets, Dark/Drying Mode, Timer, Error Alerts | `HubSpace Humidifier` |
| **Smart Blinds** | Open, Close, Set Position, Stop (`WindowShade`) | `HubSpace Blinds` |
| **Locks & Valves** | Lock/Unlock, Open/Close, Water Timer | `HubSpace Lock` / `HubSpace Valve` |
| **Security Systems & Sensors** | Arm/Disarm, Alarm Status, Motion/Contact | `HubSpace Security System` / `Sensor` |

---

## 🚀 Installation & Deployment

### Option 1: Hubitat Package Manager (Recommended)

1. Open **Hubitat Package Manager (HPM)** on your hub.
2. Select **Install** → **From a URL** and paste the package manifest URL:
   ```
   https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/packageManifest.json
   ```
3. Select **HubSpace Device Manager** (required) plus the drivers for the HubSpace device types you own.
4. Once installed, go to **Apps** → **Add User App** → **HubSpace Device Manager**.

### Option 2: Manual Import in Hubitat Admin UI

1. **Install the App**:
   - Go to **Apps Code** → **New App** → **Import**.
   - Paste: `https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/app/HubspaceDeviceManager.groovy`
   - Click **Import** → **Save**.
2. **Install Drivers**:
   - Go to **Drivers Code** → **New Driver** → **Import** for each driver you need from `Hubitat/Hubspace/drivers/`.
   - Click **Save** on each driver.
3. **Add the App Instance**:
   - Go to **Apps** → **Add User App** → **HubSpace Device Manager**.

### Option 3: Developer CLI Deployment (Direct to Hub)

If you are developing locally from this repository, you can lint, deploy, and tail logs directly against your hub over LAN:

```bash
# 1. Register your hub once in local hubs.json (git-ignored)
python3 .agents/skills/_scripts/hubs_config.py add --name main --ip 192.168.1.100 --port 8080

# 2. Run the Hubitat sandbox linter before deploying
python3 .agents/skills/_scripts/hub_lint.py Hubitat/Hubspace/app/HubspaceDeviceManager.groovy

# 3. Deploy the app update directly to the hub
python3 .agents/skills/_scripts/hub_deploy.py \
  --kind app \
  --source Hubitat/Hubspace/app/HubspaceDeviceManager.groovy \
  --name "HubSpace Device Manager" \
  --hub main

# 4. Tail live hub logs filtered to the app
python3 .agents/skills/_scripts/hub_logtail.py --ip 192.168.1.100 --name "HubSpace Device Manager" --seconds 60
```

---

## ⚙️ Configuration & Upgrading

### App Settings

| Setting | Description | Required |
|---------|-------------|----------|
| **HubSpace Username / Email** | Your HubSpace account email | Initial login |
| **HubSpace Password** | Your HubSpace password (automatically cleared once `refreshToken` is stored) | Initial login / re-auth |
| **Or Paste Refresh Token** | Optional fallback to connect directly with an existing HubSpace refresh token | Optional |
| **Verification Code (OTP)** | Appears automatically when HubSpace challenges login with 2FA | When prompted |
| **Poll interval (sec)** | Background state sync interval (default: `60`; commands also trigger a 2s refresh) | Yes |
| **Enable debug logging** | Verbose diagnostics including unhandled HubSpace state keys (default: `false`) | No |

### First-Time Login

1. Open **HubSpace Device Manager** in Hubitat **Apps**.
2. Enter your HubSpace email and password, then click **Connect to HubSpace**.
3. If HubSpace sends an email/SMS verification code (OTP), enter it in **Verification Code (OTP)** and click **Submit Verification Code**.
4. Once connected, click **Discover and Add Devices**, select the devices to install, and click **Done**.

### Upgrading from v0.3.x (Former `bridge-node` Users)

1. Update `HubspaceDeviceManager.groovy` via HPM, manual import, or `hub_deploy.py`.
2. Open **HubSpace Device Manager** and click **Done**.
   - Any existing `refreshToken` from v0.3.0 is migrated automatically and legacy bridge settings (`nodeBridgeUrl`, `healthSeconds`) are cleaned up.
3. You can safely stop and remove your old `bridge-node` server.

---

## 🔧 Troubleshooting

### Authentication Failures / OTP
- Verify your credentials work in the HubSpace mobile app.
- If HubSpace prompts for a verification code, enter it within 5 minutes and click **Submit Verification Code**.
- If your refresh token is ever revoked (HTTP `400`/`401`), re-enter your password and click **Connect to HubSpace** (or paste a fresh refresh token).

### Devices Not Updating or Unavailable
- Click **Refresh Token Now** and **Test Connection** in the app UI to verify cloud connectivity.
- Devices returning HTTP `403`/`404` are marked `not present` / `unavailable` until the next **Discover Devices Now** run.

### Debug Logging
- Enable **Enable debug logging** in **Polling & Logging** temporarily when troubleshooting, then turn it back off so HubSpace's verbose unhandled state keys (such as `color-sequence-v2` framebuffers) don't clutter hub logs.

---

## 🛠️ Development

### Repository Structure

```
Hubitat/
├── Hubitat/
│   ├── repository.json                       # HPM repository descriptor
│   └── Hubspace/
│       ├── packageManifest.json              # HPM package manifest
│       ├── release-notes.md                  # Hubitat integration release notes
│       ├── app/
│       │   └── HubspaceDeviceManager.groovy  # Direct-to-cloud app (OAuth, OTP, polling, routing)
│       └── drivers/                          # 13 HubSpace Groovy device drivers
├── docs/
│   └── Hubspace.md                           # This guide
└── .agents/skills/_scripts/                  # Hubitat lint, deploy, pull, and logtail CLI scripts
```

### Testing Checklist

Before submitting changes:
- [ ] `hub_lint.py` passes with `0` findings on modified Groovy files
- [ ] App/driver saves cleanly in Hubitat with zero sandbox compile errors
- [ ] OAuth login / OTP / `Refresh Token Now` succeed
- [ ] Device discovery, 60s async batch polling, and commands (`on`, `off`, `setLevel`, etc.) work with zero `LimitExceededException` warnings

---

## 📄 License & Credit

Licensed under **GNU Affero General Public License v3.0 (AGPL-3.0)** — see [LICENSE](../LICENSE).

- Inspired by [Hubspace-Homeassistant](https://github.com/jdeath/Hubspace-Homeassistant) and [aioafero](https://github.com/Expl0dingBanana/aioafero)
- App structure and device management patterns adapted from [HubitatActive](https://github.com/DaveGut/HubitatActive)
