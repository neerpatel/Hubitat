const express = require("express");
const fetch = require("node-fetch");
const { load: loadHtml } = require("cheerio");
const qs = require("qs");
const { v4: uuidv4 } = require("uuid");
const { randomBytes, createHash } = require("crypto");
const fs = require("fs");
const path = require("path");
const logger = require("./winston");

// Get package version
const packageJson = require("./package.json");
const appVersion = packageJson.version;

// Configuration constants
const CONFIG = {
  PORT: process.env.PORT || 3000,
  AUTH_HOST: "accounts.hubspaceconnect.com",
  AUTH_REALM: "thd",
  CLIENT_ID: "hubspace_android",
  REDIRECT_URI: "hubspace-app://loginredirect",
  USER_AGENT:
    "Mozilla/5.0 (Linux; Android 15; Hubitat Bridge Build/test; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/138.0.7204.63 Mobile Safari/537.36",
  REQUESTED_WITH: "io.afero.partner.hubspace",
  API_HOST: "api2.afero.net",
  DATA_HOST: "semantics2.afero.net",
  SESSION_CLEANUP_INTERVAL: 60000, // 1 minute
  OTP_SESSION_TTL: 5 * 60 * 1000, // 5 minutes
  TOKEN_REFRESH_BUFFER: 5000, // 5 seconds
};

// In-memory session store: sessionId -> { id_token, access_token, refresh_token, expiration, accountId, lastAccess }
const sessions = new Map();
// Short-lived pending OTP flows: otpSessionId -> { cookies, actionUrl, verifier, username, createdAt }
const pendingOtpSessions = new Map();

// Initialize Express app
const app = express();
app.use(express.json());
app.use(express.urlencoded({ extended: true }));

// ===== UTILITY FUNCTIONS =====

/**
 * Base64 URL encode a buffer
 */
