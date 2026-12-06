/*
 * ====================================================================
 *  HubSpace Light (Driver)
 *
 *  Capabilities: Switch, Switch Level, ColorTemperature, Color Control
 *  Purpose:
 *  - Map Hubitat lighting commands to HubSpace function classes via parent app.
 *  - Functions used: power, brightness, color-temperature, color-rgb.
 *  - Versioned logging via driverVer() for diagnostics.
 *
 *  Notes:
 *  - Color input is Hubitat HSV; converted to RGB for HubSpace.
 *  - Telemetry attributes (wifi, rssi, etc.) are populated by the parent app.
 * ====================================================================
 */

String deviceVer() { return "0.2.0" }

metadata {
  definition(name: "HubSpace Light", namespace: "neerpatel/hubspace", author: "Neer Patel", version: deviceVer(), importUrl: "https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/drivers/Light.groovy") {
    capability "Initialize"
    capability "Switch"
    capability "Switch Level"
    capability "ColorTemperature"
    capability "Color Control"
    capability "LightEffects"
    capability "Actuator"
    capability "Refresh"
    capability "PresenceSensor"

    command "nightLightMode"
    command "setColorChannel", [[name: "state", type: "ENUM", constraints: ["on", "off"]]]
    command "setWhiteChannel", [[name: "state", type: "ENUM", constraints: ["on", "off"]]]
    command "setColorBrightness", [[name: "level", type: "NUMBER"]]
    command "setWhiteBrightness", [[name: "level", type: "NUMBER"]]

    attribute "brightnessPreset", "string"
    attribute "hubspaceColorMode", "string"
    attribute "colorChannelSwitch", "string"
    attribute "whiteChannelSwitch", "string"
    attribute "colorBrightness", "number"
    attribute "whiteBrightness", "number"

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
    input name: "transitionMs", type: "number", title: "Fade (ms)", defaultValue: 300
    input name: "devicePollSeconds", type: "number", title: "Device refresh interval (sec)", description: "Override app polling for this device", required: false
  }
}

def initialize() { log.debug "Initializing HubSpace Light v${deviceVer()}" }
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

private String resolvedPowerInstance() {
  String stored = device.getDataValue("powerInstance")
  if (stored == null) return "light-power"
  return stored ? stored : null
}

private String resolvedBrightnessInstance() {
  String stored = device.getDataValue("brightnessInstance")
  return stored ? stored : null
}

def on() {
  log.info "Turning on ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "switch", value: "on")
  parent.sendHsCommand(id(), "power", [instance: resolvedPowerInstance(), value: "on"])
}

def off() {
  log.info "Turning off ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "switch", value: "off")
  parent.sendHsCommand(id(), "power", [instance: resolvedPowerInstance(), value: "off"])
}

def setLevel(v, dur=null) {
  log.info "Setting level to ${v} for ${device.displayName} (drv v${deviceVer()})"
  int lvl = Math.max(0, Math.min(100, (v as int)))
  if (lvl == 0) {
    off()
    return
  }
  sendEvent(name: "level", value: lvl)
  sendEvent(name: "switch", value: "on")
  if (device.getDataValue("brightnessMode") == "presets") {
    String preset = (lvl <= 33) ? "low" : ((lvl <= 66) ? "medium" : "high")
    sendEvent(name: "brightnessPreset", value: preset)
    parent.sendHsCommands(id(), [
      [functionClass: "power", functionInstance: resolvedPowerInstance(), value: "on"],
      [functionClass: "brightness-presets", functionInstance: null, value: preset]
    ])
  } else {
    parent.sendHsCommand(id(), "brightness", [instance: resolvedBrightnessInstance(), value: lvl])
  }
}

def setColorTemperature(kelvin) {
  log.info "Setting color temperature to ${kelvin}K for ${device.displayName} (drv v${deviceVer()})"
  int k = (kelvin as int)
  sendEvent(name: "colorTemperature", value: k)
  sendEvent(name: "colorMode", value: "CT")
  parent.sendHsCommands(id(), [
    [functionClass: "power", functionInstance: resolvedPowerInstance(), value: "on"],
    [functionClass: "color-mode", functionInstance: null, value: "white"],
    [functionClass: "color-temperature", functionInstance: null, value: k]
  ])
}

