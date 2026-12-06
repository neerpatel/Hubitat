/*
 * ====================================================================
 *  HubSpace Humidifier (Driver)
 *
 *  Capabilities: Initialize, Refresh, Switch, RelativeHumidityMeasurement, Actuator, PresenceSensor
 *  Purpose:
 *  - Map Hubitat humidifier controls to HubSpace function classes:
 *    power, humidity (current, auto-target, wellness-target, plant-care-target),
 *    mode (humidifier-mode), atomization-level (humidifier), dark-mode,
 *    drying-mode, power-off-timer, and diagnostic errors.
 *  - Versioned logging via deviceVer() for diagnostics.
 *
 *  Notes:
 *  - Telemetry attributes (wifi, rssi, etc.) are populated by the parent app.
 * ====================================================================
 */

String deviceVer() { return "0.1.0" }

metadata {
    definition(
        name: "HubSpace Humidifier",
        namespace: "neerpatel/hubspace",
        author: "Neer Patel",
        version: deviceVer(),
        importUrl: "https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/drivers/Humidifier.groovy"
    ) {
        capability "Initialize"
        capability "Refresh"
        capability "Switch"
        capability "RelativeHumidityMeasurement"
        capability "Actuator"
        capability "PresenceSensor"

        command "setTargetHumidity", [[name: "humidity", type: "NUMBER", description: "Target RH% (30-80, step 5)"]]
        command "setMode", [[name: "mode", type: "ENUM", constraints: ["auto", "manual", "plant-care", "sleep", "wellness"]]]
        command "setMistLevel", [[name: "level", type: "ENUM", constraints: ["level-1", "level-2", "level-3", "low", "medium", "high"]]]
        command "setWellnessTarget", [[name: "target", type: "ENUM", constraints: ["cold-flu", "congestion-cough", "skin-hydration", "wellness-sleep"]]]
        command "setPlantCareTarget", [[name: "target", type: "ENUM", constraints: ["adaptables", "cacti-succulents", "sub-tropical", "tropical"]]]
        command "setDarkMode", [[name: "state", type: "ENUM", constraints: ["on", "off"]]]
        command "setDryingMode", [[name: "state", type: "ENUM", constraints: ["on", "off"]]]
        command "setAutoOffTimer", [[name: "minutes", type: "NUMBER", description: "0-1440 min (step 60)"]]

        attribute "targetHumidity", "number"
        attribute "humidifierMode", "string"
        attribute "mistLevel", "string"
        attribute "wellnessTarget", "string"
        attribute "plantCareTarget", "string"
        attribute "darkMode", "string"
        attribute "dryingMode", "string"
        attribute "filterDryingMode", "string"
        attribute "autoOffTimer", "number"

        // Diagnostic error sensors (normal / alerting)
        attribute "lowWater", "string"
        attribute "waterTankLifted", "string"
        attribute "filterReplacementNeeded", "string"
        attribute "tankCleaningNeeded", "string"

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

def initialize() { log.debug "Initializing HubSpace Humidifier v${deviceVer()}" }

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

def on() {
    log.info "Turning on ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "switch", value: "on")
    parent.sendHsCommand(id(), "power", [instance: null, value: "on"])
}

def off() {
    log.info "Turning off ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "switch", value: "off")
    parent.sendHsCommand(id(), "power", [instance: null, value: "off"])
}

def setTargetHumidity(humidity) {
    int raw = Math.max(30, Math.min(80, (humidity as int)))
    int snapped = 30 + ((Math.round((raw - 30) / 5.0) as int) * 5)
    snapped = Math.max(30, Math.min(80, snapped))
    log.info "Setting target humidity to ${snapped}% for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "targetHumidity", value: snapped, unit: "%")
    parent.sendHsCommand(id(), "humidity", [instance: "auto-target", value: snapped])
}

def setMode(String mode) {
    String m = mode?.toLowerCase()
    log.info "Setting humidifier mode to ${m} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "humidifierMode", value: m)
    parent.sendHsCommand(id(), "mode", [instance: "humidifier-mode", value: m])
}

def setMistLevel(String level) {
    String l = level?.toLowerCase()
    Map<String, String> aliases = ["low": "level-1", "medium": "level-2", "high": "level-3"]
    String apiVal = aliases[l] ?: l
    log.info "Setting mist level to ${apiVal} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "mistLevel", value: apiVal)
    parent.sendHsCommand(id(), "atomization-level", [instance: "humidifier", value: apiVal])
}

def setWellnessTarget(String target) {
    String t = target?.toLowerCase()
    log.info "Setting wellness target to ${t} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "wellnessTarget", value: t)
    parent.sendHsCommand(id(), "humidity", [instance: "wellness-target", value: t])
}

def setPlantCareTarget(String target) {
    String t = target?.toLowerCase()
    log.info "Setting plant care target to ${t} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "plantCareTarget", value: t)
    parent.sendHsCommand(id(), "humidity", [instance: "plant-care-target", value: t])
}

def setDarkMode(String stateVal) {
    String s = (stateVal?.toLowerCase() == "on") ? "on" : "off"
    log.info "Setting dark mode to ${s} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "darkMode", value: s)
    parent.sendHsCommand(id(), "dark-mode", [instance: null, value: s])
}

def setDryingMode(String stateVal) {
    String s = (stateVal?.toLowerCase() == "on") ? "on" : "off"
    log.info "Setting drying mode to ${s} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "dryingMode", value: s)
    parent.sendHsCommand(id(), "drying-mode", [instance: null, value: s])
}

def setAutoOffTimer(minutes) {
    int raw = Math.max(0, Math.min(1440, (minutes as int)))
    int snapped = ((Math.round(raw / 60.0) as int) * 60)
    log.info "Setting humidifier auto-off timer to ${snapped} min for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "autoOffTimer", value: snapped)
    parent.sendHsCommand(id(), "power-off-timer", [instance: null, value: snapped])
}

private String id() { device.deviceNetworkId - "hubspace-" }
