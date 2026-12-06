/*
 * ====================================================================
 *  HubSpace Dehumidifier (Driver)
 *
 *  Capabilities: Initialize, Refresh, Switch, RelativeHumidityMeasurement, Actuator, PresenceSensor
 *  Purpose:
 *  - Map Hubitat dehumidifier controls to HubSpace function classes:
 *    power, humidity (current, target), mode (dehumidifier-mode),
 *    fan-speed (dehumidifier-fan-speed), pump, timer, and diagnostic errors.
 *  - Versioned logging via deviceVer() for diagnostics.
 *
 *  Notes:
 *  - Telemetry attributes (wifi, rssi, etc.) are populated by the parent app.
 * ====================================================================
 */

String deviceVer() { return "0.1.0" }

metadata {
    definition(
        name: "HubSpace Dehumidifier",
        namespace: "neerpatel/hubspace",
        author: "Neer Patel",
        version: deviceVer(),
        importUrl: "https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/drivers/Dehumidifier.groovy"
    ) {
        capability "Initialize"
        capability "Refresh"
        capability "Switch"
        capability "RelativeHumidityMeasurement"
        capability "Actuator"
        capability "PresenceSensor"

        command "setTargetHumidity", [[name: "humidity", type: "NUMBER", description: "Target RH% (35-85, step 5)"]]
        command "setMode", [[name: "mode", type: "ENUM", constraints: ["comfort", "dryer", "continuous", "set"]]]
        command "setFanSpeed", [[name: "speed", type: "ENUM", constraints: ["low", "high"]]]
        command "setPump", [[name: "state", type: "ENUM", constraints: ["on", "off"]]]
        command "setAutoOffTimer", [[name: "minutes", type: "NUMBER", description: "0-1440 min (step 30)"]]

        attribute "targetHumidity", "number"
        attribute "dehumidifierMode", "string"
        attribute "fanSpeed", "string"
        attribute "pump", "string"
        attribute "autoOffTimer", "number"

        // Diagnostic error sensors (normal / alerting)
        attribute "checkFilter", "string"
        attribute "eepromError", "string"
        attribute "waterTrayFull", "string"
        attribute "evaporatorTempSensorFailed", "string"
        attribute "indoorTempSensorFailed", "string"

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

def initialize() { log.debug "Initializing HubSpace Dehumidifier v${deviceVer()}" }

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
    int raw = Math.max(35, Math.min(85, (humidity as int)))
    int snapped = 35 + ((Math.round((raw - 35) / 5.0) as int) * 5)
    snapped = Math.max(35, Math.min(85, snapped))
    log.info "Setting target humidity to ${snapped}% for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "targetHumidity", value: snapped, unit: "%")
    parent.sendHsCommand(id(), "humidity", [instance: "target", value: snapped])
}

def setMode(String mode) {
    String m = mode?.toLowerCase()
    log.info "Setting dehumidifier mode to ${m} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "dehumidifierMode", value: m)
    parent.sendHsCommand(id(), "mode", [instance: "dehumidifier-mode", value: m])
}

def setFanSpeed(String speed) {
    String s = speed?.toLowerCase()
    String apiVal = (s == "low" || s == "fan-speed-2-050") ? "fan-speed-2-050" : "fan-speed-2-100"
    String display = (apiVal == "fan-speed-2-050") ? "low" : "high"
    log.info "Setting dehumidifier fan speed to ${display} (${apiVal}) for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "fanSpeed", value: display)
    parent.sendHsCommand(id(), "fan-speed", [instance: "dehumidifier-fan-speed", value: apiVal])
}

def setPump(String stateVal) {
    String s = (stateVal?.toLowerCase() == "on") ? "on" : "off"
    log.info "Setting dehumidifier pump to ${s} for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "pump", value: s)
    parent.sendHsCommand(id(), "pump", [instance: null, value: s])
}

def setAutoOffTimer(minutes) {
    int raw = Math.max(0, Math.min(1440, (minutes as int)))
    int snapped = ((Math.round(raw / 30.0) as int) * 30)
    log.info "Setting dehumidifier timer to ${snapped} min for ${device.displayName} (drv v${deviceVer()})"
    sendEvent(name: "autoOffTimer", value: snapped)
    parent.sendHsCommand(id(), "timer", [instance: null, value: snapped])
}

private String id() { device.deviceNetworkId - "hubspace-" }
