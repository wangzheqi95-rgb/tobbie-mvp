"use strict";
/**
 * 業務邏輯。所有外部服務（Firestore、Storage、推播、LINE、AI）都由 deps 注入，
 * 正式環境由 index.js 接上 Firebase，測試時接上記憶體假物件。
 *
 * deps = { db, now(), chat(name, history, ctx) → { text, call } 或字串, weather(city, day, now), sendPush(tokens, msg), sendLine(lineUserId, text), ... }
 *
 * 照片與骨架細節存在 Firestore 的子集合 incidents/{id}/files（免費方案不能用 Storage）：
 *   files/snapshot  { jpeg: bytes }               跌倒當下一張照片（機器人已縮到 640px）
 *   files/detail_0… { part: 字串 }                 完整事件 JSON，切成多段（單筆資料上限 1MB）
 * 事件本身記 hasSnapshot、detailParts，讀的人照段數拼回來。
 */
const C = require("./core");
const A = require("./assistant");
const FC = require("./fallcause");

class HttpError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

const DETAIL_CHUNK = 300_000; // 每段 30 萬字（全中文也不超過 1MB）
const MAX_SNAPSHOT = 900 * 1024;

/** 把完整事件 JSON 切段存起來；段數變少時把多出來的舊段刪掉。回傳段數。 */
async function saveDetail(iref, full, oldParts = 0) {
  const text = JSON.stringify(full);
  const n = Math.max(1, Math.ceil(text.length / DETAIL_CHUNK));
  for (let i = 0; i < n; i++) await iref.collection("files").doc(`detail_${i}`).set({ part: text.slice(i * DETAIL_CHUNK, (i + 1) * DETAIL_CHUNK) });
  for (let i = n; i < oldParts; i++) await iref.collection("files").doc(`detail_${i}`).delete();
  return n;
}

// ------------------------------------------------------------------ 機器人端 HTTPS API
async function authDevice(deps, header) {
  const a = C.parseDeviceAuth(header);
  if (!a) throw new HttpError(401, "缺少或格式錯誤的裝置驗證");
  const snap = await deps.db.collection("devices").doc(a.deviceId).get();
  if (!snap.exists || !C.safeEqual(snap.data().keyHash, C.sha256(a.deviceKey))) throw new HttpError(401, "裝置驗證失敗");
  return { id: a.deviceId, ref: snap.ref, data: snap.data() };
}

async function issuePairingCode(deps, deviceId) {
  for (let i = 0; i < 5; i++) {
    const code = C.newPairingCode();
    const ref = deps.db.collection("pairingCodes").doc(code);
    const s = await ref.get();
    if (s.exists && s.data().expiresAt > deps.now()) continue; // 撞號就重抽
    const expiresAt = deps.now() + C.PAIRING_TTL_MS;
    await ref.set({ deviceId, expiresAt });
    return { pairingCode: code, pairingExpiresAt: expiresAt };
  }
  throw new HttpError(503, "暫時無法產生配對碼，請稍後再試");
}

async function register(deps, body) {
  const deviceId = String(body && body.deviceId || "");
  if (!/^[A-Za-z0-9-]{8,64}$/.test(deviceId)) throw new HttpError(400, "deviceId 格式錯誤");
  const ref = deps.db.collection("devices").doc(deviceId);
  if ((await ref.get()).exists) throw new HttpError(409, "此裝置已註冊；如需重設請由管理員處理");
  const deviceKey = C.newDeviceKey();
  await ref.set({
    keyHash: C.sha256(deviceKey), model: String(body.model || "").slice(0, 80), appVersion: String(body.appVersion || "").slice(0, 20),
    members: [], guardianOrder: [], relations: {}, plan: "trial", integrations: {}, offlineNotified: false,
    elderName: "", profile: "", settings: {}, state: "NEW", createdAt: deps.now(), lastSeen: deps.now(),
  });
  return { deviceKey, ...(await issuePairingCode(deps, deviceId)) };
}

const configOf = (d) => ({
  elderName: d.elderName || "", profile: d.profile || "", settings: d.settings || {},
  // 家屬在 App 設定的（沒設過就不帶，機器人沿用自己設定頁的）
  ...(d.city ? { city: d.city } : {}),
  ...(d.robotName ? { robotName: d.robotName } : {}),
  // 提醒：雲端同一份（還沒有這個欄位＝舊機器人，機器人會把手機上的提醒傳上來）
  ...(Array.isArray(d.reminders) ? { reminders: d.reminders } : {}),
  chatLog: !!(d.chatLog && d.chatLog.enabled),
  // 人臉辨識：家屬同意了才能在機器人上登記臉；people＝可以登記的名字（長輩＋家人）
  faceRecognition: !!(d.faceRecognition && d.faceRecognition.enabled),
  people: [d.elderName || "長輩", ...Object.values(d.memberNames || {})].filter((x, i, a) => x && a.indexOf(x) === i).slice(0, 12),
});

/**
 * 這台機器人的家人（依監護人順序）：名字、稱謂、電話、有沒有綁 LINE、要不要警報時自動來電。
 * 給撥號清單、來電辨認、聊天時「打給女兒」「傳 LINE 給兒子」用。
 */
async function contactsOf(deps, device) {
  const list = [];
  for (const uid of C.guardianOrder(device)) {
    const u = await deps.db.collection("users").doc(uid).get();
    if (!u.exists) continue;
    const relation = (device.relations || {})[uid] || "家人";
    list.push({
      uid, name: u.data().displayName || relation, relation,
      phone: C.normalizePhone(u.data().phone) || "", hasLine: !!u.data().lineUserId, autoCall: C.prefsOf(u.data()).autoCall,
      hasApp: (u.data().fcmTokens || []).length > 0, // 有裝家屬 App（收得到推播）＝機器人可以打視訊給他
    });
  }
  return list;
}

/** 機器人自動撥號清單：依監護人順序，只放有填電話、且沒關掉「緊急時自動來電」的人。 */
const callListFrom = (contacts) => contacts.filter((c) => c.phone && c.autoCall).map((c) => ({ name: c.name, phone: c.phone }));
async function callListOf(deps, device) { return callListFrom(await contactsOf(deps, device)); }

async function heartbeat(deps, dev, body) {
  const patch = {
    lastSeen: deps.now(), offlineNotified: false, state: String(body.state || "").slice(0, 20),
    chassis: String(body.chassis || "").slice(0, 40), appVersion: String(body.appVersion || "").slice(0, 20),
  };
  // 長輩現在在做什麼（家屬 App 首頁「現在：坐著」）
  if (C.ACTIVITIES.includes(body.activity)) { patch.activity = body.activity; patch.activityAt = deps.now(); }
  // 長輩上次跟機器人說話的時間（家屬 App 首頁「上次聊天」）
  if (Number.isFinite(body.lastTalkAt) && body.lastTalkAt <= deps.now() + 60000) patch.lastTalkAt = body.lastTalkAt;
  // 機器人的推播 token（視訊來電響鈴用）
  if (typeof body.fcmToken === "string" && body.fcmToken.length < 4096) patch.fcmToken = body.fcmToken;
  // 智慧裝置連線狀態（目前：Health Connect 手錶）
  if (body.integrations && typeof body.integrations === "object") {
    const hc = body.integrations.healthConnect;
    if (typeof hc === "string") patch["integrations"] = { ...(dev.data.integrations || {}), healthConnect: { ...((dev.data.integrations || {}).healthConnect || {}), status: hc.slice(0, 30) } };
  }
  await dev.ref.update(patch);
  // 一小時內被「遠端結案」的事件 → 機器人停止警報；被家人按「我來處理」的 → 機器人告訴長輩誰要來
  const since = deps.now() - 3600 * 1000;
  const resolved = await dev.ref.collection("incidents").where("resolved", ">", since).get();
  const acked = await dev.ref.collection("incidents").where("ackAt", ">", since).get();
  return {
    ok: true,
    paired: (dev.data.members || []).length > 0,
    incomingCall: await ringingCall(deps, dev),
    // 家屬 App「模擬跌倒（展示）」：推播沒送到時的備援，機器人用 demoFallAt 去重
    demoFallAt: dev.data.demoFallAt && deps.now() - dev.data.demoFallAt <= C.DEMO_FALL_TTL_MS ? dev.data.demoFallAt : null,
    config: await (async () => {
      const contacts = await contactsOf(deps, dev.data);
      // contacts：有電話的家人，機器人用來辨認來電是誰（陌生號碼會提醒小心詐騙）
      return { ...configOf(dev.data), callList: callListFrom(contacts), contacts: contacts.filter((c) => c.phone).map((c) => ({ name: c.name, relation: c.relation, phone: c.phone })) };
    })(),
    resolvedIncidents: resolved.docs.map((d) => d.id),
    ackedIncidents: acked.docs.map((d) => ({ id: d.id, by: d.data().ackByName || "家人" })),
  };
}

