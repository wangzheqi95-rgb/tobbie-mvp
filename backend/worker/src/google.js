/**
 * 跟 Google／Firebase 打交道的小工具（Cloudflare Workers 上沒有 firebase-admin，所以直接呼叫 REST API）：
 *  - 服務帳戶（service account）換存取權杖（OAuth access token）
 *  - 驗證家屬 App 送來的 Firebase 登入憑證（ID token）
 *  - FCM 推播（HTTP v1）
 *  - 刪除登入帳號（Identity Toolkit）
 * 全部只用網頁標準的 fetch 與 WebCrypto。
 */

const enc = new TextEncoder();
const b64url = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const b64urlJson = (o) => b64url(enc.encode(JSON.stringify(o)));
const fromB64url = (s) => Uint8Array.from(atob(s.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((s.length + 3) % 4)), (c) => c.charCodeAt(0));

function pemToDer(pem) {
  const body = pem.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  return Uint8Array.from(atob(body), (c) => c.charCodeAt(0));
}

/** 讀服務帳戶 JSON（wrangler secret put FIREBASE_SA）。 */
export function serviceAccount(env) {
  if (!env.FIREBASE_SA) throw new Error("尚未設定 FIREBASE_SA（服務帳戶金鑰）");
  const sa = typeof env.FIREBASE_SA === "string" ? JSON.parse(env.FIREBASE_SA) : env.FIREBASE_SA;
  return { email: sa.client_email, key: sa.private_key, projectId: env.FIREBASE_PROJECT_ID || sa.project_id };
}

let cachedToken = null; // { token, exp, email }

/** 用服務帳戶簽一張 JWT，向 Google 換 1 小時有效的存取權杖；同一個執行環境內重複使用。 */
export async function accessToken(env, fetchFn = fetch, nowSec = Math.floor(Date.now() / 1000)) {
  const sa = serviceAccount(env);
  if (cachedToken && cachedToken.email === sa.email && cachedToken.exp - 60 > nowSec) return cachedToken.token;
  const key = await crypto.subtle.importKey("pkcs8", pemToDer(sa.key), { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const unsigned = `${b64urlJson({ alg: "RS256", typ: "JWT" })}.${b64urlJson({
    iss: sa.email, sub: sa.email, aud: "https://oauth2.googleapis.com/token", iat: nowSec, exp: nowSec + 3600,
    scope: "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/spreadsheets", // 試算表：對話紀錄
  })}`;
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, enc.encode(unsigned));
  const r = await fetchFn("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: `grant_type=${encodeURIComponent("urn:ietf:params:oauth:grant-type:jwt-bearer")}&assertion=${unsigned}.${b64url(sig)}`,
  });
  if (!r.ok) throw new Error(`換取 Google 權杖失敗 ${r.status} ${await r.text()}`);
  const j = await r.json();
  cachedToken = { token: j.access_token, exp: nowSec + (j.expires_in || 3600), email: sa.email };
  return cachedToken.token;
}

// ---------------------------------------------------------------- 驗證 Firebase 登入憑證（ID token）
const JWKS_URL = "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com";
let jwks = null; // { keys: Map(kid → CryptoKey), exp }

async function signingKey(kid, fetchFn, nowMs) {
  if (!jwks || jwks.exp < nowMs || !jwks.keys.has(kid)) {
    const r = await fetchFn(JWKS_URL);
    if (!r.ok) throw new Error("讀取 Google 公鑰失敗");
    const maxAge = Number((/max-age=(\d+)/.exec(r.headers.get("cache-control") || "") || [])[1] || 3600);
    const keys = new Map();
    for (const k of (await r.json()).keys || []) {
      keys.set(k.kid, await crypto.subtle.importKey("jwk", k, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["verify"]));
    }
    jwks = { keys, exp: nowMs + maxAge * 1000 };
  }
  return jwks.keys.get(kid);
}

/** 驗證成功回傳使用者 uid；任何一項不對就回傳 null。 */
export async function verifyIdToken(idToken, projectId, fetchFn = fetch, nowMs = Date.now()) {
  try {
    const [h, p, s] = String(idToken || "").split(".");
    if (!h || !p || !s) return null;
    const header = JSON.parse(new TextDecoder().decode(fromB64url(h)));
    const claims = JSON.parse(new TextDecoder().decode(fromB64url(p)));
    if (header.alg !== "RS256" || !header.kid) return null;
    const key = await signingKey(header.kid, fetchFn, nowMs);
    if (!key) return null;
    const ok = await crypto.subtle.verify("RSASSA-PKCS1-v1_5", key, fromB64url(s), enc.encode(`${h}.${p}`));
    const now = Math.floor(nowMs / 1000);
    if (!ok || claims.aud !== projectId || claims.iss !== `https://securetoken.google.com/${projectId}`) return null;
    if (!(claims.exp > now) || !(claims.iat <= now + 300) || typeof claims.sub !== "string" || !claims.sub) return null;
    return claims.sub;
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------- 推播與帳號
/** FCM HTTP v1 一次只能發一個 token，逐一發；回傳成功幾則。 */
/** onDead(token)：Google 說這個代碼已經失效（UNREGISTERED、代碼格式錯）時呼叫，讓呼叫的人刪掉它。 */
export async function fcmSend(env, messages, fetchFn = fetch, onDead = null) {
  const sa = serviceAccount(env);
  const token = await accessToken(env, fetchFn);
  let ok = 0;
  for (const message of messages) {
    const r = await fetchFn(`https://fcm.googleapis.com/v1/projects/${sa.projectId}/messages:send`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
      body: JSON.stringify({ message }),
    });
    if (r.ok) { ok++; continue; }
    const body = (await r.text()).slice(0, 300);
    console.warn("FCM 失敗", r.status, body);
    if (onDead && message.token && (r.status === 404 || /UNREGISTERED|registration token is not a valid/i.test(body))) onDead(message.token);
  }
  return ok;
}

export async function deleteAuthUser(env, uid, fetchFn = fetch) {
  const sa = serviceAccount(env);
  const r = await fetchFn(`https://identitytoolkit.googleapis.com/v1/projects/${sa.projectId}/accounts:delete`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Authorization: `Bearer ${await accessToken(env, fetchFn)}` },
    body: JSON.stringify({ localId: uid }),
  });
  if (!r.ok) throw new Error(`刪除登入帳號失敗 ${r.status}`);
}

