"use strict";
/**
 * Neara 雲端後端（Firebase Cloud Functions v2，區域 asia-east1 台灣）。
 * 業務邏輯在 lib/handlers.js；這裡只負責接上 Firebase 服務。
 *
 * 需要的 secrets（firebase functions:secrets:set 名稱）：
 *   GEMINI_KEY           AI 聊天（金鑰只放在後端）
 *   LINE_CHANNEL_TOKEN   LINE 官方帳號 Messaging API 的 channel access token
 *   LINE_CHANNEL_SECRET  LINE webhook 簽章驗證
 * 選用（環境變數 CWA_KEY）：中央氣象署開放資料金鑰，機器人回答天氣用；沒設就回答「天氣功能還沒設定好」。
 */
const { onRequest, onCall, HttpsError } = require("firebase-functions/v2/https");
const { onDocumentWritten } = require("firebase-functions/v2/firestore");
const { onSchedule } = require("firebase-functions/v2/scheduler");
const { setGlobalOptions, logger } = require("firebase-functions/v2");
const { defineSecret } = require("firebase-functions/params");
const admin = require("firebase-admin");
const H = require("./lib/handlers");
const C = require("./lib/core");
const A = require("./lib/assistant");

admin.initializeApp();
setGlobalOptions({ region: "asia-east1", maxInstances: 20 });

const GEMINI_KEY = defineSecret("GEMINI_KEY");
const LINE_TOKEN = defineSecret("LINE_CHANNEL_TOKEN");
const LINE_SECRET = defineSecret("LINE_CHANNEL_SECRET");
const AGORA_APP_ID = defineSecret("AGORA_APP_ID");      // 視訊通話（Agora 主控台 → 專案 → App ID）
const AGORA_APP_CERT = defineSecret("AGORA_APP_CERT");  // App Certificate（只放後端）

function deps() {
  return {
    db: admin.firestore(),
    now: () => Date.now(),
    chat: (name, history, ctx) => ctx ? A.geminiAssist({ key: GEMINI_KEY.value(), fetchFn: fetch, name, history, ctx }) : geminiChat(name, history),
    weather: (city, day, now) => A.weatherText({ key: process.env.CWA_KEY, fetchFn: fetch, city, day, now }),
    vision: (prompt, images) => require("./lib/fallcause").geminiVision({ key: GEMINI_KEY.value(), fetchFn: fetch, prompt, images }),
    sendPush,
    sendLine,
    deleteAuthUser: (uid) => admin.auth().deleteUser(uid),
    sendRobotPush,
    get agora() { try { return { appId: AGORA_APP_ID.value(), cert: AGORA_APP_CERT.value() }; } catch { return null; } },
  };
}

async function geminiChat(name, history) {
  const key = GEMINI_KEY.value();
  if (!key) return "";
  for (const model of ["gemini-flash-lite-latest", "gemini-flash-latest"]) {
    const r = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-goog-api-key": key },
      body: JSON.stringify({
        systemInstruction: { parts: [{ text: C.systemPrompt(name) }] },
        contents: history.map((h) => ({ role: h.role, parts: [{ text: h.text }] })),
        generationConfig: { temperature: 0.8, maxOutputTokens: 1024 },
      }),
    });
    if (r.status === 404 || r.status === 400) continue;
    if (!r.ok) { logger.warn("gemini error", r.status); return ""; }
    const j = await r.json();
    return ((j.candidates && j.candidates[0] && j.candidates[0].content && j.candidates[0].content.parts) || [])
      .map((p) => p.text || "").join("").replace(/[*#>`]/g, "").trim();
  }
  return "";
}

