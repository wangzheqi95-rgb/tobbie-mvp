/**
 * Neara 後端 — Cloudflare Workers 版（Firebase 免費方案用）。
 * 業務邏輯跟 Firebase 版共用 ../functions/lib（handlers.js、core.js），這裡只負責「接線」：
 *
 *   POST/GET/PATCH /api/device/...   機器人 API（裝置金鑰驗證）
 *   POST /api/app/{動作}             家屬 App／守護中心網頁（Firebase 登入憑證驗證），取代 Firebase callable
 *   POST /line/webhook               LINE 官方帳號 webhook
 *   排程（Cron Trigger，每分鐘一次）  升級通知、每 5 分鐘離線檢查、每晚 9 點摘要、凌晨 3 點清除
 *
 * 金鑰全部用 wrangler secret put 設定（見 README），不寫在程式裡。
 */
import H from "../../functions/lib/handlers.js";
import C from "../../functions/lib/core.js";
import A from "../../functions/lib/assistant.js";
import FC from "../../functions/lib/fallcause.js";
import { createDb } from "./firestore.js";
import { accessToken, verifyIdToken, fcmSend, deleteAuthUser, serviceAccount, sheetAppend, sheetCheck, sheetPurge } from "./google.js";

const INCIDENT_DOC = /^devices\/([^/]+)\/incidents\/([^/]+)$/;

/** 家屬 App 能呼叫的動作（名稱跟 Firebase 版 callable 一樣）。 */
const APP_ACTIONS = {
  bindDevice: H.bindDevice,
  resolveIncident: H.resolveIncident,
  updateDeviceConfig: H.updateDeviceConfig,
  updateReminders: H.updateReminders,
  getAiRules: (d, uid) => H.getAiRules(d, uid),
  updateAiRules: H.updateAiRules,
  createLineLinkCode: (d, uid) => H.createLineLinkCode(d, uid),
  createInviteCode: H.createInviteCode,
  updateGuardians: H.updateGuardians,
  updateMyProfile: H.updateMyProfile,
  ackIncident: H.ackIncident,
  sendTestAlert: H.sendTestAlert,
  demoFall: H.demoFall,
  startVideoCall: H.startVideoCall,
  endVideoCall: H.endVideoCall,
  answerRobotCall: H.answerRobotCall,
  sendTestPush: H.sendTestPush,
  getFallStats: H.getFallStats,
  deleteMyAccount: (d, uid) => H.deleteMyAccount(d, uid),
};

