/*
 * ====================================================================
 *  HubSpace Blinds (Driver)
 *
 *  Capabilities: Initialize, Refresh, WindowShade, Actuator, PresenceSensor
 *  Purpose:
 *  - Map Hubitat WindowShade controls to HubSpace Smart Blinds zones:
 *    blinds-open (instance blinds-open-N, 0=closed..100=open) and stop-moving.
 *  - Versioned logging via deviceVer() for diagnostics.
 *
 *  Notes:
 *  - Telemetry attributes (wifi, rssi, etc.) are populated by the parent app.
 * ====================================================================
 */

String deviceVer() { return "0.1.0" }

metadata {
    definition(
        name: "HubSpace Blinds",
        namespace: "neerpatel/hubspace",
        author: "Neer Patel",
        version: deviceVer(),
        importUrl: "https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/drivers/Blinds.groovy"
    ) {
        capability "Initialize"
        capability "Refresh"
        capability "WindowShade"
        capability "Actuator"
        capability "PresenceSensor"

        // Network/health telemetry surfaced by the app
        attribute "ssid", "string"
        attribute "rssi", "number"
        attribute "wifiState", "string"
        attribute "wifiSetupState", "string"
        attribute "wifiMac", "string"
        attribute "visible", "string"
        attribute "direct", "string"
        attribute "healthStatus", "string"
        attribute "latitude", "number"
        attribute "longitude", "number"
        attribute "location", "string"
        attribute "schedulerFlags", "string"
    }
    preferences {
        input name: "devicePollSeconds", type: "number", title: "Device refresh interval (sec)", description: "Override app polling for this device", required: false
    }
}

def initialize() { log.debug "Initializing HubSpace Blinds v${deviceVer()}" }

def updated() {
    try {
        if (settings?.devicePollSeconds) {
            device.updateDataValue("devicePollSeconds", String.valueOf((settings.devicePollSeconds as int)))
        } else {
            device.removeDataValue("devicePollSeconds")
        }
    } catch (ignored) {}
}

def refresh() { parent.pollChild(device) }

def open() {
    log.info "Opening ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "windowShade", value: "opening")
    setPosition(100)
}

def close() {
    log.info "Closing ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "windowShade", value: "closing")
    setPosition(0)
}

def setPosition(position) {
    int clamped = Math.max(0, Math.min(100, (position as int)))
    String inst = device.getDataValue("blindsOpenInstance") ?: "blinds-open-1"
    log.info "Setting position=${clamped}% (instance=${inst}) for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "position", value: clamped, unit: "%")
    String shade = (clamped == 0) ? "closed" : ((clamped == 100) ? "open" : "partially open")
    sendEvent(name: "windowShade", value: shade)
    parent.sendHsCommand(id(), "blinds-open", [instance: inst, value: clamped])
}

def startPositionChange(String direction) {
    String dir = direction?.toLowerCase()
    if (dir == "open") {
        open()
    } else if (dir == "close") {
        close()
    }
}

def stopPositionChange() {
    log.info "Stopping movement for ${device.displayName} (drv v${deviceVer()})"
    parent.sendHsCommand(id(), "stop-moving", [instance: null, value: "stop"])
}

private String id() { device.deviceNetworkId - "hubspace-" }
