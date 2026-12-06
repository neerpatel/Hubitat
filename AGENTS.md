# Repository Guidelines

## Project Structure & Architecture

This repo centers on the native HubSpace integration for Hubitat (no external bridge server). The Hubitat app lives in `Hubitat/Hubspace/app/HubspaceDeviceManager.groovy` and directly owns HubSpace OAuth (PKCE S256 + two-step OTP), automatic `refresh_token` rotation, device discovery, async batch polling, and command routing against `accounts.hubspaceconnect.com`, `api2.afero.net`, and `semantics2.afero.net`. Device drivers live in `Hubitat/Hubspace/drivers/` with one Groovy file per device type, for example `Light.groovy`, `Fan.groovy`, and `Thermostat.groovy`. Long-form setup, deployment, and troubleshooting notes belong in `docs/Hubspace.md`.

## Build, Lint, and Deployment Commands

- `python3 .agents/skills/_scripts/hub_lint.py <file.groovy>`: run the offline Hubitat sandbox linter before deploying.
- `python3 .agents/skills/_scripts/hubs_config.py list`: check configured local Hubitat hubs (`hubs.json` is git-ignored).
- `python3 .agents/skills/_scripts/hub_deploy.py --kind app --source Hubitat/Hubspace/app/HubspaceDeviceManager.groovy --name "HubSpace Device Manager" --hub main`: deploy app code directly to the hub.
- `python3 .agents/skills/_scripts/hub_logtail.py --ip <hub-ip> --name "HubSpace Device Manager" --seconds 60`: tail live hub logs.

Hubitat Groovy files can also be installed or updated via Hubitat Package Manager (`Hubitat/Hubspace/packageManifest.json`) or imported manually through **Apps Code** / **Drivers Code** in the Hubitat admin UI.

## Coding Style & Naming Conventions

Use 2–4 space consistent indentation matching the touched Groovy file. Keep Groovy script-style and Hubitat-native: `UpperCamelCase.groovy` filenames, Hubitat capability names, `menu:` and `singleThreaded: true` in app definitions, and helper methods before lifecycle handlers when practical. Use `camelCase` for methods and variables. Follow Hubitat sandbox constraints (no `getClass()`, `sleep()`, `println()`, or disallowed imports) and deduplicate `sendEvent`/`updateDataValue` writes to avoid `LimitExceededException`.

## Testing & Validation

Always run `hub_lint.py` (expect `0` findings) and verify changes on a live hub or offline Groovy harness. For Hubitat changes, include manual steps such as `on`, `setLevel`, `lock`, or `setThermostatMode`, plus observed log output confirming clean polling and token refresh.

## Commits, PRs, and Releases

Follow the repo's existing Conventional Commit pattern: `feat(scope): ...`, `fix(scope): ...`, or `chore: ...`. PRs should explain what changed, why, affected device types, and how you validated it. If behavior changes, bump versions in the touched Groovy files (`appVersion()` or `deviceVer()`), update `Hubitat/Hubspace/packageManifest.json` when needed, and add a new top entry to `Hubitat/Hubspace/release-notes.md`. Never commit credentials, `hubs.json`, `.env`, or log raw account secrets.