/**
 * 機器人上傳每小時活動摘要。存在 devices/{id}/activity/{台灣日期 yyyy-mm-dd}，
 * hours 以「當天第幾點」為鍵：{ "9": { SITTING: 30, ABSENT: 30 } }。一天一份文件，每小時一次寫入（免費額度夠用）。
 */
async function postActivity(deps, dev, body) {
  const hours = Array.isArray(body.hours) ? body.hours.slice(0, 48) : [];
  const byDay = {};
  for (const h of hours) {
    const start = Number(h && h.hourStart);
    if (!Number.isFinite(start) || start % 3600_000 !== 0 || start > deps.now() || start < deps.now() - 3 * 86_400_000) continue;
    const minutes = {};
    for (const [k, v] of Object.entries((h && h.minutes) || {})) {
      const n = Math.round(Number(v));
      if (C.ACTIVITIES.includes(k) && n > 0 && n <= 60) minutes[k] = n;
    }
    const local = new Date(start + 8 * 3600_000); // 台灣時間
    const day = local.toISOString().slice(0, 10);
    (byDay[day] = byDay[day] || {})[String(local.getUTCHours())] = minutes;
  }
  for (const [day, hrs] of Object.entries(byDay)) {
    await dev.ref.collection("activity").doc(day).set({ day, hours: hrs, updatedAt: deps.now() }, { merge: true });
  }
  return { ok: true, days: Object.keys(byDay).length };
}

/** 機器人主動關心的結果（久坐沒回應、很久沒看到）→ 一般通知家人；同一種 6 小時內只發一次。 */
async function postNotice(deps, dev, body) {
  const kind = String(body.kind || "");
  if (!C.NOTICE_KINDS[kind]) throw new HttpError(400, "kind 不合法");
  const last = ((dev.data.noticeAt || {})[kind]) || 0;
  if (deps.now() - last < C.NOTICE_GAP_MS) return { ok: true, skipped: "6 小時內已通知過" };
  const d = dev.data;
  const to = await usersWithPref(deps, C.guardianOrder(d), "care");
  const text = String(body.text || "").slice(0, 200) || `${d.elderName || "長輩"}：${C.NOTICE_KINDS[kind]}`;
  const r = await notifyUsers(deps, to, { level: "info", title: `機器人關心：${d.elderName || "長輩"}${C.NOTICE_KINDS[kind]}`, body: text }, { deviceId: dev.id, kind });
  await dev.ref.update({ noticeAt: { ...(d.noticeAt || {}), [kind]: deps.now() } });
  return { ok: true, notified: r.users };
}

/**
 * 警報中的新消息（長輩說沒事、機器人幫忙叫了救護車）：馬上通知這次事件已經通知過的家人＋守護中心名單上的家人。
 * 同一個事件、同一種消息 1 分鐘內只發一次。內容也記進事件的通知紀錄。
 */
const ALERT_UPDATES = { elderOk: "說自己沒事了（警報還沒解除）", ambulance: "要叫救護車，機器人正在撥 119" };
async function postIncidentUpdate(deps, dev, incidentId, body) {
  const kind = String(body.kind || "");
  if (!ALERT_UPDATES[kind]) throw new HttpError(400, "kind 不合法");
  const iref = dev.ref.collection("incidents").doc(incidentId);
  const snap = await iref.get();
  if (!snap.exists) throw new HttpError(404, "找不到事件");
  const inc = snap.data();
  if (inc.test) return { ok: true, skipped: "測試事件不通知" };
  const last = ((inc.updateAt || {})[kind]) || 0;
  if (deps.now() - last < 60 * 1000) return { ok: true, skipped: "1 分鐘內已通知過" };
  const d = dev.data;
  const elder = d.elderName || "長輩";
  const said = String(body.text || "").slice(0, 100);
  const msg = { level: kind === "ambulance" ? "critical" : "info", title: `${elder}${ALERT_UPDATES[kind]}`, body: said ? `${elder}說：「${said}」` : "請打開 App 查看。" };
  const to = C.guardianOrder(d);
  const results = await notifyUsers(deps, to, msg, { deviceId: dev.id, incidentId });
  await iref.set({ updateAt: { ...(inc.updateAt || {}), [kind]: deps.now() } }, { merge: true });
  await logNotification(deps, dev.id, incidentId, msg, { to, results });
  return { ok: true, notified: results.users };
}

/**
 * 跌倒原因：機器人送來骨架線索＋跌倒前後幾張小圖（base64 JPEG，最多 6 張），交給 Gemini 看環境。
 * 圖片不保存；推測存在事件的 cause 欄位（事件報告「可能原因」、每月統計用）。
 */
async function postFallCause(deps, dev, incidentId, body) {
  const cues = FC.cleanCues(body.cues);
  if (!cues) throw new HttpError(400, "缺少骨架線索");
  const iref = dev.ref.collection("incidents").doc(incidentId);
  if (!(await iref.get()).exists) throw new HttpError(404, "找不到事件");
  const images = (Array.isArray(body.images) ? body.images : []).filter((b) => typeof b === "string" && b.length < 400_000).slice(0, 6);
  let ai = null;
  if (images.length && deps.vision) {
    try { ai = await deps.vision(FC.causePrompt(cues), images); } catch (e) { console.warn("fall cause vision failed", e.message); }
  }
  const cause = FC.normalize(ai, cues, deps.now());
  await iref.set({ cause }, { merge: true });
  return { ok: true, cause };
}

/** 家屬 App：這個月的跌倒原因統計＋改善建議。 */
async function getFallStats(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  const s = await dev.ref.collection("incidents").get();
  return FC.monthlyStats(s.docs.map((d) => ({ id: d.id, ...d.data() })), deps.now());
}

/** 機器人上傳 Health Connect 讀到的手錶資料（心率樣本、今天步數）。 */
async function postHealth(deps, dev, body) {
  const ref = dev.ref.collection("health").doc("latest");
  const cur = await ref.get();
  const old = cur.exists ? cur.data() : {};
  const hr = C.mergeHeartRate(old.hr, Array.isArray(body.hr) ? body.hr.slice(0, 500) : [], deps.now());
  const doc = { hr, updatedAt: deps.now() };
  if (Number.isFinite(body.stepsToday)) { doc.stepsToday = Math.max(0, Math.round(body.stepsToday)); doc.stepsDay = C.taipeiDayStart(deps.now()); }
  await ref.set(doc, { merge: true });
  const integrations = dev.data.integrations || {};
  await dev.ref.update({ integrations: { ...integrations, healthConnect: { ...(integrations.healthConnect || {}), status: "OK", lastSync: deps.now() } } });
  return { ok: true, kept: hr.length };
}

async function vitalsFor(deps, dev, start) {
  const h = await dev.ref.collection("health").doc("latest").get();
  return h.exists ? C.vitalsAround(h.data().hr, start) : null;
}

async function postIncident(deps, dev, body) {
  const v = C.validateIncident(body, dev.id);
  if (v.errs.length) throw new HttpError(400, v.errs.join("；"));
  const ref = dev.ref.collection("incidents").doc(v.summary.id);
  let hasSnapshot = false;
  if (body.snapshotJpegBase64) {
    const buf = Buffer.from(String(body.snapshotJpegBase64), "base64");
    if (buf.length > MAX_SNAPSHOT) throw new HttpError(413, "照片太大");
    await ref.collection("files").doc("snapshot").set({ jpeg: buf });
    hasSnapshot = true;
  }
  const detailParts = await saveDetail(ref, v.full);
  const vitals = await vitalsFor(deps, dev, v.summary.start);
  // 最後才寫事件本身：家屬收到通知、打開事件時，照片和細節已經在了
  await ref.set({ ...v.summary, vitals, hasSnapshot, detailParts, elderName: dev.data.elderName || "", createdAt: deps.now(), updatedAt: deps.now() }, { merge: true });
  return { ok: true, id: v.summary.id };
}

async function patchIncident(deps, dev, id, body) {
  const ref = dev.ref.collection("incidents").doc(id);
  const snap = await ref.get();
  if (!snap.exists) throw new HttpError(404, "找不到這個事件");
  const v = C.validateIncident({ ...body, id }, dev.id);
  if (v.errs.length) throw new HttpError(400, v.errs.join("；"));
  const prev = snap.data();
  // 守護中心已結案的話，不讓機器人覆蓋結案資訊
  const summary = { ...v.summary };
  if (prev.resolved) { summary.resolved = prev.resolved; summary.resolvedBy = prev.resolvedBy; }
  const detailParts = await saveDetail(ref, v.full, prev.detailParts || 0);
  const vitals = await vitalsFor(deps, dev, summary.start); // 事件後的心率這時才收得到
  await ref.set({ ...summary, ...(vitals ? { vitals } : {}), detailParts, updatedAt: deps.now() }, { merge: true });
  return { ok: true };
}

