/*
 * ====================================================================
 *  HubSpace Device Manager (App)
 *
 *  Purpose:
 *  - Connects Hubitat to HubSpace via the local Node bridge (bridge-node).
 *  - Manages login/session, discovery of devices, child creation, polling,
 *    and routing commands from children to HubSpace function classes.
 *
 *  Key Features:
 *  - Preferences for bridge URL and HubSpace credentials (username/password).
 *  - Connects to bridge: POST /login; stores session/accountId.
 *  - Discovery: GET /devices; normalizes list; add selected as child devices.
 *  - Polling: GET /state/{id}; translates function states to Hubitat events.
 *  - Commands: PUT /command/{id}; maps Hubitat actions to HubSpace functions via sendHsCommand.
 *  - Health: /health periodic checks with status in app page.
 *  - Versioned logging: appVersion() is included in key log points.
 *
 *  Notes:
 *  - No credentials are logged. Session ID is shown for diagnostics only.
 *  - Function class mapping/event translation lives in updateFromState/processStateValue.
 *  - Drivers call parent.sendHsCommand to hit the bridge.
 *
 *  Credit:
 *  - Inspired by: https://github.com/jdeath/Hubspace-Homeassistant and https://github.com/Expl0dingBanana/aioafero
 *  - App structure and device management patterns adapted from: https://github.com/DaveGut/HubitatActive
 *  ====================================================================
 */

// Version helper (Kasa-style): include in logs and diagnostics
String appVersion() { return "0.3.0" }


definition(
  name: "HubSpace Device Manager",
  namespace: "neerpatel/hubspace",
  author: "Neer Patel",
  version: appVersion(),
  importUrl: "https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/app/HubspaceDeviceManager.groovy", 
  description: "Discover and control HubSpace devices via cloud API",
  iconUrl: "",
  iconX2Url: "",
  installOnOpen: true,
  singleInstance: true
)


preferences {
  page(name: "mainPage")
  page(name: "addDevicesPage")
  page(name: "addDevStatus")
  page(name: "listDevices")
  page(name: "removeDevicesPage")
  page(name: "removeDevStatus")
  page(name: "uninstalled")
}

def mainPage() {
  dynamicPage(name: "mainPage", title: "HubSpace Device Manager", install: true, uninstall: true) {
    section("Bridge & Credentials") {
      input "nodeBridgeUrl", "text", title: "Bridge Server URL", description: "e.g., http://192.168.1.100:3000", required: true
      input "username", "text", title: "HubSpace Username/Email", required: true
      input "password", "password", title: "HubSpace Password", description: (state.refreshToken ? "Optional while refresh token is active; only needed for re-authentication" : "Required for initial login"), required: (!state.refreshToken)
      if (state.otpSessionId) {
        paragraph "🔐 HubSpace requested a verification code (OTP). Enter it below and click Submit Verification Code."
        input "otpCode", "text", title: "Verification Code (OTP)", required: false
        input name: "submitOtp", type: "button", title: "Submit Verification Code"
      }
      if (state.nodeSessionId) {
        paragraph "✅ Connected to bridge"
        paragraph "Session: ${state.nodeSessionId}"
        if (state.nodeBridgeAccountId) { paragraph "Account ID: ${state.nodeBridgeAccountId}" }
        if (state.refreshToken) { paragraph "Refresh token stored (password cleared after login)" }
        input name: "testBridge", type: "button", title: "Test Bridge Connection"
        input name: "disconnectBridge", type: "button", title: "Disconnect Bridge"
      } else {
        input name: "connectBridge", type: "button", title: "Connect to Bridge"
      }
    }
    section("Health Monitoring") {
      input "healthSeconds", "number", title: "Health check interval (sec)", defaultValue: 120, required: true
      def h = state.bridgeHealth ?: [:]
      def stamp = h.last ? new Date(h.last) : 'never'
      def status = h.status ?: 'unknown'
      def extra = (h.status == 'ok') ? "uptime=${h.uptime}s sessions=${h.sessions} version=${h.version}" : (h.error ?: '')
      paragraph "Bridge Health: ${status} (${extra})\nLast checked: ${stamp}"
      input name: "checkHealth", type: "button", title: "Check Health Now"
    }
    section("Polling") {
      input "pollSeconds", "number", title: "Poll interval (sec)", defaultValue: 30, required: true
    }
    section("Actions") {
      input name: "discoverNow", type: "button", title: "Discover Devices Now"
      if (getChildDevices()?.size() > 0) {
        paragraph "Discovered devices: ${getChildDevices().size()}"
      }
      href "removeDevicesPage", title: "Remove Installed Devices", description: "Select and remove HubSpace child devices"
    }
    section("Device Discovery & Add") {
      paragraph "Use the bridge to discover HubSpace devices, then select which to add."
      href "addDevicesPage", title: "Discover and Add Devices", description: "Scan via bridge and choose devices to install"
      href "listDevices", title: "List Discovered Devices", description: "Show discovered devices and install state"
    }
    section("Uninstall") {
      paragraph "Uninstall all the devices"  
      href "uninstalled", title: "Uninstall all Devices", description: "Select and remove HubSpace child devices"
    }
  }
}

def uninstalled() {
  List lines = []
  log.info "Uninstalling all HubSpace devices"
  def childDevice = getAllChildDevices()
  log.info "Found child device: ${childDevice.size()}"
   getAllChildDevices().each {
        log.info "Attempting to remove child device ${it.deviceNetworkId}"
        lines << "<p style='font-size:14px'>${it.deviceNetworkId}</p>"
        log.info "Removing child device ${it.deviceNetworkId}"
        deleteChildDevice(it.deviceNetworkId)
        lines << "<p style='font-size:14px'>${it.deviceNetworkId}</p>"
        log.info "Removed child device ${it.deviceNetworkId}"
      }
      lines << "<p style='font-size:14px'>All child devices removed.</p>"
  return dynamicPage(name: "uninstalled", title: "Uninstalling Devices", install: false) {
    section("Removing all child devices...") {
     
      paragraph "<p style='font-size:14px'>${lines.join('\n')}</p>"
    }
  }
}

// Handle app page buttons
void appButtonHandler(String btn) {
  if (btn == "discoverNow") {
    log.debug "HubSpace Bridge: manual discovery requested"
    refreshIndexAndDiscover()
  } else if (btn == "connectBridge") {
    log.debug "HubSpace Bridge: bridge connection requested"
    connectToNodeBridge()
  } else if (btn == "submitOtp") {
    log.debug "HubSpace Bridge: OTP verification submitted"
    submitOtpToNodeBridge()
  } else if (btn == "testBridge") {
    log.debug "HubSpace Bridge: bridge test requested"
    testNodeBridgeConnection()
  } else if (btn == "disconnectBridge") {
    log.debug "HubSpace Bridge: bridge disconnect requested"
    state.nodeSessionId = null
    state.refreshToken = null
    state.otpSessionId = null
    app?.removeSetting("otpCode")
    log.info "Disconnected from Node.js bridge"
  } else if (btn == "checkHealth") {
    log.debug "HubSpace Bridge: health check requested"
    healthCheck(true)
  }
}

