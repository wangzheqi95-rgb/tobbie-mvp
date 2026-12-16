"use strict";
/** 第 4 批：機器人聽懂指令（打電話、傳 LINE、提醒、天氣、時間農曆）。 */
const test = require("node:test");
const assert = require("node:assert/strict");
const H = require("../lib/handlers");
const A = require("../lib/assistant");
const { fakeDeps } = require("./fakes");

const req = (method, path, body, auth) => ({ method, path, body, headers: auth ? { authorization: auth } : {} });

/** 機器人＋兩位家人：大明（兒子，有電話、有 LINE）、小美（女兒，有電話、沒 LINE）。 */
async function setup() {
  const f = fakeDeps(Date.UTC(2026, 11, 6, 6, 0)); // 台灣 2026-12-06 14:00
  const d = f.deps;
  const devId = "dev-assist-0001";
  const reg = await H.route(d, req("POST", "/api/device/register", { deviceId: devId }));
  const auth = `Device ${devId}:${reg.deviceKey}`;
  await H.bindDevice(d, "ming", { code: reg.pairingCode, relation: "兒子" });
  const inv = await H.createInviteCode(d, "ming", { deviceId: devId });
  await H.bindDevice(d, "mei", { code: inv.code, relation: "女兒" });
  await H.updateMyProfile(d, "ming", { displayName: "大明", phone: "0912-345-678" });
  await H.updateMyProfile(d, "mei", { displayName: "小美", phone: "0922333444" });
  await d.db.collection("users").doc("ming").set({ lineUserId: "U-ming" }, { merge: true });
  await H.updateDeviceConfig(d, "ming", { deviceId: devId, elderName: "王阿嬤" });
  return { f, d, devId, auth };
}

/** 假的 Gemini：依最後一句話回傳工具呼叫，並記下收到的系統資訊。 */
function fakeGemini(f, calls) {
  f.deps.chat = async (name, history, ctx) => {
    f.lastCtx = ctx;
    const last = history[history.length - 1].text;
    for (const [word, call] of calls) if (last.includes(word)) return { text: "", call };
    return { text: `${name}好～`, call: null };
  };
}

test("時間、農曆", () => {
  assert.equal(A.lunarDay(1), "初一");
  assert.equal(A.lunarDay(10), "初十");
  assert.equal(A.lunarDay(15), "十五");
  assert.equal(A.lunarDay(20), "二十");
  assert.equal(A.lunarDay(28), "廿八");
  assert.equal(A.lunarDay(30), "三十");
  const n = A.taipeiNow(Date.UTC(2026, 11, 6, 6, 5));
  assert.equal(n.date, "2026-12-06");
  assert.equal(n.hour, 14);
  assert.match(n.text, /^2026年12月6日 星期日 14:05/);
  assert.match(n.text, /農曆十月/, "有農曆");
  assert.equal(A.taipeiNow(Date.UTC(2026, 11, 6, 17, 0)).date, "2026-12-07", "台灣已經過午夜");
  assert.equal(A.nextDate("2026-12-31"), "2027-01-01");
});

test("找家人：名字、稱謂、部分符合", () => {
  const cs = [{ name: "大明", relation: "兒子" }, { name: "小美", relation: "女兒" }];
  assert.equal(A.findContact(cs, "女兒").name, "小美");
  assert.equal(A.findContact(cs, "小美").name, "小美");
  assert.equal(A.findContact(cs, "我女兒").name, "小美");
  assert.equal(A.findContact(cs, "孫子"), null);
  assert.equal(A.normCity("台中市"), "臺中市");
  assert.equal(A.normCity("火星"), "臺北市");
});