def setColor(value) {
  log.info "Setting color for ${device.displayName} (drv v${deviceVer()}): ${value}"
  // value is a map like [hue:0-99, saturation:0-99, level:0-100]
  def supports = device.getDataValue('supportsColor') == 'true'
  if (!supports) {
    log.warn "${device.displayName} does not report color support; skipping setColor"
    return
  }
  def rgb = hubitatColorToRgb(value)
  List<Map> cmds = [
    [functionClass: "power", functionInstance: resolvedPowerInstance(), value: "on"],
    [functionClass: "color-mode", functionInstance: null, value: "color"],
    [functionClass: "color-rgb", functionInstance: null, value: [r: rgb.r, g: rgb.g, b: rgb.b]]
  ]
  if (value.level != null) {
    int lvl = Math.max(1, Math.min(100, (value.level as int)))
    sendEvent(name: "level", value: lvl)
    if (device.getDataValue("brightnessMode") != "presets") {
      cmds << [functionClass: "brightness", functionInstance: resolvedBrightnessInstance(), value: lvl]
    }
  }
  parent.sendHsCommands(id(), cmds)
  sendEvent(name: "switch", value: "on")
  sendEvent(name: "colorMode", value: "RGB")
  if (value.hue != null) { sendEvent(name: "hue", value: (value.hue as int)) }
  if (value.saturation != null) { sendEvent(name: "saturation", value: (value.saturation as int)) }
}

def nightLightMode() {
  log.info "Enabling Night Light Mode for ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "switch", value: "on")
  sendEvent(name: "colorMode", value: "EFFECTS")
  sendEvent(name: "hubspaceColorMode", value: "night-light")
  sendEvent(name: "effectName", value: "Night Light Mode")
  parent.sendHsCommands(id(), [
    [functionClass: "power", functionInstance: resolvedPowerInstance(), value: "on"],
    [functionClass: "color-mode", functionInstance: null, value: "night-light"]
  ])
}

def setEffect(effect) {
  Map rawMap = loadRawEffectsMap()
  Map menuMap = loadEffectsMenuMap()
  String targetName = null
  String keyStr = effect?.toString()?.trim()
  if (!keyStr) return

  if (keyStr.isInteger() && menuMap.containsKey(keyStr)) {
    targetName = menuMap[keyStr] as String
  } else if (rawMap.containsKey(keyStr)) {
    targetName = keyStr
  } else {
    // Accept raw -mcu names or case-insensitive matches for backward compatibility
    String stripped = keyStr.endsWith("-mcu") ? keyStr.substring(0, keyStr.length() - 4) : keyStr
    targetName = rawMap.keySet().find { k ->
      k.equalsIgnoreCase(keyStr) || k.equalsIgnoreCase(stripped) || rawMap[k]?.value?.toString()?.equalsIgnoreCase(keyStr)
    }
  }

  if (!targetName) {
    if (keyStr.equalsIgnoreCase("Night Light Mode") || keyStr.equalsIgnoreCase("night-light")) {
      nightLightMode()
      return
    }
    log.warn "Unknown effect '${effect}' for ${device.displayName}"
    return
  }

  Map spec = rawMap[targetName]
  if (spec?.fc == "color-mode" && spec?.value == "night-light") {
    nightLightMode()
    return
  }

  log.info "Setting effect '${targetName}' (raw=${spec.value}) for ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "switch", value: "on")
  sendEvent(name: "colorMode", value: "EFFECTS")
  sendEvent(name: "effectName", value: targetName)
  parent.sendHsCommands(id(), [
    [functionClass: "power", functionInstance: resolvedPowerInstance(), value: "on"],
    [functionClass: "color-mode", functionInstance: null, value: "sequence"],
    [functionClass: spec.fc, functionInstance: spec.fi, value: spec.value]
  ])
}

def setNextEffect() {
  cycleEffect(1)
}

def setPreviousEffect() {
  cycleEffect(-1)
}

private void cycleEffect(int delta) {
  Map menuMap = loadEffectsMenuMap()
  if (!menuMap) return
  List<String> keys = menuMap.keySet().collect { it as int }.sort().collect { it.toString() }
  String current = device.currentValue("effectName") as String
  int idx = keys.findIndexOf { menuMap[it] == current }
  int nextIdx = (idx < 0) ? 0 : ((idx + delta + keys.size()) % keys.size())
  setEffect(keys[nextIdx])
}

