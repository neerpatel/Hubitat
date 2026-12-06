/*
 * ====================================================================
 *  HubSpace Portable AC (Driver)
 *
 *  Capabilities: Thermostat, ThermostatMode, ThermostatFanMode, TemperatureMeasurement
 *  Purpose:
 *  - Map Hubitat AC controls to HubSpace: "temperature" (cooling-target), "mode",
 *    "fan-speed" (instance: ac-fan-speed), and "sleep".
 *  - Versioned logging via driverVer() for diagnostics.
 *
 *  Notes:
 *  - Telemetry attributes (wifi, rssi, etc.) are populated by the parent app.
 * ====================================================================
 */

String deviceVer() { return "0.2.0" }

metadata {
    definition(name: "HubSpace Portable AC", namespace: "neerpatel/hubspace", author: "Neer Patel", version: deviceVer(), importUrl: "https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/drivers/PortableAC.groovy") {
        capability "Initialize"
        capability "Refresh"
        capability "Switch"
        capability "Thermostat"
        capability "ThermostatMode"
        capability "ThermostatFanMode"
        capability "TemperatureMeasurement"
        capability "PresenceSensor"

        command "setSleepMode", [[name: "mode", type: "ENUM", constraints: ["on", "off"]]]
        command "setContinuousFan", [[name: "mode", type: "ENUM", constraints: ["on", "off"]]]
        command "setAutoOffTimer", [[name: "minutes", type: "NUMBER"]]

        // Custom attributes for selects & diagnostics
        attribute "sleepMode", "string"
        attribute "continuousFan", "string"
        attribute "autoOffTimer", "number"
        attribute "waterTrayFull", "string"
        attribute "indoorTempSensorFailed", "string"
        attribute "indoorCoilTempSensorFailed", "string"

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
def initialize() { log.debug "Initializing HubSpace Portable AC v${deviceVer()}" }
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
    sendEvent(name: "thermostatMode", value: "off")
    parent.sendHsCommand(id(), "power", [instance: null, value: "off"])
}

def setCoolingSetpoint(temperature) {
    log.info "Set cooling setpoint ${temperature} (drv v${deviceVer()}) for ${device.displayName}"
    sendEvent(name: "coolingSetpoint", value: (temperature as float))
    parent.sendHsCommand(id(), "temperature", [instance: "cooling-target", value: temperature as float])
}

def setThermostatMode(mode) {
    log.info "Set thermostat mode ${mode} (drv v${deviceVer()}) for ${device.displayName}"
    String m = mode?.toString()?.toLowerCase()
    if (m == "off") {
        off()
        return
    }
    sendEvent(name: "switch", value: "on")
    sendEvent(name: "thermostatMode", value: m)
    parent.sendHsCommands(id(), [
        [functionClass: "power", functionInstance: null, value: "on"],
        [functionClass: "mode", functionInstance: null, value: m]
    ])
}

def setFanMode(fanMode) {
    log.info "Set fan speed ${fanMode} (drv v${deviceVer()}) for ${device.displayName}"
    sendEvent(name: "thermostatFanMode", value: fanMode as String)
    parent.sendHsCommand(id(), "fan-speed", [instance: "ac-fan-speed", value: fanMode])
}

def setSleepMode(mode) {
    log.info "Set sleep mode ${mode} (drv v${deviceVer()}) for ${device.displayName}"
    sendEvent(name: "sleepMode", value: mode as String)
    parent.sendHsCommand(id(), "sleep", [instance: null, value: mode])
}

def setContinuousFan(mode) {
    log.info "Set continuous fan ${mode} (drv v${deviceVer()}) for ${device.displayName}"
    sendEvent(name: "continuousFan", value: mode as String)
    parent.sendHsCommand(id(), "continuous-fan", [instance: null, value: mode])
}

def setAutoOffTimer(minutes) {
    int mins = Math.max(0, Math.min(1440, (minutes as int)))
    int snapped = Math.round(mins / 30.0) * 30
    log.info "Set auto-off timer ${snapped} min (drv v${deviceVer()}) for ${device.displayName}"
    sendEvent(name: "autoOffTimer", value: snapped)
    parent.sendHsCommand(id(), "timer", [instance: null, value: snapped])
}

private id() { device.deviceNetworkId - "hubspace-" }