test("聊天：一般聊天照舊，系統資訊帶入時間、家人、提醒、縣市", async () => {
  const { f, d, auth } = await setup();
  fakeGemini(f, []);
  const r = await H.route(d, req("POST", "/api/device/chat", {
    name: "王阿嬤", city: "台中市", history: [{ role: "user", text: "今天好冷" }],
    reminders: [{ text: "吃藥", hour: 8, minute: 0, repeat: "daily" }],
  }, auth));
  assert.equal(r.reply, "王阿嬤好～");
  assert.equal(r.action, undefined);
  assert.equal(f.lastCtx.city, "臺中市");
  assert.deepEqual(f.lastCtx.contacts.map((c) => [c.name, c.relation]), [["大明", "兒子"], ["小美", "女兒"]]);
  assert.equal(f.lastCtx.reminders[0].text, "吃藥");
  assert.match(f.lastCtx.now.text, /2026年12月6日/);
  const prompt = A.assistantPrompt("王阿嬤", f.lastCtx);
  // 每位家人標明能不能傳 LINE（AI 才不會答應做不到的事）
  const line = Object.fromEntries(f.lastCtx.contacts.map((c) => [c.name, c.line]));
  assert.match(prompt, line["小美"] ? /小美（女兒，已綁 LINE）/ : /小美（女兒，還沒綁 LINE，不能傳 LINE）/);
  assert.match(prompt, line["大明"] ? /大明（兒子(，[^）]*)?已綁 LINE）/ : /大明（兒子(，[^）]*)?還沒綁 LINE/);
  // 固定規則：只能做哪些事、不能播音樂
  assert.match(prompt, /不能播放音樂/);
  assert.match(prompt, /我還不會這個/);
  assert.match(prompt, /每天 08:00 吃藥/);
});

test("打電話：找到家人就問要不要打；沒有電話、找不到都說清楚", async () => {
  const { f, d, auth } = await setup();
  fakeGemini(f, [["女兒", { name: "call_family", args: { who: "女兒" } }], ["孫子", { name: "call_family", args: { who: "孫子" } }]]);
  const r = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "打給女兒" }] }, auth));
  assert.equal(r.reply, "要打電話給小美嗎？");
  assert.deepEqual(r.action, { type: "call", name: "小美", phone: "0922333444", to: "mei", app: false });
  const r2 = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "打給孫子" }] }, auth));
  assert.match(r2.reply, /找不到孫子/);
  assert.equal(r2.action, undefined);
  await d.db.collection("users").doc("mei").set({ phone: "" }, { merge: true });
  const r3 = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "打給女兒" }] }, auth));
  assert.match(r3.reply, /小美還沒有裝家屬 App，也沒有填電話/);
  // 有裝家屬 App：改打視訊（不用電話卡）
  await d.db.collection("users").doc("mei").set({ fcmTokens: ["tok-mei"] }, { merge: true });
  const r4 = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "打給女兒" }] }, auth));
  assert.equal(r4.reply, "要打視訊給小美嗎？");
  assert.deepEqual(r4.action, { type: "video", name: "小美", to: "mei" });
});

test("傳 LINE：要先確認；只能傳給有綁 LINE 的家人；確認後才真的送出", async () => {
  const { f, d, auth } = await setup();
  fakeGemini(f, [
    ["兒子", { name: "send_line", args: { who: "兒子", message: "我晚點吃飯" } }],
    ["女兒", { name: "send_line", args: { who: "女兒", message: "明天來看我" } }],
  ]);
  const r = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "跟兒子說我晚點吃飯" }] }, auth));
  assert.equal(r.reply, "要傳給大明：「我晚點吃飯」，對嗎？");
  assert.deepEqual(r.action, { type: "line", to: "ming", name: "大明", text: "我晚點吃飯" });
  assert.equal(f.sent.line.length, 0, "還沒確認，不會先送");
  const r2 = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "跟女兒說明天來看我" }] }, auth));
  assert.match(r2.reply, /小美還沒有加 LINE 通知/);

  await H.route(d, req("POST", "/api/device/line-message", { to: "ming", text: "我晚點吃飯" }, auth));
  assert.deepEqual(f.sent.line.pop(), { to: "U-ming", text: "【王阿嬤透過 Neara 機器人傳給您】\n我晚點吃飯" });
  await assert.rejects(H.route(d, req("POST", "/api/device/line-message", { to: "mei", text: "嗨" }, auth)), /還沒綁 LINE/);
  await assert.rejects(H.route(d, req("POST", "/api/device/line-message", { to: "stranger", text: "嗨" }, auth)), /不是這台機器人的家人/);
  await assert.rejects(H.route(d, req("POST", "/api/device/line-message", { to: "ming", text: "  " }, auth)), /沒有內容/);
});