/**
 * AI 聊天＋聽懂指令（第 4 批）。機器人送來：稱呼、對話、所在縣市、手機上的提醒。
 * 回傳 { reply, action? }：action 是要機器人做的事（打電話、傳 LINE 要先問長輩；提醒直接存在手機）。
 */
/** 聊天要用的資訊：長輩稱呼、家人、縣市、提醒、AI 規則、家人注意事項。一般聊天和即時語音共用。 */
async function chatContext(deps, dev, body) {
  const name = String(body.name || dev.data.elderName || "您").slice(0, 20);
  const contacts = await contactsOf(deps, dev.data);
  const city = A.normCity(body.city);
  const reminders = (Array.isArray(body.reminders) ? body.reminders.slice(0, 30) : [])
    .filter((r) => r && typeof r.text === "string")
    .map((r) => ({ text: r.text.slice(0, 30), hour: Number(r.hour) || 0, minute: Number(r.minute) || 0, repeat: r.repeat === "once" ? "once" : "daily", date: r.date || null }));
  const now = A.taipeiNow(deps.now());
  const ctx = {
    now, city, contacts: contacts.map((c) => ({ name: c.name, relation: c.relation, line: c.hasLine, phone: !!c.phone, app: !!c.hasApp })), reminders,
    rules: await aiRulesOf(deps), notes: String(dev.data.aiNotes || "").slice(0, C.AI_NOTES_MAX),
  };
  const weather = (day) => (deps.weather ? deps.weather(city, day, now) : Promise.resolve("天氣功能還沒設定好，請家人幫忙設定喔。"));
  return { name, contacts, city, now, ctx, weather };
}

async function chat(deps, dev, body) {
  const history = Array.isArray(body.history) ? body.history.slice(-12) : [];
  const { name, contacts, ctx, weather } = await chatContext(deps, dev, body);
  const out = await deps.chat(name, history.map((h) => ({ role: h.role === "user" ? "user" : "model", text: String(h.text || "").slice(0, 500) })), ctx);
  const r = typeof out === "string" ? { text: out, call: null } : (out || { text: "", call: null });
  const lastUser = [...history].reverse().find((h) => h && h.role === "user");
  const userText = lastUser ? String(lastUser.text || "") : "";
  if (!r.call) {
    if (r.text) await logChat(deps, dev, userText, r.text, null);
    return { reply: r.text || "" };
  }
  const res = await A.resolveCall(r.call, { contacts, text: r.text, weather });
  await logChat(deps, dev, userText, res.reply, res.action ? res.action.type : r.call.name);
  return { reply: res.reply, ...(res.action ? { action: res.action } : {}) };
}

// ------------------------------------------------------------------ 提醒（雲端同一份，家屬 App 和機器人共用）
const MAX_REMINDERS = 20;
/** 檢查一則提醒；不合格回傳 null。 */
function cleanReminder(r, now) {
  if (!r || typeof r !== "object") return null;
  const text = String(r.text || "").trim().slice(0, 30);
  const hour = Math.trunc(Number(r.hour)), minute = Math.trunc(Number(r.minute));
  if (!text || !(hour >= 0 && hour <= 23) || !(minute >= 0 && minute <= 59)) return null;
  const repeat = r.repeat === "once" ? "once" : "daily";
  const date = repeat === "once" && /^\d{4}-\d{2}-\d{2}$/.test(String(r.date || "")) ? r.date : null;
  if (repeat === "once" && !date) return null;
  const id = /^[A-Za-z0-9_-]{1,40}$/.test(String(r.id || "")) ? r.id : `r${now.toString(36)}${Math.random().toString(36).slice(2, 6)}`;
  return { id, text, hour, minute, repeat, date };
}
/** 套用一串操作：add（同 id 取代、同內容同時間不重複）、remove（照 id）、cancel（內容互相包含）。最多 20 則。 */
function applyReminderOps(list, ops, now) {
  let out = Array.isArray(list) ? list.slice() : [];
  for (const op of (Array.isArray(ops) ? ops : []).slice(0, 40)) {
    if (!op) continue;
    if (op.op === "add") {
      const r = cleanReminder(op.reminder, now);
      if (!r) continue;
      out = out.filter((x) => x.id !== r.id && !(x.text === r.text && x.hour === r.hour && x.minute === r.minute && x.repeat === r.repeat && x.date === r.date));
      out.push(r);
    } else if (op.op === "remove") {
      out = out.filter((x) => x.id !== op.id);
    } else if (op.op === "cancel") {
      const t = String(op.text || "").trim();
      if (t) out = out.filter((x) => !(x.text.includes(t) || t.includes(x.text)));
    }
  }
  return out.slice(-MAX_REMINDERS);
}
/** 機器人送來的提醒變動（長輩用說的新增、取消；沒網路時存著，連上再送）。 */
async function postReminders(deps, dev, body) {
  const fresh = await dev.ref.get();
  const reminders = applyReminderOps(fresh.data().reminders, body.ops, deps.now());
  await dev.ref.update({ reminders });
  return { reminders };
}
/** 家屬 App 新增或刪除提醒。data = { deviceId, add?: {text, hour, minute, repeat, date?}, remove?: id } */
async function updateReminders(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dref = deps.db.collection("devices").doc(String(data.deviceId || ""));
  const d = await dref.get();
  if (!d.exists || !C.canSeeDevice(user, d.data())) throw new HttpError(403, "沒有權限");
  const ops = [];
  if (data.add) {
    if (!cleanReminder(data.add, deps.now())) throw new HttpError(400, "提醒的內容或時間不對");
    ops.push({ op: "add", reminder: { ...data.add, id: undefined } });
  }
  if (data.remove) ops.push({ op: "remove", id: String(data.remove) });
  const reminders = applyReminderOps(d.data().reminders, ops, deps.now());
  await dref.update({ reminders });
  await audit(deps, uid, "updateReminders", { deviceId: dref.id, add: !!data.add, remove: !!data.remove });
  return { reminders };
}

// ------------------------------------------------------------------ AI 回答規則（守護中心網頁「AI 規則」頁）
const rulesCache = new WeakMap(); // 資料庫 → { rules, at }：同一個執行環境 60 秒內不重讀
/** 目前的團隊規則（資料庫 config/aiRules；沒設過就是預設）。 */
async function aiRulesOf(deps) {
  const c = rulesCache.get(deps.db);
  if (c && deps.now() - c.at >= 0 && deps.now() - c.at < 60_000) return c.rules;
  let rules = { ...C.DEFAULT_AI_RULES };
  try {
    const s = await deps.db.collection("config").doc("aiRules").get();
    if (s.exists) rules = { persona: s.data().persona || rules.persona, commands: s.data().commands || rules.commands };
  } catch (e) { console.warn("read aiRules failed", e.message); }
  rulesCache.set(deps.db, { rules, at: deps.now() });
  return rules;
}
/** 守護中心值班員、管理員看規則：目前的、預設的、固定安全規則、最近 20 次修改紀錄。 */
async function getAiRules(deps, uid) {
  const user = await userOf(deps, uid);
  if (!["guardian", "admin"].includes(user.role)) throw new HttpError(403, "沒有權限");
  const s = await deps.db.collection("config").doc("aiRules").get();
  const cur = s.exists ? s.data() : {};
  const hist = (await deps.db.collection("config").doc("aiRules").collection("history").get()).docs
    .map((d) => ({ id: d.id, ...d.data() })).sort((a, b) => b.at - a.at).slice(0, 20);
  return {
    persona: cur.persona || C.DEFAULT_AI_RULES.persona, commands: cur.commands || C.DEFAULT_AI_RULES.commands,
    updatedAt: cur.updatedAt || null, updatedByName: cur.updatedByName || null,
    defaults: C.DEFAULT_AI_RULES, safety: C.SAFETY_RULES, canEdit: user.role === "admin", history: hist,
  };
}
/** 管理員改規則：存目前的、另存一份修改紀錄（可以還原）；下一句話就生效。 */
async function updateAiRules(deps, uid, data) {
  const user = await userOf(deps, uid);
  if (user.role !== "admin") throw new HttpError(403, "只有管理員可以修改 AI 規則");
  const persona = String(data.persona || "").trim(), commands = String(data.commands || "").trim();
  if (!persona || !commands) throw new HttpError(400, "說話方式和指令規則都不能是空的");
  if (persona.length > C.AI_RULE_MAX || commands.length > C.AI_RULE_MAX) throw new HttpError(400, `每一段最多 ${C.AI_RULE_MAX} 字`);
  const rec = { persona, commands, updatedBy: uid, updatedByName: user.displayName || user.email || "管理員", updatedAt: deps.now() };
  const ref = deps.db.collection("config").doc("aiRules");
  await ref.set(rec);
  await ref.collection("history").doc().set({ persona, commands, by: uid, byName: rec.updatedByName, at: rec.updatedAt, note: String(data.note || "").slice(0, 100) });
  rulesCache.delete(deps.db); // 下一句話就用新規則
  await audit(deps, uid, "updateAiRules", { personaLength: persona.length, commandsLength: commands.length });
  return { ok: true };
}

