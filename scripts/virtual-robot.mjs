#!/usr/bin/env node
// Neara 虛擬機器人：在 Mac 上假裝成一台機器人，連真正的後端（Cloudflare Worker）。
// 不用真的機器人，就能看到配對、在線狀態、心率步數、事件報告（照片＋骨架重播＋對話）、警報、
// 「我來處理」、結案、通知順序與 LINE 通知。
//
//   node ~/Projects/neara/scripts/virtual-robot.mjs
//
// 身分存在 ~/.neara-tools/virtual-robot.json，重跑會沿用同一台（家屬 App 不用重新配對）。
// 事件、照片都是假的（照片是畫出來的示意圖，不是真人）。只用 Node.js 內建功能，不用裝套件。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";

const API = process.env.NEARA_API || "https://neara-api.wangzheqi95.workers.dev";
const STATE = path.join(os.homedir(), ".neara-tools", "virtual-robot.json");
const DEMO_JPEG = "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/WrR1mAyTP8AYSWnn8+QmUH5trj5fl45fIznGO9Y9FAGje6mLtJ1MLL5phIJkyR5aFOeOc5z2oOoxybknt2eJlhG1ZNp3RpsBzg8EZ49/as6igDZXXitzDeC2/0yIOA+/wCT5nZj8uP9sjrUUepWyxNa/ZZFtXBDDzNzAlkYkHA/55qMfrWXRQBLdTtc3U1w4w0rs5x6k5qKiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiipYYfN3fNjHtQBFRVr7H/wBNP0o+x/8ATT9KXMh2KtFWvsf/AE0/Sj7H/wBNP0o5kFirRVr7H/00/Sj7H/00/SjmQWKtFWvsf/TT9KPsf/TT9KOZBYq0Va+x/wDTT9KPsf8A00/SjmQWKtFWvsf/AE0/Sj7H/wBNP0o5kFirRVr7H/00/Sj7H/00/SjmQWKtFWvsf/TT9KPsf/TT9KOZBYq0Va+x/wDTT9KrsNrleuDimmmA2iiigQUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABVqy/j/CqtWrL+P8KUthotUUUVmUFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABWdL/rX/wB41o1nS/61/wDeNVETGUUUVZIUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABVqy/j/AAqrVqy/j/ClLYaLVFFFZlHX0UUV0GAUUUUAFFFFABRRRQAUUUUAFFFFAGbrn/Hmn/XQfyNYVbuuf8eaf9dB/I1hVjPc0hsFZ0v+tf8A3jWjWdL/AK1/940RKYyiiirJCiiigAooooAKKKKACrP2T/b/AEqtWlVJETbWxW+yf7f6UfZP9v8ASrNFOyI52Vvsn+3+lH2T/b/SrNFFkHOyt9k/2/0o+yf7f6VZoosg52Vvsn+3+lH2T/b/AEqzRRZBzsrfZP8Ab/Sj7J/t/pVmiiyDnZW+yf7f6UfZP9v9Ks0UWQc7K32T/b/Sj7J/t/pVmiiyDnZW+yf7f6UfZP8Ab/SrNFFkHOyt9k/2/wBKPsn+3+lWaKLIOdlb7J/t/pR9k/2/0qzRRZBzsrfZP9v9KPsn+3+lWaKLIOdlb7J/t/pR9k/2/wBKs0UWQc7K32T/AG/0o+yf7f6VZoosg52U5YPLUNuzzjpUNW7v/VD/AHqqVLNIu6CiiikUFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABVqy/j/AAqrVqy/j/ClLYaLVFFFZlHX0UUV0GAUUUUAFFFFABRRRQAUUUUAFFFFAGbrn/Hmn/XQfyNYVbuuf8eaf9dB/I1hVjPc0hsFZ0v+tf8A3jWjWdL/AK1/940RKYyiiirJCiiigAooooAKKKKACtKs2tKqiZ1OgUUUVRmFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAQXf8Aqh/vVUq3d/6of71VKl7m0NgoooqSgooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKtWX8f4VVq1Zfx/hSlsNFqiiisyjr6KKK6DAKKKKACiiigAooooAKKKKACiiigDN1z/jzT/roP5GsKt3XP+PNP+ug/kawqxnuaQ2Cs6X/Wv/vGtGs6X/Wv/vGiJTGUUUVZIUUUUAFFFFABRRRQAVpVm1tVUTOp0K9FWKKsyuV6KsUUBcr0VYooC5XoqxRQFyvRViigLleirFFAXK9FWKKAuV6KsUUBcr0VYooC5XoqxRQFyvRViigLleirFFAXK9FWKKAuULv/AFQ/3qqVoah/qF/3v6Gs+olubU9goooqSwooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKtWX8f4VVq1Zfx/hSlsNFqiiisyjS/tm5/uRfkf8AGj+2bn+5F+R/xrNoquZk8qNL+2bn+5F+R/xo/tm5/uRfkf8AGs2ijmYcqNL+2bn+5F+R/wAaP7Zuf7kX5H/Gs2ijmYcqNL+2bn+5F+R/xo/tm5/uRfkf8azaKOZhyo0v7Zuf7kX5H/Gj+2bn+5F+R/xrNoo5mHKjS/tm5/uRfkf8aP7Zuf7kX5H/ABrNoo5mHKi3d6hNdxCORUADbvlB/wAaqUUUm7jtYKzpf9a/+8a0azpf9a/+8acQYyiiirJCiiigAooooAKKKKACtqsWtqriZVegUUUVRkFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAVdQ/1C/wC9/Q1n1oah/qF/3v6Gs+olub0/hCiiipLCiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAq1Zfx/hVWrVl/H+FKWw0WqKKKzKCiiigAooooAKKKKACiiigAooooAKKKKACiiigArOl/1r/wC8a0azpf8AWv8A7xqoiYyiiirJCiiigAooooAKKKKACtqsWtqriZVegUUUVRkFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAVdQ/1C/739DWfWhqH+oX/AHv6Gs+olub0/hCiiipLCiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAq1Zfx/hVWrVl/H+FKWw0WqKKKzKCiiigAooooAKKKKACiiigAooooAKKKKACiiigArOl/1r/7xrRrOl/1r/wC8aqImMoooqyQooooAKKKKACiiigArarFraq4mVXoFFFFUZBRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFAFXUP9Qv+9/Q1n1oah/qF/3v6Gs+olub0/hCiiipLCiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAq1Zfx/hVWrVl/H+FKWw0WqKKKzKCiiigAooooAKKKKACiiigAooooAKKKKACiiigArOl/1r/7xrRrOl/1r/7xqoiYyiiirJCiiigAooooAKKKKACtqsWtqriZVegUUUVRkFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAVdQ/wBQv+9/Q1n1oah/qF/3v6Gs+olub0/hCiiipLCiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAq1Zfx/hVWnKzL91iPoaGrjNKis7zJP77fnR5kn99vzqOUdzRorO8yT++350eZJ/fb86OULmjRWd5kn99vzo8yT++350coXNGis7zJP77fnR5kn99vzo5QuaNFZ3mSf32/OjzJP77fnRyhc0aKzvMk/vt+dHmSf32/OjlC5o0VneZJ/fb86PMk/vt+dHKFzRorO8yT++350eZJ/fb86OULmjWdL/rX/3jR5kn99vzppOTk9apKwmxKKKKYgooooAKKKKACiiigArarFraq4mVXoFFFFUZBRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFAFXUP9Qv+9/Q1n1oah/qF/wB7+hrPqJbm9P4QoooqSwooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigArarFraq4mVXoFFFFUZBRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFABRRRQAUUUUAFFFFAFXUP9Qv+9/Q1n1oah/qF/wB7+hrPqJbm9P4QoooqSwooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooA3KKKK5TpCiiigAoooouDSYUUUU7sXKuwUUUUXYcq7BRRRRdhyrsFFFFF2HKuwUUUUXYcq7BRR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";