test("提醒：新增、取消、時間不合理就再問", async () => {
  const { f, d, auth } = await setup();
  fakeGemini(f, [
    ["不用", { name: "cancel_reminder", args: { text: "吃藥" } }],
    ["吃藥", { name: "set_reminder", args: { text: "吃藥", hour: 8, minute: 0, repeat: "daily" } }],
    ["醫生", { name: "set_reminder", args: { text: "看醫生", hour: 14, minute: 30, repeat: "once", date: "2026-12-07" } }],
    ["亂", { name: "set_reminder", args: { text: "吃藥", hour: 27, minute: 0, repeat: "daily" } }],
  ]);
  const chat = async (t) => H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: t }] }, auth));
  const r = await chat("每天早上八點提醒我吃藥");
  assert.equal(r.reply, "好，每天早上8點提醒您吃藥。");
  assert.deepEqual(r.action, { type: "reminder_add", text: "吃藥", hour: 8, minute: 0, repeat: "daily" });
  const r2 = await chat("明天下午兩點半提醒我看醫生");
  assert.equal(r2.reply, "好，那天下午2點30分提醒您看醫生。");
  assert.deepEqual(r2.action, { type: "reminder_add", text: "看醫生", hour: 14, minute: 30, repeat: "once", date: "2026-12-07" });
  const r3 = await chat("亂設");
  assert.equal(r3.action, undefined);
  const r4 = await chat("吃藥提醒不用了");
  assert.deepEqual(r4.action, { type: "reminder_cancel", text: "吃藥" });
});

test("天氣：後端查好整理成一句話；沒設金鑰、查不到都有交代", async () => {
  const now = A.taipeiNow(Date.UTC(2026, 11, 6, 2, 0)); // 台灣早上 10 點
  const el = (name, vals) => ({ elementName: name, time: vals.map((v, i) => ({ startTime: ["2026-12-06 06:00:00", "2026-12-06 18:00:00", "2026-12-07 06:00:00"][i], parameter: { parameterName: v } })) });
  const body = { records: { location: [{ locationName: "臺中市", weatherElement: [
    el("Wx", ["多雲", "陰短暫雨", "晴時多雲"]), el("PoP", ["20", "60", "10"]), el("MinT", ["16", "15", "14"]),
    el("MaxT", ["24", "18", "25"]), el("CI", ["舒適", "寒冷", "舒適"]),
  ] }] } };
  let asked = "";
  const fetchFn = async (url) => { asked = url; return { ok: true, json: async () => body }; };
  const t = await A.weatherText({ key: "k", fetchFn, city: "台中市", day: "today", now });
  assert.equal(t, "臺中市今天多雲，16到24度，舒適。應該不會下雨。");
  assert.match(decodeURIComponent(asked), /locationName=臺中市/);
  const t2 = await A.weatherText({ key: "k", fetchFn, city: "台中市", day: "tomorrow", now });
  assert.equal(t2, "臺中市明天晴時多雲，14到25度，舒適。應該不會下雨。");
  body.records.location[0].weatherElement[1] = el("PoP", ["70", "60", "10"]);
  assert.match(await A.weatherText({ key: "k", fetchFn, city: "台中市", day: "today", now }), /下雨機率70%，出門記得帶傘喔。$/);
  assert.match(await A.weatherText({ key: "", fetchFn, city: "台中市", day: "today", now }), /還沒設定好/);
  assert.match(await A.weatherText({ key: "k", fetchFn: async () => ({ ok: false, status: 500 }), city: "台中市", day: "today", now }), /查不到天氣/);

  // 透過聊天
  const { f, d, auth } = await setup();
  fakeGemini(f, [["傘", { name: "get_weather", args: { day: "today" } }]]);
  f.deps.weather = async (city, day) => `${city}${day}晴`;
  const r = await H.route(d, req("POST", "/api/device/chat", { city: "高雄市", history: [{ role: "user", text: "要帶傘嗎" }] }, auth));
  assert.equal(r.reply, "高雄市today晴");
});

test("結束聊天：AI 判斷想結束，只回一句", async () => {
  const { f, d, auth } = await setup();
  fakeGemini(f, [["停", { name: "end_chat", args: {} }]]);
  const r = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "你可以停了" }] }, auth));
  assert.deepEqual(r, { reply: "好，有事再叫我。", action: { type: "end" } });
});

test("心跳設定：家人電話清單（辨認來電用）", async () => {
  const { d, auth } = await setup();
  const b = await H.route(d, req("POST", "/api/device/heartbeat", { state: "MONITOR" }, auth));
  assert.deepEqual(b.config.contacts, [
    { name: "大明", relation: "兒子", phone: "0912345678" },
    { name: "小美", relation: "女兒", phone: "0922333444" },
  ]);
  assert.deepEqual(b.config.callList.map((c) => c.name), ["大明", "小美"]);
});