/** FCM 推播：critical 用高優先度與「緊急」通知頻道（家屬 App 會建立 neara_critical 頻道）。 */
async function sendPush(tokens, msg, onDead) {
  const critical = msg.level === "critical";
  const res = await admin.messaging().sendEachForMulticast({
    tokens,
    notification: { title: msg.title, body: msg.body },
    data: Object.fromEntries(Object.entries(msg.data || {}).map(([k, v]) => [k, String(v)])),
    android: { priority: "high", notification: { channelId: critical ? "neara_critical" : msg.level === "call" ? "neara_call" : "neara_info", sound: "default" } },
    apns: { headers: { "apns-priority": "10" }, payload: { aps: { sound: critical ? { critical: 1, name: "default", volume: 1 } : "default" } } },
  });
  // 失效的代碼（App 被刪、舊裝置）回報給呼叫的人刪掉
  if (onDead) res.responses.forEach((r, i) => {
    const code = r.error && r.error.code;
    if (code === "messaging/registration-token-not-registered" || code === "messaging/invalid-registration-token") onDead(tokens[i]);
  });
  return res.successCount;
}

/** 叫醒機器人（視訊來電）：只帶資料、高優先，不顯示系統通知，由機器人 App 自己響鈴。 */
async function sendRobotPush(token, data) {
  try {
    await admin.messaging().send({ token, data, android: { priority: "high", ttl: 45 * 1000 } });
    return true;
  } catch (e) { logger.warn("robot push failed", e.message); return false; }
}

async function sendLine(to, text) {
  const token = LINE_TOKEN.value();
  if (!token) return { ok: false, status: 0, body: "no token" };
  try {
    const r = await fetch("https://api.line.me/v2/bot/message/push", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
      body: JSON.stringify({ to, messages: [{ type: "text", text: text.slice(0, 4900) }] }),
    });
    if (r.ok) return { ok: true, status: r.status };
    const body = await r.text();
    logger.warn("LINE push failed", r.status, body);
    return { ok: false, status: r.status, body };
  } catch (e) { logger.warn("LINE push failed", e.message); return { ok: false, status: 0, body: e.message }; }
}

const asHttps = (e) => {
  if (e instanceof H.HttpError) {
    const code = { 400: "invalid-argument", 401: "unauthenticated", 403: "permission-denied", 404: "not-found", 409: "already-exists", 410: "not-found", 429: "resource-exhausted", 503: "unavailable" }[e.status] || "internal";
    return new HttpsError(code, e.message);
  }
  logger.error(e);
  return new HttpsError("internal", "伺服器錯誤");
};

// ---- 機器人端 HTTPS API
exports.api = onRequest({ secrets: [GEMINI_KEY, AGORA_APP_ID, AGORA_APP_CERT], cors: false, timeoutSeconds: 60 }, async (req, res) => {
  try {
    res.json(await H.route(deps(), req));
  } catch (e) {
    const status = e instanceof H.HttpError ? e.status : 500;
    if (status === 500) logger.error(e);
    res.status(status).json({ ok: false, error: status === 500 ? "伺服器錯誤" : e.message });
  }
});

// ---- 家屬／守護中心（callable，需 Firebase 登入）
const callable = (fn, opts = {}) => onCall(opts, async (req) => {
  try { return await fn(deps(), req.auth && req.auth.uid, req.data || {}); } catch (e) { throw asHttps(e); }
});
exports.bindDevice = callable(H.bindDevice);
exports.resolveIncident = callable(H.resolveIncident);
exports.updateDeviceConfig = callable(H.updateDeviceConfig);
exports.updateReminders = callable(H.updateReminders);         // 家屬 App 新增／刪除提醒
exports.getAiRules = callable((d, uid) => H.getAiRules(d, uid)); // 守護中心「AI 規則」頁
exports.updateAiRules = callable(H.updateAiRules);
exports.createLineLinkCode = callable((d, uid) => H.createLineLinkCode(d, uid));
exports.createInviteCode = callable(H.createInviteCode);   // 邀請其他家人
exports.updateGuardians = callable(H.updateGuardians);     // 通知順序、稱謂、移除
exports.updateMyProfile = callable(H.updateMyProfile);     // 電話、名稱、通知偏好
exports.ackIncident = callable(H.ackIncident);             // 「我來處理」
exports.sendTestAlert = callable(H.sendTestAlert);
exports.demoFall = callable(H.demoFall); // 家屬 App「模擬跌倒（展示）」
exports.startVideoCall = callable(H.startVideoCall, { secrets: [AGORA_APP_ID, AGORA_APP_CERT] }); // 視訊通話
exports.endVideoCall = callable(H.endVideoCall);
exports.getFallStats = callable(H.getFallStats);
exports.sendTestPush = callable(H.sendTestPush); // 家屬 App「傳送測試通知」 // 家屬 App：本月跌倒原因統計
exports.answerRobotCall = callable(H.answerRobotCall, { secrets: [AGORA_APP_ID, AGORA_APP_CERT] }); // 接聽機器人打來的視訊
exports.deleteMyAccount = callable((d, uid) => H.deleteMyAccount(d, uid)); // 上架要求：App 內刪除帳號         // 新手引導：測試警報（只發給自己）