def installed() { initialize() }
def updated()  { unschedule(); initialize() }

def initialize() {
  log.debug "Initializing HubspaceDeviceManager v${appVersion()}"
  if (!state.nodeSessionId || !settings.nodeBridgeUrl) {
    log.info "Bridge not connected (app v${appVersion()}). Configure URL and connect."
    return
  }
  
  // Seed discovery list on init so the Add Devices page has content
  discoverDevices()
  if (state.knownIds == null) state.knownIds = []
  if (state.lastPolled == null) state.lastPolled = [:]
  schedule("*/${Math.max(15, pollSeconds)} * * * * ?", pollAll)
  // Health monitor
  schedule("*/${Math.max(30, (settings.healthSeconds ?: 120) as int)} * * * * ?", healthCheck)
}


private extractFromHtml(String html, String pattern) {
  def matcher = html =~ pattern
  return matcher ? matcher[0][1] : null
}

private extractAuthCode(String url) {
  def matcher = url =~ /code=([^&]*)/
  return matcher ? java.net.URLDecoder.decode(matcher[0][1], "UTF-8") : null
}

private discoverDevices() { refreshIndexAndDiscover() }

private connectToNodeBridge() {
  if (!settings.nodeBridgeUrl) {
    log.warn "Bridge URL not configured"
    return
  }

  Map loginData = [:]
  if (settings.password && settings.username) {
    loginData = [username: settings.username, password: settings.password]
  } else if (state.refreshToken) {
    loginData = [refreshToken: state.refreshToken]
  } else {
    log.warn "HubSpace credentials or refresh token required for bridge authentication (app v${appVersion()})"
    return
  }

  try {
    log.info "[NodeBridge] POST /login ${settings.nodeBridgeUrl} (app v${appVersion()})"
    httpPost([
      uri: "${settings.nodeBridgeUrl}/login",
      headers: ["Content-Type": "application/json"],
      contentType: 'application/json',
      body: groovy.json.JsonOutput.toJson(loginData),
      timeout: 15
    ]) { resp ->
      if (resp.status == 200) {
        def responseData = resp.data
        if (responseData?.otpRequired) {
          state.otpSessionId = responseData.otpSessionId
          state.nodeSessionId = null
          log.info "[NodeBridge] OTP verification required (app v${appVersion()})"
          return
        }
        applyLoginSuccess(responseData)
      } else {
        throw new Exception("[NodeBridge] Login failed (app v${appVersion()}) with status: ${resp.status}")
      }
    }
  } catch (Exception e) {
    log.error "[NodeBridge] Failed to connect (app v${appVersion()}): ${e.message}"
    state.nodeSessionId = null
  }
}

private submitOtpToNodeBridge() {
  if (!settings.nodeBridgeUrl || !state.otpSessionId || !settings.otpCode) {
    log.warn "OTP session or verification code missing (app v${appVersion()})"
    return
  }

  try {
    def payload = [otpSessionId: state.otpSessionId, otpCode: settings.otpCode.toString().trim()]
    log.info "[NodeBridge] POST /login/otp ${settings.nodeBridgeUrl} (app v${appVersion()})"
    httpPost([
      uri: "${settings.nodeBridgeUrl}/login/otp",
      headers: ["Content-Type": "application/json"],
      contentType: 'application/json',
      body: groovy.json.JsonOutput.toJson(payload),
      timeout: 15
    ]) { resp ->
      if (resp.status == 200) {
        applyLoginSuccess(resp.data)
      } else {
        throw new Exception("[NodeBridge] OTP login failed (app v${appVersion()}) with status: ${resp.status}")
      }
    }
  } catch (Exception e) {
    log.error "[NodeBridge] OTP verification failed (app v${appVersion()}): ${e.message}"
  }
}

private void applyLoginSuccess(responseData) {
  state.nodeSessionId = responseData?.sessionId
  state.nodeBridgeAccountId = responseData?.accountId
  if (responseData?.refreshToken) {
    state.refreshToken = responseData.refreshToken
    // Clear stored account password once refresh token is persisted (matches upstream v8.0.0)
    app?.removeSetting("password")
  }
  state.otpSessionId = null
  app?.removeSetting("otpCode")
  log.info "[NodeBridge] Connected (app v${appVersion()}). session=${state.nodeSessionId} accountId=${state.nodeBridgeAccountId}"
}

private Boolean restoreBridgeSession() {
  if (!settings.nodeBridgeUrl || !state.refreshToken) {
    return false
  }
  try {
    log.info "[NodeBridge] Attempting session restore via refresh token (app v${appVersion()})"
    Boolean ok = false
    httpPost([
      uri: "${settings.nodeBridgeUrl}/login",
      headers: ["Content-Type": "application/json"],
      contentType: 'application/json',
      body: groovy.json.JsonOutput.toJson([refreshToken: state.refreshToken]),
      timeout: 15
    ]) { resp ->
      if (resp.status == 200 && resp.data?.sessionId) {
        applyLoginSuccess(resp.data)
        ok = true
      }
    }
    return ok
  } catch (Exception e) {
    log.warn "[NodeBridge] Session restore failed (app v${appVersion()}): ${e.message}"
    return false
  }
}

private testNodeBridgeConnection() {
  if (!state.nodeSessionId || !settings.nodeBridgeUrl) {
    log.warn "Bridge not connected or URL not configured"
    return
  }
  
  try {
    httpGet([
      uri: "${settings.nodeBridgeUrl}/devices",
      params: [session: state.nodeSessionId],
      timeout: 10
    ]) { resp ->
      if (resp.status == 200) {
        def deviceCount = resp.data?.size() ?: 0
        log.info "Bridge connection successful (app v${appVersion()})! Found ${deviceCount} devices."
      } else {
        throw new Exception("Bridge test failed (app v${appVersion()}) with status: ${resp.status}")
      }
    }
  } catch (Exception e) {
    log.error "Bridge connection test failed (app v${appVersion()}): ${e.message}"
    state.nodeSessionId = null
  }
}


