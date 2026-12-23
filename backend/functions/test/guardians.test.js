"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");
const H = require("../lib/handlers");
const C = require("../lib/core");
const { fakeDeps } = require("./fakes");

const req = (method, path, body, auth) => ({ method, path, body, headers: auth ? { authorization: auth } : {} });
const MIN = 60 * 1000;

/** 建一台機器人＋三位家人（大明主要、小美、阿華）＋一位守護中心值班員。 */
async function setup() {
  const f = fakeDeps(); const d = f.deps;
  const devId = "dev-aaaa-bbbb-cccc";
  const reg = await H.route(d, req("POST", "/api/device/register", { deviceId: devId }));
  const auth = `Device ${devId}:${reg.deviceKey}`;
  const b1 = await H.bindDevice(d, "ming", { code: reg.pairingCode, relation: "兒子" });
  assert.equal(b1.primary, true, "第一個綁的人是主要監護人");
  const inv = await H.createInviteCode(d, "ming", { deviceId: devId });
  const b2 = await H.bindDevice(d, "mei", { code: inv.code, relation: "女兒" });
  assert.equal(b2.primary, false);
  const inv2 = await H.createInviteCode(d, "mei", { deviceId: devId });
  await H.bindDevice(d, "hua", { code: inv2.code, relation: "孫子女" });
  await assert.rejects(H.createInviteCode(d, "stranger", { deviceId: devId }), /沒有權限/);
  for (const [uid, name] of [["ming", "大明"], ["mei", "小美"], ["hua", "阿華"]]) {
    await d.db.collection("users").doc(uid).set({ fcmTokens: [`tok-${uid}`] }, { merge: true });
    await H.updateMyProfile(d, uid, { displayName: name });
  }
  await d.db.collection("users").doc("guard1").set({ role: "guardian", displayName: "林專員", fcmTokens: ["tok-guard"] });
  await H.updateDeviceConfig(d, "ming", { deviceId: devId, elderName: "王阿嬤" });
  assert.deepEqual(f.store.docs.get(`devices/${devId}`).memberNames, { ming: "大明", mei: "小美", hua: "阿華" }, "名稱同步到裝置");
  return { f, d, devId, auth };
}

const tokensOf = (sent) => sent.flatMap((p) => p.tokens).sort();

test("核心：升級步驟、心率合併、事件前後心率", () => {
  assert.deepEqual(C.escalationStep(["a", "b", "c"], 0, 0), { who: "a", nextAt: C.ESCALATE_MS });
  assert.deepEqual(C.escalationStep(["a", "b", "c"], 2, 0), { who: "c", nextAt: null });
  assert.deepEqual(C.escalationStep(["a"], 0, 0), { who: "a", nextAt: null });
  assert.deepEqual(C.guardianOrder({ members: ["x", "y", "z"], guardianOrder: ["z", "gone", "x"] }), ["z", "x", "y"]);
  const now = 10_000_000;
  const hr = C.mergeHeartRate([{ t: now - 3 * 3600e3, bpm: 70 }, { t: now - 60e3, bpm: 74 }], [{ t: now - 60e3, bpm: 74 }, { t: now, bpm: 300 }, { t: now - 30e3, bpm: 80 }], now);
  assert.deepEqual(hr.map((s) => s.bpm), [74, 80], "去掉 2 小時前、重複、不合理的值");
  const v = C.vitalsAround([{ t: 100, bpm: 74 }, { t: 200, bpm: 100 }, { t: 300, bpm: 112 }], 150);
  assert.deepEqual([v.hrBefore, v.hrAfter], [74, 112]);
  assert.equal(C.vitalsAround([], 1), null);
  assert.equal(C.normalizePhone("0912-345-678"), "0912345678");
  assert.equal(C.normalizePhone("abc"), null);
});