// ------------------------------------------------------------------ 對話紀錄（家屬同意才記）
/**
 * 記下一輪對話：存在 devices/{id}/chats（家屬 App 看，90 天後刪除），也寫一列到團隊的 Google 試算表（找優化方向）。
 * 只記經過 AI 的對話；寫入失敗不影響聊天。
 */
async function logChat(deps, dev, user, reply, actionType) {
  if (!(dev.data.chatLog && dev.data.chatLog.enabled) || !user) return;
  const t = deps.now();
  try {
    await dev.ref.collection("chats").doc().set({ t, user: user.slice(0, 500), reply: reply.slice(0, 500), action: actionType || null });
  } catch (e) { console.warn("chat log failed", e.message); }
  if (deps.sheetAppend) {
    try {
      await deps.sheetAppend([A.taipeiNow(t).text.replace(/，農曆.*$/, ""), dev.data.elderName || "", dev.id.slice(-6), user, reply, actionType || ""]);
    } catch (e) { console.warn("sheet append failed", e.message); }
  }
}

// ------------------------------------------------------------------ 即時語音（Gemini Live）
/**
 * 開一段即時語音：後端用自己的 Gemini 金鑰換一張幾分鐘就過期、只能用一次的臨時通行證（ephemeral token），
 * 系統提示（AI 規則、家人注意事項、固定安全規則）和工具都鎖在通行證裡，機器人只拿得到通行證、改不了設定。
 * body.resume：接續上一段（Gemini 一段連線約 10 分鐘就要換）。
 */
async function liveSession(deps, dev, body) {
  if (!deps.liveToken) throw new HttpError(503, "即時語音還沒設定");
  const { name, ctx } = await chatContext(deps, dev, body);
  const voice = A.LIVE_VOICES[body.voice] ? body.voice : "Aoede";
  const handle = /^[A-Za-z0-9_\-.:/+=]{1,600}$/.test(String(body.resume || "")) ? body.resume : null;
  let lastErr = null;
  for (const model of deps.liveModels || A.LIVE_MODELS) {
    try {
      const reason = String(body.reason || "").slice(0, 60);
      const setup = body.mode === "confirm" ? A.liveConfirmSetup({ model, name, voice, reason }) // 跌倒詢問：只問狀況
        : body.mode === "alert" ? A.liveAlertSetup({ model, name, voice, reason, handle }) // 警報中陪伴
        : A.liveSetup({ model, name, ctx, voice, handle });
      const token = await deps.liveToken(setup);
      return { token, model, voice, url: LIVE_WS_URL };
    } catch (e) { lastErr = e; console.warn("live token failed", model, e.message); }
  }
  throw new HttpError(503, `即時語音暫時不能用：${lastErr ? lastErr.message : "沒有可用的模型"}`);
}
const LIVE_WS_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained";

/** 即時語音中 AI 呼叫功能（打電話、傳 LINE、提醒、天氣…）：回傳給 AI 的結果＋機器人要做的事。 */
async function liveTool(deps, dev, body) {
  const call = { name: String(body.name || ""), args: body.args && typeof body.args === "object" ? body.args : {} };
  const { contacts, weather } = await chatContext(deps, dev, body);
  return A.resolveLiveCall(call, { contacts, text: "", weather });
}

/** 即時語音的一輪對話（逐字稿）：有同意才記，規則跟一般聊天一樣。 */
async function liveLog(deps, dev, body) {
  const user = String(body.user || "").trim(), reply = String(body.reply || "").trim();
  if (user || reply) await logChat(deps, dev, user || "（沒聽清楚）", reply, body.action ? String(body.action).slice(0, 30) : null);
  return { ok: true };
}

/** 長輩說好之後，機器人把話傳到家人的 LINE（只能傳給這台機器人的家人，而且要有綁 LINE）。 */
async function lineMessage(deps, dev, body) {
  const to = String(body.to || "");
  const text = String(body.text || "").trim().slice(0, 200);
  if (!text) throw new HttpError(400, "沒有內容");
  if (!(dev.data.members || []).includes(to)) throw new HttpError(403, "不是這台機器人的家人");
  const u = await deps.db.collection("users").doc(to).get();
  if (!u.exists || !u.data().lineUserId) throw new HttpError(409, "這位家人還沒綁 LINE");
  const elder = dev.data.elderName || "長輩";
  await deps.sendLine(u.data().lineUserId, `【${elder}透過 Neara 機器人傳給您】\n${text}`);
  await audit(deps, `device:${dev.id}`, "robotLineMessage", { to, length: text.length });
  return { ok: true };
}

/** HTTPS 路由（不用 express，減少相依套件）。 */
async function route(deps, req) {
  const method = String(req.headers["x-http-method-override"] || req.method).toUpperCase();
  const path = String(req.path || "").replace(/\/+$/, "");
  const body = req.body && typeof req.body === "object" ? req.body : {};
  if (method === "POST" && path === "/api/device/register") return register(deps, body);
  const dev = await authDevice(deps, req.headers.authorization);
  if (method === "POST" && path === "/api/device/pairing-code") return issuePairingCode(deps, dev.id);
  if (method === "POST" && path === "/api/device/heartbeat") return heartbeat(deps, dev, body);
  if (method === "GET" && path === "/api/device/config") return configOf(dev.data);
  if (method === "POST" && path === "/api/device/incidents") return postIncident(deps, dev, body);
  const m = /^\/api\/device\/incidents\/([A-Za-z0-9_-]{6,80})$/.exec(path);
  if (method === "PATCH" && m) return patchIncident(deps, dev, m[1], body);
  if (method === "POST" && path === "/api/device/chat") return chat(deps, dev, body);
  if (method === "POST" && path === "/api/device/line-message") return lineMessage(deps, dev, body);
  if (method === "POST" && path === "/api/device/live-session") return liveSession(deps, dev, body);
  if (method === "POST" && path === "/api/device/live-tool") return liveTool(deps, dev, body);
  const um = /^\/api\/device\/incidents\/([A-Za-z0-9_-]{6,120})\/update$/.exec(path);
  if (method === "POST" && um) return postIncidentUpdate(deps, dev, um[1], body);
  const fm = /^\/api\/device\/incidents\/([A-Za-z0-9_-]{6,120})\/cause$/.exec(path);
  if (method === "POST" && fm) return postFallCause(deps, dev, fm[1], body);
  if (method === "POST" && path === "/api/device/live-log") return liveLog(deps, dev, body);
  if (method === "POST" && path === "/api/device/reminders") return postReminders(deps, dev, body);
  if (method === "POST" && path === "/api/device/health") return postHealth(deps, dev, body);
  if (method === "POST" && path === "/api/device/activity") return postActivity(deps, dev, body);
  if (method === "POST" && path === "/api/device/notice") return postNotice(deps, dev, body);
  if (method === "POST" && path === "/api/device/calls/outgoing") return robotStartCall(deps, dev, body);
  const cm = /^\/api\/device\/calls\/([A-Za-z0-9_-]{6,80})\/(answer|decline|end|status)$/.exec(path);
  if (method === "POST" && cm) return robotCall(deps, dev, cm[1], cm[2]);
  throw new HttpError(404, "沒有這個路徑");
}

// ------------------------------------------------------------------ 家屬／守護中心（callable，需登入）
async function userOf(deps, uid) {
  if (!uid) throw new HttpError(401, "請先登入");
  const s = await deps.db.collection("users").doc(uid).get();
  return { uid, role: "family", ...(s.exists ? s.data() : {}) };
}

async function audit(deps, uid, action, detail) {
  await deps.db.collection("auditLogs").doc().set({ uid, action, detail, at: deps.now() });
}