def healthCheck(force=false) {
  if (!settings.nodeBridgeUrl) return
  try {
    httpGet([
      uri: "${settings.nodeBridgeUrl}/health",
      timeout: 10
    ]) { resp ->
      def ok = (resp.status == 200 && resp.data?.status == 'ok')
      state.bridgeHealth = [
        status: ok ? 'ok' : 'error',
        uptime: resp.data?.uptime,
        sessions: resp.data?.sessions,
        version: resp.data?.version,
        last: now(),
        error: ok ? null : "status=${resp.status}"
      ]
      if (ok) {
        log.debug "[NodeBridge] Health OK (app v${appVersion()}) uptime=${resp.data?.uptime}s sessions=${resp.data?.sessions}"
      } else {
        log.warn "[NodeBridge] Health check returned non-OK (app v${appVersion()}) status=${resp.status}"
      }
    }
  } catch (Exception e) {
    state.bridgeHealth = [status: 'error', last: now(), error: e.message]
    if (force) {
      log.error "[NodeBridge] Health check failed (app v${appVersion()}): ${e.message}"
    } else {
      log.warn "[NodeBridge] Health check failed (app v${appVersion()}): ${e.message}"
    }
  }
}

def pollAll() {
  if (!state.nodeSessionId && !restoreBridgeSession()) {
    log.warn "Cannot poll devices - no Node bridge session"
    return
  }
  if (state.lastPolled == null) state.lastPolled = [:]
  if (state.unavailableDevices == null) state.unavailableDevices = [:]
  Long nowMs = now()
  Integer defaultSec = ((settings.pollSeconds ?: 30) as int)
  getChildDevices()?.each { cd ->
    if (state.unavailableDevices?.containsKey(cd.deviceNetworkId)) {
      log.debug "Skipping unavailable device ${cd.displayName} until next discovery"
      return
    }
    Integer devSec = null
    try {
      def v = cd.getDataValue('devicePollSeconds')
      if (v && v.isInteger()) { devSec = (v as Integer) }
    } catch (ignored) {}
    int interval = (devSec ?: defaultSec)
    Long last = (state.lastPolled[cd.deviceNetworkId] ?: 0L) as Long
    if (last == 0L || (nowMs - last) >= (interval * 1000L)) {
      pollChild(cd)
      state.lastPolled[cd.deviceNetworkId] = nowMs
    }
  }
}

def pollChild(cd, Boolean isRetry=false) {
  if (!cd) return
  String devId = cd.getDataValue("hsMetadeviceId") ?: (cd.deviceNetworkId - "hubspace-")
  try {
    httpGet([
      uri: "${settings.nodeBridgeUrl}/state/${devId}",
      params: [session: state.nodeSessionId],
      timeout: 10
    ]) { resp ->
      if (state.unavailableDevices?.containsKey(cd.deviceNetworkId)) {
        state.unavailableDevices.remove(cd.deviceNetworkId)
      }
      updateFromState(cd, resp.data)
      try {
        if (state.lastPolled == null) state.lastPolled = [:]
        state.lastPolled[cd.deviceNetworkId] = now()
      } catch (ignored) {}
    }
  } catch (Exception e) {
    int status = extractHttpStatus(e)
    if (status == 401 && !isRetry && restoreBridgeSession()) {
      pollChild(cd, true)
      return
    }
    if (status == 403 || status == 404) {
      log.warn "Device ${cd.displayName} returned HTTP ${status}; marking unavailable until next discovery"
      if (state.unavailableDevices == null) state.unavailableDevices = [:]
      state.unavailableDevices[cd.deviceNetworkId] = now()
      cd.sendEvent(name: "presence", value: "not present")
      cd.sendEvent(name: "healthStatus", value: "unavailable")
      return
    }
    log.warn "Node bridge error polling device ${cd.displayName} (app v${appVersion()}): ${e.message}"
  }
}

private int extractHttpStatus(Throwable e) {
  try {
    if (e?.hasProperty("statusCode") && e.statusCode != null) { return (e.statusCode as int) }
    if (e?.hasProperty("response") && e.response?.status != null) { return (e.response.status as int) }
  } catch (ignored) {}
  return 0
}

String driverForType(String t) {
  switch(t) {
    case "light": return "HubSpace Light"
    case "switch": return "HubSpace Switch"
    case "power-outlet": return "HubSpace Switch"
    case "landscape-transformer": return "HubSpace Switch"
    case "fan": return "HubSpace Fan"
    case "ceiling-fan": return "HubSpace Fan"
    case "exhaust-fan": return "HubSpace Exhaust Fan"
    case "lock": return "HubSpace Lock"
    case "door-lock": return "HubSpace Lock"
    case "thermostat": return "HubSpace Thermostat"
    case "portable-air-conditioner": return "HubSpace Portable AC"
    case "valve": return "HubSpace Valve"
    case "water-timer": return "HubSpace Valve"
    case "security-system": return "HubSpace Security System"
    case "security-system-sensor": return "HubSpace Security System Sensor"
    case "dehumidifier": return "HubSpace Dehumidifier"
    case "humidifier": return "HubSpace Humidifier"
    case "blinds-zone": return "HubSpace Blinds"
    default: return "HubSpace Device"
  }
}

// Called by child driver commands (single value)
def sendHsCommand(String devId, String cmd, Map args=[:]) {
  def fi = args.containsKey("instance") ? args.instance : null
  sendHsCommands(devId, [[functionClass: cmd, functionInstance: fi, value: args.value]])
}

// Called by child driver commands (atomic multi-value batch)
def sendHsCommands(String devId, List<Map> values, Boolean isRetry=false) {
  if (!state.nodeSessionId && !restoreBridgeSession()) {
    log.warn "Cannot send command to ${devId} - no Node bridge session"
    return
  }
  def childDevice = getChildDevices()?.find {
    it.deviceNetworkId == "hubspace-${devId}" || it.getDataValue("hsMetadeviceId") == devId
  }
  String targetId = childDevice?.getDataValue("hsMetadeviceId") ?: devId
  try {
    httpPost([
      uri: "${settings.nodeBridgeUrl}/command/${targetId}",
      params: [session: state.nodeSessionId],
      headers: ["Content-Type": "application/json; charset=utf-8"],
      contentType: 'application/json',
      body: groovy.json.JsonOutput.toJson([values: values]),
      timeout: 10
    ]) { resp ->
      if (resp.status != 200) {
        log.warn "Node bridge command failed (app v${appVersion()}): ${values} -> ${resp.data}"
      } else {
        log.debug "Node bridge command successful (app v${appVersion()}): ${values}"
        if (childDevice) {
          runIn(2, "pollChildByDni", [data: [dni: childDevice.deviceNetworkId]])
        }
      }
    }
  } catch (Exception e) {
    int status = extractHttpStatus(e)
    if (status == 401 && !isRetry && restoreBridgeSession()) {
      sendHsCommands(devId, values, true)
      return
    }
    log.error "Node bridge error sending command to device ${targetId} (app v${appVersion()}): ${e.message}"
  }
}

def pollChildByDni(Map data) {
  if (!data?.dni) return
  def cd = getChildDevice(data.dni as String)
  if (cd) { pollChild(cd) }
}