test("警報：守護中心＋第 1 位同時通知，3 分鐘沒人接手依序升級，按「我來處理」就停", async () => {
  const { f, d, devId } = await setup();
  const inc = { id: "NEARA-esc-1", deviceId: devId, outcome: "PENDING", reason: "LYING", start: d.now() };
  const r = await H.onIncidentWritten(d, devId, inc, { ...inc, outcome: "ALERTED" });
  assert.equal(r.msg.level, "critical");
  assert.deepEqual(tokensOf(f.sent.push.splice(0)), ["tok-guard", "tok-ming"], "中心＋第 1 位同時");
  const path = `devices/${devId}/incidents/${inc.id}`;
  await f.store.docs.set(path, { ...f.store.docs.get(path), ...inc, outcome: "ALERTED" });
  assert.equal(f.store.docs.get(path).escNextAt, d.now() + 3 * MIN);

  const due = async () => (await d.db.collection("devices").doc(devId).collection("incidents").get()).docs;
  f.advance(2 * MIN);
  assert.equal(await H.escalateDue(d, await due()), 0, "還沒到 3 分鐘");
  f.advance(1 * MIN);
  assert.equal(await H.escalateDue(d, await due()), 1);
  const second = f.sent.push.splice(0);
  assert.deepEqual(tokensOf(second), ["tok-mei"], "第 2 位");
  assert.match(second[0].msg.body, /兒子 3 分鐘內沒有接手/);

  // 小美按「我來處理」→ 通知已收到的大明，之後不再升級
  const ack = await H.ackIncident(d, "mei", { deviceId: devId, incidentId: inc.id });
  assert.equal(ack.by, "小美");
  assert.deepEqual(tokensOf(f.sent.push.splice(0)), ["tok-ming"]);
  f.advance(10 * MIN);
  assert.equal(await H.escalateDue(d, await due()), 0);
  assert.equal(f.sent.push.length, 0, "阿華不會收到");
  const again = await H.ackIncident(d, "ming", { deviceId: devId, incidentId: inc.id });
  assert.equal(again.already, true);
});

test("沒人接手會一路升級到最後一位，之後停止；結案的不升級", async () => {
  const { f, d, devId } = await setup();
  const path = `devices/${devId}/incidents/NEARA-esc-2`;
  const inc = { id: "NEARA-esc-2", deviceId: devId, outcome: "ALERTED", reason: "LYING", start: d.now() };
  await f.store.docs.set(path, inc);
  await H.onIncidentWritten(d, devId, { ...inc, outcome: "PENDING" }, inc);
  f.sent.push.length = 0;
  const due = async () => (await d.db.collection("devices").doc(devId).collection("incidents").get()).docs;
  const order = [];
  for (let i = 0; i < 4; i++) { f.advance(3 * MIN); await H.escalateDue(d, await due()); order.push(...tokensOf(f.sent.push.splice(0))); }
  assert.deepEqual(order, ["tok-mei", "tok-hua"]);
  assert.equal(f.store.docs.get(path).escNextAt, null);

  // 另一件：已結案就不升級
  const p3 = `devices/${devId}/incidents/NEARA-esc-3`;
  await f.store.docs.set(p3, { ...inc, id: "NEARA-esc-3", escLevel: 0, escNotified: ["ming"], escNextAt: d.now(), resolved: d.now() });
  assert.equal(await H.escalateDue(d, await due()), 0);
});

test("試用期間預設通知中心；basic 方案不通知中心", async () => {
  const { f, d, devId } = await setup();
  await d.db.collection("devices").doc(devId).update({ plan: "basic" });
  const inc = { id: "NEARA-esc-4", deviceId: devId, outcome: "PENDING", reason: "LYING", start: d.now() };
  const r = await H.onIncidentWritten(d, devId, inc, { ...inc, outcome: "ALERTED" });
  assert.equal(r.center, false);
  assert.deepEqual(tokensOf(f.sent.push), ["tok-ming"]);
});