// ---- LINE webhook（在 LINE Developers 後台把 Webhook URL 設為這個函式的網址）
exports.lineWebhook = onRequest({ secrets: [LINE_TOKEN, LINE_SECRET] }, async (req, res) => {
  if (!C.verifyLineSignature(req.rawBody, req.get("x-line-signature"), LINE_SECRET.value())) { res.status(401).end(); return; }
  const replies = await H.lineWebhook(deps(), req.body && req.body.events);
  for (const r of replies) {
    await fetch("https://api.line.me/v2/bot/message/reply", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${LINE_TOKEN.value()}` },
      body: JSON.stringify({ replyToken: r.replyToken, messages: [{ type: "text", text: r.text }] }),
    });
  }
  res.status(200).end();
});

// ---- 事件新增或更新 → 通知家屬
exports.onIncidentWritten = onDocumentWritten({ document: "devices/{deviceId}/incidents/{incidentId}", secrets: [LINE_TOKEN] }, async (event) => {
  const before = event.data.before.exists ? event.data.before.data() : null;
  const after = event.data.after.exists ? event.data.after.data() : null;
  const r = await H.onIncidentWritten(deps(), event.params.deviceId, before, after);
  if (r) logger.info("notified", event.params.incidentId, r.msg.level, r.results);
});

// ---- 每分鐘：還沒人接手的警報，3 分鐘到了就通知下一位家人
exports.escalate = onSchedule({ schedule: "every 1 minutes", timeZone: "Asia/Taipei", secrets: [LINE_TOKEN] }, async () => {
  const due = (await admin.firestore().collectionGroup("incidents").where("escNextAt", "<=", Date.now()).limit(200).get()).docs;
  const n = await H.escalateDue(deps(), due);
  if (n) logger.info("escalated", n);
});

// ---- 每 5 分鐘：機器人離線超過 30 分鐘就通知家人（只通知一次）
exports.offlineCheck = onSchedule({ schedule: "every 5 minutes", timeZone: "Asia/Taipei", secrets: [LINE_TOKEN] }, async () => {
  const stale = (await admin.firestore().collection("devices").where("offlineNotified", "==", false).where("lastSeen", "<", Date.now() - C.OFFLINE_MS).limit(500).get()).docs;
  const n = await H.notifyOffline(deps(), stale);
  if (n) logger.info("offline notified", n);
});

// ---- 每晚 9 點：平安摘要（家人自己在 App 開啟）
exports.dailySummary = onSchedule({ schedule: "0 21 * * *", timeZone: "Asia/Taipei", secrets: [LINE_TOKEN] }, async () => {
  const devices = (await admin.firestore().collection("devices").limit(2000).get()).docs;
  logger.info("daily summaries", await H.dailySummary(deps(), devices));
});

// ---- 每天凌晨 3 點清除超過保存期限的事件
exports.purgeExpired = onSchedule({ schedule: "0 3 * * *", timeZone: "Asia/Taipei" }, async () => {
  const n = await H.purgeExpired(deps(), async (cutoff) =>
    (await admin.firestore().collectionGroup("incidents").where("start", "<", cutoff).limit(500).get()).docs,
  async (cutoff) => (await admin.firestore().collectionGroup("chats").where("t", "<", cutoff).limit(500).get()).docs);
  logger.info("purged incidents", n);
});
