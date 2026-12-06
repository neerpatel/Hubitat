# Release Notes

## Version 0.4.4 (2026-12-06)

### ⚡ State Size & Log-Spam Elimination

- **Strip Raw Payloads from `state.devices`**: Moved full HubSpace metadevice JSON (`raw` capabilities/semantics/framebuffers) out of persisted `state.devices` into an in-memory `RAW_DEVICE_CACHE`, shrinking `state` by ~99% on large accounts (29+ devices) and stopping Hubitat DB serialization overhead on every poll
- **Gate Unhandled-State Debug Logs**: Added an `Enable debug logging` preference (default `false`) so `Unhandled state:` framebuffer dumps no longer flood Hubitat's log DB on every poll
- **Skip Undeclared Attributes**: `emitEvent` checks `cd.hasAttribute(attr)` on cold cache so undeclared attributes never trigger unnecessary DB writes

---

## Version 0.4.3 (2026-12-06)

### ⚡ In-Memory Event & Metadata Cache

- **RAM-Backed Event Deduplication (`LAST_EMITTED`)**: Replaced per-poll `cd.currentValue()` DB lookups with a `@Field static final ConcurrentHashMap` cache, eliminating DB reads and repeated `sendEvent` writes for both declared and undeclared attributes on steady-state polls
- **Metadata Cache (`DEVICE_META_CACHE`)**: Cached `hsMetadeviceId` and device data lookups in memory to eliminate repeated `getDataValue()` calls during batch polling

---

## Version 0.4.2 (2026-12-06)

### ⚡ Hub Load & Event Deduplication Fix

- **Event Deduplication (`emitEvent`)**: Only calls `cd.sendEvent(...)` when the attribute's value actually changed (compared against `cd.currentValue(name)`), dropping steady-state batch polls from 100+ event writes to 0 and eliminating `LimitExceededException: generates excessive hub load`
- **Metadata Deduplication (`setDataValueIfChanged`)**: Only calls `cd.updateDataValue(...)` when the stored value changed, eliminating `applyDeviceMetadata` load bursts on discovery/init
- **Token Refresh Buffer**: Tuned `hubspaceRefreshBufferMs` from 60s to 10s to match HubSpace's ~120s access token TTL (cutting token refresh calls in half)

---

## Version 0.4.1 (2026-12-06)

### ⚡ Performance & Hub Load Fix

- **Single-Request Async Batch Polling**: Replaced per-device synchronous `httpGet` polling loops with a single non-blocking `asynchttpGet` call to `/metadevices?expansions=state` that updates all installed child devices in one shot, eliminating Hubitat's `generates excessive hub load` warnings
- **Async Single-Device Refresh**: Switched post-command `pollChild` refreshes to `asynchttpGet` with in-flight overlap protection and proper cron scheduling for poll intervals >= 60s

---

## Version 0.4.0 (2026-12-06)

### 🚀 Direct Hubitat Cloud Integration (No Bridge Required)

- **Native Hubitat OAuth & Token Refresh**: `HubspaceDeviceManager` now authenticates directly with `accounts.hubspaceconnect.com` using PKCE S256, supports two-step OTP verification (`kc-otp-login-form`), persists and rotates `refreshToken` automatically (with a 15-minute proactive refresh schedule + on-demand `401` retry), and clears the stored password after login
- **Optional Manual Refresh-Token Bootstrap**: Added an optional "Paste Refresh Token" input on the setup page as a fallback if Keycloak login HTML ever changes
- **Direct Afero Cloud API Calls**: Discovery, polling, and device commands now talk directly to `api2.afero.net` (`/v1/users/me`) and `semantics2.afero.net` (`/v1/accounts/{id}/metadevices...`) without needing `bridge-node`
- **Seamless Upgrade from v0.3.0**: Existing `state.refreshToken` values are migrated automatically and legacy bridge settings (`nodeBridgeUrl`, `healthSeconds`) are cleaned up
- **Hubitat Sandbox & 2.5.1.x Hardening**: Properly reads `StringReader` HTML responses (`textParser: true`), avoids manual `accept-encoding: gzip` overrides, sets `singleThreaded: true` and `menu: "Integrations"`, and guards `HttpResponseException.statusCode` against null-response NPEs

---

## Version 0.3.0 (2026-12-05)

### ✨ New Device Drivers

- **HubSpace Dehumidifier (`0.1.0`)**: Power, current/target humidity (35–85%, step 5), mode (`comfort`, `dryer`, `continuous`, `set`), fan speed, pump toggle, auto-off timer, and diagnostic error alerts
- **HubSpace Humidifier (`0.1.0`)**: Power, current/target humidity (30–80%, step 5), mode (`auto`, `manual`, `plant-care`, `sleep`, `wellness`), mist level, wellness/plant-care targets, dark mode, drying mode, auto-off timer, and diagnostic error alerts
- **HubSpace Blinds (`0.1.0`)**: `WindowShade` driver (`open`, `close`, `setPosition`, `stopPositionChange`) for `blinds-zone` devices with parent `blinds-gateway` offline propagation

### 🚀 Improvements & Upstream Parity (`Hubspace-Homeassistant` 6.0.2 → 8.5.0)