test("一般通知依偏好；調整順序、移除、權限", async () => {
  const { f, d, devId, auth } = await setup();
  await H.updateMyProfile(d, "mei", { notifyPrefs: { checking: false, emergency: false } });
  assert.equal(f.store.docs.get("users/mei").notifyPrefs.checking, false);
  assert.equal(f.store.docs.get("users/mei").notifyPrefs.emergency, undefined, "不認得的偏好（例如想關緊急警報）不會寫入");
  const inc = { id: "NEARA-info-1", deviceId: devId, outcome: "PENDING", reason: "LYING", reasonLabel: "偵測到疑似跌倒", start: d.now() };
  await H.onIncidentWritten(d, devId, null, inc);
  assert.deepEqual(tokensOf(f.sent.push.splice(0)), ["tok-hua", "tok-ming"], "小美關了「確認中」通知");

  await assert.rejects(H.updateGuardians(d, "mei", { deviceId: devId, order: ["mei", "ming", "hua"] }), /主要監護人/);
  await assert.rejects(H.updateGuardians(d, "ming", { deviceId: devId, order: ["mei", "ming"] }), /所有監護人/);
  await H.updateGuardians(d, "ming", { deviceId: devId, order: ["mei", "ming", "hua"] });
  assert.deepEqual(f.store.docs.get(`devices/${devId}`).guardianOrder, ["mei", "ming", "hua"]);
  // 現在小美是主要監護人，可以移除阿華；大明不行
  await assert.rejects(H.updateGuardians(d, "ming", { deviceId: devId, remove: "hua" }), /主要監護人/);
  await H.updateGuardians(d, "mei", { deviceId: devId, remove: "hua" });
  assert.deepEqual(f.store.docs.get(`devices/${devId}`).members.sort(), ["mei", "ming"]);
  assert.equal(f.store.docs.get(`devices/${devId}`).memberNames.hua, undefined);
  // 每個人都可以退出自己
  await H.updateGuardians(d, "ming", { deviceId: devId, remove: "ming" });
  assert.deepEqual(f.store.docs.get(`devices/${devId}`).members, ["mei"]);
  assert.deepEqual(f.store.docs.get("users/ming").devices, []);
  await assert.rejects(H.updateMyProfile(d, "mei", { phone: "電話" }), /格式/);

  // 心跳帶回撥號清單（依順序、只含有電話且沒關自動來電的人）
  await H.updateMyProfile(d, "mei", { phone: "0912-345-678" });
  const hb = await H.route(d, req("POST", "/api/device/heartbeat", { state: "MONITOR", integrations: { healthConnect: "NO_PERMISSION" }, lastTalkAt: d.now() - 1000 }, auth));
  assert.equal(hb.paired, true);
  assert.equal(f.store.docs.get(`devices/${devId}`).lastTalkAt, d.now() - 1000);
  assert.deepEqual(hb.config.callList, [{ name: "小美", phone: "0912345678" }]);
  await H.updateMyProfile(d, "mei", { notifyPrefs: { autoCall: false } });
  const hb2 = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.deepEqual(hb2.config.callList, []);
  assert.equal(f.store.docs.get(`devices/${devId}`).integrations.healthConnect.status, "NO_PERMISSION");
});

test("手錶資料：上傳心率 → 事件報告帶事件前後心率；機器人心跳拿到誰接手", async () => {
  const { f, d, devId, auth } = await setup();
  const t0 = d.now();
  await H.route(d, req("POST", "/api/device/health", { hr: [{ t: t0 - 60e3, bpm: 74 }], stepsToday: 2840 }, auth));
  const incident = {
    schema: "neara.incident.v1", id: "NEARA-hr-1", deviceId: devId, reason: "LYING", start: t0, outcome: "PENDING", dialog: [], pre: [], post: [],
  };
  await H.route(d, req("POST", "/api/device/incidents", incident, auth));
  const path = `devices/${devId}/incidents/NEARA-hr-1`;
  assert.deepEqual([f.store.docs.get(path).vitals.hrBefore, f.store.docs.get(path).vitals.hrAfter], [74, null]);
  f.advance(2 * MIN);
  await H.route(d, req("POST", "/api/device/health", { hr: [{ t: t0 + 60e3, bpm: 112 }] }, auth));
  await H.route(d, { ...req("POST", "/api/device/incidents/NEARA-hr-1", { ...incident, outcome: "ALERTED" }, auth), headers: { authorization: auth, "x-http-method-override": "PATCH" } });
  assert.equal(f.store.docs.get(path).vitals.hrAfter, 112);
  assert.equal(f.store.docs.get(`devices/${devId}/health/latest`).stepsToday, 2840);
  assert.equal(f.store.docs.get(`devices/${devId}`).integrations.healthConnect.status, "OK");

  await H.ackIncident(d, "ming", { deviceId: devId, incidentId: "NEARA-hr-1" });
  const hb = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.deepEqual(hb.ackedIncidents, [{ id: "NEARA-hr-1", by: "大明" }]);
});