void refreshIndexAndDiscover(Boolean isRetry=false) {
  if (!state.nodeSessionId && !restoreBridgeSession()) {
    log.warn "Cannot discover devices - no Node bridge session"
    return
  }
  // Maintain a discovery cache similar to Kasa app's state.devices
  Map<String, Map> disc = state.devices ?: [:]

  // Get all devices from Hubspace via Node bridge
  List allDevices = []
  try {
    log.info "[NodeBridge] GET /devices"
    httpGet([
      uri: "${settings.nodeBridgeUrl}/devices",
      params: [session: state.nodeSessionId],
      timeout: 15
    ]) { resp ->
      log.debug "[NodeBridge] devices status=${resp.status} count=${resp?.data?.size()}"
      allDevices = (resp?.data as List) ?: []
    }
  } catch (Throwable t) {
    int status = extractHttpStatus(t)
    if (status == 401 && !isRetry && restoreBridgeSession()) {
      refreshIndexAndDiscover(true)
      return
    }
    log.warn "Failed to retrieve devices from Hubspace API: ${t?.message}"
    return
  }

  // Successful discovery resets unavailable backoff list (matches upstream v8.0.0)
  state.unavailableDevices = [:]

  // Track gateway availability for blinds-zone children
  Map<String, Boolean> gatewayAvailable = [:]

  // Normalize and cache
  allDevices.each { Map d ->
    String typeId = (d.typeId ?: d.type)?.toString()
    if (typeId && typeId != 'metadevice.device') { return }

    String id = (d.id ?: d.deviceId ?: d.metadeviceId ?: d.device_id)?.toString()
    String type = resolveDeviceClass(d)
    String name = resolveDeviceName(d, id)?.trim()
    String deviceId = (d.deviceId ?: d.device_id)?.toString()
    List children = []
    try {
      if (d.children instanceof List) {
        children = d.children.collect { it?.toString() }.findAll { it }
      }
    } catch (ignored) {}
    if (!id || !type) { return }

    if (type == "blinds-gateway") {
      def stList = (d.states instanceof Map) ? d.states?.values : (d.states instanceof List ? d.states : [])
      def availEntry = (stList instanceof List) ? stList.find { it?.functionClass == "available" } : null
      if (availEntry != null) {
        gatewayAvailable[id] = (availEntry.value == true || availEntry.value?.toString() == "true")
      }
    }

    String dni = "hubspace-${id}"
    disc[dni] = [
      dni: dni,
      id: id,
      type: type,
      name: name ?: dni,
      deviceId: deviceId,
      children: children,
      raw: d
    ]

    // Sync discovered metadata onto already-installed child devices
    def existing = getChildDevice(dni)
    if (existing) {
      applyDeviceMetadata(existing, disc[dni])
    }
  }

  // Propagate blinds-gateway offline status to installed blinds-zone devices
  disc.each { String dni, Map rec ->
    if (rec.type == "blinds-gateway" && gatewayAvailable.containsKey(rec.id) && !gatewayAvailable[rec.id]) {
      (rec.children ?: []).each { String cid ->
        def zoneChild = getChildDevice("hubspace-${cid}")
        if (zoneChild) {
          zoneChild.sendEvent(name: "presence", value: "not present")
        }
      }
    }
  }

  state.devices = disc
}

private void applyDeviceMetadata(cd, Map rec) {
  if (!cd || !rec) return
  try {
    if (rec.id) { cd.updateDataValue("hsMetadeviceId", rec.id as String) }
    if (rec.type) { cd.updateDataValue("hsType", rec.type as String) }

    List funcs = []
    if (rec.raw?.description?.functions instanceof List) {
      funcs = rec.raw.description.functions
    } else if (rec.raw?.functions instanceof List) {
      funcs = rec.raw.functions
    }
    if (!funcs) return

    // Discover exact functionInstance for power, brightness, timer, blinds-open
    def powerFn = funcs.find { it?.functionClass == "power" }
    if (powerFn != null) {
      cd.updateDataValue("powerInstance", powerFn.functionInstance ? (powerFn.functionInstance as String) : "")
    }

    def primaryBrightFn = funcs.find { it?.functionClass == "brightness" && (!it?.functionInstance || it?.functionInstance == "primary") }
    def presetBrightFn = funcs.find { it?.functionClass == "brightness-presets" }
    if (primaryBrightFn != null) {
      cd.updateDataValue("brightnessInstance", primaryBrightFn.functionInstance ? (primaryBrightFn.functionInstance as String) : "")
      cd.updateDataValue("brightnessMode", "numeric")
    } else if (presetBrightFn != null) {
      cd.updateDataValue("brightnessMode", "presets")
    }

    // Dual-channel RGB+WW detection (toggle/brightness with color + white instances)
    boolean hasColorChan = funcs.any { (it?.functionClass == "toggle" || it?.functionClass == "brightness") && it?.functionInstance == "color" }
    boolean hasWhiteChan = funcs.any { (it?.functionClass == "toggle" || it?.functionClass == "brightness") && it?.functionInstance == "white" }
    if (hasColorChan && hasWhiteChan) {
      cd.updateDataValue("isDualChannel", "true")
    }

    // Color support
    if (funcs.any { it?.functionClass == "color-rgb" }) {
      cd.updateDataValue("supportsColor", "true")
    }

    // Night Light & Light Effects (strip -mcu suffix for display, keep raw mapping)
    def colorModeFn = funcs.find { it?.functionClass == "color-mode" }
    List<String> colorModes = (colorModeFn?.values ?: []).collect { it?.name?.toString() }.findAll { it }
    boolean supportsNightLight = colorModes.contains("night-light")
    if (supportsNightLight) {
      cd.updateDataValue("supportsNightLight", "true")
    }

    Map<String, Map> rawEffects = [:]
    Map<Integer, String> effectsMenu = [:]
    int idx = 1
    if (supportsNightLight) {
      effectsMenu[idx++] = "Night Light Mode"
      rawEffects["Night Light Mode"] = [fc: "color-mode", fi: null, value: "night-light"]
    }
    funcs.findAll { it?.functionClass == "color-sequence" }.each { seqFn ->
      String fi = seqFn.functionInstance ? (seqFn.functionInstance as String) : null
      (seqFn.values ?: []).each { v ->
        String rawName = v?.name?.toString()
        if (!rawName || rawName == "custom") return
        String pretty = prettyEffectName(rawName)
        if (!rawEffects.containsKey(pretty)) {
          effectsMenu[idx++] = pretty
          rawEffects[pretty] = [fc: "color-sequence", fi: fi, value: rawName]
        }
      }
    }
    if (effectsMenu) {
      cd.updateDataValue("lightEffectsRaw", groovy.json.JsonOutput.toJson(rawEffects))
      cd.sendEvent(name: "lightEffects", value: groovy.json.JsonOutput.toJson(effectsMenu))
    }

    // Blinds open instance (e.g. blinds-open-1)
    def blindsFn = funcs.find { it?.functionClass == "blinds-open" }
    if (blindsFn != null) {
      cd.updateDataValue("blindsOpenInstance", blindsFn.functionInstance ? (blindsFn.functionInstance as String) : "blinds-open-1")
    }

    // Timer functionClass/functionInstance (fan timer/fan-power vs auto-off-timer vs power-off-timer)
    def timerFn = funcs.find { it?.functionClass in ["timer", "auto-off-timer", "power-off-timer"] }
    if (timerFn != null) {
      cd.updateDataValue("timerFunctionClass", timerFn.functionClass as String)
      cd.updateDataValue("timerFunctionInstance", timerFn.functionInstance ? (timerFn.functionInstance as String) : "")
    }
  } catch (Throwable t) {
    log.debug "applyDeviceMetadata warning for ${cd?.displayName}: ${t?.message}"
  }
}