test("提醒雲端同步：機器人送變動、家屬 App 新增刪除、心跳帶回", async () => {
  const { f, d, devId, auth } = await setup();
  // 舊機器人：還沒有雲端提醒欄位，心跳不帶 reminders（機器人會把手機上的傳上來）
  let b = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(b.config.reminders, undefined);
  const r1 = await H.route(d, req("POST", "/api/device/reminders", { ops: [
    { op: "add", reminder: { id: "rA", text: "吃藥", hour: 8, minute: 0, repeat: "daily" } },
    { op: "add", reminder: { id: "rB", text: "看醫生", hour: 14, minute: 30, repeat: "once", date: "2026-12-07" } },
    { op: "add", reminder: { id: "rC", text: "吃藥", hour: 8, minute: 0, repeat: "daily" } },
    { op: "add", reminder: { text: "", hour: 9, minute: 0 } },
    { op: "add", reminder: { text: "沒日期", hour: 9, minute: 0, repeat: "once" } },
  ] }, auth));
  assert.deepEqual(r1.reminders.map((r) => r.id), ["rB", "rC"], "同內容同時間只留一則；不合格的不收");
  const add = await H.updateReminders(d, "mei", { deviceId: devId, add: { text: "量血壓", hour: 20, minute: 0, repeat: "daily" } });
  assert.equal(add.reminders.length, 3);
  const id = add.reminders[2].id;
  await assert.rejects(H.updateReminders(d, "mei", { deviceId: devId, add: { text: "x", hour: 25, minute: 0 } }), /不對/);
  await assert.rejects(H.updateReminders(d, "stranger", { deviceId: devId, remove: id }), /沒有權限/);
  b = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.deepEqual(b.config.reminders.map((r) => r.text), ["看醫生", "吃藥", "量血壓"]);
  await H.updateReminders(d, "mei", { deviceId: devId, remove: id });
  const r2 = await H.route(d, req("POST", "/api/device/reminders", { ops: [{ op: "cancel", text: "藥" }] }, auth));
  assert.deepEqual(r2.reminders.map((r) => r.text), ["看醫生"]);
  assert.equal(H.applyReminderOps([], Array.from({ length: 25 }, (_, i) => ({ op: "add", reminder: { text: "事" + i, hour: 9, minute: 0, repeat: "daily" } })), 1).length, 20);
});

test("家屬設定縣市、機器人名字；心跳帶給機器人", async () => {
  const { d, devId, auth } = await setup();
  await H.updateDeviceConfig(d, "mei", { deviceId: devId, city: "台中市", robotName: "小福" });
  const b = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(b.config.city, "臺中市");
  assert.equal(b.config.robotName, "小福");
  await assert.rejects(H.updateDeviceConfig(d, "mei", { deviceId: devId, city: "火星市" }), /不認識的縣市/);
  await assert.rejects(H.updateDeviceConfig(d, "mei", { deviceId: devId, robotName: "R2D2" }), /2 到 4 個中文字/);
});

test("對話紀錄：家屬同意才記，存資料庫＋試算表，90 天後刪除", async () => {
  const { f, d, devId, auth } = await setup();
  fakeGemini(f, [["女兒", { name: "call_family", args: { who: "女兒" } }]]);
  const rows = [];
  f.deps.sheetAppend = async (row) => { rows.push(row); };
  const chats = () => [...f.store.docs.keys()].filter((k) => k.startsWith(`devices/${devId}/chats/`));
  await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "今天好冷" }] }, auth));
  assert.equal(chats().length, 0, "沒同意不記");
  assert.equal(rows.length, 0);
  await H.updateDeviceConfig(d, "ming", { deviceId: devId, chatLog: true });
  assert.equal(f.store.docs.get(`devices/${devId}`).chatLog.by, "ming", "記錄誰同意");
  let b = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(b.config.chatLog, true);
  await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "model", text: "我在！" }, { role: "user", text: "今天好冷" }] }, auth));
  await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "打給女兒" }] }, auth));
  const logged = chats().map((k) => f.store.docs.get(k));
  assert.deepEqual(logged.map((c) => [c.user, c.reply, c.action]), [["今天好冷", "王阿嬤好～", null], ["打給女兒", "要打電話給小美嗎？", "call"]]);
  assert.equal(rows.length, 2);
  assert.deepEqual(rows[1].slice(1), ["王阿嬤", devId.slice(-6), "打給女兒", "要打電話給小美嗎？", "call"]);
  assert.match(rows[1][0], /^2026年12月6日/);
  // 試算表寫不進去也不影響聊天
  f.deps.sheetAppend = async () => { throw new Error("boom"); };
  const r = await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "你好" }] }, auth));
  assert.equal(r.reply, "王阿嬤好～");
  // 關掉就不再記
  await H.updateDeviceConfig(d, "ming", { deviceId: devId, chatLog: false });
  const n = chats().length;
  await H.route(d, req("POST", "/api/device/chat", { history: [{ role: "user", text: "你好" }] }, auth));
  assert.equal(chats().length, n);
  // 90 天後刪除
  f.advance(91 * 24 * 3600 * 1000);
  let sheetCutoff = null;
  d.sheetPurge = async (c) => { sheetCutoff = c; return 3; };
  await H.purgeExpired(d, async () => [], async (cutoff) => (await d.db.collection("devices").doc(devId).collection("chats").where("t", "<", cutoff).get()).docs);
  assert.equal(chats().length, 0);
  assert.equal(sheetCutoff, d.now() - 90 * 24 * 3600 * 1000, "試算表也用同一個 90 天期限清");
  // 試算表清不掉（例如取消分享）也不影響資料庫照常清
  d.sheetPurge = async () => { throw new Error("403"); };
  await H.purgeExpired(d, async () => [], async () => []);
});