test("離線通知只發一次、恢復後重置；每日摘要只發給有開的人", async () => {
  const { f, d, devId, auth } = await setup();
  const devs = async () => (await d.db.collection("devices").get()).docs;
  f.advance(20 * MIN);
  assert.equal(await H.notifyOffline(d, await devs()), 0);
  f.advance(15 * MIN);
  assert.equal(await H.notifyOffline(d, await devs()), 1);
  assert.match(f.sent.push.at(-1).msg.title, /離線/);
  assert.equal(await H.notifyOffline(d, await devs()), 0, "不重複通知");
  await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(f.store.docs.get(`devices/${devId}`).offlineNotified, false);

  f.sent.push.length = 0;
  assert.equal(await H.dailySummary(d, await devs()), 0, "預設沒開每日摘要");
  await H.updateMyProfile(d, "hua", { notifyPrefs: { daily: true } });
  await H.route(d, req("POST", "/api/device/health", { stepsToday: 3100 }, auth));
  assert.equal(await H.dailySummary(d, await devs()), 1);
  assert.deepEqual(f.sent.push[0].tokens, ["tok-hua"]);
  assert.match(f.sent.push[0].msg.body, /沒有任何跌倒偵測，走了 3,100 步/);
});

test("長輩資料表單 → 整理成文字；測試警報只發給自己、每分鐘一次", async () => {
  const { f, d, devId } = await setup();
  await H.updateDeviceConfig(d, "mei", { deviceId: devId, elder: { age: "82歲", living: "獨居", meds: "降血壓藥（早上一顆）", allergies: "無", history: "" } });
  const dev = f.store.docs.get(`devices/${devId}`);
  assert.equal(dev.profile, "82 歲，獨居\n慣用藥物：降血壓藥（早上一顆）\n過敏：無");
  assert.equal(dev.elder.age, "82");
  f.sent.push.length = 0;
  const r = await H.sendTestAlert(d, "mei", { deviceId: devId });
  assert.equal(r.push, 1);
  assert.deepEqual(f.sent.push[0].tokens, ["tok-mei"], "只發給自己");
  assert.equal(f.sent.push[0].msg.level, "critical");
  await assert.rejects(H.sendTestAlert(d, "mei", { deviceId: devId }), /一分鐘/);
  f.advance(61 * 1000);
  await H.sendTestAlert(d, "mei", { deviceId: devId });
  await assert.rejects(H.sendTestAlert(d, "stranger", { deviceId: devId }), /沒有權限/);
});

test("刪除帳號：從所有機器人移除、主要監護人由下一位遞補、刪除資料與登入帳號", async () => {
  const { f, d, devId } = await setup();
  const { code } = await H.createLineLinkCode(d, "ming");
  assert.ok(f.store.docs.get(`lineLinks/${code}`));
  const r = await H.deleteMyAccount(d, "ming");
  assert.equal(r.devicesLeft, 1);
  const dev = f.store.docs.get(`devices/${devId}`);
  assert.deepEqual(dev.guardianOrder, ["mei", "hua"], "小美遞補為主要監護人");
  assert.ok(!dev.members.includes("ming"));
  assert.equal(dev.memberNames.ming, undefined);
  assert.equal(f.store.docs.get("users/ming"), undefined);
  assert.equal(f.store.docs.get(`lineLinks/${code}`), undefined);
  assert.deepEqual(f.sent.deletedAuth, ["ming"]);
  await H.updateGuardians(d, "mei", { deviceId: devId, remove: "hua" }); // 小美現在有主要監護人權限
  await assert.rejects(H.deleteMyAccount(d, null), /登入/);
});

