# 🏠 Hubitat Development Hub 🔧

### Custom Drivers, Apps, and Cloud Integrations for Hubitat

![Groovy](https://img.shields.io/badge/Groovy-4298B8?style=for-the-badge&logo=apachegroovy&logoColor=white) ![Hubitat](https://img.shields.io/badge/Hubitat-00A1C9?style=for-the-badge&logo=smartthings&logoColor=white) ![License: AGPL-3.0](https://img.shields.io/badge/License-AGPL--3.0-blue?style=for-the-badge)

![GitHub Stars](https://img.shields.io/github/stars/neerpatel/Hubitat) ![GitHub Issues](https://img.shields.io/github/issues/neerpatel/Hubitat) ![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen)

🌟 **Native Hubitat apps and device drivers — no external bridge servers required!**

---

## 📋 Projects & Integrations

| Project | Description | Status | Documentation |
|---------|-------------|--------|---------------|
| 🏠 **HubSpace Integration** | Direct Hubitat-to-HubSpace cloud app + 13 device drivers (PKCE OAuth, OTP, auto token refresh, async batch polling) | ✅ Production | [docs/Hubspace.md](docs/Hubspace.md) |
| **House Sitter** | Simulate an evening with room-by-room lighting, optional music, and a weekly schedule | 0.1.0 | [House Sitter setup](docs/HouseSitter.md) |

---

## 🚀 Quick Start (HubSpace Integration)

### Install via Hubitat Package Manager (Recommended)

1. Open **Hubitat Package Manager (HPM)** → **Install** → **From a URL**.
2. Paste the manifest URL:
   ```
   https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/packageManifest.json
   ```
3. Select **HubSpace Device Manager** and the drivers for your HubSpace devices.
4. Go to **Apps** → **Add User App** → **HubSpace Device Manager**, sign in with your HubSpace account (with OTP support), and discover your devices.

**📖 Full Setup, CLI Deploy & Troubleshooting Guide**: [docs/Hubspace.md](docs/Hubspace.md)

---

## 🏗️ Repository Structure

```
Hubitat/
├── 📁 Hubitat/
│   ├── 📄 repository.json                   # HPM repository descriptor
│   └── 📁 Hubspace/
│       ├── 📄 packageManifest.json          # HPM package manifest
│       ├── 📄 release-notes.md              # Release notes
│       ├── 📁 app/
│       │   └── HubspaceDeviceManager.groovy # Direct cloud app (OAuth, OTP, polling, routing)
│       └── 📁 drivers/                      # 13 Groovy device drivers
├── 📁 docs/
│   └── 📄 Hubspace.md                       # Full setup & deployment guide
├── 📁 .agents/skills/_scripts/              # Hubitat lint, deploy, pull, and logtail CLI scripts
└── 📄 README.md                             # This file
```

---

## ✨ HubSpace Integration Highlights

- 🔐 **Direct Hubitat OAuth (PKCE S256 + OTP)**: Authenticates directly with HubSpace — no external bridge or Raspberry Pi needed
- 🔄 **Automatic Token Refresh**: Rotates refresh tokens automatically and clears your account password after login
- ⚡ **Low-Load Async Polling**: Single-request `asynchttpGet` batch polling with RAM-backed event deduplication
- 📱 **13 Device Drivers**: Lights (RGB/CT/Night Light/Effects/Dual-Channel), ceiling fans, exhaust fans, switches/outlets, blinds, thermostats, portable AC, dehumidifiers, humidifiers, locks, valves, security systems, and sensors

---

## 🛠️ Local Development & CLI Deploy

```bash
# Configure your hub in local hubs.json (git-ignored)
python3 .agents/skills/_scripts/hubs_config.py add --name main --ip 192.168.1.100 --port 8080

# Lint before deploying
python3 .agents/skills/_scripts/hub_lint.py Hubitat/Hubspace/app/HubspaceDeviceManager.groovy

# Deploy directly to your hub
python3 .agents/skills/_scripts/hub_deploy.py \
  --kind app \
  --source Hubitat/Hubspace/app/HubspaceDeviceManager.groovy \
  --name "HubSpace Device Manager" \
  --hub main

# Tail live hub logs
python3 .agents/skills/_scripts/hub_logtail.py --ip 192.168.1.100 --name "HubSpace Device Manager" --seconds 60
```

---

## 📬 Support & License

- 🐛 **Bug reports & feature requests**: [GitHub Issues](https://github.com/neerpatel/Hubitat/issues)
- 💬 **Community thread**: [Hubitat Community](https://community.hubitat.com/t/hubspace-integration/156320)
- 📄 **License**: [AGPL-3.0](LICENSE)