private String prettyEffectName(String rawName) {
  if (!rawName) return rawName
  return rawName.endsWith("-mcu") ? rawName.substring(0, rawName.length() - 4) : rawName
}

private String resolveDeviceClass(Map d) {
  return (
    d.device_class ?:
    d?.description?.device?.deviceClass ?:
    d?.description?.deviceClass ?:
    d?.semantics?.device?.deviceClass ?:
    d?.semantics?.deviceClass ?:
    d?.capabilities?.device?.deviceClass ?:
    d?.capabilities?.deviceClass
  )?.toString()?.toLowerCase()
}

private String resolveDeviceName(Map d, String id) {
  return (
    d.friendlyName ?:
    d.friendly_name ?:
    d?.description?.device?.friendlyName ?:
    d?.description?.deviceName ?:
    d?.semantics?.device?.friendlyName ?:
    d?.semantics?.deviceName ?:
    d.default_name ?:
    (id ? "HubSpace ${id}" : null)
  )?.toString()
}

// ===== Kasa-style Add Devices Flow (adapted for HubSpace bridge) =====
def addDevicesPage() {
  log.debug "addDevicesPage: begin"
  // Always refresh discovery cache on entry
  refreshIndexAndDiscover()

  Map devices = state.devices ?: [:]
  Map uninstalled = [:]
  // Group by physical deviceId when available to identify parent/child sets
  Map<String, List<Map>> byDevId = [:].withDefault { [] }
  devices.each { String k, Map v ->
    String devId = (v.deviceId ?: '') as String
    if (devId) {
      byDevId[devId] << v
    }
  }
  // Build list of parent/standalone DNIs to show
  Set<String> showDnis = [] as Set
  if (byDevId) {
    byDevId.each { String physId, List<Map> group ->
      if (group.size() > 1) {
        // Prefer explicit parent with children; fallback to class 'ceiling-fan'
        Map parent = group.find { (it.children instanceof List) && it.children.size() > 0 }
        if (!parent) { parent = group.find { (it.type as String) == 'ceiling-fan' } }
        if (!parent) { parent = group[0] }
        showDnis << (parent.dni as String)
      } else {
        showDnis << (group[0].dni as String)
      }
    }
  } else {
    // Fallback to children-based filtering if deviceId not provided
    Set childDnis = [] as Set
    devices.each { String k, Map v -> (v.children ?: []).each { String cid -> childDnis << "hubspace-${cid}" } }
    devices.each { String k, Map v -> if (!childDnis.contains(k)) { showDnis << k } }
  }
  showDnis.each { String k ->
    def v = devices[k]
    if (v && !getChildDevice(k)) {
      uninstalled[k] = "${v.name ?: v.id}, ${v.type}"
    }
  }

  return dynamicPage(name: "addDevicesPage",
                     title: "Add HubSpace Devices to Hubitat",
                     nextPage: "addDevStatus",
                     install: false) {
    section() {
      paragraph "Select devices to add. This page refreshes each time you open it."
      input(name: "selectedAddDevices", type: "enum", title: "Devices to add (${uninstalled.size() ?: 0} available)",
            multiple: true, required: false, options: uninstalled)
    }
  }
}

def addDevStatus() {
  addDevices()
  def addMsg = new StringBuilder()
  def failMsg = new StringBuilder()
  if (!state.addedDevices) {
    addMsg << "Added Devices: No devices added."
  } else {
    addMsg << "<b>The following devices were installed:</b>\n"
    state.addedDevices.each { addMsg << "\t${it}\n" }
  }
  if (state.failedAdds) {
    failMsg << "<b>The following devices were not installed:</b>\n"
    state.failedAdds.each { failMsg << "\t${it}\n" }
  }
  return dynamicPage(name: "addDevStatus",
                     title: "Installation Status",
                     nextPage: "listDevices",
                     install: false) {
    section() {
      paragraph addMsg.toString()
      paragraph failMsg.toString()
    }
  }
}

// ===== Remove Devices Flow =====
def removeDevicesPage() {
  log.debug "removeDevicesPage: begin"
  Map devices = state.devices ?: [:]
  def installedDevices = [:]
  devices.keySet().sort().each { String dni ->
    def rec = devices[dni]
    def installed = getChildDevice(dni) ? 'Yes' : 'No'
    installedDevices[dni] = "${rec.name} - ${rec.type} [id: ${rec.id}, installed: ${installed}]"
  }
	
  // getChildDevices()?.each { cd -> installed[cd.deviceNetworkId] = cd.displayName }
  return dynamicPage(name: "removeDevicesPage",
                     title: "Remove HubSpace Devices from Hubitat",
                     nextPage: "removeDevStatus",
                     install: false) {
    section("Select Devices to Remove from Hubitat") {
      if (!installedDevices) {
        paragraph "No installed HubSpace devices found."
      } else {
        paragraph "Select devices to remove. This will delete the child device(s) from Hubitat."
        input(
          name: "selectedRemoveDevices", 
          type: "enum", 
          title: "Devices to remove (${installedDevices.size()})",
          multiple: true, 
          required: false, 
          options: installedDevices)
      }
    }
  }
}

def removeDevStatus() {
  removeSelectedDevices()
  def ok = state.removedDevices ?: []
  def fail = state.failedRemoves ?: []
  def okMsg = new StringBuilder()
  def failMsg = new StringBuilder()
  if (ok) {
    okMsg << "<b>The following devices were removed:</b>\n"
    ok.each { okMsg << "\t${it}\n" }
  } else {
    okMsg << "No devices were removed."
  }
  if (fail) {
    failMsg << "<b>Failed to remove:</b>\n"
    fail.each { m -> failMsg << "\t${m}\n" }
  }
  return dynamicPage(name: "removeDevStatus",
                     title: "Removal Status",
                     nextPage: "mainPage",
                     install: false) {
    section() {
      paragraph okMsg.toString()
      if (fail) { paragraph failMsg.toString() }
    }
  }
}