test("視訊通話：響鈴 → 機器人接聽拿到憑證；警報中自動接通；過期與掛斷", async () => {
  const { f, d, devId, auth } = await setup();
  await H.route(d, req("POST", "/api/device/heartbeat", { fcmToken: "robot-token" }, auth));
  const c = await H.startVideoCall(d, "mei", { deviceId: devId });
  assert.equal(c.autoAnswer, false, "平常要長輩按接聽");
  assert.ok(c.token.startsWith("007") && c.appId && c.channel.startsWith("neara-"));
  assert.deepEqual(f.sent.robot.at(-1), { token: "robot-token", data: { type: "call", callId: c.callId, fromName: "小美", autoAnswer: "0" } });
  const hb = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.deepEqual(hb.incomingCall, { callId: c.callId, fromName: "小美", autoAnswer: false }, "推播沒到時心跳也看得到");
  const ans = await H.route(d, req("POST", `/api/device/calls/${c.callId}/answer`, {}, auth));
  assert.equal(ans.uid, 100);
  assert.equal(ans.channel, c.channel);
  assert.ok(ans.token.startsWith("007"));
  assert.equal(f.store.docs.get(`devices/${devId}/calls/${c.callId}`).status, "active");
  await assert.rejects(H.route(d, req("POST", `/api/device/calls/${c.callId}/answer`, {}, auth)), /結束/);
  await H.endVideoCall(d, "mei", { deviceId: devId, callId: c.callId });
  assert.equal(f.store.docs.get(`devices/${devId}/calls/${c.callId}`).status, "ended");

  // 警報中：自動接通
  await f.store.docs.set(`devices/${devId}/incidents/NEARA-v-1`, { id: "NEARA-v-1", outcome: "ALERTED", resolved: null, start: d.now() });
  const c2 = await H.startVideoCall(d, "ming", { deviceId: devId });
  assert.equal(c2.autoAnswer, true);
  // 沒接：45 秒後過期
  f.advance(46 * 1000);
  await assert.rejects(H.route(d, req("POST", `/api/device/calls/${c2.callId}/answer`, {}, auth)), /結束/);
  const hb2 = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(hb2.incomingCall, null);
  await assert.rejects(H.startVideoCall(d, "stranger", { deviceId: devId }), /沒有權限/);
  await assert.rejects(H.startVideoCall({ ...d, agora: null }, "mei", { deviceId: devId }), /尚未設定視訊/);
});

test("機器人打視訊給家人：推播到家人手機、家人接聽拿憑證、機器人看得到狀態；拒接、沒接、沒裝 App", async () => {
  const { f, d, devId, auth } = await setup();
  const r = await H.route(d, req("POST", "/api/device/calls/outgoing", { to: "mei" }, auth));
  assert.equal(r.uid, 100);
  assert.ok(r.token.startsWith("007") && r.channel.startsWith("neara-"));
  const p = f.sent.push.at(-1);
  assert.deepEqual(p.tokens, ["tok-mei"]);
  assert.equal(p.msg.level, "call");
  assert.equal(p.msg.data.type, "call");
  assert.equal(p.msg.data.callId, r.callId);
  // 機器人自己打出去的，不能當成來電
  const hb = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(hb.incomingCall, null);
  await assert.rejects(H.route(d, req("POST", `/api/device/calls/${r.callId}/answer`, {}, auth)), /打出去/);
  // 已經在響：不能再打
  await assert.rejects(H.route(d, req("POST", "/api/device/calls/outgoing", { to: "ming" }, auth)), /通話中/);
  // 不是打給他的人不能接
  await assert.rejects(H.answerRobotCall(d, "ming", { deviceId: devId, callId: r.callId }), /不是打給你/);
  const a = await H.answerRobotCall(d, "mei", { deviceId: devId, callId: r.callId });
  assert.equal(a.uid, 1);
  assert.equal(a.channel, r.channel);
  assert.equal((await H.route(d, req("POST", `/api/device/calls/${r.callId}/status`, {}, auth))).status, "active");
  await H.route(d, req("POST", `/api/device/calls/${r.callId}/end`, {}, auth));
  assert.equal(f.store.docs.get(`devices/${devId}/calls/${r.callId}`).status, "ended");

  // 拒接
  const r2 = await H.route(d, req("POST", "/api/device/calls/outgoing", { to: "mei" }, auth));
  await H.answerRobotCall(d, "mei", { deviceId: devId, callId: r2.callId, action: "decline" });
  assert.equal((await H.route(d, req("POST", `/api/device/calls/${r2.callId}/status`, {}, auth))).status, "declined");
  // 沒接：45 秒後算未接，家人再按也接不到
  const r3 = await H.route(d, req("POST", "/api/device/calls/outgoing", { to: "mei" }, auth));
  f.advance(46 * 1000);
  assert.equal((await H.route(d, req("POST", `/api/device/calls/${r3.callId}/status`, {}, auth))).status, "missed");
  await assert.rejects(H.answerRobotCall(d, "mei", { deviceId: devId, callId: r3.callId }), /結束/);
  // 沒裝 App、不是家人
  await d.db.collection("users").doc("hua").set({ fcmTokens: [] }, { merge: true });
  await assert.rejects(H.route(d, req("POST", "/api/device/calls/outgoing", { to: "hua" }, auth)), /還沒有裝家屬 App/);
  await assert.rejects(H.route(d, req("POST", "/api/device/calls/outgoing", { to: "stranger" }, auth)), /不是這台機器人的家人/);
});

