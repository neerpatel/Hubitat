/*
 * ====================================================================
 *  HubSpace Device Manager (App)
 *
 *  Purpose:
 *  - Connects Hubitat directly to HubSpace cloud APIs (no bridge required).
 *  - Manages OAuth PKCE login, two-step OTP verification, automatic refresh-token
 *    rotation, device discovery, child creation, polling, and command routing.
 *
 *  Key Features:
 *  - Direct OAuth login (PKCE S256) + two-step OTP verification against
 *    accounts.hubspaceconnect.com, plus optional manual refresh-token bootstrap.
 *  - Automatic token refresh & rotation; account password is cleared after login.
 *  - Discovery: GET semantics2.afero.net/v1/accounts/{id}/metadevices.
 *  - Polling: GET semantics2.afero.net/v1/accounts/{id}/metadevices/{devId}/state.
 *  - Commands: PUT semantics2.afero.net/v1/accounts/{id}/metadevices/{devId}/state.
 *  - Versioned logging: appVersion() is included in key log points.
 *
 *  Notes:
 *  - No credentials or raw tokens are logged.
 *  - Function class mapping/event translation lives in updateFromState/processStateValue.
 *  - Drivers call parent.sendHsCommand / parent.sendHsCommands.
 *
 *  Credit:
 *  - Inspired by: https://github.com/jdeath/Hubspace-Homeassistant and https://github.com/Expl0dingBanana/aioafero
 *  - App structure and device management patterns adapted from: https://github.com/DaveGut/HubitatActive
 *  ====================================================================
 */

import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> LAST_EMITTED = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> DEVICE_META_CACHE = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, Map> RAW_DEVICE_CACHE = new ConcurrentHashMap<>()

// Version helper (Kasa-style): include in logs and diagnostics
String appVersion() { return "0.4.4" }


definition(
  name: "HubSpace Device Manager",
  namespace: "neerpatel/hubspace",
  author: "Neer Patel",
  version: appVersion(),
  menu: "Integrations",
  importUrl: "https://raw.githubusercontent.com/neerpatel/Hubitat/refs/heads/main/Hubitat/Hubspace/app/HubspaceDeviceManager.groovy",
  description: "Discover and control HubSpace devices directly via HubSpace cloud API",
  iconUrl: "",
  iconX2Url: "",
  installOnOpen: true,
  singleInstance: true,
  singleThreaded: true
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

// ===== HubSpace Cloud Constants & Low-Level Helpers =====

private String hubspaceAuthBase()      { return "https://accounts.hubspaceconnect.com/auth/realms/thd" }
private String hubspaceAuthOrigin()    { return "https://accounts.hubspaceconnect.com" }
private String hubspaceApiBase()       { return "https://api2.afero.net" }
private String hubspaceDataBase()      { return "https://semantics2.afero.net" }
private String hubspaceClientId()      { return "hubspace_android" }
private String hubspaceRedirectUri()   { return "hubspace-app://loginredirect" }
private String hubspaceRequestedWith() { return "io.afero.partner.hubspace" }
private String hubspaceUserAgent()     { return "Mozilla/5.0 (Linux; Android 15; Hubitat Groovy Build/test; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/138.0.7204.63 Mobile Safari/537.36" }
private Long hubspaceRefreshBufferMs() { return 10000L }
private Long hubspaceOtpTtlMs()        { return 5L * 60L * 1000L }

private Map hubspaceDefaultHeaders(Map extra = [:]) {
  // Do NOT set 'accept-encoding: gzip' manually; Hubitat's Apache HttpClient
  // disables automatic decompression when a caller supplies Accept-Encoding.
  Map headers = ["User-Agent": hubspaceUserAgent()]
  if (extra) { headers.putAll(extra) }
  return headers
}

private Map buildPkcePair() {
  String verifier = ""
  while (verifier.length() < 64) {
    verifier += java.util.UUID.randomUUID().toString().replace("-", "")
  }
  verifier = verifier.take(64)
  byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes("UTF-8"))
  String challenge = digest.encodeBase64().toString().replace("+", "-").replace("/", "_").replace("=", "")
  return [verifier: verifier, challenge: challenge]
}

private String urlEncode(value) {
  return java.net.URLEncoder.encode(value?.toString() ?: "", "UTF-8")
}

private String urlDecode(String value) {
  return java.net.URLDecoder.decode(value ?: "", "UTF-8")
}

private String toQueryString(Map params) {
  return (params ?: [:]).collect { k, v -> "${urlEncode(k)}=${urlEncode(v)}" }.join("&")
}

private String authUrl(String path, Map query = [:]) {
  String clean = path?.startsWith("/") ? path.substring(1) : (path ?: "")
  String qs = toQueryString(query)
  return qs ? "${hubspaceAuthBase()}/${clean}?${qs}" : "${hubspaceAuthBase()}/${clean}"
}

private String apiUrl(String path) {
  String clean = path?.startsWith("/") ? path.substring(1) : (path ?: "")
  return "${hubspaceApiBase()}/${clean}"
}

private String dataUrl(String path) {
  String clean = path?.startsWith("/") ? path.substring(1) : (path ?: "")
  return "${hubspaceDataBase()}/${clean}"
}

private String readResponseText(resp) {
  if (resp == null) return null
  def body = null
  try { body = resp.data } catch (ignored) {}
  if (body == null) {
    try { body = resp.getData() } catch (ignored) {}
  }
  if (body == null) return null
  if (body instanceof String) return body
  if (body instanceof java.io.StringReader) {
    try { return body.text } catch (ignored) {}
  }
  if (body instanceof java.io.ByteArrayInputStream) {
    try { return body.getText("UTF-8") } catch (ignored) {}
  }
  try {
    if (body.respondsTo("getText")) {
      return body.getText()?.toString()
    }
  } catch (ignored) {}
  try { return body.toString() } catch (ignored) {}
  return null
}

private Map collectHeaders(resp) {
  Map headers = [:].withDefault { [] }
  List rawSets = []
  try { if (resp?.headers != null) rawSets << resp.headers } catch (ignored) {}
  try { if (resp?.allHeaders != null) rawSets << resp.allHeaders } catch (ignored) {}
  try { if (resp?.getHeaders() != null) rawSets << resp.getHeaders() } catch (ignored) {}

  rawSets.each { raw ->
    if (raw instanceof Map) {
      raw.each { k, v -> addHeaderValues(headers, k?.toString(), v) }
    } else if (raw instanceof Collection) {
      raw.each { h -> addHeaderObject(headers, h) }
    } else if (raw instanceof Object[]) {
      raw.each { h -> addHeaderObject(headers, h) }
    } else {
      addHeaderObject(headers, raw)
    }
  }

  return headers.collectEntries { String k, List v ->
    [(k.toLowerCase()): v.findAll { it != null }.collect { it.toString() }.unique()]
  }
}

private void addHeaderObject(Map headers, header) {
  if (header == null) return
  String name = null
  def value = null
  try { name = header?.name?.toString() } catch (ignored) {}
  try { if (!name && header?.respondsTo("getName")) name = header.getName()?.toString() } catch (ignored) {}
  try { value = header?.value } catch (ignored) {}
  try { if (value == null && header?.respondsTo("getValue")) value = header.getValue() } catch (ignored) {}
  addHeaderValues(headers, name, value)
}

private void addHeaderValues(Map headers, String name, value) {
  if (!name || value == null) return
  if (value instanceof Collection) {
    value.each { headers[name] << it?.toString() }
  } else if (value instanceof Object[]) {
    value.each { headers[name] << it?.toString() }
  } else {
    headers[name] << value.toString()
  }
}