private void removeSelectedDevices() {
  state.removedDevices = []
  state.failedRemoves = []
  def picks = settings.selectedRemoveDevices ?: []
  if (!picks) return
  picks.each { String dni ->
    try {
      log.info("Attempting to remove child device ${dni}")
      def cd = getChildDevice(dni)
      log.info("Attempting to remove child device ${cd}")
      if (cd) {
        def label = cd.displayName
        deleteChildDevice(dni)
        state.removedDevices << label
        log.info "Removed child device ${label} (${dni})"
      } else {
        state.failedRemoves << "${dni} (not found)"
      }
    } catch (Throwable t) {
      state.failedRemoves << "${dni}: ${t?.message}"
      log.warn "Failed to remove child device ${dni}: ${t?.message}"
    }
    pauseExecution(150)
  }
  app?.removeSetting("selectedRemoveDevices")
}

def addDevices() {
  log.info "addDevices: selected=${settings.selectedAddDevices}"
  state.addedDevices = []
  state.failedAdds = []
  def devices = state.devices ?: [:]
  (settings.selectedAddDevices ?: []).each { String dni ->
    def child = getChildDevice(dni)
    if (child) { return }
    def rec = devices[dni]
    if (!rec) { state.failedAdds << [dni: dni, reason: 'not in discovery']; return }
    try {
      List created = []
      List children = (rec.children instanceof List) ? rec.children : []
      // If children are not present, derive from other metadevices with the same physical deviceId
      if (!children || children.size() == 0) {
        String physId = rec.deviceId as String
        if (physId) {
          devices.each { String dk, Map dv ->
            if (dv.deviceId == physId && dv.id != rec.id) {
              children << (dv.id as String)
            }
          }
        }
      }
      if (children && children.size() > 0) {
        // Create a Hubitat device for each child metadevice under this parent
        children.each { String cid ->
          String cdni = "hubspace-${cid}"
          def crec = devices[cdni]
          if (!crec) { return }
          if (getChildDevice(cdni)) { return }
          String cdriver = driverForType(crec.type as String)
          def cadded = addChildDevice(
            "neerpatel/hubspace",
            cdriver,
            cdni,
            [label: crec.name ?: cdni, isComponent: false]
          )
          cadded?.updateDataValue("hsType", crec.type as String)
          if (rec.id) { cadded?.updateDataValue("hsParentId", rec.id as String) }
          applyDeviceMetadata(cadded, crec)
          created << (crec.name ?: cdni)
          log.info "Installed child ${crec.name} (${crec.type}) for parent ${rec.name}"
          pauseExecution(150)
        }
      } else {
        // Standalone device; create directly
        String driver = driverForType(rec.type as String)
        def added = addChildDevice(
          "neerpatel/hubspace",
          driver,
          dni,
          [label: rec.name ?: dni, isComponent: false]
        )
        added?.updateDataValue("hsType", rec.type as String)
        applyDeviceMetadata(added, rec)
        created << (rec.name ?: dni)
        log.info "Installed ${rec.name} (${rec.type})"
      }
      created.each { state.addedDevices << [label: it, id: rec.id] }
    } catch (Throwable t) {
      state.failedAdds << [label: rec?.name, driver: rec?.type, id: rec?.id, error: t?.message]
      log.warn "Failed to add ${rec?.name}: ${t?.message}"
    }
    pauseExecution(250)
  }
  app?.removeSetting("selectedAddDevices")
}

def listDevices() {
  log.debug "listDevices"
  Map devices = state.devices ?: [:]
  // Display only parent/standalone devices for clarity
  Set<String> childDnis = [] as Set
  devices.each { String k, Map v -> (v.children ?: []).each { String cid -> childDnis << "hubspace-${cid}" } }
  List lines = []
  devices.keySet().sort().each { String dni ->
    def rec = devices[dni]
    if (childDnis.contains(dni)) { return }
    def installed = getChildDevice(dni) ? 'Yes' : 'No'
    lines << "<b>${rec.name} - ${rec.type}</b>: [id: ${rec.id}, installed: ${installed}]"
  }
  return dynamicPage(name: "listDevices",
                     title: "Discovered HubSpace Devices",
                     nextPage: "mainPage",
                     install: false) {
    section() {
      paragraph "<b>Total HubSpace devices: ${devices.size() ?: 0}</b>\n<b>Alias: [id, Installed?]</b>"
      paragraph "<p style='font-size:14px'>${lines.join('\n')}</p>"
    }
  }
}

private updateFromState(cd, Map deviceData) {
  // Normalize various response shapes from the bridge
  if (!deviceData) return

  // Common shapes observed: { states: [...] }, { values: [...] }, or flat map of fc->value
  def listStates = null
  if (deviceData.states instanceof List) {
    listStates = deviceData.states
  } else if (deviceData.values instanceof List) {
    listStates = deviceData.values
  }

  if (listStates instanceof List) {
    listStates.each { st ->
      if (st instanceof Map) {
        processStateValue(cd, st.functionClass as String, st.functionInstance as String, st.value)
      }
    }
    return
  }

  // Fallback: treat entries as key/value pairs but ignore non-state metadata
  def ignoreKeys = [
    'id','metadeviceId','name','type','friendlyName','friendly_name','device_class','description',
    'lastUpdateTime','accountId','deviceId','device_id','typeId'
  ] as Set
  deviceData.each { k, v ->
    if (!ignoreKeys.contains(k as String)) {
      processStateValue(cd, k as String, null, v)
    }
  }
}

private Integer toIntSafe(value) {
  if (value == null) return null
  if (value instanceof Number) return (value as Number).intValue()
  String s = value.toString().trim()
  if (s.isBigDecimal()) return (s as BigDecimal).intValue()
  return null
}

private Float toFloatSafe(value) {
  if (value == null) return null
  if (value instanceof Number) return (value as Number).floatValue()
  String s = value.toString().trim()
  if (s.isBigDecimal()) return (s as BigDecimal).floatValue()
  return null
}