test("警報中的新消息：長輩說沒事、叫救護車 → 通知家人；1 分鐘內不重複；測試事件不通知；即時語音警報模式", async () => {
  const { f, d, devId, auth } = await setup();
  const incident = { schema: "neara.incident.v1", id: "NEARA-up-1", deviceId: devId, reason: "BUTTON", start: d.now(), outcome: "ALERTED", dialog: [], pre: [], post: [] };
  await H.route(d, req("POST", "/api/device/incidents", incident, auth));
  const n0 = f.sent.push.length;
  const r = await H.route(d, req("POST", "/api/device/incidents/NEARA-up-1/update", { kind: "ambulance", text: "叫救護車" }, auth));
  assert.ok(r.notified >= 1);
  const p = f.sent.push.at(-1);
  assert.equal(p.msg.level, "critical");
  assert.match(p.msg.title, /救護車/);
  assert.match(p.msg.body, /叫救護車/);
  const again = await H.route(d, req("POST", "/api/device/incidents/NEARA-up-1/update", { kind: "ambulance" }, auth));
  assert.match(again.skipped, /1 分鐘/);
  const ok = await H.route(d, req("POST", "/api/device/incidents/NEARA-up-1/update", { kind: "elderOk", text: "我沒事了" }, auth));
  assert.ok(ok.notified >= 1);
  assert.equal(f.sent.push.at(-1).msg.level, "info");
  assert.match(f.sent.push.at(-1).msg.title, /還沒解除/);
  assert.ok(f.sent.push.length > n0);
  await assert.rejects(H.route(d, req("POST", "/api/device/incidents/NEARA-up-1/update", { kind: "hack" }, auth)), /kind/);
  await assert.rejects(H.route(d, req("POST", "/api/device/incidents/NEARA-none-1/update", { kind: "elderOk" }, auth)), /找不到/);
  await H.route(d, req("POST", "/api/device/incidents", { ...incident, id: "NEARA-up-2", test: true }, auth));
  const t = await H.route(d, req("POST", "/api/device/incidents/NEARA-up-2/update", { kind: "ambulance" }, auth));
  assert.match(t.skipped, /測試/);

  const setups = [];
  d.liveToken = async (s) => { setups.push(s); return "tok"; };
  await H.route(d, req("POST", "/api/device/live-session", { mode: "alert", reason: "長輩按下「我需要幫忙」" }, auth));
  const names = setups[0].tools[0].functionDeclarations.map((x) => x.name);
  assert.deepEqual(names.sort(), ["call_ambulance", "call_family", "elder_says_ok", "report_condition"]);
  assert.match(setups[0].systemInstruction.parts[0].text, /call_ambulance/);
  assert.match(setups[0].systemInstruction.parts[0].text, /不會解除|才會關/);
});