private String firstHeader(Map headers, String name) {
  List values = headers?."${name?.toLowerCase()}"
  return values ? values[0]?.toString() : null
}

private Map parseCookieMap(Map headers, Map existing = [:]) {
  Map<String, String> jar = [:]
  if (existing) { jar.putAll(existing) }
  List rawCookies = headers?."set-cookie" ?: []
  rawCookies.each { String cookie ->
    String pair = cookie?.split(";", 2)?.getAt(0)?.trim()
    if (pair && pair.contains("=")) {
      List parts = pair.split("=", 2) as List
      String k = parts[0]?.trim()
      String v = parts.size() > 1 ? parts[1]?.trim() : ""
      if (k) { jar[k] = v }
    }
  }
  String header = jar.collect { k, v -> "${k}=${v}" }.join("; ")
  return [jar: jar, cookieHeader: header]
}

private Map parseJsonMap(data, String text = null) {
  if (data instanceof Map) return data
  if (!text) return [:]
  try {
    def parsed = new groovy.json.JsonSlurper().parseText(text)
    return (parsed instanceof Map) ? parsed : [:]
  } catch (ignored) {
    return [:]
  }
}

private Map doHttp(String method, Map params) {
  Map result = [:]
  def handler = { resp ->
    result = [
      status : resp?.status,
      data   : (resp?.data instanceof Map || resp?.data instanceof List) ? resp.data : null,
      text   : readResponseText(resp),
      headers: collectHeaders(resp)
    ]
  }
  if (method == "GET") {
    httpGet(params, handler)
  } else if (method == "POST") {
    httpPost(params, handler)
  } else if (method == "PUT") {
    httpPut(params, handler)
  } else {
    throw new IllegalArgumentException("Unsupported HTTP method: ${method}")
  }
  return result
}

private String extractFromHtml(String html, String pattern) {
  def matcher = (html ?: "") =~ pattern
  return matcher ? matcher[0][1]?.toString() : null
}

private String extractAuthCode(String url) {
  def matcher = (url ?: "") =~ /[?&]code=([^&]+)/
  return matcher ? urlDecode(matcher[0][1].toString()) : null
}

private String extractFormAction(String html, String formId) {
  String qId = java.util.regex.Pattern.quote(formId)
  String action = extractFromHtml(html, "(?is)<form[^>]*id=[\"']${qId}[\"'][^>]*action=[\"']([^\"']+)[\"']")
  if (!action) {
    action = extractFromHtml(html, "(?is)<form[^>]*action=[\"']([^\"']+)[\"'][^>]*id=[\"']${qId}[\"']")
  }
  if (!action) return null
  action = action.replace("&amp;", "&")
  if (action.startsWith("/")) {
    action = "${hubspaceAuthOrigin()}${action}"
  }
  return action
}

private String queryParamValue(String url, String key) {
  String qKey = java.util.regex.Pattern.quote(key)
  return extractFromHtml(url ?: "", "(?i)[?&]${qKey}=([^&]+)")
}

private String hiddenField(String html, String fieldName) {
  String qName = java.util.regex.Pattern.quote(fieldName)
  String pA = "(?is)<input[^>]*name=[\"']${qName}[\"'][^>]*value=[\"']([^\"']*)[\"']"
  String pB = "(?is)<input[^>]*value=[\"']([^\"']*)[\"'][^>]*name=[\"']${qName}[\"']"
  return extractFromHtml(html, pA) ?: extractFromHtml(html, pB)
}

// ===== UI Pages =====