/** 家屬輸入機器人螢幕上的配對碼，把裝置綁到自己帳號。 */
async function bindDevice(deps, uid, data) {
  if (!uid) throw new HttpError(401, "請先登入");
  const code = String(data && data.code || "");
  if (!/^\d{6}$/.test(code)) throw new HttpError(400, "配對碼是 6 位數字");
  const cref = deps.db.collection("pairingCodes").doc(code);
  const c = await cref.get();
  if (!c.exists || c.data().expiresAt < deps.now()) throw new HttpError(404, "配對碼錯誤或已過期，請在機器人畫面上確認");
  const deviceId = c.data().deviceId;
  await cref.delete(); // 用過即失效
  const dref = deps.db.collection("devices").doc(deviceId);
  const d = (await dref.get()).data();
  const members = Array.from(new Set([...(d.members || []), uid]));
  const guardianOrder = Array.from(new Set([...C.guardianOrder(d), uid])); // 第一個綁的人＝主要監護人，之後的人排在後面
  const relation = C.RELATIONS.includes(data.relation) ? data.relation : "其他";
  const uref = deps.db.collection("users").doc(uid);
  const u = await uref.get();
  // 家人之間看不到彼此的使用者資料，所以把顯示名稱抄一份在裝置上（只給同一台的家人看）
  const memberNames = { ...(d.memberNames || {}), [uid]: (u.exists && u.data().displayName) || relation };
  await dref.update({ members, guardianOrder, relations: { ...(d.relations || {}), [uid]: relation }, memberNames });
  const devices = Array.from(new Set([...((u.exists && u.data().devices) || []), deviceId]));
  await uref.set({ devices, role: (u.exists && u.data().role) || "family" }, { merge: true });
  await audit(deps, uid, "bindDevice", { deviceId, invitedBy: c.data().invitedBy || null });
  return { deviceId, primary: guardianOrder[0] === uid };
}

async function deviceFor(deps, user, deviceId) {
  const dref = deps.db.collection("devices").doc(String(deviceId || ""));
  const d = await dref.get();
  if (!d.exists || !C.canSeeDevice(user, d.data())) throw new HttpError(403, "沒有權限");
  return { ref: dref, data: d.data() };
}

/** 已綁定的家人產生邀請碼，讓其他家人加入（用法跟機器人螢幕上的配對碼一樣）。 */
async function createInviteCode(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  for (let i = 0; i < 5; i++) {
    const code = C.newPairingCode();
    const ref = deps.db.collection("pairingCodes").doc(code);
    const s = await ref.get();
    if (s.exists && s.data().expiresAt > deps.now()) continue;
    const expiresAt = deps.now() + C.PAIRING_TTL_MS;
    await ref.set({ deviceId: dev.ref.id, expiresAt, invitedBy: uid });
    await audit(deps, uid, "createInviteCode", { deviceId: dev.ref.id });
    return { code, expiresAt };
  }
  throw new HttpError(503, "暫時無法產生邀請碼");
}

/**
 * 調整監護人：順序（只有主要監護人或守護中心能改）、稱謂、移除成員（主要監護人可移除別人；每個人都可以退出自己）。
 * data = { deviceId, order?: [uid…], relations?: {uid: 稱謂}, remove?: uid }
 */
async function updateGuardians(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  const d = dev.data;
  const current = C.guardianOrder(d);
  const isPrimary = current[0] === uid;
  const isStaff = user.role === "guardian" || user.role === "admin";
  let members = [...(d.members || [])];
  let order = current;
  const relations = { ...(d.relations || {}) };
  let memberNames = { ...(d.memberNames || {}) };

  if (data.remove) {
    const target = String(data.remove);
    if (!members.includes(target)) throw new HttpError(404, "這個人不在監護人名單裡");
    if (target !== uid && !isPrimary && !isStaff) throw new HttpError(403, "只有主要監護人可以移除其他家人");
    members = members.filter((m) => m !== target);
    order = order.filter((m) => m !== target);
    delete relations[target];
    memberNames = { ...memberNames }; delete memberNames[target];
    const uref = deps.db.collection("users").doc(target);
    const u = await uref.get();
    if (u.exists) await uref.set({ devices: (u.data().devices || []).filter((x) => x !== dev.ref.id) }, { merge: true });
  }
  if (Array.isArray(data.order)) {
    if (!isPrimary && !isStaff) throw new HttpError(403, "只有主要監護人可以調整通知順序");
    const o = data.order.map(String);
    if (o.length !== order.length || new Set(o).size !== o.length || !o.every((x) => order.includes(x))) throw new HttpError(400, "順序必須包含所有監護人，且不能重複");
    order = o;
  }
  if (data.relations && typeof data.relations === "object") {
    for (const [k, v] of Object.entries(data.relations)) {
      if (!members.includes(k)) continue;
      if (k !== uid && !isPrimary && !isStaff) throw new HttpError(403, "只能改自己的稱謂");
      if (C.RELATIONS.includes(v)) relations[k] = v;
    }
  }
  await dev.ref.update({ members, guardianOrder: order, relations, memberNames });
  await audit(deps, uid, "updateGuardians", { deviceId: dev.ref.id, remove: data.remove || null, reordered: Array.isArray(data.order) });
  return { ok: true, order };
}

/** 家屬改自己的電話、顯示名稱、通知偏好。緊急警報不能關。 */
async function updateMyProfile(deps, uid, data) {
  if (!uid) throw new HttpError(401, "請先登入");
  const patch = {};
  if (typeof data.displayName === "string") patch.displayName = data.displayName.trim().slice(0, 20);
  if (data.phone !== undefined) {
    if (data.phone === "" || data.phone === null) patch.phone = "";
    else { const p = C.normalizePhone(data.phone); if (!p) throw new HttpError(400, "電話格式不正確"); patch.phone = p; }
  }
  if (data.notifyPrefs && typeof data.notifyPrefs === "object") {
    const np = {};
    for (const k of Object.keys(C.DEFAULT_PREFS)) if (typeof data.notifyPrefs[k] === "boolean") np[k] = data.notifyPrefs[k];
    const u = await deps.db.collection("users").doc(uid).get();
    patch.notifyPrefs = { ...C.prefsOf(u.exists ? u.data() : {}), ...np };
  }
  await deps.db.collection("users").doc(uid).set(patch, { merge: true });
  if (patch.displayName) {
    const u = await deps.db.collection("users").doc(uid).get();
    for (const did of (u.data().devices || [])) {
      const dref = deps.db.collection("devices").doc(did);
      const ds = await dref.get();
      if (ds.exists && (ds.data().members || []).includes(uid)) await dref.update({ memberNames: { ...(ds.data().memberNames || {}), [uid]: patch.displayName } });
    }
  }
  return { ok: true };
}

/**
 * 刪除帳號（Google Play／App Store 上架要求：使用者能在 App 內自己刪除）。
 * 會：從每台機器人的監護人名單移除（如果是主要監護人，第 2 位自動遞補）、刪除使用者資料與 LINE 綁定、刪除登入帳號。
 * 不會刪：長輩機器人的事件紀錄（屬於長輩，其他家人還需要；90 天後自動刪除）、操作紀錄（稽核用）。
 */
async function deleteMyAccount(deps, uid) {
  if (!uid) throw new HttpError(401, "請先登入");
  const uref = deps.db.collection("users").doc(uid);
  const u = await uref.get();
  const deviceIds = (u.exists && u.data().devices) || [];
  let left = 0;
  for (const did of deviceIds) {
    const dref = deps.db.collection("devices").doc(did);
    const ds = await dref.get();
    if (!ds.exists || !(ds.data().members || []).includes(uid)) continue;
    const d = ds.data();
    const relations = { ...(d.relations || {}) }; delete relations[uid];
    const memberNames = { ...(d.memberNames || {}) }; delete memberNames[uid];
    await dref.update({
      members: (d.members || []).filter((m) => m !== uid),
      guardianOrder: C.guardianOrder(d).filter((m) => m !== uid),
      relations, memberNames,
    });
    left++;
  }
  const links = await deps.db.collection("lineLinks").where("uid", "==", uid).get();
  for (const l of links.docs) await l.ref.delete();
  await uref.delete();
  await audit(deps, uid, "deleteMyAccount", { devicesLeft: left });
  await deps.deleteAuthUser(uid);
  return { ok: true, devicesLeft: left };
}

// ------------------------------------------------------------------ 視訊通話
function agoraCreds(deps) {
  if (!deps.agora || !deps.agora.appId || !deps.agora.cert) throw new HttpError(503, "尚未設定視訊服務（Agora）");
  return deps.agora;
}

/**
 * 家人（或守護中心）打視訊給機器人：
 *  - 平常：機器人響鈴，長輩按「接聽」才接通
 *  - 長輩正在警報中：機器人自動接通（讓家人立刻看到現場）
 * 用推播叫醒機器人；推播失敗時機器人下次心跳也會看到來電。
 */
async function startVideoCall(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  const ag = agoraCreds(deps);
  const open = await dev.ref.collection("incidents").where("outcome", "==", "ALERTED").get();
  const autoAnswer = open.docs.some((d) => !d.data().resolved);
  const staff = user.role === "guardian" || user.role === "admin";
  const fromName = staff ? "守護中心" : (user.displayName || (dev.data.relations || {})[uid] || "家人");
  const now = deps.now();
  const channel = `neara-${dev.ref.id}-${now}`.slice(0, 64);
  const ref = dev.ref.collection("calls").doc();
  const callerUid = 1;
  await ref.set({ from: uid, fromName, channel, status: "ringing", autoAnswer, createdAt: now, expiresAt: now + C.CALL_RING_MS });
  const pushed = dev.data.fcmToken ? await deps.sendRobotPush(dev.data.fcmToken, { type: "call", callId: ref.id, fromName, autoAnswer: autoAnswer ? "1" : "0" }) : false;
  await audit(deps, uid, "startVideoCall", { deviceId: dev.ref.id, callId: ref.id, autoAnswer });
  return { callId: ref.id, appId: ag.appId, channel, uid: callerUid, token: C.agoraToken(ag.appId, ag.cert, channel, callerUid), autoAnswer, robotPushed: !!pushed };
}