test("跌倒原因：骨架線索＋畫面交給 AI → 存推測（圖片不存）；AI 連不上用骨架；每月統計只算有拍到的、不算測試", async () => {
  const FC = require("../lib/fallcause");
  const { f, d, devId, auth } = await setup();
  const inc = (id, extra = {}) => ({ schema: "neara.incident.v1", id, deviceId: devId, reason: "LYING", start: d.now(), outcome: "CANCELLED", dialog: [], pre: [], post: [], ...extra });
  const cues = { fallStart: 1, fallAt: 2, before: "walking", pattern: "tilt_first", speedMs: 500, speed: "sudden", movedAfter: false, guess: "trip", evil: "x" };
  await H.route(d, req("POST", "/api/device/incidents", inc("NEARA-fc-1"), auth));
  let asked = null;
  d.vision = async (prompt, images) => { asked = { prompt, images }; return { category: "trip", before: "walking", hazards: ["furniture_leg", "hack", "none"], room: "living", confidence: "medium", summary: "推測：走路時被桌腳絆到，往前撲倒。", suggestion: "桌腳靠邊。" }; };
  const r = await H.route(d, req("POST", "/api/device/incidents/NEARA-fc-1/cause", { cues, images: ["aGVsbG8=", 5, "d29ybGQ="] }, auth));
  assert.equal(asked.images.length, 2, "只收字串圖片");
  assert.match(asked.prompt, /走路/);
  assert.equal(r.cause.category, "trip");
  assert.deepEqual(r.cause.hazards, ["furniture_leg"], "不認得的、none 拿掉");
  assert.equal(r.cause.roomLabel, "客廳");
  assert.equal(r.cause.confidenceLabel, "中");
  assert.equal(r.cause.cues.evil, undefined);
  const saved = f.store.docs.get(`devices/${devId}/incidents/NEARA-fc-1`);
  assert.equal(saved.cause.summary, "推測：走路時被桌腳絆到，往前撲倒。");
  assert.ok(!JSON.stringify(saved).includes("aGVsbG8="), "圖片不保存");
  // AI 連不上：只用骨架，把握程度低
  await H.route(d, req("POST", "/api/device/incidents", inc("NEARA-fc-2"), auth));
  d.vision = async () => null;
  const r2 = await H.route(d, req("POST", "/api/device/incidents/NEARA-fc-2/cause", { cues: { ...cues, guess: "slip" }, images: ["aGVsbG8="] }, auth));
  assert.equal(r2.cause.by, "pose");
  assert.equal(r2.cause.confidence, "low");
  assert.match(r2.cause.summary, /滑倒/);
  await assert.rejects(H.route(d, req("POST", "/api/device/incidents/NEARA-fc-2/cause", {}, auth)), /骨架/);
  await assert.rejects(H.route(d, req("POST", "/api/device/incidents/NEARA-none-9/cause", { cues }, auth)), /找不到/);
  // 測試事件、沒拍到的事件不算
  await H.route(d, req("POST", "/api/device/incidents", inc("NEARA-fc-3", { test: true }), auth));
  await H.route(d, req("POST", "/api/device/incidents/NEARA-fc-3/cause", { cues }, auth));
  await H.route(d, req("POST", "/api/device/incidents", inc("NEARA-fc-4", { reason: "BUTTON" }), auth));
  const st = await H.getFallStats(d, "ming", { deviceId: devId });
  assert.equal(st.total, 2);
  assert.deepEqual(st.byCategory.map((x) => [x.key, x.count]).sort(), [["slip", 1], ["trip", 1]]);
  assert.equal(st.byHazard[0].label, "桌腳、椅腳");
  assert.ok(st.suggestions.some((x) => /走道淨空/.test(x.text)));
  assert.ok(st.suggestions.some((x) => /桌腳/.test(x.text)));
  assert.match(st.month, /^\d{4}-\d{2}$/);
  await assert.rejects(H.getFallStats(d, "stranger", { deviceId: devId }));
  // 上個月的不算
  assert.equal(FC.monthlyStats([{ id: "a", start: FC.taipeiMonthStart(d.now()) - 1, cause: { category: "trip" } }], d.now()).total, 0);
});

test("失效的推播代碼會被刪掉；全部失效時機器人打視訊直接說收不到；測試通知回報送到幾支", async () => {
  const { f, d, devId, auth } = await setup();
  await d.db.collection("users").doc("mei").set({ fcmTokens: ["dead-sim", "tok-mei"] }, { merge: true });
  const t = await H.sendTestPush(d, "mei");
  assert.deepEqual([t.tokens, t.push, t.dead], [2, 1, 1]);
  assert.deepEqual(f.store.docs.get("users/mei").fcmTokens, ["tok-mei"]);
  await assert.rejects(H.sendTestPush(d, "mei"), /一分鐘/);
  // 只剩失效的代碼：打視訊直接回「收不到通知」，代碼也被清掉
  await d.db.collection("users").doc("mei").set({ fcmTokens: ["dead-old"] }, { merge: true });
  await assert.rejects(H.route(d, req("POST", "/api/device/calls/outgoing", { to: "mei" }, auth)), /收不到通知/);
  assert.deepEqual(f.store.docs.get("users/mei").fcmTokens, []);
  // 沒有代碼了：之後判斷成沒裝 App
  await assert.rejects(H.route(d, req("POST", "/api/device/calls/outgoing", { to: "mei" }, auth)), /還沒有裝家屬 App/);
});