def mainPage() {
  migrateLegacyBridgeState()
  dynamicPage(name: "mainPage", title: "HubSpace Device Manager", install: true, uninstall: true) {
    section("HubSpace Cloud Account") {
      input "username", "text", title: "HubSpace Username / Email", required: (!state.hsRefreshToken)
      input "password", "password", title: "HubSpace Password",
        description: (state.hsRefreshToken ? "Optional while refresh token is active; only needed for re-authentication" : "Required for initial login (cleared once refresh token is stored)"),
        required: (!state.hsRefreshToken && !settings.manualRefreshToken)
      if (!hasHubspaceSession()) {
        input "manualRefreshToken", "password", title: "Or Paste Refresh Token (Optional Fallback)",
          description: "Bypass password login by pasting an existing HubSpace refresh token", required: false
      }
      if (state.pendingOtp) {
        paragraph "🔐 HubSpace requested a verification code (OTP). Enter it below and click Submit Verification Code."
        input "otpCode", "text", title: "Verification Code (OTP)", required: false
        input name: "submitOtp", type: "button", title: "Submit Verification Code"
      }
      if (hasHubspaceSession()) {
        String expiresStr = state.hsTokenExpiry ? new Date((state.hsTokenExpiry as Long)).toString() : "unknown"
        String lastRefStr = state.hsLastRefreshAt ? new Date((state.hsLastRefreshAt as Long)).toString() : "never"
        paragraph "✅ Connected directly to HubSpace Cloud\nAccount ID: ${state.hsAccountId}\nToken expires: ${expiresStr}\nLast refreshed: ${lastRefStr}\nRefresh token stored (password cleared after login)"
        input name: "refreshTokenNow", type: "button", title: "Refresh Token Now"
        input name: "testConnection", type: "button", title: "Test Connection"
        input name: "disconnectHubspace", type: "button", title: "Disconnect HubSpace"
      } else {
        if (state.hsLastAuthError) {
          paragraph "⚠️ Last auth error: ${state.hsLastAuthError}"
        }
        input name: "connectHubspace", type: "button", title: "Connect to HubSpace"
      }
    }
    section("Polling & Logging") {
      input "pollSeconds", "number", title: "Poll interval (sec)", defaultValue: 60, required: true
      input "debugLogging", "bool", title: "Enable debug logging", defaultValue: false, required: false
    }
    section("Actions") {
      input name: "discoverNow", type: "button", title: "Discover Devices Now"
      if (getChildDevices()?.size() > 0) {
        paragraph "Installed child devices: ${getChildDevices().size()}"
      }
      href "removeDevicesPage", title: "Remove Installed Devices", description: "Select and remove HubSpace child devices"
    }
    section("Device Discovery & Add") {
      paragraph "Scan your HubSpace cloud account, then select which devices to add."
      href "addDevicesPage", title: "Discover and Add Devices", description: "Scan HubSpace cloud and choose devices to install"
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
    deleteChildDevice(it.deviceNetworkId)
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
    log.debug "HubSpace: manual discovery requested"
    refreshIndexAndDiscover()
  } else if (btn == "connectHubspace") {
    log.debug "HubSpace: cloud connection requested"
    connectToHubspace()
  } else if (btn == "submitOtp") {
    log.debug "HubSpace: OTP verification submitted"
    submitOtpToHubspace()
  } else if (btn == "refreshTokenNow") {
    log.debug "HubSpace: manual token refresh requested"
    try {
      refreshHubspaceToken(true)
      log.info "HubSpace token refreshed successfully (app v${appVersion()})"
    } catch (Throwable t) {
      log.error "HubSpace manual token refresh failed (app v${appVersion()}): ${t?.message}"
    }
  } else if (btn == "testConnection") {
    log.debug "HubSpace: connection test requested"
    testHubspaceConnection()
  } else if (btn == "disconnectHubspace") {
    log.debug "HubSpace: disconnect requested"
    clearHubspaceAuthState(null, true)
    app?.removeSetting("otpCode")
    app?.removeSetting("manualRefreshToken")
    log.info "Disconnected from HubSpace cloud (app v${appVersion()})"
  }
}

def installed() { initialize() }
def updated()   { unschedule(); initialize() }

def initialize() {
  log.debug "Initializing HubspaceDeviceManager v${appVersion()}"
  migrateLegacyBridgeState()

  if (!hasHubspaceSession() && state.hsRefreshToken) {
    try {
      loginWithRefreshToken(state.hsRefreshToken as String)
    } catch (Throwable t) {
      log.warn "HubSpace: could not restore session from stored refresh token on init: ${t?.message}"
    }
  }

  if (!hasHubspaceSession()) {
    log.info "HubSpace not connected (app v${appVersion()}). Configure credentials and connect."
    return
  }

  // Seed discovery list on init so the Add Devices page has content
  discoverDevices()
  if (state.knownIds == null) state.knownIds = []
  if (state.lastPolled == null) state.lastPolled = [:]
  state.pollInFlightAt = null
  int pollSec = Math.max(15, ((settings.pollSeconds ?: 60) as int))
  if (pollSec < 60) {
    schedule("*/${pollSec} * * * * ?", "pollAll")
  } else {
    int mins = Math.max(1, (int) Math.round(pollSec / 60.0))
    schedule("0 */${mins} * * * ?", "pollAll")
  }
  // Proactive token refresh safety schedule (runs every 15 minutes)
  runEvery15Minutes("scheduledTokenRefresh")
}

private void migrateLegacyBridgeState() {
  // Strip bulky raw payloads from state.devices (moved to in-memory RAW_DEVICE_CACHE in v0.4.4)
  if (state.devices instanceof Map) {
    state.devices.each { k, v ->
      if (v instanceof Map && v.containsKey("raw")) {
        v.remove("raw")
      }
    }
  }
  // Carry forward any v0.3.0 refreshToken seamlessly on in-place upgrade
  if (!state.hsRefreshToken && state.refreshToken) {
    state.hsRefreshToken = state.refreshToken
    log.info "HubSpace: migrated existing refreshToken from v0.3.0 state"
  }
  if (state.nodeSessionId != null || state.nodeBridgeAccountId != null || state.bridgeHealth != null || state.refreshToken != null || state.otpSessionId != null) {
    state.remove("nodeSessionId")
    state.remove("nodeBridgeAccountId")
    state.remove("bridgeHealth")
    state.remove("refreshToken")
    state.remove("otpSessionId")
  }
  try {
    if (settings?.containsKey("nodeBridgeUrl")) { app?.removeSetting("nodeBridgeUrl") }
    if (settings?.containsKey("healthSeconds")) { app?.removeSetting("healthSeconds") }
  } catch (ignored) {}
}

// ===== Direct HubSpace OAuth, OTP & Token Refresh =====

private Boolean hasHubspaceSession() {
  return !!(state.hsRefreshToken && (state.hsIdToken || state.hsAccessToken) && state.hsAccountId)
}

private String currentHubspaceBearer() {
  return (state.hsIdToken ?: state.hsAccessToken)?.toString()
}

private Boolean isTokenNearExpiry() {
  Long expiryMs = (state.hsTokenExpiry ?: 0L) as Long
  return (expiryMs <= 0L) || (now() >= (expiryMs - hubspaceRefreshBufferMs()))
}

private void clearHubspaceAuthState(String reason = null, Boolean clearRefresh = false) {
  state.hsAccessToken = null
  state.hsIdToken = null
  state.hsTokenExpiry = null
  state.hsAccountId = null
  state.pendingOtp = null
  if (clearRefresh) {
    state.hsRefreshToken = null
    state.hsLastRefreshAt = null
  }
  state.hsLastAuthError = reason
}

private void applyHubspaceTokens(Map tokenJson, String fallbackRefreshToken = null) {
  if (tokenJson?.id_token)     { state.hsIdToken = tokenJson.id_token.toString() }
  if (tokenJson?.access_token) { state.hsAccessToken = tokenJson.access_token.toString() }
  String nextRefresh = (tokenJson?.refresh_token ?: fallbackRefreshToken)?.toString()
  if (nextRefresh) {
    state.hsRefreshToken = nextRefresh
    // Clear stored password once refresh token is persisted
    app?.removeSetting("password")
  }
  Integer expiresIn = 0
  try { expiresIn = ((tokenJson?.expires_in ?: 0) as Integer) } catch (ignored) {}
  if (expiresIn > 0) {
    state.hsTokenExpiry = now() + Math.max(0, expiresIn - 5) * 1000L
  }
  state.hsLastRefreshAt = now()
  state.hsLastAuthError = null
  state.pendingOtp = null
  app?.removeSetting("otpCode")
}

private String resolveHubspaceAccountId() {
  String bearer = currentHubspaceBearer()
  if (!bearer) {
    throw new IllegalStateException("Cannot resolve accountId without bearer token")
  }
  Map resp = doHttp("GET", [
    uri        : apiUrl("/v1/users/me"),
    headers    : hubspaceDefaultHeaders([
      Authorization: "Bearer ${bearer}"
    ]),
    contentType: "application/json",
    timeout    : 20
  ])
  Map me = parseJsonMap(resp.data, resp.text)
  String accountId = me?.accountAccess?.getAt(0)?.account?.accountId?.toString()
  if (!accountId) {
    throw new IllegalStateException("Unable to resolve HubSpace accountId from /v1/users/me")
  }
  state.hsAccountId = accountId
  return accountId
}

private void exchangeCodeForSession(String code, String verifier) {
  Map tokenResp = doHttp("POST", [
    uri               : authUrl("protocol/openid-connect/token"),
    headers           : hubspaceDefaultHeaders([
      "Content-Type": "application/x-www-form-urlencoded",
      Accept        : "application/json"
    ]),
    body              : toQueryString([
      grant_type   : "authorization_code",
      client_id    : hubspaceClientId(),
      redirect_uri : hubspaceRedirectUri(),
      code         : code,
      code_verifier: verifier
    ]),
    requestContentType: "application/x-www-form-urlencoded",
    contentType       : "application/json",
    timeout           : 20
  ])

  Map tokenJson = parseJsonMap(tokenResp.data, tokenResp.text)
  if (!tokenJson?.access_token && !tokenJson?.id_token) {
    throw new IllegalStateException("HubSpace token exchange failed (status ${tokenResp.status})")
  }

  applyHubspaceTokens(tokenJson)
  resolveHubspaceAccountId()
  log.info "[HubSpace] Connected directly (app v${appVersion()}). accountId=${state.hsAccountId}"
}

private void loginWithRefreshToken(String refreshToken) {
  if (!refreshToken) {
    throw new IllegalStateException("HubSpace refresh token is missing")
  }
  Map resp = doHttp("POST", [
    uri               : authUrl("protocol/openid-connect/token"),
    headers           : hubspaceDefaultHeaders([
      "Content-Type": "application/x-www-form-urlencoded",
      Accept        : "application/json"
    ]),
    body              : toQueryString([
      grant_type   : "refresh_token",
      client_id    : hubspaceClientId(),
      refresh_token: refreshToken,
      scope        : "openid email offline_access profile"
    ]),
    requestContentType: "application/x-www-form-urlencoded",
    contentType       : "application/json",
    timeout           : 20
  ])

  Map tokenJson = parseJsonMap(resp.data, resp.text)
  if (!tokenJson?.access_token && !tokenJson?.id_token) {
    throw new IllegalStateException("HubSpace refresh-token login failed (status ${resp.status})")
  }

  applyHubspaceTokens(tokenJson, refreshToken)
  if (!state.hsAccountId) {
    resolveHubspaceAccountId()
  }
  log.debug "[HubSpace] Token refreshed via refresh_token (app v${appVersion()})"
}

private void hubspaceLogin() {
  if (!settings.username || !settings.password) {
    throw new IllegalStateException("HubSpace username and password are required")
  }

  Map pkce = buildPkcePair()

  // Step 1: GET Keycloak login page (textParser: true -> StringReader read via readResponseText)
  Map authResp = doHttp("GET", [
    uri            : authUrl("protocol/openid-connect/auth", [
      response_type        : "code",
      client_id            : hubspaceClientId(),
      redirect_uri         : hubspaceRedirectUri(),
      scope                : "openid offline_access",
      code_challenge       : pkce.challenge,
      code_challenge_method: "S256"
    ]),
    headers        : hubspaceDefaultHeaders([
      Accept: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    ]),
    contentType    : "text/html",
    textParser     : true,
    followRedirects: false,
    timeout        : 20
  ])

  String loginHtml = authResp.text ?: ""
  Map cookieState = parseCookieMap(authResp.headers)
  String action = extractFormAction(loginHtml, "kc-form-login")
  String sessionCode = queryParamValue(action, "session_code") ?: hiddenField(loginHtml, "session_code")
  String execution = queryParamValue(action, "execution") ?: hiddenField(loginHtml, "execution")
  String tabId = queryParamValue(action, "tab_id") ?: hiddenField(loginHtml, "tab_id")

  if (!action || !sessionCode || !execution || !tabId) {
    log.error "[HubSpace] Login form parse failed (status=${authResp.status} htmlLen=${loginHtml.length()})"
    throw new IllegalStateException("Unable to parse HubSpace login form (status ${authResp.status})")
  }

  // Step 2: POST credentials with session cookies and followRedirects: false
  Map postResp = doHttp("POST", [
    uri               : authUrl("login-actions/authenticate", [
      session_code: sessionCode,
      execution   : execution,
      client_id   : hubspaceClientId(),
      tab_id      : tabId
    ]),
    headers           : hubspaceDefaultHeaders([
      "Content-Type"    : "application/x-www-form-urlencoded",
      "x-requested-with": hubspaceRequestedWith(),
      Accept            : "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
      Cookie            : cookieState.cookieHeader
    ]),
    body              : toQueryString([
      username    : settings.username,
      password    : settings.password,
      credentialId: ""
    ]),
    requestContentType: "application/x-www-form-urlencoded",
    contentType       : "text/html",
    textParser        : true,
    followRedirects   : false,
    timeout           : 20
  ])

  Map postCookieState = parseCookieMap(postResp.headers, cookieState.jar)
  String postHtml = postResp.text ?: ""

  // Handle two-step OTP challenge
  if ((postResp.status as Integer) == 200 && postHtml.contains("kc-otp-login-form")) {
    String otpAction = extractFormAction(postHtml, "kc-otp-login-form")
    if (!otpAction) {
      throw new IllegalStateException("HubSpace OTP form found but action URL is missing")
    }
    state.pendingOtp = [
      actionUrl   : otpAction,
      cookieJar   : postCookieState.jar,
      cookieHeader: postCookieState.cookieHeader,
      verifier    : pkce.verifier,
      createdAt   : now()
    ]
    state.hsLastAuthError = null
    log.info "[HubSpace] OTP verification required (app v${appVersion()}). Enter verification code in app UI."
    return
  }

  String location = firstHeader(postResp.headers, "location")
  String authCode = extractAuthCode(location)
  if (!authCode) {
    throw new IllegalStateException("HubSpace login did not return an auth code (status ${postResp.status}); verify credentials")
  }

  // Step 3 & 4: Exchange authorization code for tokens and resolve accountId
  exchangeCodeForSession(authCode, pkce.verifier)
}

private void connectToHubspace() {
  try {
    String manualToken = settings.manualRefreshToken?.toString()?.trim()
    if (manualToken) {
      log.info "[HubSpace] Connecting using pasted refresh token (app v${appVersion()})"
      loginWithRefreshToken(manualToken)
      app?.removeSetting("manualRefreshToken")
    } else if (settings.username && settings.password) {
      log.info "[HubSpace] Starting direct OAuth login (app v${appVersion()})"
      hubspaceLogin()
    } else if (state.hsRefreshToken) {
      log.info "[HubSpace] Restoring session from stored refresh token (app v${appVersion()})"
      loginWithRefreshToken(state.hsRefreshToken as String)
    } else {
      state.hsLastAuthError = "Enter HubSpace username/password or a refresh token"
      log.warn "[HubSpace] Credentials or refresh token required (app v${appVersion()})"
    }
  } catch (Throwable t) {
    state.hsLastAuthError = t?.message ?: "Login failed"
    log.error "[HubSpace] Connection failed (app v${appVersion()}): ${t?.message}"
  }
}

private void submitOtpToHubspace() {
  Map pending = (state.pendingOtp instanceof Map) ? state.pendingOtp : null
  String codeInput = settings.otpCode?.toString()?.trim()
  if (!pending || !pending.actionUrl || !codeInput) {
    log.warn "[HubSpace] OTP session or verification code missing (app v${appVersion()})"
    return
  }
  Long createdAt = (pending.createdAt ?: 0L) as Long
  if (createdAt > 0L && (now() - createdAt) > hubspaceOtpTtlMs()) {
    state.pendingOtp = null
    app?.removeSetting("otpCode")
    state.hsLastAuthError = "OTP session expired; click Connect to HubSpace to try again"
    log.warn "[HubSpace] Pending OTP session expired (app v${appVersion()})"
    return
  }

  try {
    Map otpResp = doHttp("POST", [
      uri               : pending.actionUrl.toString(),
      headers           : hubspaceDefaultHeaders([
        "Content-Type"    : "application/x-www-form-urlencoded",
        "x-requested-with": hubspaceRequestedWith(),
        Accept            : "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        Cookie            : pending.cookieHeader?.toString() ?: ""
      ]),
      body              : toQueryString([
        otp  : codeInput,
        login: "Sign In"
      ]),
      requestContentType: "application/x-www-form-urlencoded",
      contentType       : "text/html",
      textParser        : true,
      followRedirects   : false,
      timeout           : 20
    ])

    String location = firstHeader(otpResp.headers, "location")
    String authCode = extractAuthCode(location)
    if (!authCode) {
      String html = otpResp.text ?: ""
      if ((otpResp.status as Integer) == 200 && html.contains("kc-otp-login-form")) {
        String nextAction = extractFormAction(html, "kc-otp-login-form")
        Map updatedCookies = parseCookieMap(otpResp.headers, (pending.cookieJar instanceof Map) ? pending.cookieJar : [:])
        if (nextAction) {
          pending.actionUrl = nextAction
          pending.cookieJar = updatedCookies.jar
          pending.cookieHeader = updatedCookies.cookieHeader
          state.pendingOtp = pending
        }
        state.hsLastAuthError = "Invalid OTP verification code; please retry"
        log.warn "[HubSpace] Invalid OTP verification code (app v${appVersion()})"
        return
      }
      state.pendingOtp = null
      app?.removeSetting("otpCode")
      throw new IllegalStateException("OTP authentication failed (status ${otpResp.status})")
    }

    String verifier = pending.verifier?.toString()
    exchangeCodeForSession(authCode, verifier)
  } catch (Throwable t) {
    state.hsLastAuthError = t?.message ?: "OTP verification failed"
    log.error "[HubSpace] OTP verification failed (app v${appVersion()}): ${t?.message}"
  }
}

private Boolean refreshHubspaceToken(Boolean force = false) {
  if (!state.hsRefreshToken) {
    return false
  }
  if (!force && hasHubspaceSession() && !isTokenNearExpiry()) {
    return true
  }
  try {
    loginWithRefreshToken(state.hsRefreshToken as String)
    return hasHubspaceSession()
  } catch (Throwable t) {
    int status = extractHttpStatus(t)
    state.hsLastAuthError = t?.message ?: "Token refresh failed"
    log.warn "[HubSpace] Token refresh failed (status=${status}, app v${appVersion()}): ${t?.message}"
    if (status == 400 || status == 401) {
      // Refresh token revoked/expired; require re-login
      clearHubspaceAuthState("Refresh token rejected (HTTP ${status}); please re-authenticate", true)
    }
    return false
  }
}

private Boolean ensureHubspaceSession() {
  if (hasHubspaceSession() && !isTokenNearExpiry()) {
    return true
  }
  return refreshHubspaceToken(false)
}

void scheduledTokenRefresh() {
  if (!state.hsRefreshToken) return
  if (isTokenNearExpiry() || !hasHubspaceSession()) {
    refreshHubspaceToken(true)
  }
}

private void testHubspaceConnection() {
  if (!ensureHubspaceSession()) {
    log.warn "[HubSpace] Not connected or token refresh failed (app v${appVersion()})"
    return
  }
  try {
    List devices = hubspaceFetchDevices()
    log.info "[HubSpace] Connection test successful (app v${appVersion()})! Found ${devices.size()} metadevices."
  } catch (Throwable t) {
    log.error "[HubSpace] Connection test failed (app v${appVersion()}): ${t?.message}"
  }
}

private Map hubspaceCloudRequest(String method, String url, Map opts = [:], Boolean isRetry = false) {
  if (!ensureHubspaceSession()) {
    throw new IllegalStateException("HubSpace session unavailable")
  }
  Map reqParams = [
    uri        : url,
    headers    : hubspaceDefaultHeaders([
      Authorization: "Bearer ${currentHubspaceBearer()}"
    ]) + (opts.headers ?: [:]),
    contentType: opts.contentType ?: "application/json",
    timeout    : opts.timeout ?: 20
  ]
  if (opts.requestContentType) { reqParams.requestContentType = opts.requestContentType }
  if (opts.body != null)       { reqParams.body = opts.body }

  try {
    return doHttp(method, reqParams)
  } catch (Throwable t) {
    int status = extractHttpStatus(t)
    Boolean shouldRefreshRetry = !isRetry && (status == 401 || (status == 0 && isTokenNearExpiry()))
    if (shouldRefreshRetry && refreshHubspaceToken(true)) {
      return hubspaceCloudRequest(method, url, opts, true)
    }
    throw t
  }
}

private List hubspaceFetchDevices() {
  String url = dataUrl("/v1/accounts/${state.hsAccountId}/metadevices?expansions=state,capabilities,semantics")
  Map resp = hubspaceCloudRequest("GET", url, [timeout: 20])
  List rawList = []
  if (resp.data instanceof List) {
    rawList = resp.data
  } else if (resp.text) {
    try {
      def parsed = new groovy.json.JsonSlurper().parseText(resp.text)
      if (parsed instanceof List) { rawList = parsed }
    } catch (ignored) {}
  }
  return rawList.collect { Map d ->
    [
      id          : d.id ?: d.deviceId ?: d.metadeviceId ?: d.device_id,
      deviceId    : d.deviceId ?: d.device_id,
      typeId      : d.typeId ?: d.type,
      device_class: d.device_class ?: d?.description?.device?.deviceClass ?: d?.description?.deviceClass,
      friendlyName: d.friendlyName ?: d.friendly_name ?: d?.description?.device?.friendlyName ?: d.default_name,
      children    : d.children ?: [],
      semantics   : d.semantics,
      capabilities: d.capabilities,
      description : d.description,
      states      : d.state ?: d.states
    ]
  }
}

private discoverDevices() { refreshIndexAndDiscover() }

def pollAll(Boolean isRetry = false) {
  if (!ensureHubspaceSession()) {
    log.warn "Cannot poll devices - HubSpace not connected"
    return
  }
  if (!getChildDevices()) return

  Long inFlightAt = (state.pollInFlightAt ?: 0L) as Long
  if (!isRetry && inFlightAt > 0L && (now() - inFlightAt) < 20000L) {
    log.debug "Skipping pollAll - previous async poll still in flight"
    return
  }

  state.pollInFlightAt = now()
  Map reqParams = [
    uri        : dataUrl("/v1/accounts/${state.hsAccountId}/metadevices?expansions=state"),
    headers    : hubspaceDefaultHeaders([
      Authorization: "Bearer ${currentHubspaceBearer()}"
    ]),
    contentType: "application/json",
    timeout    : 20
  ]
  asynchttpGet("pollAllCallback", reqParams, [isRetry: isRetry])
}

def pollAllCallback(resp, Map data) {
  state.pollInFlightAt = null
  Boolean isRetry = !!(data?.isRetry)
  int status = 0
  try { status = (resp?.status ?: 0) as int } catch (ignored) {}

  if (status == 401 || (resp?.hasError() && status == 0 && isTokenNearExpiry())) {
    if (!isRetry && refreshHubspaceToken(true)) {
      pollAll(true)
      return
    }
    log.warn "HubSpace async batch poll unauthorized (status=${status}, app v${appVersion()})"
    return
  }
  if (resp?.hasError() || status < 200 || status >= 300) {
    log.warn "HubSpace async batch poll failed (status=${status}, app v${appVersion()}): ${resp?.errorMessage}"
    return
  }

  List rawList = []
  try {
    def parsed = resp?.json
    if (parsed instanceof List) {
      rawList = parsed
    } else if (resp?.data) {
      def slurped = new groovy.json.JsonSlurper().parseText(resp.data.toString())
      if (slurped instanceof List) { rawList = slurped }
    }
  } catch (Throwable t) {
    log.warn "HubSpace async batch poll JSON parse error (app v${appVersion()}): ${t?.message}"
    return
  }

  Map<String, Map> stateById = [:]
  rawList.each { item ->
    if (!(item instanceof Map)) return
    String id = (item.id ?: item.metadeviceId ?: item.deviceId ?: item.device_id)?.toString()
    if (!id) return
    def st = item.state != null ? item.state : item.states
    if (st instanceof Map) {
      stateById[id] = st
    } else if (st instanceof List) {
      stateById[id] = [values: st]
    }
  }

  state.lastBatchPollAt = now()
  if (state.unavailableDevices == null) state.unavailableDevices = [:]
  getChildDevices()?.each { cd ->
    String devId = getCachedDataValue(cd, "hsMetadeviceId") ?: (cd.deviceNetworkId - "hubspace-")
    Map payload = stateById[devId]
    if (payload) {
      if (state.unavailableDevices?.containsKey(cd.deviceNetworkId)) {
        state.unavailableDevices.remove(cd.deviceNetworkId)
      }
      updateFromState(cd, payload)
    }
  }
}

def pollChild(cd, Boolean isRetry=false) {
  if (!cd) return
  if (!ensureHubspaceSession()) {
    log.warn "Cannot poll device ${cd.displayName} - HubSpace not connected"
    return
  }
  String devId = cd.getDataValue("hsMetadeviceId") ?: (cd.deviceNetworkId - "hubspace-")
  Map reqParams = [
    uri        : dataUrl("/v1/accounts/${state.hsAccountId}/metadevices/${devId}/state"),
    headers    : hubspaceDefaultHeaders([
      Authorization: "Bearer ${currentHubspaceBearer()}"
    ]),
    contentType: "application/json",
    timeout    : 15
  ]
  asynchttpGet("pollChildCallback", reqParams, [dni: cd.deviceNetworkId, devId: devId, isRetry: isRetry])
}

def pollChildCallback(resp, Map data) {
  if (!data?.dni) return
  def cd = getChildDevice(data.dni as String)
  if (!cd) return

  Boolean isRetry = !!(data?.isRetry)
  int status = 0
  try { status = (resp?.status ?: 0) as int } catch (ignored) {}

  if (status == 401 || (resp?.hasError() && status == 0 && isTokenNearExpiry())) {
    if (!isRetry && refreshHubspaceToken(true)) {
      pollChild(cd, true)
      return
    }
  }
  if (status == 403 || status == 404) {
    log.warn "Device ${cd.displayName} returned HTTP ${status}; marking unavailable until next discovery"
    if (state.unavailableDevices == null) state.unavailableDevices = [:]
    state.unavailableDevices[cd.deviceNetworkId] = now()
    emitEvent(cd, name: "presence", value: "not present")
    emitEvent(cd, name: "healthStatus", value: "unavailable")
    return
  }
  if (resp?.hasError() || status < 200 || status >= 300) {
    log.warn "HubSpace error polling device ${cd.displayName} (status=${status}, app v${appVersion()}): ${resp?.errorMessage}"
    return
  }

  Map payload = [:]
  try {
    def parsed = resp?.json
    if (parsed instanceof Map) {
      payload = parsed
    } else if (resp?.data) {
      payload = parseJsonMap(null, resp.data.toString())
    }
  } catch (Throwable t) {
    log.warn "HubSpace error parsing state for ${cd.displayName} (app v${appVersion()}): ${t?.message}"
    return
  }

  if (state.unavailableDevices?.containsKey(cd.deviceNetworkId)) {
    state.unavailableDevices.remove(cd.deviceNetworkId)
  }
  updateFromState(cd, payload)
  try {
    if (state.lastPolled == null) state.lastPolled = [:]
    state.lastPolled[cd.deviceNetworkId] = now()
  } catch (ignored) {}
}

// Doubly-guarded HTTP status extractor (avoids Hubitat 2.5.1.x HttpResponseException.statusCode NPE)
private int extractHttpStatus(Throwable e) {
  if (e == null) return 0
  try {
    if (e.hasProperty("statusCode")) {
      def sc = e.statusCode
      if (sc != null) return (sc as int)
    }
  } catch (ignored) {}
  try {
    if (e.hasProperty("response")) {
      def r = e.response
      if (r?.status != null) return (r.status as int)
    }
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
  if (!ensureHubspaceSession()) {
    log.warn "Cannot send command to ${devId} - HubSpace not connected"
    return
  }
  def childDevice = getChildDevices()?.find {
    it.deviceNetworkId == "hubspace-${devId}" || it.getDataValue("hsMetadeviceId") == devId
  }
  String targetId = childDevice?.getDataValue("hsMetadeviceId") ?: devId
  try {
    String url = dataUrl("/v1/accounts/${state.hsAccountId}/metadevices/${targetId}/state")
    String jsonBody = groovy.json.JsonOutput.toJson([metadeviceId: "${targetId}", values: values])
    Map resp = hubspaceCloudRequest("PUT", url, [
      headers           : ["Content-Type": "application/json; charset=utf-8"],
      requestContentType: "application/json",
      contentType       : "application/json",
      body              : jsonBody,
      timeout           : 15
    ], isRetry)
    if ((resp.status as Integer) >= 200 && (resp.status as Integer) < 300) {
      log.debug "HubSpace command successful (app v${appVersion()}): ${values}"
      if (childDevice) {
        runIn(2, "pollChildByDni", [data: [dni: childDevice.deviceNetworkId]])
      }
    } else {
      log.warn "HubSpace command failed (app v${appVersion()}): status=${resp.status} ${values}"
    }
  } catch (Throwable e) {
    log.error "HubSpace error sending command to device ${targetId} (app v${appVersion()}): ${e?.message}"
  }
}

def pollChildByDni(Map data) {
  if (!data?.dni) return
  def cd = getChildDevice(data.dni as String)
  if (cd) { pollChild(cd) }
}

void refreshIndexAndDiscover(Boolean isRetry=false) {
  if (!ensureHubspaceSession()) {
    log.warn "Cannot discover devices - HubSpace not connected"
    return
  }
  // Maintain a discovery cache similar to Kasa app's state.devices
  Map<String, Map> disc = state.devices ?: [:]

  // Get all devices directly from HubSpace cloud API
  List allDevices = []
  try {
    log.info "[HubSpace] GET metadevices (app v${appVersion()})"
    allDevices = hubspaceFetchDevices()
    log.debug "[HubSpace] devices count=${allDevices.size()}"
  } catch (Throwable t) {
    log.warn "Failed to retrieve devices from HubSpace API: ${t?.message}"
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
    RAW_DEVICE_CACHE.put(dni, d)
    disc[dni] = [
      dni: dni,
      id: id,
      type: type,
      name: name ?: dni,
      deviceId: deviceId,
      children: children
    ]

    // Sync discovered metadata onto already-installed child devices
    def existing = getChildDevice(dni)
    if (existing) {
      applyDeviceMetadata(existing, disc[dni], d)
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

private void applyDeviceMetadata(cd, Map rec, Map rawDevice = null) {
  if (!cd || !rec) return
  try {
    setDataValueIfChanged(cd, "hsMetadeviceId", rec.id as String)
    if (rec.type) { setDataValueIfChanged(cd, "hsType", rec.type as String) }

    Map raw = rawDevice ?: (rec.dni ? RAW_DEVICE_CACHE.get(rec.dni as String) : null)
    List funcs = []
    if (raw?.description?.functions instanceof List) {
      funcs = raw.description.functions
    } else if (raw?.functions instanceof List) {
      funcs = raw.functions
    }
    if (!funcs) return

    // Discover exact functionInstance for power, brightness, timer, blinds-open
    def powerFn = funcs.find { it?.functionClass == "power" }
    if (powerFn != null) {
      setDataValueIfChanged(cd, "powerInstance", powerFn.functionInstance ? (powerFn.functionInstance as String) : "")
    }

    def primaryBrightFn = funcs.find { it?.functionClass == "brightness" && (!it?.functionInstance || it?.functionInstance == "primary") }
    def presetBrightFn = funcs.find { it?.functionClass == "brightness-presets" }
    if (primaryBrightFn != null) {
      setDataValueIfChanged(cd, "brightnessInstance", primaryBrightFn.functionInstance ? (primaryBrightFn.functionInstance as String) : "")
      setDataValueIfChanged(cd, "brightnessMode", "numeric")
    } else if (presetBrightFn != null) {
      setDataValueIfChanged(cd, "brightnessMode", "presets")
    }

    // Dual-channel RGB+WW detection (toggle/brightness with color + white instances)
    boolean hasColorChan = funcs.any { (it?.functionClass == "toggle" || it?.functionClass == "brightness") && it?.functionInstance == "color" }
    boolean hasWhiteChan = funcs.any { (it?.functionClass == "toggle" || it?.functionClass == "brightness") && it?.functionInstance == "white" }
    if (hasColorChan && hasWhiteChan) {
      setDataValueIfChanged(cd, "isDualChannel", "true")
    }

    // Color support
    if (funcs.any { it?.functionClass == "color-rgb" }) {
      setDataValueIfChanged(cd, "supportsColor", "true")
    }

    // Night Light & Light Effects (strip -mcu suffix for display, keep raw mapping)
    def colorModeFn = funcs.find { it?.functionClass == "color-mode" }
    List<String> colorModes = (colorModeFn?.values ?: []).collect { it?.name?.toString() }.findAll { it }
    boolean supportsNightLight = colorModes.contains("night-light")
    if (supportsNightLight) {
      setDataValueIfChanged(cd, "supportsNightLight", "true")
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
      setDataValueIfChanged(cd, "lightEffectsRaw", groovy.json.JsonOutput.toJson(rawEffects))
      emitEvent(cd, name: "lightEffects", value: groovy.json.JsonOutput.toJson(effectsMenu))
    }

    // Blinds open instance (e.g. blinds-open-1)
    def blindsFn = funcs.find { it?.functionClass == "blinds-open" }
    if (blindsFn != null) {
      setDataValueIfChanged(cd, "blindsOpenInstance", blindsFn.functionInstance ? (blindsFn.functionInstance as String) : "blinds-open-1")
    }

    // Timer functionClass/functionInstance (fan timer/fan-power vs auto-off-timer vs power-off-timer)
    def timerFn = funcs.find { it?.functionClass in ["timer", "auto-off-timer", "power-off-timer"] }
    if (timerFn != null) {
      setDataValueIfChanged(cd, "timerFunctionClass", timerFn.functionClass as String)
      setDataValueIfChanged(cd, "timerFunctionInstance", timerFn.functionInstance ? (timerFn.functionInstance as String) : "")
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

// ===== Kasa-style Add Devices Flow (adapted for HubSpace Cloud) =====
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

// Pure in-memory deduplication for Hubitat events (zero DB reads/writes on unchanged steady-state polls)
private void emitEvent(Map evt, cd) {
  if (!cd || !evt?.name || evt.value == null) return
  String dni = cd.deviceNetworkId?.toString()
  String attr = evt.name.toString()
  String valStr = evt.value.toString()

  if (dni) {
    ConcurrentHashMap<String, String> devCache = LAST_EMITTED.computeIfAbsent(dni) { new ConcurrentHashMap<String, String>() }
    String prev = devCache.get(attr)
    if (prev != null && prev == valStr) {
      return
    }
    if (prev == null) {
      // Cold cache (first poll after hub reboot/save): skip undeclared attributes & seed once
      Boolean declared = true
      try { declared = cd.hasAttribute(attr) } catch (ignored) {}
      if (!declared) {
        devCache.put(attr, valStr)
        return
      }
      def cur = null
      try { cur = cd.currentValue(attr) } catch (ignored) {}
      devCache.put(attr, valStr)
      if (cur != null && cur.toString() == valStr) {
        return
      }
    } else {
      devCache.put(attr, valStr)
    }
  }
  try {
    cd.sendEvent(evt)
  } catch (Throwable t) {
    log.warn "emitEvent failed on ${cd.displayName} ${attr}=${valStr}: ${t?.message}"
  }
}

private String getCachedDataValue(cd, String key) {
  if (!cd || !key) return null
  String dni = cd.deviceNetworkId?.toString()
  if (dni) {
    ConcurrentHashMap<String, String> meta = DEVICE_META_CACHE.computeIfAbsent(dni) { new ConcurrentHashMap<String, String>() }
    if (meta.containsKey(key)) {
      String cached = meta.get(key)
      return cached == "__NULL__" ? null : cached
    }
    String val = null
    try { val = cd.getDataValue(key) } catch (ignored) {}
    meta.put(key, val != null ? val : "__NULL__")
    return val
  }
  try { return cd.getDataValue(key) } catch (ignored) { return null }
}

// Only write device data values when they actually changed
private void setDataValueIfChanged(cd, String key, String val) {
  if (!cd || !key) return
  String cur = getCachedDataValue(cd, key)
  if (cur == val) return
  cd.updateDataValue(key, val)
  String dni = cd.deviceNetworkId?.toString()
  if (dni) {
    ConcurrentHashMap<String, String> meta = DEVICE_META_CACHE.computeIfAbsent(dni) { new ConcurrentHashMap<String, String>() }
    meta.put(key, val != null ? val : "__NULL__")
  }
}

private updateFromState(cd, Map deviceData) {
  // Normalize various response shapes from HubSpace cloud API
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
      String expectedPowerInst = getCachedDataValue(cd, "powerInstance")
      if (expectedPowerInst && functionInstance && functionInstance != expectedPowerInst) {
        break
      }
      def onoff = (value == "on") ? "on" : "off"
      emitEvent(cd, name: "switch", value: onoff)
      try {
        def hsType = (getCachedDataValue(cd, 'hsType') ?: '').toLowerCase()
        if (hsType == 'valve' || hsType == 'water-timer') {
          emitEvent(cd, name: 'valve', value: (onoff == 'on') ? 'open' : 'closed')
        }
      } catch (ignored) {}
      break
    case "brightness":
      Integer bVal = toIntSafe(value)
      if (bVal != null) {
        if (functionInstance == "color") {
          emitEvent(cd, name: "colorBrightness", value: bVal)
        } else if (functionInstance == "white") {
          emitEvent(cd, name: "whiteBrightness", value: bVal)
        } else {
          emitEvent(cd, name: "level", value: bVal)
        }
      }
      break
    case "brightness-presets":
      String preset = value?.toString()?.toLowerCase()
      if (preset) {
        emitEvent(cd, name: "brightnessPreset", value: preset)
        Integer pct = (preset == "low") ? 33 : ((preset == "medium") ? 66 : ((preset == "high") ? 100 : null))
        if (pct != null) { emitEvent(cd, name: "level", value: pct) }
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
        if (ct != null) { emitEvent(cd, name: "colorTemperature", value: ct) }
      } catch (ignored) { /* ignore malformed CT */ }
      break
    case "color-mode":
      // Map HubSpace color modes to Hubitat colorMode values
      String cm = value?.toString()
      if (cm) {
        emitEvent(cd, name: "hubspaceColorMode", value: cm)
        if (cm == "night-light") {
          emitEvent(cd, name: "colorMode", value: "EFFECTS")
          emitEvent(cd, name: "effectName", value: "Night Light Mode")
        } else if (cm == "color") {
          emitEvent(cd, name: "colorMode", value: "RGB")
        } else if (cm == "white") {
          emitEvent(cd, name: "colorMode", value: "CT")
        } else if (cm == "sequence") {
          emitEvent(cd, name: "colorMode", value: "EFFECTS")
        } else {
          emitEvent(cd, name: "colorMode", value: cm)
        }
      }
      break
    case "color-sequence":
      String rawSeq = value?.toString()
      if (rawSeq && rawSeq != "custom") {
        emitEvent(cd, name: "effectName", value: prettyEffectName(rawSeq))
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
          emitEvent(cd, name: "hue", value: hsv.h)
          emitEvent(cd, name: "saturation", value: hsv.s)
        }
      }
      try { setDataValueIfChanged(cd, 'supportsColor', 'true') } catch (ignored) {}
      break
    case "toggle":
      String tVal = value?.toString()?.toLowerCase()
      if (functionInstance == "color") {
        emitEvent(cd, name: "colorChannelSwitch", value: (tVal == "on" || tVal == "enabled") ? "on" : "off")
      } else if (functionInstance == "white") {
        emitEvent(cd, name: "whiteChannelSwitch", value: (tVal == "on" || tVal == "enabled") ? "on" : "off")
      } else if (functionInstance == "comfort-breeze") {
        emitEvent(cd, name: "comfortBreeze", value: (tVal == "on" || tVal == "enabled") ? "on" : "off")
      }
      break
    case "fan-speed":
      if (functionInstance == "ac-fan-speed") {
        emitEvent(cd, name: "thermostatFanMode", value: value as String)
      } else if (functionInstance == "dehumidifier-fan-speed") {
        String dv = value?.toString()
        String mapped = (dv == "fan-speed-2-050") ? "low" : ((dv == "fan-speed-2-100") ? "high" : dv)
        emitEvent(cd, name: "fanSpeed", value: mapped)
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
          try { setDataValueIfChanged(cd, 'fanMaxLevels', String.valueOf(maxLevels)) } catch (ignored) {}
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
        if (speedName) { emitEvent(cd, name: "speed", value: speedName) }
      }
      break
    case "fan-direction":
      emitEvent(cd, name: "direction", value: value as String)
      break
    case "fan-reverse":
      // Some fans report/use 'fan-reverse' instead of 'fan-direction'
      emitEvent(cd, name: "direction", value: (value as String))
      break
    case "lock":
      emitEvent(cd, name: "lock", value: value == "locked" ? "locked" : "unlocked")
      break
    case "motion-detection":
      emitEvent(cd, name: "motion", value: value == "motion-detected" ? "active" : "inactive")
      break
    case "humidity-threshold-met":
      emitEvent(cd, name: "humidity", value: value == "above-threshold" ? "active" : "inactive")
      break
    case "auto-off-timer":
    case "timer":
    case "power-off-timer":
      Integer tMin = toIntSafe(value)
      if (tMin != null) { emitEvent(cd, name: "autoOffTimer", value: tMin) }
      break
    case "humidity":
      if (functionInstance == "current") {
        Integer hum = toIntSafe(value)
        if (hum != null) { emitEvent(cd, name: "humidity", value: hum, unit: "%") }
      } else if (functionInstance == "target" || functionInstance == "auto-target") {
        Integer th = toIntSafe(value)
        if (th != null) { emitEvent(cd, name: "targetHumidity", value: th, unit: "%") }
      } else if (functionInstance == "wellness-target") {
        emitEvent(cd, name: "wellnessTarget", value: value?.toString())
      } else if (functionInstance == "plant-care-target") {
        emitEvent(cd, name: "plantCareTarget", value: value?.toString())
      }
      break
    case "pump":
      emitEvent(cd, name: "pump", value: value?.toString())
      break
    case "atomization-level":
      emitEvent(cd, name: "mistLevel", value: value?.toString())
      break
    case "dark-mode":
      emitEvent(cd, name: "darkMode", value: value?.toString())
      break
    case "drying-mode":
      emitEvent(cd, name: "dryingMode", value: value?.toString())
      break
    case "continuous-fan":
      emitEvent(cd, name: "continuousFan", value: value?.toString())
      break
    case "indication":
      if (functionInstance == "filter-drying-mode") {
        emitEvent(cd, name: "filterDryingMode", value: value?.toString())
      }
      break
    case "blinds-open":
      Integer pos = toIntSafe(value)
      if (pos != null) {
        int clamped = Math.max(0, Math.min(100, pos))
        emitEvent(cd, name: "position", value: clamped, unit: "%")
        String shade = (clamped == 0) ? "closed" : ((clamped == 100) ? "open" : "partially open")
        emitEvent(cd, name: "windowShade", value: shade)
      }
      break
    case "timer-duration":
      // Water timer duration setting
      Integer dur = toIntSafe(value)
      if (dur != null) { emitEvent(cd, name: "duration", value: dur) }
      break
    case "motion-action":
      emitEvent(cd, name: "motionAction", value: value as String)
      break
    case "sensitivity":
      emitEvent(cd, name: "sensitivity", value: value as String)
      break
    case "alarm-status":
      // Raise both custom and standard Alarm capability events
      emitEvent(cd, name: "alarmStatus", value: value as String)
      emitEvent(cd, name: "alarm", value: value as String)
      break
    case "temperature":
      Float tempVal = toFloatSafe(value)
      if (tempVal != null) {
        if (functionInstance == "current-temp") {
          emitEvent(cd, name: "temperature", value: tempVal)
        } else if (functionInstance == "cooling-target") {
          emitEvent(cd, name: "coolingSetpoint", value: tempVal)
        } else if (functionInstance == "heating-target") {
          emitEvent(cd, name: "heatingSetpoint", value: tempVal)
        }
      }
      break
    case "mode":
      if (functionInstance == "dehumidifier-mode") {
        emitEvent(cd, name: "dehumidifierMode", value: value as String)
      } else if (functionInstance == "humidifier-mode") {
        emitEvent(cd, name: "humidifierMode", value: value as String)
      } else {
        emitEvent(cd, name: "thermostatMode", value: value as String)
      }
      break
    case "sleep":
      emitEvent(cd, name: "sleepMode", value: value as String)
      break
    case "available":
      emitEvent(cd, name: "presence", value: value ? "present" : "not present")
      break
    case "visible":
      emitEvent(cd, name: "visible", value: value as String)
      break
    case "direct":
      emitEvent(cd, name: "direct", value: value as String)
      break
    case "wifi-ssid":
      emitEvent(cd, name: "ssid", value: value as String)
      break
    case "wifi-rssi":
      try { emitEvent(cd, name: "rssi", value: (value as int)) } catch (ignored) { emitEvent(cd, name: "rssi", value: value as String) }
      break
    case "wifi-steady-state":
      emitEvent(cd, name: "wifiState", value: value as String)
      break
    case "wifi-setup-state":
      emitEvent(cd, name: "wifiSetupState", value: value as String)
      break
    case "wifi-mac-address":
      emitEvent(cd, name: "wifiMac", value: value as String)
      break
    case "geo-coordinates":
      def lat = null; def lon = null
      try {
        def gc = value?.get('geo-coordinates') ?: value
        lat = (gc?.latitude as BigDecimal)
        lon = (gc?.longitude as BigDecimal)
      } catch (ignored) {}
      if (lat != null && lon != null) {
        emitEvent(cd, name: "latitude", value: lat)
        emitEvent(cd, name: "longitude", value: lon)
        emitEvent(cd, name: "location", value: "${lat},${lon}")
      } else {
        emitEvent(cd, name: "location", value: value?.toString())
      }
      break
    case "scheduler-flags":
      emitEvent(cd, name: "schedulerFlags", value: value as String)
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
      emitEvent(cd, name: attrName, value: errVal)
      if (errVal == 'alerting' || errVal == 'true') {
        emitEvent(cd, name: 'healthStatus', value: 'error')
      }
      break
    case "error-flag":
      // Emit a per-instance boolean flag and an aggregate status
      def inst = (functionInstance ?: 'error')?.toString().replace('-', '_')
      emitEvent(cd, name: inst, value: (value?.toString()))
      // Optional: if any error flag is true, set healthStatus = error
      if (value == true || value?.toString() == 'true') {
        emitEvent(cd, name: 'healthStatus', value: 'error')
      }
      break
    case "battery-level":
      Integer bat = toIntSafe(value)
      if (bat != null) { emitEvent(cd, name: "battery", value: bat, unit: "%") }
      break
    // Handle switches and power outlets
    case "switch":
      emitEvent(cd, name: "switch", value: value ? "on" : "off")
      break
    // Add more cases for other device types and attributes as needed
    default:
      if (settings.debugLogging) {
        log.debug "Unhandled state: ${functionClass}/${functionInstance} - ${value}"
      }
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