/** 家人掛斷或取消。 */
async function endVideoCall(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  const ref = dev.ref.collection("calls").doc(String(data.callId || ""));
  const s = await ref.get();
  if (!s.exists) throw new HttpError(404, "找不到這通電話");
  if (!["ended", "declined", "missed"].includes(s.data().status)) {
    await ref.set({ status: s.data().status === "ringing" ? "missed" : "ended", endedAt: deps.now(), endedBy: uid }, { merge: true });
  }
  return { ok: true };
}

/** 機器人接聽／拒接／掛斷。接聽時回傳加入頻道需要的憑證。 */
async function robotCall(deps, dev, callId, action) {
  const ref = dev.ref.collection("calls").doc(callId);
  const s = await ref.get();
  if (!s.exists) throw new HttpError(404, "找不到這通電話");
  const c = s.data();
  if (action === "status") return { status: c.status === "ringing" && c.expiresAt < deps.now() ? "missed" : c.status };
  if (action === "end") {
    if (!["ended", "declined", "missed"].includes(c.status)) await ref.set({ status: "ended", endedAt: deps.now(), endedBy: "robot" }, { merge: true });
    return { ok: true };
  }
  if (c.direction === "out") throw new HttpError(400, "這是機器人打出去的電話");
  if (c.status !== "ringing" || c.expiresAt < deps.now()) throw new HttpError(410, "這通電話已經結束");
  if (action === "decline") { await ref.set({ status: "declined", endedAt: deps.now() }, { merge: true }); return { ok: true }; }
  const ag = agoraCreds(deps);
  await ref.set({ status: "active", answeredAt: deps.now() }, { merge: true });
  return { ok: true, appId: ag.appId, channel: c.channel, uid: C.ROBOT_UID, token: C.agoraToken(ag.appId, ag.cert, c.channel, C.ROBOT_UID), fromName: c.fromName };
}

/**
 * 機器人打視訊給家人（長輩說「打給女兒」，家人有裝家屬 App）：
 * 建立一通「打出去」的電話、推播到家人的手機（點通知打開 App 接聽），回傳機器人先加入頻道等候要的憑證。
 * 響 45 秒沒接算未接；機器人每幾秒問一次狀態（接了／拒接／沒接）。
 */
async function robotStartCall(deps, dev, body) {
  const ag = agoraCreds(deps);
  const to = String(body.to || "");
  if (!(dev.data.members || []).includes(to)) throw new HttpError(403, "這位不是這台機器人的家人");
  const u = await deps.db.collection("users").doc(to).get();
  const tokens = (u.exists && u.data().fcmTokens) || [];
  if (!tokens.length) throw new HttpError(409, "這位家人還沒有裝家屬 App");
  const now = deps.now();
  const ringing = await dev.ref.collection("calls").where("status", "==", "ringing").get();
  const active = await dev.ref.collection("calls").where("status", "==", "active").get();
  // 通話中（2 小時內接通、還沒掛斷）或還在響：不能再打
  if (active.docs.some((d) => (d.data().answeredAt || 0) > now - 2 * 3600 * 1000) || ringing.docs.some((d) => d.data().expiresAt > now)) throw new HttpError(409, "現在已經在通話中");
  const elder = dev.data.elderName || "長輩";
  const toName = u.data().displayName || (dev.data.relations || {})[to] || "家人";
  const channel = `neara-${dev.ref.id}-${now}`.slice(0, 64);
  const ref = dev.ref.collection("calls").doc();
  await ref.set({ direction: "out", to, toName, fromName: elder, channel, status: "ringing", createdAt: now, expiresAt: now + C.CALL_RING_MS });
  const dead = [];
  const push = await deps.sendPush(tokens, { level: "call", title: `${elder}打視訊給你`, body: "點這裡打開 App 接聽", data: { type: "call", deviceId: dev.ref.id, callId: ref.id, elderName: elder } }, (t) => dead.push(t));
  await dropDeadTokens(deps, dead, new Map(dead.map((t) => [t, to])));
  if (!push) {
    await ref.set({ status: "missed", endedAt: deps.now() }, { merge: true });
    throw new HttpError(409, "這位家人的家屬 App 現在收不到通知（請打開 App，在「我的」按「傳送測試通知」檢查）");
  }
  return { callId: ref.id, appId: ag.appId, channel, uid: C.ROBOT_UID, token: C.agoraToken(ag.appId, ag.cert, channel, C.ROBOT_UID), toName, pushed: push };
}

/** 家人在 App 接聽或拒接機器人打來的視訊。接聽時回傳加入頻道的憑證。 */
async function answerRobotCall(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  const ref = dev.ref.collection("calls").doc(String(data.callId || ""));
  const s = await ref.get();
  if (!s.exists || s.data().direction !== "out") throw new HttpError(404, "找不到這通電話");
  const c = s.data();
  if (c.to !== uid) throw new HttpError(403, "這通電話不是打給你的");
  if (c.status !== "ringing" || c.expiresAt < deps.now()) throw new HttpError(410, "這通電話已經結束");
  if (data.action === "decline") { await ref.set({ status: "declined", endedAt: deps.now() }, { merge: true }); return { ok: true }; }
  const ag = agoraCreds(deps);
  await ref.set({ status: "active", answeredAt: deps.now() }, { merge: true });
  await audit(deps, uid, "answerRobotCall", { deviceId: dev.ref.id, callId: ref.id });
  const callerUid = 1;
  return { ok: true, callId: ref.id, appId: ag.appId, channel: c.channel, uid: callerUid, token: C.agoraToken(ag.appId, ag.cert, c.channel, callerUid), elderName: c.fromName };
}

/** 心跳時一併看有沒有還在響的來電（推播沒送到時的備援）。 */
async function ringingCall(deps, dev) {
  const s = await dev.ref.collection("calls").where("status", "==", "ringing").get();
  const c = s.docs.map((d) => ({ id: d.id, ...d.data() })).filter((x) => x.direction !== "out" && x.expiresAt > deps.now()).sort((a, b) => b.createdAt - a.createdAt)[0];
  return c ? { callId: c.id, fromName: c.fromName, autoAnswer: !!c.autoAnswer } : null;
}

/**
 * 展示用：家人在家屬 App 按「模擬跌倒」→ 機器人立刻走跌倒流程（事件原因 DEMO，不是測試：照常推播、傳 LINE；
 * 機器人那邊不打電話給家人、不通報 119）。用推播叫醒機器人，推播沒送到時機器人下次心跳也會看到。
 * 每 30 秒最多一次，避免連按。
 */
async function demoFall(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  const now = deps.now();
  if (dev.data.demoFallAt && now - dev.data.demoFallAt < 30 * 1000) throw new HttpError(429, "剛剛已經送出，請等 30 秒再試");
  await dev.ref.set({ demoFallAt: now }, { merge: true });
  const pushed = dev.data.fcmToken ? await deps.sendRobotPush(dev.data.fcmToken, { type: "demo_fall", at: String(now) }) : false;
  const online = dev.data.lastSeen && now - dev.data.lastSeen < 2 * 60 * 1000;
  await audit(deps, uid, "demoFall", { deviceId: dev.ref.id, pushed: !!pushed });
  return { ok: true, robotPushed: !!pushed, robotOnline: !!online };
}

/** 新手引導最後一步：發一則「測試警報」給自己，確認手機會響（不會通知其他人或守護中心）。每分鐘最多一次。 */
async function sendTestAlert(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  if (user.lastTestAlertAt && deps.now() - user.lastTestAlertAt < 60 * 1000) throw new HttpError(429, "請稍等一分鐘再試");
  await deps.db.collection("users").doc(uid).set({ lastTestAlertAt: deps.now() }, { merge: true });
  const msg = { level: "critical", title: "測試警報：這只是測試", body: `如果你聽到聲音、看到這則通知，${dev.data.elderName || "長輩"}真的有狀況時你就收得到。` };
  const r = await notifyUsers(deps, [uid], msg, { deviceId: dev.ref.id, test: "1" });
  await audit(deps, uid, "sendTestAlert", { deviceId: dev.ref.id });
  return { ok: true, push: r.push, line: r.line, tokens: r.tokens };
}