test("測試事件（暫停中或模擬跌倒）：照樣記錄，不通知任何人", async () => {
  const { f, d, devId } = await setup();
  const base = { id: "NEARA-test-1", deviceId: devId, start: d.now(), outcome: "PENDING", reason: "LYING", test: true };
  assert.equal(await H.onIncidentWritten(d, devId, null, base), null);
  assert.equal(await H.onIncidentWritten(d, devId, base, { ...base, outcome: "ALERTED" }), null);
  assert.notEqual(await H.onIncidentWritten(d, devId, null, { ...base, id: "NEARA-real-1", test: false }), null, "正式事件照常通知");
  const C = require("../lib/core");
  const v = C.validateIncident({ schema: "neara.incident.v1", id: "NEARA-test-2", deviceId: devId, reason: "TEST", outcome: "ALERTED", start: 1 }, devId);
  assert.equal(v.summary.test, true);
  assert.equal(C.notificationFor(null, v.summary, "王阿嬤"), null);
});

test("AI 規則：預設規則、管理員修改後馬上生效、修改紀錄、家人注意事項、安全規則固定", async () => {
  const { f, d, devId, auth } = await setup();
  const C = require("../lib/core");
  let prompt = "";
  f.deps.chat = async (name, history, ctx) => { prompt = A.assistantPrompt(name, ctx); return { text: "好", call: null }; };
  const talk = () => H.route(d, req("POST", "/api/device/chat", { name: "王阿嬤", history: [{ role: "user", text: "你好" }] }, auth));
  await talk();
  assert.match(prompt, /^你是一台住在長輩家裡的居家陪伴機器人，正在跟「王阿嬤」聊天。/);
  assert.ok(prompt.includes(C.DEFAULT_AI_RULES.persona) && prompt.includes(C.DEFAULT_AI_RULES.commands), "沒設過用預設");
  assert.ok(prompt.trim().endsWith(C.SAFETY_RULES), "安全規則固定在最後");

  await d.db.collection("users").doc("boss").set({ role: "admin", displayName: "小黑" });
  await d.db.collection("users").doc("staff").set({ role: "guardian", displayName: "林專員" });
  await assert.rejects(H.updateAiRules(d, "staff", { persona: "a", commands: "b" }), /只有管理員/);
  await assert.rejects(H.updateAiRules(d, "ming", { persona: "a", commands: "b" }), /只有管理員/);
  await assert.rejects(H.getAiRules(d, "ming"), /沒有權限/);
  await assert.rejects(H.updateAiRules(d, "boss", { persona: " ", commands: "b" }), /不能是空的/);
  await H.updateAiRules(d, "boss", { persona: "每次只回一句，不要反問。", commands: "要打電話就呼叫工具。" });
  await talk();
  assert.ok(prompt.includes("每次只回一句，不要反問。") && !prompt.includes("常常用一個簡單的問題結尾"), "改完下一句就生效");
  assert.ok(prompt.trim().endsWith(C.SAFETY_RULES), "改了規則，安全規則還在");
  f.advance(1000);
  await H.updateAiRules(d, "boss", { persona: "第二版", commands: "第二版指令" });
  const seen = await H.getAiRules(d, "staff");
  assert.equal(seen.canEdit, false, "值班員只能看");
  assert.equal(seen.persona, "第二版");
  assert.deepEqual(seen.history.map((h) => h.persona), ["第二版", "每次只回一句，不要反問。"], "修改紀錄新的在前");
  assert.equal(seen.history[0].byName, "小黑");
  assert.equal((await H.getAiRules(d, "boss")).canEdit, true);

  // 家人填的注意事項，只影響這位長輩
  await H.updateDeviceConfig(d, "mei", { deviceId: devId, aiNotes: "阿嬤聽台語比較習慣，用詞簡單；不要提到爺爺。" });
  await talk();
  assert.match(prompt, /家人提醒你跟王阿嬤聊天時要注意：阿嬤聽台語比較習慣/);
  await H.updateDeviceConfig(d, "mei", { deviceId: devId, aiNotes: "x".repeat(400) });
  assert.equal(f.store.docs.get(`devices/${devId}`).aiNotes.length, 300);
});