export function makeDeps(env, fetchFn = fetch) {
  const sa = serviceAccount(env);
  const deps = {
    now: () => Date.now(),
    chat: (name, history, ctx) => ctx
      ? A.geminiAssist({ key: env.GEMINI_KEY, fetchFn, name, history, ctx })
      : geminiChat(env, name, history, fetchFn),
    weather: (city, day, now) => A.weatherText({ key: env.CWA_KEY, fetchFn, city, day, now }),
    vision: (prompt, images) => FC.geminiVision({ key: env.GEMINI_KEY, fetchFn, prompt, images }),
    // 對話紀錄寫到團隊的試算表（有設 CHAT_SHEET_ID 才寫）
    sheetAppend: env.CHAT_SHEET_ID ? (row) => sheetAppend(env, env.CHAT_SHEET_ID, row, fetchFn) : null,
    sheetPurge: env.CHAT_SHEET_ID ? (cutoff) => sheetPurge(env, env.CHAT_SHEET_ID, cutoff, fetchFn) : null,
    // 即時語音：用 Gemini 金鑰換臨時通行證（金鑰不離開後端）
    // 記住上次能用的模型，下次直接先試它（少一次失敗的來回，叫名字後回應比較快）
    liveToken: env.GEMINI_KEY ? async (setup) => { const t = await liveToken(env, setup, fetchFn); liveModelOk = setup.model.replace(/^models\//, ""); return t; } : null,
    liveModels: [...new Set([liveModelOk, env.LIVE_MODEL, ...A.LIVE_MODELS].filter(Boolean))],
    sendPush: (tokens, msg, onDead) => sendPush(env, tokens, msg, fetchFn, onDead),
    sendLine: (to, text) => sendLine(env, to, text, fetchFn),
    sendRobotPush: (token, data) => sendRobotPush(env, token, data, fetchFn),
    deleteAuthUser: (uid) => deleteAuthUser(env, uid, fetchFn),
    get agora() { return env.AGORA_APP_ID && env.AGORA_APP_CERT ? { appId: env.AGORA_APP_ID, cert: env.AGORA_APP_CERT } : null; },
  };
  // 事件文件一有變動就跑通知（等同 Firebase 版的 onIncidentWritten 觸發器）
  const onWrite = {
    matches: (path) => INCIDENT_DOC.test(path),
    run: async (path, before, after) => {
      const r = await H.onIncidentWritten(deps, INCIDENT_DOC.exec(path)[1], before, after);
      if (r) console.log("notified", path, r.msg.level, JSON.stringify(r.results));
    },
  };
  deps.db = createDb({ projectId: sa.projectId, getToken: () => accessToken(env, fetchFn), fetchFn, onWrite });
  return deps;
}

/**
 * 換一張即時語音的臨時通行證：只能開一次連線、2 分鐘內要連上、最長 30 分鐘；設定整份鎖在通行證裡。
 * Google 文件的寫法有兩種（REST 的 bidiGenerateContentSetup／SDK 的 liveConnectConstraints），第一種被拒絕就試第二種。
 */
let liveModelOk = null; // 同一個 Worker 執行個體內記住

export async function liveToken(env, setup, fetchFn = fetch, nowMs = Date.now()) {
  const iso = (ms) => new Date(ms).toISOString();
  const base = { uses: 1, expireTime: iso(nowMs + 30 * 60_000), newSessionExpireTime: iso(nowMs + 2 * 60_000) };
  const { model, generationConfig, ...rest } = setup;
  const bodies = [
    { ...base, bidiGenerateContentSetup: setup },
    { ...base, liveConnectConstraints: { model, config: { ...rest, responseModalities: generationConfig.responseModalities, speechConfig: generationConfig.speechConfig } } },
  ];
  let err = "";
  for (const body of bodies) {
    const r = await fetchFn("https://generativelanguage.googleapis.com/v1beta/auth_tokens", {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-goog-api-key": env.GEMINI_KEY },
      body: JSON.stringify(body),
    });
    if (r.ok) {
      const j = await r.json();
      if (j.name) return j.name;
      err = "回應裡沒有通行證";
      continue;
    }
    err = `HTTP ${r.status} ${(await r.text()).slice(0, 160)}`;
    if (r.status !== 400) break; // 金鑰錯、沒權限之類的，換寫法也沒用
  }
  throw new Error(err);
}

async function geminiChat(env, name, history, fetchFn) {
  if (!env.GEMINI_KEY) return "";
  for (const model of ["gemini-flash-lite-latest", "gemini-flash-latest"]) {
    const r = await fetchFn(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-goog-api-key": env.GEMINI_KEY },
      body: JSON.stringify({
        systemInstruction: { parts: [{ text: C.systemPrompt(name) }] },
        contents: history.map((h) => ({ role: h.role, parts: [{ text: h.text }] })),
        generationConfig: { temperature: 0.8, maxOutputTokens: 1024 },
      }),
    });
    if (r.status === 404 || r.status === 400) continue;
    if (!r.ok) { console.warn("gemini error", r.status); return ""; }
    const j = await r.json();
    return ((j.candidates && j.candidates[0] && j.candidates[0].content && j.candidates[0].content.parts) || [])
      .map((p) => p.text || "").join("").replace(/[*#>`]/g, "").trim();
  }
  return "";
}

/** 家屬推播：critical 用高優先度與「緊急」通知頻道（跟 Firebase 版一樣）。 */
function sendPush(env, tokens, msg, fetchFn, onDead) {
  const critical = msg.level === "critical";
  const data = Object.fromEntries(Object.entries(msg.data || {}).map(([k, v]) => [k, String(v)]));
  return fcmSend(env, tokens.map((token) => ({
    token,
    notification: { title: msg.title, body: msg.body },
    data,
    android: { priority: "HIGH", notification: { channel_id: critical ? "neara_critical" : msg.level === "call" ? "neara_call" : "neara_info", sound: "default" } },
    apns: { headers: { "apns-priority": "10" }, payload: { aps: { sound: critical ? { critical: 1, name: "default", volume: 1 } : "default" } } },
  })), fetchFn, onDead);
}

/** 叫醒機器人（視訊來電）：只帶資料、高優先，由機器人 App 自己響鈴。 */
async function sendRobotPush(env, token, data, fetchFn) {
  try { return (await fcmSend(env, [{ token, data, android: { priority: "HIGH", ttl: "45s" } }], fetchFn)) > 0; } catch (e) { console.warn("robot push failed", e.message); return false; }
}

/** 傳 LINE：回傳 { ok, status, body }（失敗原因交給 handlers 翻成中文）。 */
async function sendLine(env, to, text, fetchFn) {
  if (!env.LINE_CHANNEL_TOKEN) return { ok: false, status: 0, body: "no token" };
  try {
    const r = await fetchFn("https://api.line.me/v2/bot/message/push", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${env.LINE_CHANNEL_TOKEN}` },
      body: JSON.stringify({ to, messages: [{ type: "text", text: text.slice(0, 4900) }] }),
    });
    if (r.ok) return { ok: true, status: r.status };
    const body = await r.text();
    console.warn("LINE push failed", r.status, body);
    return { ok: false, status: r.status, body };
  } catch (e) { console.warn("LINE push failed", e.message); return { ok: false, status: 0, body: e.message }; }
}

// ---------------------------------------------------------------- HTTP
const json = (obj, status = 200, extra = {}) => new Response(JSON.stringify(obj), { status, headers: { "Content-Type": "application/json; charset=utf-8", ...extra } });

/** 守護中心網頁在瀏覽器裡呼叫，要允許跨網域（CORS）；只開放自家網域。 */
function corsHeaders(req, env) {
  const origin = req.headers.get("origin") || "";
  const allowed = String(env.ALLOWED_ORIGINS || "").split(",").map((s) => s.trim()).filter(Boolean);
  if (!allowed.includes(origin)) return {};
  return { "Access-Control-Allow-Origin": origin, "Access-Control-Allow-Headers": "authorization, content-type", "Access-Control-Allow-Methods": "POST, OPTIONS", Vary: "Origin" };
}

function errorResponse(e, cors = {}) {
  const status = e instanceof H.HttpError ? e.status : 500;
  if (status === 500) console.error(e && e.stack || e);
  return json({ ok: false, error: status === 500 ? "伺服器錯誤" : e.message }, status, cors);
}

async function handleApp(req, env, name, fetchFn) {
  const cors = corsHeaders(req, env);
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: cors });
  if (req.method !== "POST" || !Object.hasOwn(APP_ACTIONS, name)) return json({ ok: false, error: "沒有這個動作" }, 404, cors);
  try {
    const auth = req.headers.get("authorization") || "";
    const uid = auth.startsWith("Bearer ") ? await verifyIdToken(auth.slice(7), serviceAccount(env).projectId, fetchFn) : null;
    if (!uid) throw new H.HttpError(401, "請先登入");
    const data = await req.json().catch(() => ({}));
    const result = await APP_ACTIONS[name](makeDeps(env, fetchFn), uid, data && typeof data === "object" ? data : {});
    return json(result === undefined ? null : result, 200, cors);
  } catch (e) {
    return errorResponse(e, cors);
  }
}

async function handleDevice(req, env, url, fetchFn) {
  try {
    const text = await req.text();
    let body = {};
    if (text) { try { body = JSON.parse(text); } catch { throw new H.HttpError(400, "內容不是 JSON"); } }
    const headers = Object.fromEntries([...req.headers].map(([k, v]) => [k.toLowerCase(), v]));
    return json(await H.route(makeDeps(env, fetchFn), { method: req.method, path: url.pathname, headers, body }));
  } catch (e) {
    return errorResponse(e);
  }
}

async function handleLine(req, env, fetchFn) {
  const raw = await req.text();
  if (!env.LINE_CHANNEL_SECRET || !C.verifyLineSignature(raw, req.headers.get("x-line-signature"), env.LINE_CHANNEL_SECRET)) return new Response(null, { status: 401 });
  let events = [];
  try { events = JSON.parse(raw).events; } catch { /* 空的驗證請求 */ }
  const replies = await H.lineWebhook(makeDeps(env, fetchFn), events);
  for (const r of replies) {
    await fetchFn("https://api.line.me/v2/bot/message/reply", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${env.LINE_CHANNEL_TOKEN}` },
      body: JSON.stringify({ replyToken: r.replyToken, messages: [{ type: "text", text: r.text }] }),
    });
  }
  return new Response(null, { status: 200 });
}

/** 只回報每個金鑰「有沒有設」，不回傳內容。 */
const secretStatus = (env) => Object.fromEntries(
  ["FIREBASE_SA", "GEMINI_KEY", "LINE_CHANNEL_TOKEN", "LINE_CHANNEL_SECRET", "AGORA_APP_ID", "AGORA_APP_CERT", "CWA_KEY", "CHAT_SHEET_ID"].map((k) => [k, !!env[k]]));

export async function handle(req, env, fetchFn = fetch) {
  const url = new URL(req.url);
  const p = url.pathname.replace(/\/+$/, "");
  if (p.startsWith("/api/device/")) return handleDevice(req, env, url, fetchFn);
  const m = /^\/api\/app\/([A-Za-z]+)$/.exec(p);
  if (m) return handleApp(req, env, m[1], fetchFn);
  if (p === "/line/webhook" && req.method === "POST") return handleLine(req, env, fetchFn);
  if (p === "" || p === "/health") {
    // ?deep=1：順便確認服務帳戶金鑰能不能讀資料庫（讀一筆不存在的資料，不會寫入任何東西）
    if (url.searchParams.get("deep") !== "1") return json({ ok: true, service: "neara" });
    try {
      await makeDeps(env, fetchFn).db.collection("_health").doc("ping").get();
      // 服務帳戶的 Email（不是金鑰）：分享試算表時要用；試算表有設就順便檢查能不能寫
      const extra = { serviceAccount: serviceAccount(env).email };
      if (env.CHAT_SHEET_ID) extra.chatSheet = await sheetCheck(env, env.CHAT_SHEET_ID, fetchFn);
      // 即時語音：試換一張臨時通行證（不會開始對話、不花錢），看金鑰和模型能不能用
      if (env.GEMINI_KEY) extra.live = await liveCheck(env, fetchFn);
      return json({ ok: true, service: "neara", firestore: "ok", secrets: secretStatus(env), ...extra });
    } catch (e) {
      console.error("health", e && e.message);
      return json({ ok: false, service: "neara", firestore: "連不上資料庫：服務帳戶金鑰（FIREBASE_SA）沒設或不對", secrets: secretStatus(env) }, 503);
    }
  }
  return json({ ok: false, error: "沒有這個路徑" }, 404);
}

async function liveCheck(env, fetchFn) {
  const models = env.LIVE_MODEL ? [env.LIVE_MODEL, ...A.LIVE_MODELS] : A.LIVE_MODELS;
  let last = "";
  for (const model of models) {
    try {
      await liveToken(env, A.liveSetup({ model, name: "測試", ctx: { now: A.taipeiNow(Date.now()), contacts: [], reminders: [] }, voice: "Aoede" }), fetchFn);
      return `ok（${model}）`;
    } catch (e) { last = `${model}：${e.message}`; }
  }
  return `不能用：${last}`.slice(0, 300);
}

// ---------------------------------------------------------------- 排程
// 只用一個「每分鐘」排程（免費方案整個帳號的排程數有上限，帳號裡還有別的 Worker），進來後再依時間分派：
//   每分鐘：沒人接手的警報通知下一位　每 5 分鐘：離線檢查
//   台灣時間 21:00–21:29：每晚摘要　　03:00–03:29：清除 90 天前的事件
// Workers 免費方案每次執行最多 50 個對外請求（讀寫資料庫、推播都算），所以大量工作拆成每分鐘一小批。
export const CRON = "* * * * *";
const DAILY_PER_RUN = 3;
const PURGE_PER_RUN = 4;

/** 這一分鐘要做哪些事（依台灣時間）。 */
export function jobsAt(now) {
  const t = new Date(now + 8 * 3600 * 1000); // 台灣 UTC+8，沒有日光節約
  const h = t.getUTCHours(), m = t.getUTCMinutes();
  return { escalate: true, offline: m % 5 === 0, daily: h === 21 && m < 30, purge: h === 3 && m < 30 };
}

export async function scheduled(env, fetchFn = fetch, now = Date.now(), jobs = jobsAt(now)) {
  const deps = makeDeps(env, fetchFn);
  deps.now = () => now;
  const out = {};
  // 各項工作分開 try，一項失敗不影響其他項
  const run = async (name, fn) => { try { out[name] = await fn(); } catch (e) { out[name] = "失敗"; console.error("cron", name, e && e.stack || e); } };
  if (jobs.escalate) await run("escalated", async () => {
    const due = (await deps.db.collectionGroup("incidents").where("escNextAt", "<=", now).limit(5).get()).docs;
    return H.escalateDue(deps, due);
  });
  if (jobs.offline) await run("offline", async () => {
    const stale = (await deps.db.collection("devices").where("offlineNotified", "==", false).where("lastSeen", "<", now - C.OFFLINE_MS).limit(5).get()).docs;
    return H.notifyOffline(deps, stale);
  });
  if (jobs.daily) await run("daily", async () => {
    const day = C.taipeiDayStart(now);
    const todo = (await deps.db.collection("devices").limit(500).get()).docs
      .filter((d) => (d.data().members || []).length && d.data().dailySummaryDay !== day).slice(0, DAILY_PER_RUN);
    const n = await H.dailySummary(deps, todo);
    for (const d of todo) await d.ref.update({ dailySummaryDay: day }); // 每台一天只發一次
    return n;
  });
  if (jobs.purge) await run("purged", () =>
    H.purgeExpired(deps,
      async (cutoff) => (await deps.db.collectionGroup("incidents").where("start", "<", cutoff).limit(PURGE_PER_RUN).get()).docs,
      async (cutoff) => (await deps.db.collectionGroup("chats").where("t", "<", cutoff).limit(20).get()).docs));
  return out;
}

export default {
  fetch: (req, env) => handle(req, env),
  async scheduled(event, env, ctx) {
    ctx.waitUntil(scheduled(env, fetch, event.scheduledTime || Date.now()).then((r) => console.log("cron", event.cron, JSON.stringify(r)), (e) => console.error("cron", event.cron, e && e.stack || e)));
  },
};