/** 家人按「我來處理」：停止往下一位升級，並告訴其他收到通知的人與機器人。 */
async function ackIncident(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dev = await deviceFor(deps, user, data.deviceId);
  const iref = dev.ref.collection("incidents").doc(String(data.incidentId || ""));
  const s = await iref.get();
  if (!s.exists) throw new HttpError(404, "找不到事件");
  const inc = s.data();
  if (inc.ackAt) return { ok: true, already: true, by: inc.ackByName };
  const staff = user.role === "guardian" || user.role === "admin";
  const name = staff ? `守護中心 ${user.displayName || ""}`.trim() : (user.displayName || (dev.data.relations || {})[uid] || "家人");
  await iref.set({ ackBy: uid, ackByName: name, ackAt: deps.now(), escNextAt: null, updatedAt: deps.now() }, { merge: true });
  const others = (inc.escNotified || []).filter((x) => x !== uid);
  const msg = { level: "info", title: `${name} 已接手處理`, body: `${dev.data.elderName || "長輩"}的警報由 ${name} 處理中。` };
  const sent = await notifyUsers(deps, others, msg, { deviceId: dev.ref.id, incidentId: iref.id });
  await audit(deps, uid, "ackIncident", { deviceId: dev.ref.id, incidentId: iref.id });
  return { ok: true, by: name, notified: sent.users };
}

/** 家屬或守護中心結案。 */
async function resolveIncident(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dref = deps.db.collection("devices").doc(String(data.deviceId || ""));
  const d = await dref.get();
  if (!d.exists || !C.canSeeDevice(user, d.data())) throw new HttpError(403, "沒有權限");
  const iref = dref.collection("incidents").doc(String(data.incidentId || ""));
  if (!(await iref.get()).exists) throw new HttpError(404, "找不到事件");
  const by = `${user.role === "guardian" ? "守護中心" : "家屬"} ${user.displayName || ""}`.trim();
  await iref.set({ resolved: deps.now(), resolvedBy: by, resolveNote: String(data.note || "").slice(0, 500), updatedAt: deps.now() }, { merge: true });
  await audit(deps, uid, "resolveIncident", { deviceId: dref.id, incidentId: iref.id });
  return { ok: true };
}

/** 家屬修改長者稱呼與資料（機器人下次心跳會收到）。 */
async function updateDeviceConfig(deps, uid, data) {
  const user = await userOf(deps, uid);
  const dref = deps.db.collection("devices").doc(String(data.deviceId || ""));
  const d = await dref.get();
  if (!d.exists || !C.canSeeDevice(user, d.data())) throw new HttpError(403, "沒有權限");
  const patch = {};
  if (typeof data.elderName === "string") patch.elderName = data.elderName.slice(0, 20);
  if (typeof data.profile === "string") patch.profile = data.profile.slice(0, 2000);
  if (data.elder && typeof data.elder === "object") Object.assign(patch, C.elderProfile(data.elder)); // 表單欄位會覆蓋 profile 文字
  // 人臉辨識同意：記錄誰、什麼時候同意或關閉（關閉時機器人會刪掉手機上的臉部資料）
  if (typeof data.faceRecognition === "boolean") patch.faceRecognition = { enabled: data.faceRecognition, by: uid, at: deps.now() };
  // 對話紀錄同意：同樣記錄誰、什麼時候開關（關掉後不再記，已記的照 90 天規則刪除）
  if (typeof data.chatLog === "boolean") patch.chatLog = { enabled: data.chatLog, by: uid, at: deps.now() };
  if (typeof data.city === "string") {
    const c = A.normCity(data.city);
    if (c !== data.city.replace(/台/g, "臺").trim()) throw new HttpError(400, "不認識的縣市");
    patch.city = c;
  }
  // 家人填的「跟長輩聊天要注意的事」（加進 AI 的規則，只影響這位長輩）
  if (typeof data.aiNotes === "string") patch.aiNotes = data.aiNotes.trim().slice(0, C.AI_NOTES_MAX);
  if (typeof data.robotName === "string") {
    const n = data.robotName.trim();
    if (!/^[\u4e00-\u9fff]{2,4}$/.test(n)) throw new HttpError(400, "機器人的名字要 2 到 4 個中文字");
    patch.robotName = n;
  }
  await dref.update(patch);
  await audit(deps, uid, "updateDeviceConfig", { deviceId: dref.id, fields: Object.keys(patch) });
  return { ok: true };
}

/** 產生 LINE 綁定碼：家屬把這組碼傳給 Neara 的 LINE 官方帳號，就會收到警報。 */
async function createLineLinkCode(deps, uid) {
  if (!uid) throw new HttpError(401, "請先登入");
  const code = C.newLinkCode();
  await deps.db.collection("lineLinks").doc(code).set({ uid, expiresAt: deps.now() + C.PAIRING_TTL_MS });
  return { code };
}

/** LINE webhook：收到綁定碼 → 把 LINE userId 存到使用者資料。 */
async function lineWebhook(deps, events) {
  const replies = [];
  for (const ev of events || []) {
    if (ev.type !== "message" || !ev.message || ev.message.type !== "text") continue;
    const code = String(ev.message.text || "").trim().toUpperCase();
    if (!/^N\d{8}$/.test(code)) { replies.push({ replyToken: ev.replyToken, text: "請傳送家屬 App 上顯示的綁定碼（N 開頭 9 碼）。" }); continue; }
    const ref = deps.db.collection("lineLinks").doc(code);
    const s = await ref.get();
    if (!s.exists || s.data().expiresAt < deps.now()) { replies.push({ replyToken: ev.replyToken, text: "綁定碼錯誤或已過期，請在 App 重新產生。" }); continue; }
    await ref.delete();
    await deps.db.collection("users").doc(s.data().uid).set({ lineUserId: ev.source && ev.source.userId }, { merge: true });
    await audit(deps, s.data().uid, "linkLine", {});
    replies.push({ replyToken: ev.replyToken, text: "綁定成功！之後長輩有狀況，Neara 會在這裡通知您。" });
  }
  return replies;
}

// ------------------------------------------------------------------ 通知
/** 發給一群使用者（推播＋LINE），回傳各發了幾則。 */
async function notifyUsers(deps, uids, msg, data) {
  const tokens = [], lines = [], owner = new Map();
  for (const uid of [...new Set(uids)]) {
    const u = await deps.db.collection("users").doc(uid).get();
    if (!u.exists) continue;
    for (const t of u.data().fcmTokens || []) { tokens.push(t); owner.set(t, uid); }
    if (u.data().lineUserId) lines.push(u.data().lineUserId);
  }
  const dead = [];
  const push = tokens.length ? await deps.sendPush(tokens, { ...msg, data: { ...data, level: msg.level } }, (t) => dead.push(t)) : 0;
  await dropDeadTokens(deps, dead, owner);
  let lineOk = 0, lineError = null;
  for (const l of lines) {
    const r = await deps.sendLine(l, `${msg.title}\n${msg.body}`);
    if (!r || r.ok !== false) lineOk++; // 舊版 sendLine 不回傳結果：當作成功
    else lineError = lineError || lineReason(r);
  }
  return { users: [...new Set(uids)].length, push, line: lines.length, lineOk, lineError, tokens: tokens.length, dead: dead.length };
}

/** LINE 傳送失敗的原因（給家屬 App 看）。 */
function lineReason(r) {
  const b = String(r.body || "");
  if (r.status === 0 && b === "no token") return "後端沒有設定 LINE 金鑰";
  if (r.status === 429 && /monthly limit/i.test(b)) return "這個月的 LINE 免費訊息額度已經用完";
  if (r.status === 429) return "LINE 傳太快被暫時限制，稍後再試";
  if (r.status === 401) return "LINE 金鑰失效，請重新設定 LINE_CHANNEL_TOKEN";
  if (r.status === 400 || r.status === 403 || r.status === 404) return "這個 LINE 帳號收不到（可能封鎖了官方帳號或還沒加好友）";
  return `LINE 回覆錯誤 ${r.status || ""}`.trim();
}

/**
 * Google 回報「這個推播代碼已經失效」（App 被刪、模擬器、重裝前的舊代碼）：從使用者資料刪掉，
 * 「有沒有裝家屬 App」的判斷才會準。owner：代碼 → 使用者。
 */
async function dropDeadTokens(deps, dead, owner) {
  const byUser = new Map();
  for (const t of dead) { const uid = owner.get(t); if (uid) byUser.set(uid, [...(byUser.get(uid) || []), t]); }
  for (const [uid, ts] of byUser) {
    const ref = deps.db.collection("users").doc(uid);
    const u = await ref.get();
    if (!u.exists) continue;
    await ref.set({ fcmTokens: (u.data().fcmTokens || []).filter((t) => !ts.includes(t)) }, { merge: true });
  }
}