private processStateValue(cd, String functionClass, String functionInstance, value) {
  switch (functionClass) {
    case "values":
      // Already handled at caller; ignore to avoid log noise
      break
    case "power":
      def onoff = (value == "on") ? "on" : "off"
      cd.sendEvent(name: "switch", value: onoff)
      try {
        def hsType = (cd.getDataValue('hsType') ?: '').toLowerCase()
        if (hsType == 'valve' || hsType == 'water-timer') {
          cd.sendEvent(name: 'valve', value: (onoff == 'on') ? 'open' : 'closed')
        }
      } catch (ignored) {}
      break
    case "brightness":
      Integer bVal = toIntSafe(value)
      if (bVal != null) {
        if (functionInstance == "color") {
          cd.sendEvent(name: "colorBrightness", value: bVal)
        } else if (functionInstance == "white") {
          cd.sendEvent(name: "whiteBrightness", value: bVal)
        } else {
          cd.sendEvent(name: "level", value: bVal)
        }
      }
      break
    case "brightness-presets":
      String preset = value?.toString()?.toLowerCase()
      if (preset) {
        cd.sendEvent(name: "brightnessPreset", value: preset)
        Integer pct = (preset == "low") ? 33 : ((preset == "medium") ? 66 : ((preset == "high") ? 100 : null))
        if (pct != null) { cd.sendEvent(name: "level", value: pct) }
      }
      break
    case "color-temperature":
      try {
        Integer ct
        if (value instanceof Number) {
          ct = (value as int)
        } else {
          def s = (value?.toString() ?: "").trim()
          def m = (s =~ /(\d{3,5})/)
          ct = m ? (m[0][1] as int) : null
        }
        if (ct != null) { cd.sendEvent(name: "colorTemperature", value: ct) }
      } catch (ignored) { /* ignore malformed CT */ }
      break
    case "color-mode":
      // Map HubSpace color modes to Hubitat colorMode values
      String cm = value?.toString()
      if (cm) {
        cd.sendEvent(name: "hubspaceColorMode", value: cm)
        if (cm == "night-light") {
          cd.sendEvent(name: "colorMode", value: "EFFECTS")
          cd.sendEvent(name: "effectName", value: "Night Light Mode")
        } else if (cm == "color") {
          cd.sendEvent(name: "colorMode", value: "RGB")
        } else if (cm == "white") {
          cd.sendEvent(name: "colorMode", value: "CT")
        } else if (cm == "sequence") {
          cd.sendEvent(name: "colorMode", value: "EFFECTS")
        } else {
          cd.sendEvent(name: "colorMode", value: cm)
        }
      }
      break
    case "color-sequence":
      String rawSeq = value?.toString()
      if (rawSeq && rawSeq != "custom") {
        cd.sendEvent(name: "effectName", value: prettyEffectName(rawSeq))
      }
      break
    case "color-rgb":
      if (value instanceof Map) {
        def rgb = (value['color-rgb'] instanceof Map) ? value['color-rgb'] : value
        Integer r = toIntSafe(rgb?.r)
        Integer g = toIntSafe(rgb?.g)
        Integer b = toIntSafe(rgb?.b)
        if (r != null && g != null && b != null) {
          def hsv = rgbToHSV(r, g, b)
          cd.sendEvent(name: "hue", value: hsv.h)
          cd.sendEvent(name: "saturation", value: hsv.s)
        }
      }
      try { cd.updateDataValue('supportsColor', 'true') } catch (ignored) {}
      break
    case "toggle":
      String tVal = value?.toString()?.toLowerCase()
      if (functionInstance == "color") {
        cd.sendEvent(name: "colorChannelSwitch", value: (tVal == "on" || tVal == "enabled") ? "on" : "off")
      } else if (functionInstance == "white") {
        cd.sendEvent(name: "whiteChannelSwitch", value: (tVal == "on" || tVal == "enabled") ? "on" : "off")
      } else if (functionInstance == "comfort-breeze") {
        cd.sendEvent(name: "comfortBreeze", value: (tVal == "on" || tVal == "enabled") ? "on" : "off")
      }
      break
    case "fan-speed":
      if (functionInstance == "ac-fan-speed") {
        cd.sendEvent(name: "thermostatFanMode", value: value as String)
      } else if (functionInstance == "dehumidifier-fan-speed") {
        String dv = value?.toString()
        String mapped = (dv == "fan-speed-2-050") ? "low" : ((dv == "fan-speed-2-100") ? "high" : dv)
        cd.sendEvent(name: "fanSpeed", value: mapped)
      } else {
        // value pattern: fan-speed-<maxLevels>-<percent>
        String v = (value as String)
        Integer maxLevels = null
        Integer percent = null
        try {
          def m = (v =~ /fan-speed-(\d+)-(\d{1,3})/)
          if (m && m.size() > 0) {
            maxLevels = (m[0][1] as Integer)
            percent = (m[0][2] as Integer)
          }
        } catch (ignored) {}

        if (maxLevels != null) {
          try { cd.updateDataValue('fanMaxLevels', String.valueOf(maxLevels)) } catch (ignored) {}
        }

        // Map percent to Hubitat FanControl speed names
        String speedName = null
        if (maxLevels == null) {
          try { speedName = cd?.currentValue('speed') ?: 'off' } catch (ignored) { speedName = 'off' }
        } else if (maxLevels >= 6) {
          if      (percent <= 16) speedName = 'low'
          else if (percent <= 33) speedName = 'medium-low'
          else if (percent <= 50) speedName = 'medium'
          else if (percent <= 66) speedName = 'medium-high'
          else if (percent <= 83) speedName = 'high'
          else                    speedName = 'on' // treat max as 'on'
        } else { // assume 3 levels
          if      (percent <= 33) speedName = 'low'
          else if (percent <= 66) speedName = 'medium'
          else                    speedName = 'high'
        }
        if (speedName) { cd.sendEvent(name: "speed", value: speedName) }
      }
      break
    case "fan-direction":
      cd.sendEvent(name: "direction", value: value as String)
      break
    case "fan-reverse":
      // Some fans report/use 'fan-reverse' instead of 'fan-direction'
      cd.sendEvent(name: "direction", value: (value as String))
      break
    case "lock":
      cd.sendEvent(name: "lock", value: value == "locked" ? "locked" : "unlocked")
      break
    case "motion-detection":
      cd.sendEvent(name: "motion", value: value == "motion-detected" ? "active" : "inactive")
      break
    case "humidity-threshold-met":
      cd.sendEvent(name: "humidity", value: value == "above-threshold" ? "active" : "inactive")
      break
    case "auto-off-timer":
    case "timer":
    case "power-off-timer":
      Integer tMin = toIntSafe(value)
      if (tMin != null) { cd.sendEvent(name: "autoOffTimer", value: tMin) }
      break
    case "humidity":
      if (functionInstance == "current") {
        Integer hum = toIntSafe(value)
        if (hum != null) { cd.sendEvent(name: "humidity", value: hum, unit: "%") }
      } else if (functionInstance == "target" || functionInstance == "auto-target") {
        Integer th = toIntSafe(value)
        if (th != null) { cd.sendEvent(name: "targetHumidity", value: th, unit: "%") }
      } else if (functionInstance == "wellness-target") {
        cd.sendEvent(name: "wellnessTarget", value: value?.toString())
      } else if (functionInstance == "plant-care-target") {
        cd.sendEvent(name: "plantCareTarget", value: value?.toString())
      }
      break
    case "pump":
      cd.sendEvent(name: "pump", value: value?.toString())
      break
    case "atomization-level":
      cd.sendEvent(name: "mistLevel", value: value?.toString())
      break
    case "dark-mode":
      cd.sendEvent(name: "darkMode", value: value?.toString())
      break
    case "drying-mode":
      cd.sendEvent(name: "dryingMode", value: value?.toString())
      break
    case "continuous-fan":
      cd.sendEvent(name: "continuousFan", value: value?.toString())
      break
    case "indication":
      if (functionInstance == "filter-drying-mode") {
        cd.sendEvent(name: "filterDryingMode", value: value?.toString())
      }
      break
    case "blinds-open":
      Integer pos = toIntSafe(value)
      if (pos != null) {
        int clamped = Math.max(0, Math.min(100, pos))
        cd.sendEvent(name: "position", value: clamped, unit: "%")
        String shade = (clamped == 0) ? "closed" : ((clamped == 100) ? "open" : "partially open")
        cd.sendEvent(name: "windowShade", value: shade)
      }
      break
    case "timer-duration":
      // Water timer duration setting
      Integer dur = toIntSafe(value)
      if (dur != null) { cd.sendEvent(name: "duration", value: dur) }
      break
    case "motion-action":
      cd.sendEvent(name: "motionAction", value: value as String)
      break
    case "sensitivity":
      cd.sendEvent(name: "sensitivity", value: value as String)
      break
    case "alarm-status":
      // Raise both custom and standard Alarm capability events
      cd.sendEvent(name: "alarmStatus", value: value as String)
      cd.sendEvent(name: "alarm", value: value as String)
      break
    case "temperature":
      Float tempVal = toFloatSafe(value)
      if (tempVal != null) {
        if (functionInstance == "current-temp") {
          cd.sendEvent(name: "temperature", value: tempVal)
        } else if (functionInstance == "cooling-target") {
          cd.sendEvent(name: "coolingSetpoint", value: tempVal)
        } else if (functionInstance == "heating-target") {
          cd.sendEvent(name: "heatingSetpoint", value: tempVal)
        }
      }
      break
    case "mode":
      if (functionInstance == "dehumidifier-mode") {
        cd.sendEvent(name: "dehumidifierMode", value: value as String)
      } else if (functionInstance == "humidifier-mode") {
        cd.sendEvent(name: "humidifierMode", value: value as String)
      } else {
        cd.sendEvent(name: "thermostatMode", value: value as String)
      }
      break
    case "sleep":
      cd.sendEvent(name: "sleepMode", value: value as String)
      break
    case "available":
      cd.sendEvent(name: "presence", value: value ? "present" : "not present")
      break
    case "visible":
      cd.sendEvent(name: "visible", value: value as String)
      break
    case "direct":
      cd.sendEvent(name: "direct", value: value as String)
      break
    case "wifi-ssid":
      cd.sendEvent(name: "ssid", value: value as String)
      break
    case "wifi-rssi":
      try { cd.sendEvent(name: "rssi", value: (value as int)) } catch (ignored) { cd.sendEvent(name: "rssi", value: value as String) }
      break
    case "wifi-steady-state":
      cd.sendEvent(name: "wifiState", value: value as String)
      break
    case "wifi-setup-state":
      cd.sendEvent(name: "wifiSetupState", value: value as String)
      break
    case "wifi-mac-address":
      cd.sendEvent(name: "wifiMac", value: value as String)
      break
    case "geo-coordinates":
      def lat = null; def lon = null
      try {
        def gc = value?.get('geo-coordinates') ?: value
        lat = (gc?.latitude as BigDecimal)
        lon = (gc?.longitude as BigDecimal)
      } catch (ignored) {}
      if (lat != null && lon != null) {
        cd.sendEvent(name: "latitude", value: lat)
        cd.sendEvent(name: "longitude", value: lon)
        cd.sendEvent(name: "location", value: "${lat},${lon}")
      } else {
        cd.sendEvent(name: "location", value: value?.toString())
      }
      break
    case "scheduler-flags":
      cd.sendEvent(name: "schedulerFlags", value: value as String)
      break
    case "error":
      // Diagnostic error sensors used by Portable AC, Dehumidifier, Humidifier (alerting / normal)
      String errInst = (functionInstance ?: 'error')?.toString()
      String errVal = value?.toString()?.toLowerCase() ?: 'normal'
      Map<String, String> errAttrMap = [
        "water-tray-full": "waterTrayFull",
        "indoor-temperature-sensor-failed": "indoorTempSensorFailed",
        "indoor-coil-temperature-sensor-failed": "indoorCoilTempSensorFailed",
        "check-filter": "checkFilter",
        "eeprom": "eepromError",
        "evaporator-temperature-sensor-failed": "evaporatorTempSensorFailed",
        "low-water-alert": "lowWater",
        "water-tank-lifted": "waterTankLifted",
        "humidifier-filter-replacement-needed": "filterReplacementNeeded",
        "tank-cleaning-needed": "tankCleaningNeeded"
      ]
      String attrName = errAttrMap[errInst] ?: errInst.replace('-', '_')
      cd.sendEvent(name: attrName, value: errVal)
      if (errVal == 'alerting' || errVal == 'true') {
        cd.sendEvent(name: 'healthStatus', value: 'error')
      }
      break
    case "error-flag":
      // Emit a per-instance boolean flag and an aggregate status
      def inst = (functionInstance ?: 'error')?.toString().replace('-', '_')
      cd.sendEvent(name: inst, value: (value?.toString()))
      // Optional: if any error flag is true, set healthStatus = error
      if (value == true || value?.toString() == 'true') {
        cd.sendEvent(name: 'healthStatus', value: 'error')
      }
      break
    case "battery-level":
      Integer bat = toIntSafe(value)
      if (bat != null) { cd.sendEvent(name: "battery", value: bat, unit: "%") }
      break
    // Handle switches and power outlets
    case "switch":
      cd.sendEvent(name: "switch", value: value ? "on" : "off")
      break
    // Add more cases for other device types and attributes as needed
    default:
      log.debug "Unhandled state: ${functionClass}/${functionInstance} - ${value}"
      break
  }
}

// Helper function to convert RGB to HSV
private Map rgbToHSV(int r, int g, int b) {
  float rf = r / 255.0
  float gf = g / 255.0
  float bf = b / 255.0
  
  float max = Math.max(rf, Math.max(gf, bf))
  float min = Math.min(rf, Math.min(gf, bf))
  float delta = max - min
  
  float h = 0, s = 0, v = max
  
  if (delta != 0) {
    s = delta / max
    if (max == rf) {
      h = ((gf - bf) / delta) % 6
    } else if (max == gf) {
      h = (bf - rf) / delta + 2
    } else {
      h = (rf - gf) / delta + 4
    }
    h *= 60
    if (h < 0) h += 360
  }
  
  return [h: Math.round(h * 100 / 360), s: Math.round(s * 100), v: Math.round(v * 100)]
}