test("即時語音：臨時通行證鎖住整份設定（規則、注意事項、安全規則、工具、聲音），金鑰不給機器人", async () => {
  const { f, d, auth, devId } = await setup();
  await H.updateDeviceConfig(d, "ming", { deviceId: devId, aiNotes: "阿嬤耳朵不好，講慢一點" });
  // 沒設定 → 503，機器人改用一般聊天
  d.liveToken = null;
  await assert.rejects(H.route(d, req("POST", "/api/device/live-session", {}, auth)), (e) => e.status === 503);
  const setups = [];
  d.liveToken = async (setup) => {
    setups.push(setup);
    if (setup.model.endsWith(A.LIVE_MODELS[0])) throw new Error("model not found");
    return "auth_tokens/abc";
  };
  const r = await H.route(d, req("POST", "/api/device/live-session", { voice: "Charon", city: "臺中市" }, auth));
  assert.equal(r.token, "auth_tokens/abc");
  assert.equal(r.model, A.LIVE_MODELS[1], "第一個模型不能用就換下一個");
  assert.equal(r.voice, "Charon");
  assert.match(r.url, /BidiGenerateContentConstrained$/);
  assert.ok(!JSON.stringify(r).includes("GEMINI"), "回給機器人的沒有金鑰");
  const s = setups[1];
  const prompt = s.systemInstruction.parts[0].text;
  assert.match(prompt, /王阿嬤/);
  assert.match(prompt, /講慢一點/, "家人注意事項");
  assert.match(prompt, /臺中市/);
  assert.match(prompt, /台灣華語/, "即時語音說話方式");
  assert.ok(prompt.trim().endsWith(require("../lib/core").SAFETY_RULES), "安全規則固定在最後");
  assert.match(require("../lib/core").SAFETY_RULES, /回報緊急狀況/);
  assert.equal(s.generationConfig.speechConfig.voiceConfig.prebuiltVoiceConfig.voiceName, "Charon");
  assert.ok(s.tools[0].functionDeclarations.some((x) => x.name === "report_emergency"));
  assert.deepEqual(s.inputAudioTranscription, {});
  // 不認得的聲音 → 預設；接續上一段
  const r2 = await H.route(d, req("POST", "/api/device/live-session", { voice: "Hacker", resume: "h-123" }, auth));
  assert.equal(r2.voice, "Aoede");
  assert.deepEqual(setups[setups.length - 1].sessionResumption, { handle: "h-123" });
});

test("即時語音的功能：打電話、傳 LINE 要長輩說好才執行；緊急狀況直接回報；天氣、提醒照舊", async () => {
  const { f, d, auth } = await setup();
  f.deps.weather = async () => "臺北市今天晴天。";
  const tool = (name, args) => H.route(d, req("POST", "/api/device/live-tool", { name, args }, auth));
  const a = await tool("call_family", { who: "女兒" });
  assert.ok(!a.action, "還沒確認不能打");
  assert.match(a.result, /要打電話給小美嗎/);
  const b = await tool("call_family", { who: "女兒", confirmed: true });
  assert.deepEqual(b.action, { type: "call", name: "小美", phone: "0922333444", to: "mei", app: false });
  const c = await tool("send_line", { who: "兒子", message: "我晚點吃飯", confirmed: true });
  assert.equal(c.action.type, "line");
  assert.equal(c.action.text, "我晚點吃飯");
  const nl = await tool("send_line", { who: "女兒", message: "嗨", confirmed: true });
  assert.ok(!nl.action, "沒綁 LINE 不能傳");
  const e = await tool("report_emergency", { what: "跌倒了" });
  assert.deepEqual(e.action, { type: "emergency", what: "跌倒了" });
  assert.equal((await tool("get_weather", { day: "today" })).result, "臺北市今天晴天。");
  const rem = await tool("set_reminder", { text: "吃藥", hour: 8, minute: 0, repeat: "daily" });
  assert.equal(rem.action.type, "reminder_add");
  assert.equal((await tool("end_chat", {})).action.type, "end");
});