private Map loadRawEffectsMap() {
  try {
    String json = device.getDataValue("lightEffectsRaw")
    if (json) { return (new groovy.json.JsonSlurper().parseText(json) as Map) ?: [:] }
  } catch (ignored) {}
  return [:]
}

private Map loadEffectsMenuMap() {
  try {
    String json = device.currentValue("lightEffects") as String
    if (json) { return (new groovy.json.JsonSlurper().parseText(json) as Map) ?: [:] }
  } catch (ignored) {}
  return [:]
}

def setColorChannel(String stateVal) {
  String s = (stateVal?.toLowerCase() == "on") ? "on" : "off"
  log.info "Setting color channel=${s} for ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "colorChannelSwitch", value: s)
  String whiteState = (device.currentValue("whiteChannelSwitch") ?: "off") as String
  List<Map> cmds = [[functionClass: "toggle", functionInstance: "color", value: s]]
  if (s == "on" && whiteState == "on") {
    cmds << [functionClass: "color-mode", functionInstance: null, value: "mixed"]
  } else if (s == "on") {
    cmds << [functionClass: "color-mode", functionInstance: null, value: "color"]
  } else if (whiteState == "on") {
    cmds << [functionClass: "color-mode", functionInstance: null, value: "white"]
  }
  parent.sendHsCommands(id(), cmds)
}

def setWhiteChannel(String stateVal) {
  String s = (stateVal?.toLowerCase() == "on") ? "on" : "off"
  log.info "Setting white channel=${s} for ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "whiteChannelSwitch", value: s)
  String colorState = (device.currentValue("colorChannelSwitch") ?: "off") as String
  List<Map> cmds = [[functionClass: "toggle", functionInstance: "white", value: s]]
  if (s == "on" && colorState == "on") {
    cmds << [functionClass: "color-mode", functionInstance: null, value: "mixed"]
  } else if (s == "on") {
    cmds << [functionClass: "color-mode", functionInstance: null, value: "white"]
  } else if (colorState == "on") {
    cmds << [functionClass: "color-mode", functionInstance: null, value: "color"]
  }
  parent.sendHsCommands(id(), cmds)
}

def setColorBrightness(level) {
  int lvl = Math.max(1, Math.min(100, (level as int)))
  log.info "Setting color channel brightness=${lvl} for ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "colorBrightness", value: lvl)
  parent.sendHsCommand(id(), "brightness", [instance: "color", value: lvl])
}

def setWhiteBrightness(level) {
  int lvl = Math.max(1, Math.min(100, (level as int)))
  log.info "Setting white channel brightness=${lvl} for ${device.displayName} (drv v${deviceVer()})"
  sendEvent(name: "whiteBrightness", value: lvl)
  parent.sendHsCommand(id(), "brightness", [instance: "white", value: lvl])
}

def setHue(hue) {
  def currentColor = [hue: hue, saturation: device.currentValue("saturation") ?: 100]
  setColor(currentColor)
}

def setSaturation(saturation) {
  def currentColor = [hue: device.currentValue("hue") ?: 0, saturation: saturation]
  setColor(currentColor)
}

private Map hubitatColorToRgb(Map color) {
  def hue = color.hue ?: 0
  def saturation = color.saturation ?: 100
  def level = color.level ?: device.currentValue("level") ?: 100

  def h = hue * 3.6 // Convert to 0-360
  def s = saturation / 100.0 // Convert to 0-1
  def v = level / 100.0 // Convert to 0-1

  def r, g, b

  def i = Math.floor(h / 60)
  def f = h / 60 - i
  def p = v * (1 - s)
  def q = v * (1 - f * s)
  def t = v * (1 - (1 - f) * s)

  switch (i) {
    case 0: r = v; g = t; b = p; break
    case 1: r = q; g = v; b = p; break
    case 2: r = p; g = v; b = t; break
    case 3: r = p; g = q; b = v; break
    case 4: r = t; g = p; b = v; break
    case 5: r = v; g = p; b = q; break
  }

  return [
    r: Math.round(r * 255),
    g: Math.round(g * 255),
    b: Math.round(b * 255)
  ]
}

private id() { 
  device.deviceNetworkId - "hubspace-" 
}