const c = { b: (s) => `\x1b[1m${s}\x1b[0m`, g: (s) => `\x1b[32m${s}\x1b[0m`, y: (s) => `\x1b[33m${s}\x1b[0m`, r: (s) => `\x1b[31m${s}\x1b[0m`, cy: (s) => `\x1b[36m${s}\x1b[0m` };
const log = (s) => console.log(`${c.cy(new Date().toLocaleTimeString("zh-TW", { hour12: false }))} ${s}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------- 後端
let me = null; // { deviceId, deviceKey }
async function api(method, p, body) {
  const r = await fetch(API + p, {
    method,
    headers: { "Content-Type": "application/json", ...(me ? { Authorization: `Device ${me.deviceId}:${me.deviceKey}` } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const j = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(`${method} ${p} → ${r.status} ${j.error || ""}`);
  return j;
}

async function ensureRegistered() {
  try { me = JSON.parse(fs.readFileSync(STATE, "utf8")); } catch { me = null; }
  if (me) { log(`沿用虛擬機器人 ${c.b(me.deviceId)}`); return null; }
  const deviceId = `robot-virtual-${Math.random().toString(36).slice(2, 10)}`;
  const r = await api("POST", "/api/device/register", { deviceId, model: "Neara 虛擬機器人（Mac）", appVersion: "virtual-1" });
  me = { deviceId, deviceKey: r.deviceKey };
  fs.mkdirSync(path.dirname(STATE), { recursive: true });
  fs.writeFileSync(STATE, JSON.stringify(me), { mode: 0o600 });
  log(`已註冊新的虛擬機器人 ${c.b(deviceId)}`);
  return r.pairingCode;
}

// ---------------------------------------------------------------- 心跳（每 30 秒）
let paired = null, elderName = "", lastBeat = 0;
let offlineUntil = 0; // 離線測試：這個時間之前不回報
const openIncidents = new Map(); // id → 事件 JSON
const announced = new Set();
async function beat() {
  if (Date.now() < offlineUntil) return;
  try {
    const r = await api("POST", "/api/device/heartbeat", { state: openIncidents.size ? "ALERT" : "MONITOR", chassis: "virtual", appVersion: "virtual-1", lastTalkAt: Date.now() - 20 * 60_000, activity: "SITTING" });
    lastBeat = Date.now();
    if (paired !== r.paired) {
      paired = r.paired;
      if (paired) log(c.g("✔ 已跟家屬 App 配對"));
    }
    if (r.config && r.config.elderName !== undefined && r.config.elderName !== elderName) {
      elderName = r.config.elderName || "";
      if (elderName) log(`長輩稱呼同步：${c.b(elderName)}`);
    }
    for (const a of r.ackedIncidents || []) {
      const k = `ack:${a.id}`;
      if (openIncidents.has(a.id) && !announced.has(k)) { announced.add(k); log(c.g(`✔ ${a.by} 在 App 按了「我來處理」→ 機器人會跟長輩說「${a.by}正在處理」`)); }
    }
    for (const id of r.resolvedIncidents || []) {
      if (openIncidents.delete(id)) log(c.g(`✔ 事件已由家人結案，機器人停止警報（${id}）`));
    }
    const call = r.incomingCall;
    if (call && call.callId && !announced.has(`call:${call.callId}`)) {
      announced.add(`call:${call.callId}`);
      log(c.y(`☎ ${call.fromName || "家人"} 打視訊來了：虛擬機器人沒有鏡頭，自動回覆「現在不方便」`));
      await api("POST", `/api/device/calls/${call.callId}/decline`, {}).catch(() => {});
    }
  } catch (e) {
    log(c.r(`心跳失敗：${e.message}`));
  }
}

async function postHealth() {
  const now = Date.now();
  const hr = Array.from({ length: 12 }, (_, i) => ({ t: now - (11 - i) * 5 * 60_000, bpm: 68 + Math.round(Math.sin(i) * 6) }));
  await api("POST", "/api/device/health", { hr, stepsToday: 2300 + Math.round(Math.random() * 800) }).catch((e) => log(c.r(`手錶資料上傳失敗：${e.message}`)));
}

/** 假的「今天的活動」：從早上 6 點到上一個整點，每小時一筆（家屬 App 首頁的時間軸）。 */
async function postActivity() {
  const H = 3600_000, now = Date.now();
  const twMidnight = now - ((now + 8 * H) % (24 * H));
  const hours = [];
  for (let t = twMidnight + 6 * H; t + H <= now; t += H) {
    const h = Math.round((t - twMidnight) / H);
    const m = h < 8 ? { LYING: 40, SITTING: 10, WALKING: 10 } : h === 12 || h === 18 ? { SITTING: 35, WALKING: 15, STANDING: 10 }
      : h >= 14 && h <= 15 ? { ABSENT: 50, WALKING: 10 } : { SITTING: 45, WALKING: 8, STANDING: 7 };
    hours.push({ hourStart: t, minutes: m });
  }
  if (hours.length) await api("POST", "/api/device/activity", { hours }).catch((e) => log(c.r(`活動摘要上傳失敗：${e.message}`)));
}

// ---------------------------------------------------------------- 假骨架（MediaPipe 33 點，座標 0~1）
const BASE = { 0: [0.5, 0.18], 11: [0.44, 0.3], 12: [0.56, 0.3], 13: [0.42, 0.42], 14: [0.58, 0.42], 15: [0.41, 0.53], 16: [0.59, 0.53],
  23: [0.46, 0.55], 24: [0.54, 0.55], 25: [0.46, 0.72], 26: [0.54, 0.72], 27: [0.46, 0.88], 28: [0.54, 0.88] };
const NEAR = { 1: 0, 2: 0, 3: 0, 4: 0, 5: 0, 6: 0, 7: 0, 8: 0, 9: 0, 10: 0, 17: 15, 18: 16, 19: 15, 20: 16, 21: 15, 22: 16, 29: 27, 30: 28, 31: 27, 32: 28 };
const r3 = (v) => Math.round(v * 1000) / 1000;
/** angle：身體從直立（0°）倒到躺平（90°），以腳踝為支點往右倒；sway：站著時輕微晃動。 */
function pose(angle, sway = 0) {
  const a = (angle * Math.PI) / 180, px = 0.5, py = 0.88;
  const pts = [];
  for (let i = 0; i < 33; i++) {
    const [x, y] = BASE[i] || BASE[NEAR[i]];
    const dx = x - px + sway, dy = y - py;
    const nx = px + dx * Math.cos(a) - dy * Math.sin(a);
    const ny = py + dx * Math.sin(a) + dy * Math.cos(a);
    pts.push([r3(Math.min(0.99, Math.max(0.01, nx))), r3(Math.min(0.99, Math.max(0.01, ny)))]);
  }
  return pts;
}
/** 事件前 60 秒（最後 2 秒跌倒）＋事件後 seconds 秒躺著，每秒 5 幀。 */
function frames(start, postSeconds) {
  const pre = [], post = [];
  for (let t = -60_000; t < 0; t += 200) {
    const fall = t > -2000 ? (t + 2000) / 2000 : 0;
    const angle = fall * 85, sway = fall ? 0 : Math.sin(t / 900) * 0.01;
    pre.push({ t: start + t, deg: Math.round(angle + Math.abs(sway) * 100), p: pose(angle, sway) });
  }
  for (let t = 0; t < postSeconds * 1000; t += 200) post.push({ t: start + t, deg: 85, p: pose(85 + Math.sin(t / 3000)) });
  return { pre, post };
}

function newIncident(reason, reasonLabel) {
  const start = Date.now();
  const { pre, post } = frames(start, 3);
  return {
    schema: "neara.incident.v1", id: `NEARA-${me.deviceId.slice(-6)}-${start}`, deviceId: me.deviceId,
    reason, reasonLabel, start, lastWell: start - 25 * 60_000, outcome: "PENDING", outcomeLabel: "處理中",
    end: null, resolved: null, resolvedBy: null, profile: "", chassis: "virtual", frameW: 640, frameH: 360,
    dialog: [], pre, post,
  };
}
const say = (inc, who, text) => { inc.dialog.push({ t: Date.now(), who, text }); log(`  ${c.b(who)}：${text}`); };
const name = () => elderName || "阿嬤";

// ---------------------------------------------------------------- 情境
async function scenarioAlert() {
  const inc = newIncident("LYING", "偵測到疑似跌倒");
  log(c.b("情境：跌倒 → 長輩沒有回應 → 警報"));
  say(inc, "機器人", `${name()}，您還好嗎？需要幫忙嗎？`);
  await api("POST", "/api/device/incidents", { ...inc, snapshotJpegBase64: DEMO_JPEG });
  openIncidents.set(inc.id, inc);
  log("→ 家人應該收到「機器人正在確認狀況」（一般通知）");
  for (let i = 0; i < 2; i++) { await sleep(8000); say(inc, "系統", "（沒有回應）"); say(inc, "機器人", `${name()}，聽得到我嗎？請回答我一聲。`); }
  await sleep(8000);
  say(inc, "系統", "（沒有回應）");
  say(inc, "機器人", `${name()}，我已經通知家人了，請不要亂動，我會一直陪著您。`);
  inc.outcome = "ALERTED"; inc.outcomeLabel = "無回應或求救，已發出警報"; inc.end = Date.now();
  inc.post = frames(inc.start, 30).post;
  await api("PATCH", `/api/device/incidents/${inc.id}`, inc);
  log(c.r("→ 已發出警報！第 1 位家人＋守護中心收到緊急通知；3 分鐘沒人按「我來處理」會通知下一位"));
  log("  在家屬 App 打開事件 → 按「我來處理」→ 再按結案，這裡會顯示對應的變化");
}

async function scenarioOk() {
  const inc = newIncident("LYING", "偵測到疑似跌倒");
  log(c.b("情境：跌倒 → 長輩說沒事 → 取消"));
  say(inc, "機器人", `${name()}，您還好嗎？需要幫忙嗎？`);
  await api("POST", "/api/device/incidents", { ...inc, snapshotJpegBase64: DEMO_JPEG });
  await sleep(6000);
  say(inc, "長輩", "我沒事啦，只是坐下來撿東西。");
  say(inc, "機器人", "好的，那我就不通知家人了。起來的時候慢慢來喔。");
  inc.outcome = "CANCELLED"; inc.outcomeLabel = "長者表示沒事，已取消"; inc.end = Date.now();
  await api("PATCH", `/api/device/incidents/${inc.id}`, inc);
  log(c.g("→ 家人會收到「長輩表示沒事」（一般通知）"));
}

async function scenarioButton() {
  const inc = newIncident("BUTTON", "長輩按下「我需要幫忙」");
  inc.pre = inc.pre.map((f) => ({ ...f, deg: 3, p: pose(0) })); inc.post = []; // 按鈕求救：人是站著的
  log(c.b("情境：長輩按「我需要幫忙」"));
  say(inc, "長輩", "（按下「我需要幫忙」）");
  await api("POST", "/api/device/incidents", inc);
  openIncidents.set(inc.id, inc);
  await sleep(1500);
  say(inc, "機器人", `${name()}，我馬上通知家人。`);
  inc.outcome = "ALERTED"; inc.outcomeLabel = "無回應或求救，已發出警報"; inc.end = Date.now();
  await api("PATCH", `/api/device/incidents/${inc.id}`, inc);
  log(c.r("→ 已發出警報（緊急通知）"));
}

// ---------------------------------------------------------------- 主程式
async function main() {
  console.log(c.b("\nNeara 虛擬機器人") + `（後端：${API}）`);
  const code = await ensureRegistered();
  await beat();
  if (!paired) {
    const pc = code || (await api("POST", "/api/device/pairing-code", {})).pairingCode;
    console.log(`\n  家屬配對碼：${c.b(String(pc))}（10 分鐘內有效）`);
    console.log("  在家屬 App：新手引導第 2 步，或首頁右下「新增長輩」→ 輸入這 6 位數\n");
  }
  await postHealth();
  await postActivity();
  setInterval(beat, 30_000);
  setInterval(postActivity, 60 * 60_000);
  setInterval(postHealth, 10 * 60_000);

  const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
  const menu = () => console.log(`
${c.b("要模擬什麼？")}
  1  跌倒 → 長輩沒有回應 → 警報（約 25 秒）
  2  跌倒 → 長輩說沒事 → 取消
  3  長輩按「我需要幫忙」
  4  重新產生配對碼
  5  離線測試：停止回報 35 分鐘（家人會收到「機器人離線」）
  q  結束（機器人會被當成離線；重跑會沿用同一台）`);
  menu();
  for await (const line of rl) {
    const k = line.trim();
    try {
      if (Date.now() < offlineUntil && k !== "q") { log("（離線測試中，先不動作）"); continue; }
      if (k === "1") await scenarioAlert();
      else if (k === "2") await scenarioOk();
      else if (k === "3") await scenarioButton();
      else if (k === "4") { const r = await api("POST", "/api/device/pairing-code", {}); log(`家屬配對碼：${c.b(String(r.pairingCode))}（10 分鐘內有效）`); }
      else if (k === "5") {
        offlineUntil = Date.now() + 35 * 60_000;
        setTimeout(() => log("恢復回報（家人會看到機器人回到在線）"), 35 * 60_000);
        log("停止回報 35 分鐘；30 分鐘沒回報家人會收到離線通知（排程每 5 分鐘檢查一次）");
      } else if (k === "q") { rl.close(); process.exit(0); }
      else if (k) console.log("請輸入 1–5 或 q");
    } catch (e) { log(c.r(`失敗：${e.message}`)); }
    menu();
  }
}
main().catch((e) => { console.error(c.r(`\n✘ ${e.message}`)); process.exit(1); });