export const _test = { b64url, fromB64url, reset: () => { cachedToken = null; jwks = null; } };

// ---------------------------------------------------------------- Google 試算表（對話紀錄給團隊找優化方向）
/** 在試算表第一個分頁最後面加一列。試算表要先分享給服務帳戶（可編輯）。 */
export async function sheetAppend(env, sheetId, row, fetchFn = fetch) {
  const token = await accessToken(env, fetchFn);
  const r = await fetchFn(`https://sheets.googleapis.com/v4/spreadsheets/${encodeURIComponent(sheetId)}/values/A1:append?valueInputOption=RAW&insertDataOption=INSERT_ROWS`, {
    method: "POST",
    headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    body: JSON.stringify({ values: [row.map((x) => String(x ?? ""))] }),
  });
  if (!r.ok) throw new Error(`寫入試算表失敗 ${r.status} ${(await r.text()).slice(0, 200)}`);
}

/** 試算表第一欄的時間文字（例如「2026年12月6日 星期日 20:46」）→ 那一天台灣時間 0 點的毫秒；看不懂回傳 null。 */
export function sheetRowDay(text) {
  const m = /(\d{4})年(\d{1,2})月(\d{1,2})日/.exec(String(text || ""));
  return m ? Date.UTC(+m[1], +m[2] - 1, +m[3]) - 8 * 3600 * 1000 : null;
}

/**
 * 刪掉試算表裡超過保留期限的列（每天凌晨跟資料庫一起清）。
 * 列是照時間往下加的，所以從第 2 列（第 1 列是標題）開始，連續「整天都在 cutoff 之前」的列一次刪掉。
 * 回傳刪了幾列。
 */
export async function sheetPurge(env, sheetId, cutoffMs, fetchFn = fetch) {
  const token = await accessToken(env, fetchFn);
  const base = `https://sheets.googleapis.com/v4/spreadsheets/${encodeURIComponent(sheetId)}`;
  const meta = await fetchFn(`${base}?fields=sheets.properties(sheetId,title)`, { headers: { Authorization: `Bearer ${token}` } });
  if (!meta.ok) throw new Error(`讀取試算表失敗 ${meta.status}`);
  const first = ((await meta.json()).sheets || [])[0];
  if (!first) return 0;
  const { sheetId: tabId, title } = first.properties;
  const r = await fetchFn(`${base}/values/${encodeURIComponent(`'${title}'!A2:A`)}`, { headers: { Authorization: `Bearer ${token}` } });
  if (!r.ok) throw new Error(`讀取試算表失敗 ${r.status}`);
  const rows = (await r.json()).values || [];
  let n = 0;
  for (const row of rows) {
    const day = sheetRowDay(row[0]);
    if (day === null || day + 24 * 3600 * 1000 > cutoffMs) break; // 看不懂或還在保留期內 → 停（後面的都比較新）
    n++;
  }
  if (!n) return 0;
  const d = await fetchFn(`${base}:batchUpdate`, {
    method: "POST",
    headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    body: JSON.stringify({ requests: [{ deleteDimension: { range: { sheetId: tabId, dimension: "ROWS", startIndex: 1, endIndex: 1 + n } } }] }),
  });
  if (!d.ok) throw new Error(`刪除試算表舊資料失敗 ${d.status}`);
  return n;
}

/** 檢查試算表能不能寫（部署檢查用）：讀試算表名稱。回傳 "ok" 或原因。 */
export async function sheetCheck(env, sheetId, fetchFn = fetch) {
  try {
    const token = await accessToken(env, fetchFn);
    const r = await fetchFn(`https://sheets.googleapis.com/v4/spreadsheets/${encodeURIComponent(sheetId)}?fields=properties.title`, { headers: { Authorization: `Bearer ${token}` } });
    if (r.ok) return "ok";
    if (r.status === 403) {
      const t = await r.text();
      return /SERVICE_DISABLED|has not been used|is disabled/i.test(t) ? "還沒啟用 Google Sheets API" : "沒有權限：試算表還沒分享給服務帳戶（可編輯）";
    }
    if (r.status === 404) return "找不到這個試算表（ID 不對）";
    return `錯誤 ${r.status}`;
  } catch (e) { return `錯誤：${e.message}`; }
}