test("即時語音的逐字稿：家屬同意才記", async () => {
  const { f, d, auth, devId } = await setup();
  const chats = () => [...f.store.docs.keys()].filter((k) => k.includes("/chats/"));
  await H.route(d, req("POST", "/api/device/live-log", { user: "今天好冷", reply: "對呀，要多穿一點喔。" }, auth));
  assert.equal(chats().length, 0, "沒同意不記");
  await H.updateDeviceConfig(d, "ming", { deviceId: devId, chatLog: true });
  await H.route(d, req("POST", "/api/device/live-log", { user: "今天好冷", reply: "對呀，要多穿一點喔。", action: "get_weather" }, auth));
  assert.equal(chats().length, 1);
});

test("沒有任何家人綁 LINE／有電話：不給 AI「傳 LINE」「打電話」功能，提示也寫明做不到", () => {
  const names = (ctx) => A.toolsFor(ctx, A.TOOLS)[0].functionDeclarations.map((f) => f.name);
  const none = { contacts: [{ name: "小黑", relation: "女兒", line: false, phone: false }] };
  assert.ok(!names(none).includes("send_line"));
  assert.ok(!names(none).includes("call_family"));
  assert.ok(names(none).includes("set_reminder"));
  const some = { contacts: [{ name: "小黑", relation: "女兒", line: false, phone: true }, { name: "大明", relation: "兒子", line: true, phone: false }] };
  assert.ok(names(some).includes("send_line") && names(some).includes("call_family"));
  assert.ok(names({ contacts: [{ name: "小美", relation: "女兒" }] }).includes("send_line"), "舊資料沒標就照舊");
  assert.ok(!names({ contacts: [] }).includes("send_line"), "沒有家人就不給");
  assert.ok(names({ contacts: [{ name: "小黑", relation: "女兒", line: false, phone: false, app: true }] }).includes("call_family"), "沒電話但有裝 App：可以打視訊");
  const p = A.assistantPrompt("王阿嬤", { now: A.taipeiNow(0), contacts: none.contacts, reminders: [] });
  assert.match(p, /目前沒有任何家人綁 LINE，所以不能傳 LINE/);
  assert.match(p, /不要主動提議幫忙打電話或傳 LINE/);
  const live = A.liveSetup({ model: "m", name: "王阿嬤", ctx: { now: A.taipeiNow(0), contacts: none.contacts, reminders: [] }, voice: "Aoede" });
  const ln = live.tools[0].functionDeclarations.map((f) => f.name);
  assert.ok(!ln.includes("send_line") && ln.includes("report_emergency"), "即時語音也一樣，但緊急回報一定在");
});

test("跌倒詢問（即時語音）：只有回報狀況一個工具，不確定不能當沒事", () => {
  const s = A.liveConfirmSetup({ model: "m", name: "王阿嬤", reason: "長者往下掉後消失在畫面中", voice: "Kore" });
  const names = s.tools[0].functionDeclarations.map((f) => f.name);
  assert.deepStrictEqual(names, ["report_status"], "不能打電話、傳 LINE");
  assert.deepStrictEqual(s.tools[0].functionDeclarations[0].parameters.properties.status.enum, ["ok", "help", "unclear"]);
  const p = s.systemInstruction.parts[0].text;
  assert.match(p, /王阿嬤/);
  assert.match(p, /長者往下掉後消失在畫面中/);
  assert.match(p, /絕對不要猜 ok/);
  assert.strictEqual(s.generationConfig.speechConfig.voiceConfig.prebuiltVoiceConfig.voiceName, "Kore");
  assert.ok(!("sessionResumption" in s), "跌倒詢問很短，不用接續");
});