test("活動辨識：心跳帶現在的活動、每小時摘要存成一天一份、關心通知 6 小時內只發一次", async () => {
  const { f, d, devId, auth } = await setup();
  const now = d.now();
  await H.route(d, req("POST", "/api/device/heartbeat", { activity: "SITTING" }, auth));
  assert.equal(f.store.docs.get(`devices/${devId}`).activity, "SITTING");
  await H.route(d, req("POST", "/api/device/heartbeat", { activity: "DANCING" }, auth));
  assert.equal(f.store.docs.get(`devices/${devId}`).activity, "SITTING", "不認得的活動不寫");

  const hourStart = now - (now % 3600_000) - 3600_000; // 上一個整點
  const r = await H.route(d, req("POST", "/api/device/activity", { hours: [
    { hourStart, minutes: { SITTING: 40, WALKING: 5, ABSENT: 15, HACK: 99 } },
    { hourStart: hourStart + 123, minutes: { SITTING: 1 } }, // 不是整點 → 忽略
  ] }, auth));
  assert.equal(r.days, 1);
  const local = new Date(hourStart + 8 * 3600_000);
  const doc = f.store.docs.get(`devices/${devId}/activity/${local.toISOString().slice(0, 10)}`);
  assert.deepEqual(doc.hours[String(local.getUTCHours())], { SITTING: 40, WALKING: 5, ABSENT: 15 }, "只收認得的活動");

  // 關心通知：一般等級、發給有開「care」的家人（預設開）；小美關掉就不發給她
  await H.updateMyProfile(d, "mei", { notifyPrefs: { care: false } });
  const before = f.sent.push.length;
  const n1 = await H.route(d, req("POST", "/api/device/notice", { kind: "inactive", text: "王阿嬤坐了 2 小時沒動" }, auth));
  assert.equal(n1.notified, 2);
  const msg = f.sent.push.at(-1);
  assert.equal(msg.msg.level, "info");
  assert.deepEqual(msg.tokens.sort(), ["tok-hua", "tok-ming"]);
  assert.equal(f.sent.push.length, before + 1);
  const n2 = await H.route(d, req("POST", "/api/device/notice", { kind: "inactive", text: "again" }, auth));
  assert.ok(n2.skipped, "6 小時內不重複");
  await assert.rejects(H.route(d, req("POST", "/api/device/notice", { kind: "spam" }, auth)), /kind/);
});

test("人臉辨識同意：家人開關會記錄誰、何時，機器人心跳拿得到同意狀態與可登記的名字", async () => {
  const { f, d, devId, auth } = await setup();
  let hb = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(hb.config.faceRecognition, false, "預設不開");
  assert.deepEqual(hb.config.people, ["王阿嬤", "大明", "小美", "阿華"]);
  await H.updateDeviceConfig(d, "mei", { deviceId: devId, faceRecognition: true });
  assert.equal(f.store.docs.get(`devices/${devId}`).faceRecognition.by, "mei");
  hb = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(hb.config.faceRecognition, true);
  await assert.rejects(H.updateDeviceConfig(d, "stranger", { deviceId: devId, faceRecognition: true }), /沒有權限/);
});

test("展示：家屬按模擬跌倒 → 推播機器人＋心跳備援；30 秒內不能連按；DEMO 事件照常通知", async () => {
  const { f, d, devId, auth } = await setup();
  await H.route(d, req("POST", "/api/device/heartbeat", { fcmToken: "robot-token" }, auth));
  const r = await H.demoFall(d, "mei", { deviceId: devId });
  assert.equal(r.robotPushed, true);
  assert.equal(r.robotOnline, true);
  const at = f.store.docs.get(`devices/${devId}`).demoFallAt;
  assert.deepEqual(f.sent.robot.at(-1), { token: "robot-token", data: { type: "demo_fall", at: String(at) } });
  const hb = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(hb.demoFallAt, at, "推播沒到時心跳也看得到");
  await assert.rejects(H.demoFall(d, "mei", { deviceId: devId }), /30 秒/);
  await assert.rejects(H.demoFall(d, "stranger", { deviceId: devId }), /沒有權限/);
  f.advance(61 * 1000);
  const hb2 = await H.route(d, req("POST", "/api/device/heartbeat", {}, auth));
  assert.equal(hb2.demoFallAt, null, "超過 60 秒就不再給");
  const v = C.validateIncident({ schema: "neara.incident.v1", id: "NEARA-demo-1", deviceId: devId, reason: "DEMO", reasonLabel: "展示：遠端模擬跌倒", start: 1, outcome: "PENDING" }, devId);
  assert.deepEqual(v.errs, []);
  assert.equal(v.summary.test, false, "展示事件不是測試：照常通知");
  assert.equal(v.summary.demo, true);
  assert.match(C.notificationFor(null, v.summary, "王阿嬤").body, /（偵測到疑似跌倒）/, "推播跟真的一樣");
});