/** 家屬 App「傳送測試通知」：只發給自己，回傳送到幾支手機、成功幾支、LINE 幾則（1 分鐘一次）。 */
async function sendTestPush(deps, uid) {
  const user = await userOf(deps, uid);
  if (user.lastTestPushAt && deps.now() - user.lastTestPushAt < 60 * 1000) throw new HttpError(429, "請稍等一分鐘再試");
  await deps.db.collection("users").doc(uid).set({ lastTestPushAt: deps.now() }, { merge: true });
  const r = await notifyUsers(deps, [uid], { level: "info", title: "測試通知", body: "看到這則，代表機器人打視訊、警報都能通知到這支手機。" }, { test: "1" });
  return { ok: true, tokens: r.tokens, push: r.push, dead: r.dead, line: r.line, lineOk: r.lineOk, lineError: r.lineError };
}

/** 守護中心值班人員（role = guardian）。 */
async function staffUids(deps) {
  const s = await deps.db.collection("users").where("role", "==", "guardian").get();
  return s.docs.map((d) => d.id);
}

async function usersWithPref(deps, uids, key) {
  const out = [];
  for (const uid of uids) {
    const u = await deps.db.collection("users").doc(uid).get();
    if (u.exists && C.prefsOf(u.data())[key]) out.push(uid);
  }
  return out;
}

async function logNotification(deps, deviceId, incidentId, msg, extra) {
  await deps.db.collection("devices").doc(deviceId).collection("incidents").doc(incidentId)
    .collection("notifications").doc().set({ ...msg, ...extra, at: deps.now() });
}

/**
 * 事件新增或更新時：
 *  - 變成「警報」→ 守護中心＋第 1 位家人同時通知，並排好 3 分鐘後的升級；
 *  - 其他狀態（確認中、長輩說沒事、已結案）→ 依每個人的通知偏好發一般通知。
 */
async function onIncidentWritten(deps, deviceId, before, after) {
  if (!after) return null;
  const dsnap = await deps.db.collection("devices").doc(deviceId).get();
  const device = dsnap.exists ? dsnap.data() : {};
  const msg = C.notificationFor(before, after, device.elderName);
  if (!msg) return null;
  const data = { deviceId, incidentId: after.id };
  const order = C.guardianOrder(device);
  const iref = deps.db.collection("devices").doc(deviceId).collection("incidents").doc(after.id);

  if (msg.level === "critical") {
    const step = C.escalationStep(order, 0, deps.now());
    const family = step.who ? [step.who] : [];
    const center = C.centerEnabled(device);
    const results = await notifyUsers(deps, [...family, ...(center ? await staffUids(deps) : [])], msg, data);
    await iref.set({ escLevel: 0, escNotified: family, escNextAt: step.nextAt, centerNotifiedAt: center ? deps.now() : null }, { merge: true });
    await logNotification(deps, deviceId, after.id, msg, { to: family, center, results });
    return { msg, to: family, center, results };
  }
  const key = !before ? "checking" : after.outcome === "CANCELLED" && before.outcome !== "CANCELLED" ? "cancelled" : null;
  const to = key ? await usersWithPref(deps, order, key) : order; // 「已結案」一律通知
  const results = await notifyUsers(deps, to, msg, data);
  await logNotification(deps, deviceId, after.id, msg, { to, results });
  return { msg, to, results };
}

/** 每分鐘：找出到期還沒人接手的警報，通知下一位家人。 */
async function escalateDue(deps, dueIncidentDocs) {
  let n = 0;
  for (const s of dueIncidentDocs) {
    const inc = s.data();
    if (inc.ackAt || inc.resolved || inc.outcome !== "ALERTED" || !inc.escNextAt || inc.escNextAt > deps.now()) continue;
    const deviceId = inc.deviceId;
    const device = (await deps.db.collection("devices").doc(deviceId).get()).data() || {};
    const order = C.guardianOrder(device);
    const level = (inc.escLevel || 0) + 1;
    const step = C.escalationStep(order, level, deps.now());
    const notified = [...(inc.escNotified || [])];
    if (step.who) {
      const prevName = (device.relations || {})[order[level - 1]] || "前一位家人";
      const msg = { level: "critical", title: `緊急：${device.elderName || "長輩"}可能跌倒且沒有回應`, body: `${prevName} 3 分鐘內沒有接手，請您立即聯絡或前往查看。` };
      const results = await notifyUsers(deps, [step.who], msg, { deviceId, incidentId: inc.id });
      notified.push(step.who);
      await logNotification(deps, deviceId, inc.id, msg, { to: [step.who], escLevel: level, results });
      n++;
    }
    await s.ref.set({ escLevel: level, escNotified: notified, escNextAt: step.nextAt, updatedAt: deps.now() }, { merge: true });
  }
  return n;
}

/** 每 5 分鐘：超過 30 分鐘沒心跳的機器人，通知家人一次（恢復連線後重置）。 */
async function notifyOffline(deps, staleDeviceDocs) {
  let n = 0;
  for (const s of staleDeviceDocs) {
    const d = s.data();
    if (d.offlineNotified || !(d.members || []).length || d.lastSeen > deps.now() - C.OFFLINE_MS) continue;
    const to = await usersWithPref(deps, C.guardianOrder(d), "offline");
    const mins = Math.round((deps.now() - d.lastSeen) / 60000);
    await notifyUsers(deps, to, { level: "info", title: `${d.elderName || "長輩"}的機器人離線了`, body: `已經 ${mins} 分鐘沒有回報，請確認電源與網路。` }, { deviceId: s.id });
    await s.ref.update({ offlineNotified: true });
    n++;
  }
  return n;
}

/** 每晚 9 點：平安摘要（只發給有開這個選項的家人）。 */
async function dailySummary(deps, deviceDocs) {
  const dayStart = C.taipeiDayStart(deps.now());
  let n = 0;
  for (const s of deviceDocs) {
    const d = s.data();
    const to = await usersWithPref(deps, C.guardianOrder(d), "daily");
    if (!to.length) continue;
    const incs = (await s.ref.collection("incidents").where("start", ">", dayStart - 1).get()).docs.map((x) => x.data());
    const alerts = incs.filter((x) => x.outcome === "ALERTED").length;
    const h = await s.ref.collection("health").doc("latest").get();
    const steps = h.exists && h.data().stepsDay === dayStart ? h.data().stepsToday : null;
    const parts = [incs.length ? `今天有 ${incs.length} 次偵測（其中 ${alerts} 次警報）` : "今天沒有任何跌倒偵測"];
    if (steps != null) parts.push(`走了 ${steps.toLocaleString("en-US")} 步`);
    if (d.lastSeen < deps.now() - C.OFFLINE_MS) parts.push("機器人目前離線");
    await notifyUsers(deps, to, { level: "info", title: `${d.elderName || "長輩"}今天平安摘要`, body: parts.join("，") + "。" }, { deviceId: s.id });
    n++;
  }
  return n;
}

// ------------------------------------------------------------------ 每日清除過期資料
async function purgeExpired(deps, incidentsQueryOlderThan, chatsQueryOlderThan) {
  const cutoff = C.retentionCutoff(deps.now());
  // 對話紀錄：90 天前的刪掉（一次最多刪查到的那些，每天凌晨分批跑）
  if (chatsQueryOlderThan) for (const c of await chatsQueryOlderThan(cutoff)) await c.ref.delete();
  // 試算表裡的對話紀錄也一樣 90 天（失敗只記錄，不影響資料庫照常清）
  if (deps.sheetPurge) {
    try { const k = await deps.sheetPurge(cutoff); if (k) console.log("sheet purged rows", k); } catch (e) { console.warn("sheet purge failed", e.message); }
  }
  const docs = await incidentsQueryOlderThan(cutoff);
  let n = 0;
  for (const d of docs) {
    // 子集合不會跟著父文件刪掉，要自己清：照片、骨架細節、通知紀錄
    for (const sub of ["files", "notifications"]) for (const f of (await d.ref.collection(sub).get()).docs) await f.ref.delete();
    await d.ref.delete();
    n++;
  }
  return n;
}

module.exports = {
  HttpError, route, authDevice, register, heartbeat, postIncident, patchIncident, chat, lineMessage, contactsOf,
  liveSession, liveTool, liveLog, LIVE_WS_URL, postIncidentUpdate, postFallCause, getFallStats,
  postReminders, updateReminders, applyReminderOps, getAiRules, updateAiRules, aiRulesOf,
  bindDevice, resolveIncident, updateDeviceConfig, createLineLinkCode, lineWebhook, onIncidentWritten, purgeExpired,
  startVideoCall, endVideoCall, robotCall, robotStartCall, answerRobotCall, sendTestPush, deleteMyAccount, sendTestAlert, demoFall, postHealth, createInviteCode, updateGuardians, updateMyProfile, ackIncident, escalateDue, notifyOffline, dailySummary, notifyUsers,
};