function base64UrlEncode(buf) {
  return Buffer.from(buf)
    .toString("base64")
    .replace(/=/g, "")
    .replace(/\+/g, "-")
    .replace(/\//g, "_");
}

/**
 * Generate PKCE verifier and challenge
 */
function genPkce() {
  const verifier = base64UrlEncode(randomBytes(40)).replace(
    /[^a-zA-Z0-9_-]/g,
    ""
  );
  const challenge = base64UrlEncode(
    createHash("sha256").update(verifier).digest()
  );
  return { verifier, challenge };
}

/**
 * HTTP client wrapper
 */
async function http(
  method,
  url,
  { headers = {}, body, redirect = "follow" } = {}
) {
  const resp = await fetch(url, { method, headers, body, redirect });
  return resp;
}

function defaultHeaders(headers = {}) {
  return {
    "User-Agent": CONFIG.USER_AGENT,
    "accept-encoding": "gzip",
    ...headers,
  };
}

/**
 * Parse cookies from response headers
 */
function parseSetCookie(resp) {
  const cookies = [];
  const setCookie = resp.headers.raw()["set-cookie"] || [];
  for (const c of setCookie) {
    const nv = c.split(";")[0];
    if (nv) cookies.push(nv);
  }
  return cookies.join("; ");
}

/**
 * Build auth URL
 */
function getAuthUrl(path) {
  const endpoint = path.startsWith("/") ? path.slice(1) : path;
  return `https://${CONFIG.AUTH_HOST}/auth/realms/${CONFIG.AUTH_REALM}/${endpoint}`;
}

/**
 * Build API URL
 */
function getApiUrl(endpoint) {
  const p = endpoint.startsWith("/") ? endpoint.slice(1) : endpoint;
  return `https://${CONFIG.API_HOST}/${p}`;
}

/**
 * Clean up expired sessions
 */
function cleanupSessions() {
  const now = Date.now();
  const oneHour = 60 * 60 * 1000;

  for (const [sessionId, session] of sessions.entries()) {
    if (!session.lastAccess || now - session.lastAccess > oneHour) {
      sessions.delete(sessionId);
      logger.info(`[cleanup] Removed expired session: ${sessionId}`);
    }
  }

  for (const [otpSessionId, pending] of pendingOtpSessions.entries()) {
    if (!pending.createdAt || now - pending.createdAt > CONFIG.OTP_SESSION_TTL) {
      pendingOtpSessions.delete(otpSessionId);
      logger.info(`[cleanup] Removed expired OTP session: ${otpSessionId}`);
    }
  }
}

// ===== REQUEST LOGGING MIDDLEWARE =====

app.use((req, _res, next) => {
  try {
    const safeBody =
      req.body && typeof req.body === "object"
        ? Object.keys(req.body).reduce((acc, k) => {
            const lk = k.toLowerCase();
            acc[k] =
              lk.includes("password") ||
              lk.includes("token") ||
              lk.includes("otp")
                ? "***"
                : req.body[k];
            return acc;
          }, {})
        : undefined;

    // Log only safe request properties to avoid circular references
    logger.info(
      JSON.stringify({
        method: req.method,
        url: req.url,
        ip: req.ip,
        userAgent: req.get("User-Agent"),
        body: safeBody,
        timestamp: new Date().toISOString(),
      })
    );
  } catch (_) {
    // ignore logging errors
    logger.error("Logging error:", _);
  }
  next();
});

// ===== AUTHENTICATION FUNCTIONS =====

/**
 * Resolve Afero accountId from an access/id token
 */
async function resolveAccountId(token) {
  const meResp = await http("GET", getApiUrl("/v1/users/me"), {
    headers: defaultHeaders({
      Authorization: `Bearer ${token}`,
      Host: CONFIG.API_HOST,
    }),
  });

  if (!meResp.ok) {
    const errText = await meResp.text();
    const err = new Error(
      `Failed to resolve accountId: ${meResp.status} ${errText}`
    );
    err.statusCode = meResp.status;
    throw err;
  }

  const meJson = await meResp.json();
  const accountId = meJson?.accountAccess?.[0]?.account?.accountId;

  if (!accountId) {
    throw new Error("Unable to resolve accountId");
  }

  return accountId;
}

/**
 * Exchange authorization code for OAuth tokens and resolve accountId
 */
async function exchangeCodeForSession(code, verifier) {
  const tokenUrl = getAuthUrl("protocol/openid-connect/token");
  const tokenBody = qs.stringify({
    grant_type: "authorization_code",
    client_id: CONFIG.CLIENT_ID,
    redirect_uri: CONFIG.REDIRECT_URI,
    code,
    code_verifier: verifier,
  });

  const tokenResp = await http("POST", tokenUrl, {
    headers: defaultHeaders({
      "Content-Type": "application/x-www-form-urlencoded",
      Accept: "application/json",
      Host: CONFIG.AUTH_HOST,
    }),
    body: tokenBody,
  });

  const tokenJson = await tokenResp.json();
  if (!tokenResp.ok) {
    const err = new Error(
      `Token exchange failed: ${tokenResp.status} ${JSON.stringify(tokenJson)}`
    );
    err.statusCode = tokenResp.status;
    throw err;
  }

  const { id_token, access_token, refresh_token, expires_in } = tokenJson;
  const expiration = Date.now() + (expires_in - 5) * 1000;
  const accountId = await resolveAccountId(id_token || access_token);

  return {
    id_token,
    access_token,
    refresh_token,
    expiration,
    accountId,
    lastAccess: Date.now(),
  };
}

/**
 * Restore a session directly from a persisted refresh token (no password needed)
 */
async function loginWithRefreshToken(refreshToken) {
  const tokenUrl = getAuthUrl("protocol/openid-connect/token");
  const body = qs.stringify({
    grant_type: "refresh_token",
    client_id: CONFIG.CLIENT_ID,
    refresh_token: refreshToken,
    scope: "openid email offline_access profile",
  });

  const resp = await http("POST", tokenUrl, {
    headers: defaultHeaders({
      "Content-Type": "application/x-www-form-urlencoded",
      Accept: "application/json",
      Host: CONFIG.AUTH_HOST,
    }),
    body,
  });

  const json = await resp.json();
  if (!resp.ok) {
    const err = new Error(
      `Refresh-token login failed: ${resp.status} ${JSON.stringify(json)}`
    );
    err.statusCode = resp.status === 400 ? 401 : resp.status;
    throw err;
  }

  const id_token = json.id_token;
  const access_token = json.access_token;
  const nextRefresh = json.refresh_token || refreshToken;
  const expiration = Date.now() + (json.expires_in - 5) * 1000;
  const accountId = await resolveAccountId(id_token || access_token);

  return {
    id_token,
    access_token,
    refresh_token: nextRefresh,
    expiration,
    accountId,
    lastAccess: Date.now(),
  };
}

/**
 * Perform complete OAuth login flow (or pause for OTP if required)
 */
async function performLogin(username, password) {
  const { verifier, challenge } = genPkce();

  // Step 1: GET login page
  const authParams = {
    response_type: "code",
    client_id: CONFIG.CLIENT_ID,
    redirect_uri: CONFIG.REDIRECT_URI,
    scope: "openid offline_access",
    code_challenge: challenge,
    code_challenge_method: "S256",
  };

  const url =
    getAuthUrl("protocol/openid-connect/auth") + `?${qs.stringify(authParams)}`;
  const getResp = await http("GET", url, {
    headers: defaultHeaders({
      Accept: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    }),
    redirect: "manual",
  });

  const cookies = parseSetCookie(getResp);
  const html = await getResp.text();
  const $ = loadHtml(html);
  const form = $("form#kc-form-login");

  if (!form || form.length === 0) {
    throw new Error("Login form not found");
  }

  let action = form.attr("action") || "";
  action = action.replace(/&amp;/g, "&");

  const session_code =
    action.match(/session_code=([^&]+)/)?.[1] ||
    $('input[name="session_code"]').attr("value");
  const execution =
    action.match(/execution=([^&]+)/)?.[1] ||
    $('input[name="execution"]').attr("value");
  const tab_id =
    action.match(/tab_id=([^&]+)/)?.[1] ||
    $('input[name="tab_id"]').attr("value");

  if (!session_code || !execution || !tab_id) {
    throw new Error("Missing session parameters");
  }

  // Step 2: POST credentials
  const loginUrl = getAuthUrl("login-actions/authenticate");
  const loginQs = {
    session_code,
    execution,
    client_id: CONFIG.CLIENT_ID,
    tab_id,
  };
  const loginBody = qs.stringify({ username, password, credentialId: "" });

  const postResp = await http("POST", `${loginUrl}?${qs.stringify(loginQs)}`, {
    headers: defaultHeaders({
      "Content-Type": "application/x-www-form-urlencoded",
      "x-requested-with": CONFIG.REQUESTED_WITH,
      Accept: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
      Cookie: cookies,
    }),
    body: loginBody,
    redirect: "manual",
  });

  const postCookies = parseSetCookie(postResp) || cookies;
  const loginHtml = await postResp.text();
  if (postResp.status === 200 && loginHtml.includes("kc-otp-login-form")) {
    const $otp = loadHtml(loginHtml);
    const otpForm = $otp("form#kc-otp-login-form");
    let otpAction = (otpForm.attr("action") || "").replace(/&amp;/g, "&");
    if (!otpAction) {
      throw new Error("OTP form found but action URL is missing");
    }
    if (otpAction.startsWith("/")) {
      otpAction = `https://${CONFIG.AUTH_HOST}${otpAction}`;
    }
    const otpSessionId = uuidv4();
    pendingOtpSessions.set(otpSessionId, {
      cookies: postCookies,
      actionUrl: otpAction,
      verifier,
      username,
      createdAt: Date.now(),
    });
    return { otpRequired: true, otpSessionId };
  }

  const location = postResp.headers.get("location") || "";
  const code = location.match(/[?&]code=([^&]+)/)?.[1];

  if (!code) {
    const err = new Error(`No auth code in response; status ${postResp.status}`);
    err.statusCode = postResp.status === 200 ? 401 : postResp.status;
    throw err;
  }

  // Step 3 & 4: Exchange code for tokens and resolve accountId
  return exchangeCodeForSession(code, verifier);
}

/**
 * Complete a pending OTP login challenge
 */
async function completeOtpLogin(otpSessionId, otpCode) {
  const pending = pendingOtpSessions.get(otpSessionId);
  if (!pending) {
    const err = new Error("Invalid or expired OTP session");
    err.statusCode = 400;
    throw err;
  }

  const otpBody = qs.stringify({ otp: String(otpCode).trim(), login: "Sign In" });
  const otpResp = await http("POST", pending.actionUrl, {
    headers: defaultHeaders({
      "Content-Type": "application/x-www-form-urlencoded",
      "x-requested-with": CONFIG.REQUESTED_WITH,
      Accept: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
      Cookie: pending.cookies,
    }),
    body: otpBody,
    redirect: "manual",
  });

  const location = otpResp.headers.get("location") || "";
  const code = location.match(/[?&]code=([^&]+)/)?.[1];

  if (!code) {
    const html = await otpResp.text();
    if (otpResp.status === 200 && html.includes("kc-otp-login-form")) {
      // Refresh form action URL in case user retries with a corrected code
      const $otp = loadHtml(html);
      let nextAction = ($otp("form#kc-otp-login-form").attr("action") || "").replace(
        /&amp;/g,
        "&"
      );
      if (nextAction.startsWith("/")) {
        nextAction = `https://${CONFIG.AUTH_HOST}${nextAction}`;
      }
      if (nextAction) {
        pending.actionUrl = nextAction;
        pending.cookies = parseSetCookie(otpResp) || pending.cookies;
      }
      const err = new Error("Invalid OTP verification code");
      err.statusCode = 401;
      throw err;
    }
    pendingOtpSessions.delete(otpSessionId);
    const err = new Error(`OTP authentication failed; status ${otpResp.status}`);
    err.statusCode = otpResp.status === 200 ? 401 : otpResp.status;
    throw err;
  }

  pendingOtpSessions.delete(otpSessionId);
  return exchangeCodeForSession(code, pending.verifier);
}

/**
 * Refresh access token if needed
 */
async function refreshIfNeeded(sess) {
  if (!sess || !sess.refresh_token) {
    throw new Error("Invalid session");
  }

  // Update last access time
  sess.lastAccess = Date.now();

  if (Date.now() < sess.expiration - CONFIG.TOKEN_REFRESH_BUFFER) {
    return sess;
  }

  const tokenUrl = getAuthUrl("protocol/openid-connect/token");
  const body = qs.stringify({
    grant_type: "refresh_token",
    client_id: CONFIG.CLIENT_ID,
    refresh_token: sess.refresh_token,
    scope: "openid email offline_access profile",
  });

  const resp = await http("POST", tokenUrl, {
    headers: defaultHeaders({
      "Content-Type": "application/x-www-form-urlencoded",
      Accept: "application/json",
      Host: CONFIG.AUTH_HOST,
    }),
    body,
  });

  const json = await resp.json();
  if (!resp.ok) {
    throw new Error(`Refresh failed: ${resp.status} ${JSON.stringify(json)}`);
  }

  sess.id_token = json.id_token || sess.id_token;
  sess.access_token = json.access_token;
  sess.refresh_token = json.refresh_token || sess.refresh_token;
  sess.expiration = Date.now() + (json.expires_in - 5) * 1000;

  return sess;
}

// ===== API ENDPOINTS =====

/**
 * POST /login - Authenticate with HubSpace credentials or restore via refreshToken
 */
app.post("/login", async (req, res) => {
  const { username, password, refreshToken } = req.body || {};

  if (!refreshToken && (!username || !password)) {
    return res
      .status(400)
      .json({ error: "refreshToken or username and password required" });
  }

  try {
    let tok;
    if (refreshToken) {
      logger.info("[auth] Restoring session from refresh token");
      tok = await loginWithRefreshToken(refreshToken);
    } else {
      logger.info(`[auth] Starting login for ${username}`);
      tok = await performLogin(username, password);
    }

    if (tok.otpRequired) {
      logger.info(`[auth] OTP required for ${username}, otpSession=${tok.otpSessionId}`);
      return res.status(200).json({
        otpRequired: true,
        otpSessionId: tok.otpSessionId,
      });
    }

    const sessionId = uuidv4();
    sessions.set(sessionId, tok);
    logger.info(
      `[auth] Login success, session=${sessionId} accountId=${tok.accountId}`
    );
    res.json({
      sessionId,
      accountId: tok.accountId,
      refreshToken: tok.refresh_token,
    });
  } catch (e) {
    logger.error(`[auth] Login failed: ${e.message}`);
    res.status(e.statusCode || 500).json({ error: e.message });
  }
});

/**
 * POST /login/otp - Complete OTP verification for a pending login
 */
app.post("/login/otp", async (req, res) => {
  const { otpSessionId, otpCode } = req.body || {};

  if (!otpSessionId || !otpCode) {
    return res
      .status(400)
      .json({ error: "otpSessionId and otpCode required" });
  }

  try {
    logger.info(`[auth] Completing OTP login for otpSession=${otpSessionId}`);
    const tok = await completeOtpLogin(otpSessionId, otpCode);
    const sessionId = uuidv4();
    sessions.set(sessionId, tok);
    logger.info(
      `[auth] OTP login success, session=${sessionId} accountId=${tok.accountId}`
    );
    res.json({
      sessionId,
      accountId: tok.accountId,
      refreshToken: tok.refresh_token,
    });
  } catch (e) {
    logger.error(`[auth] OTP login failed: ${e.message}`);
    res.status(e.statusCode || 500).json({ error: e.message });
  }
});

/**
 * GET /devices - List all devices for authenticated session
 */
app.get("/devices", async (req, res) => {
  try {
    const sessionId = req.query.session;
    const sess = sessions.get(sessionId);

    if (!sess) {
      return res.status(401).json({ error: "invalid session" });
    }

    await refreshIfNeeded(sess);

    const url = getApiUrl(
      `/v1/accounts/${sess.accountId}/metadevices?expansions=state,capabilities,semantics`
    );
    const resp = await http("GET", url, {
      headers: defaultHeaders({
        Authorization: `Bearer ${sess.id_token || sess.access_token}`,
        Host: CONFIG.DATA_HOST,
      }),
    });

    if (!resp.ok) {
      const errText = await resp.text();
      logger.warn(
        `[devices] upstream error account=${sess.accountId} status=${resp.status} body=${errText}`
      );
      return res
        .status(resp.status)
        .json({ error: errText || `Upstream HTTP ${resp.status}`, upstreamStatus: resp.status });
    }

    const data = await resp.json();
    logger.info(
      `[devices] account=${sess.accountId} status=${resp.status} count=${
        Array.isArray(data) ? data.length : "n/a"
      }`
    );

    const minimal = (Array.isArray(data) ? data : []).map((d) => ({
      id: d.id || d.deviceId || d.metadeviceId || d.device_id,
      deviceId: d.deviceId || d.device_id,
      typeId: d.typeId || d.type,
      device_class:
        d.device_class ||
        d?.description?.device?.deviceClass ||
        d?.description?.deviceClass,
      friendlyName:
        d.friendlyName ||
        d.friendly_name ||
        d?.description?.device?.friendlyName ||
        d.default_name,
      children: d.children || [],
      semantics: d.semantics,
      capabilities: d.capabilities,
      description: d.description,
      states: d.state || d.states || undefined,
    }));

    res.json(minimal);
  } catch (e) {
    console.error("[devices] error", e);
    res.status(500).json({ error: e.message });
  }
});

/**
 * GET /state/:id - Get device state
 */
app.get("/state/:id", async (req, res) => {
  try {
    const sessionId = req.query.session;
    const deviceId = req.params.id;
    const sess = sessions.get(sessionId);

    if (!sess) {
      return res.status(401).json({ error: "invalid session" });
    }

    await refreshIfNeeded(sess);

    const url = getApiUrl(
      `/v1/accounts/${sess.accountId}/metadevices/${deviceId}/state`
    );
    const resp = await http("GET", url, {
      headers: defaultHeaders({
        Authorization: `Bearer ${sess.id_token || sess.access_token}`,
        Host: CONFIG.DATA_HOST,
      }),
    });

    logger.info(`[state] device=${deviceId} status=${resp.status}`);
    if (!resp.ok) {
      const errText = await resp.text();
      logger.warn(
        `[state] upstream error device=${deviceId} status=${resp.status} body=${errText}`
      );
      return res
        .status(resp.status)
        .json({ error: errText || `Upstream HTTP ${resp.status}`, upstreamStatus: resp.status });
    }
    const json = await resp.json();
    res.json(json);
  } catch (e) {
    logger.error("[state] error", e);
    res.status(500).json({ error: e.message });
  }
});

/**
 * POST /command/:id - Send command to device
 */
app.post("/command/:id", async (req, res) => {
  try {
    const sessionId = req.query.session;
    const deviceId = req.params.id;
    const { values } = req.body || {};

    if (!Array.isArray(values)) {
      return res.status(400).json({ error: "values array required" });
    }

    const sess = sessions.get(sessionId);
    if (!sess) {
      return res.status(401).json({ error: "invalid session" });
    }

    await refreshIfNeeded(sess);

    const url = getApiUrl(
      `/v1/accounts/${sess.accountId}/metadevices/${deviceId}/state`
    );
    const payload = { metadeviceId: String(deviceId), values };

    const resp = await http("PUT", url, {
      headers: defaultHeaders({
        Authorization: `Bearer ${sess.id_token || sess.access_token}`,
        Host: CONFIG.DATA_HOST,
        "Content-Type": "application/json; charset=utf-8",
      }),
      body: JSON.stringify(payload),
    });

    logger.info(
      `[command] device=${deviceId} status=${resp.status} body=${JSON.stringify(
        values
      )}`
    );

    const text = await resp.text();
    if (!resp.ok) {
      return res.status(resp.status).json({ error: text });
    }

    res.json({ ok: true });
  } catch (e) {
    console.error("[command] error", e);
    res.status(500).json({ error: e.message });
  }
});

/**
 * GET /health - Health check endpoint
 */
app.get("/health", (req, res) => {
  try {
    res.json({
      status: "ok",
      uptime: process.uptime(),
      sessions: sessions.size,
      version: appVersion,
    });
  } catch (e) {
    res.status(500).json({ status: "error", error: e.message });
  }
});

// ===== SERVER STARTUP =====

// Set up session cleanup interval
setInterval(cleanupSessions, CONFIG.SESSION_CLEANUP_INTERVAL);

// Start the server
app.listen(CONFIG.PORT, () => {
  logger.info(`HubSpace bridge v${appVersion} listening on :${CONFIG.PORT}`);
  logger.info(`Session cleanup interval: ${CONFIG.SESSION_CLEANUP_INTERVAL}ms`);
});

process.on("SIGINT", () => {
  // was SIGTERM
  logger.info("SIGINT signal received.");
});