- **Auth Hardening & OTP Login**: Persists `refreshToken` for automatic session recovery after bridge restarts, clears the stored password after login, and adds a two-step OTP verification flow in the app UI
- **Unavailable Device Backoff**: Devices returning HTTP `403`/`404` are marked `not present` / `unavailable` and paused from polling until the next successful discovery
- **Light Driver (`0.2.0`)**:
  - Uses discovered `functionInstance` for `power` and `brightness` instead of hardcoded values
  - Adds `LightEffects` capability with **Night Light Mode** (`color-mode: night-light`) and `-mcu` suffix stripping for device-hosted sequence effects (accepting both pretty and raw `-mcu` names)
  - Adds preset brightness support (`brightness-presets`: `low`/`medium`/`high`) for fixtures like pre-lit trees
  - Adds dual-channel RGB+WW controls (`setColorChannel`, `setWhiteChannel`, `setColorBrightness`, `setWhiteBrightness`) and `color-mode: mixed` transitions
- **Portable AC Driver (`0.2.0`)**: Adds `Switch` capability (`on`/`off`) wired to `power`, synchronizes `setThermostatMode` with power state, and adds `continuousFan`, `autoOffTimer`, and diagnostic error attributes
- **Fan Driver (`0.2.2`)**: Adds `autoOffTimer` (`setAutoOffTimer`) and uses discovered `powerInstance`
- **Resilient State Parsing**: Safe numeric coercion for string-encoded numbers, atomic multi-value `sendHsCommands`, `hsMetadeviceId` routing for split/child devices, and `error` (`alerting`/`normal`) diagnostic event handling

---

## Version 0.2.6 (2026-07-06)

### 🐛 Bug Fixes

- **Updated HubSpace Discovery Inputs**: Device discovery now works with the newer upstream HubSpace payload
  - Accepts device class and friendly name data from `semantics` and `capabilities` fallback fields
  - Keeps filtering to real `metadevice.device` entries while ignoring home/room/group containers
  - Preserves richer raw payload data from the bridge for future device-type handling

### 🔧 Technical Improvements

- **Bridge Payload Compatibility**: Hubitat app discovery now matches the richer metadata returned by the updated Node bridge
- **Version Bump**: App/package manifest updated to `0.2.6`

## Version 0.2.5 (2025-08-24)

### 🐛 Bug Fixes

- **Fixed Uninstall Functionality**: Corrected the uninstall process for removing all child devices
  - Fixed incorrect method call from `getChildDevices()` to `getAllChildDevices()`
  - Uncommented device deletion logic to properly remove devices during uninstall
  - Added proper logging for device removal process
  - Improved error handling during bulk device removal

### 🔧 Technical Improvements

- **Enhanced Device Management**: Better handling of device lifecycle operations
- **Improved Logging**: More detailed logging during device installation and removal processes
- **Code Cleanup**: Fixed inconsistencies in device management code

## Version 0.2.4 (2025-08-24)

### 🎉 Initial Release Features

- **HubSpace Device Manager**: Complete device management app for Hubitat integration
  - Automatic device discovery from HubSpace cloud accounts
  - Secure authentication flow through bridge server
  - Device state polling and real-time updates
  - Support for adding/removing devices dynamically
  - Health monitoring and diagnostics

- **Device Driver Support**: Full driver collection for HubSpace devices
  - **Smart Lights**: On/off, dimming (0-100%), color temperature control, full RGB color support
  - **Ceiling Fans**: Variable speed control, direction control, integrated lighting
  - **Smart Switches**: Basic on/off control with state feedback
  - **Exhaust Fans**: Speed control and power management
  - **Locks**: Lock/unlock control with status reporting
  - **Portable AC Units**: Temperature control and mode settings
  - **Security Systems**: Arm/disarm with sensor monitoring
  - **Security Sensors**: Motion detection and contact sensor support
  - **Thermostats**: Temperature control with heating/cooling modes
  - **Valves**: Open/close control for water and gas applications

### 🔧 Core Capabilities

- **Bridge Integration**: Seamless communication with Node.js bridge server
- **OAuth Authentication**: Secure credential handling without local storage
- **State Synchronization**: Real-time device state updates from HubSpace cloud
- **Command Routing**: Hubitat device commands mapped to HubSpace function classes
- **Error Handling**: Comprehensive error logging and recovery mechanisms
- **Dashboard Compatibility**: Full integration with Hubitat dashboards and automations

### 📋 Technical Details

- **Device Manager Version**: 0.1.2
- **Driver Versions**: 0.1.2 across all device types
- **Function Class Support**: power, brightness, color-temperature, color-rgb, fan-speed, direction
- **Polling**: Configurable polling interval (default 30 seconds)
- **Session Management**: Automatic session handling and token refresh

### 🚀 Installation Requirements

- Running HubSpace bridge server (bridge-node component)
- Valid HubSpace account credentials
- Network connectivity between Hubitat hub and bridge server
- Hubitat hub with custom driver support

### 📝 Notes

- All device drivers include telemetry attributes (wifi, rssi, battery status)
- Comprehensive logging with version information for diagnostics
- No credentials stored locally - all authentication handled through bridge
- Compatible with Hubitat dashboard tiles and rule engine

---
