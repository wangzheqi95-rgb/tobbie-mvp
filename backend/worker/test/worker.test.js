import test from "node:test";
import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import { handle, scheduled, makeDeps, jobsAt, liveToken } from "../src/index.js";
import { encodeValue, decodeValue, mergeMask, quoteField } from "../src/firestore.js";
import { verifyIdToken, sheetPurge, sheetRowDay } from "../src/google.js";
import { fakeGoogle } from "./fake-google.js";

const BASE = "https://neara-api.example.workers.dev";

function setup(extraEnv = {}) {
  const g = fakeGoogle();
  const env = { ...g.env, ...extraEnv };
  const call = (method, path, body, headers = {}) =>
    handle(new Request(BASE + path, { method, headers: { "content-type": "application/json", ...headers }, body: body === undefined ? undefined : JSON.stringify(body) }), env, g.fetchFn);
  const app = async (name, uid, data) => {
    const r = await call("POST", `/api/app/${name}`, data, uid ? { authorization: `Bearer ${g.idToken(uid)}` } : {});
    return { status: r.status, body: await r.json() };
  };
  const dev = async (method, path, body, key) => {
    const r = await call(method, path, body, key ? { authorization: key } : {});
    return { status: r.status, body: await r.json() };
  };
  const db = () => makeDeps(env, g.fetchFn).db;
  return { g, env, call, app, dev, db };
}

const incident = (deviceId, over = {}) => ({
  schema: "neara.incident.v1", id: `inc-${Date.now()}`, deviceId, reason: "LYING", reasonLabel: "躺在地上",
  start: Date.now(), outcome: "PENDING", outcomeLabel: "確認中", dialog: [{ t: 1, who: "機器人", text: "您還好嗎？" }],
  pre: [{ t: 0, deg: 10, p: [[0.1, 0.2, 0.9]] }], post: [], ...over,
});

test("Firestore 格式轉換：數字、巢狀物件、陣列、位元組都能來回", () => {
  const sample = { n: 3, d: 1.5, s: "中文", b: true, z: null, arr: [1, "a", { x: 2 }], m: { deep: { k: "v" } }, bytes: Buffer.from([1, 2, 255]) };
  const back = decodeValue(encodeValue(sample));
  assert.deepEqual({ ...back, bytes: [...back.bytes] }, { ...sample, bytes: [1, 2, 255] });
  assert.equal(quoteField("9abc"), "`9abc`");
  assert.equal(quoteField("ok_1"), "ok_1");
  assert.deepEqual(mergeMask({ a: 1, m: { "9u": "x", y: { z: 1 } }, e: {}, arr: [1] }), ["a", "m.`9u`", "m.y.z", "e", "arr"]);
});

test("登入憑證：正確才放行；過期、別的專案、亂碼都擋", async () => {
  const g = fakeGoogle();
  assert.equal(await verifyIdToken(g.idToken("u1"), "neara-care", g.fetchFn), "u1");
  assert.equal(await verifyIdToken(g.idToken("u1", { exp: Math.floor(Date.now() / 1000) - 10 }), "neara-care", g.fetchFn), null);
  assert.equal(await verifyIdToken(g.idToken("u1", { aud: "other" }), "neara-care", g.fetchFn), null);
  const t = g.idToken("u1").split(".");
  assert.equal(await verifyIdToken(`${t[0]}.${Buffer.from(JSON.stringify({ sub: "admin" })).toString("base64url")}.${t[2]}`, "neara-care", g.fetchFn), null, "改內容簽章就不對");
  assert.equal(await verifyIdToken("garbage", "neara-care", g.fetchFn), null);
});

test("完整流程：註冊 → 配對 → 事件 → 警報通知 → 升級 → 接手 → 結案 → 視訊 → 清除", async () => {
  const { g, app, dev, db, call } = setup({ AGORA_APP_ID: "970CA35de60c44645bbae8a215061b33", AGORA_APP_CERT: "5CFd2fd1755d40ecb72977518be15d3b", LINE_CHANNEL_TOKEN: "x" });
  // 數字開頭的 uid（測欄位名稱的反引號）
  const A = "1uidDaughter", B = "uidSon";
  await db().collection("users").doc(A).set({ displayName: "小美", fcmTokens: ["tokA"], lineUserId: "Uline" });
  await db().collection("users").doc(B).set({ displayName: "阿明", fcmTokens: ["tokB", "BAD"] });

  // 機器人註冊
  const devId = "robot-12345678";
  const reg = await dev("POST", "/api/device/register", { deviceId: devId, model: "Pixel" });
  assert.equal(reg.status, 200);
  const key = `Device ${devId}:${reg.body.deviceKey}`;
  assert.equal((await dev("POST", "/api/device/heartbeat", {}, "Device x:y")).status, 401);

  // 家屬 App：沒登入不行；用配對碼綁定
  assert.equal((await app("bindDevice", null, { code: reg.body.pairingCode })).status, 401);
  const bind = await app("bindDevice", A, { code: reg.body.pairingCode, relation: "女兒" });
  assert.equal(bind.status, 200);
  assert.equal(bind.body.primary, true);
  const inv = await app("createInviteCode", A, { deviceId: devId });
  assert.equal((await app("bindDevice", B, { code: inv.body.code, relation: "兒子" })).body.primary, false);
  const d0 = (await db().collection("devices").doc(devId).get()).data();
  assert.deepEqual(d0.guardianOrder, [A, B]);
  assert.equal(d0.relations[A], "女兒", "數字開頭的 uid 也能當欄位名稱");
  await app("updateDeviceConfig", A, { deviceId: devId, elderName: "王阿嬤" });

  // 心跳
  const hb = await dev("POST", "/api/device/heartbeat", { state: "MONITOR", lastTalkAt: Date.now() }, key);
  assert.equal(hb.body.paired, true);
  assert.equal(hb.body.config.elderName, "王阿嬤");

  // 事件（含照片）→ 自動發「確認中」通知（模擬觸發器）
  const inc = incident(devId);
  const jpeg = Buffer.from([0xff, 0xd8, 0xff, 0x00, 0x10]);
  const r1 = await dev("POST", "/api/device/incidents", { ...inc, snapshotJpegBase64: jpeg.toString("base64") }, key);
  assert.equal(r1.status, 200);
  const path = `devices/${devId}/incidents/${inc.id}`;
  const s1 = (await db().collection("devices").doc(devId).collection("incidents").doc(inc.id).get()).data();
  assert.equal(s1.hasSnapshot, true);
  const snap = (await db().collection("devices").doc(devId).collection("incidents").doc(inc.id).collection("files").doc("snapshot").get()).data();
  assert.deepEqual([...snap.jpeg], [...jpeg], "照片以位元組存進 Firestore");
  assert.equal(g.docs.get(`${path}/files/snapshot`).jpeg.bytesValue, jpeg.toString("base64"));
  assert.match(g.sent.fcm.at(-1).notification.title, /確認狀況/);

  // 沒回應 → 警報：只通知第 1 位（小美），推播＋LINE
  g.sent.fcm.length = 0;
  await dev("PATCH", `/api/device/incidents/${inc.id}`, { ...inc, outcome: "ALERTED", outcomeLabel: "已發出警報" }, key);
  assert.deepEqual(g.sent.fcm.map((m) => m.token), ["tokA"]);
  assert.equal(g.sent.fcm[0].android.notification.channel_id, "neara_critical");
  assert.equal(g.sent.line.at(-1).to, "Uline");
  const s2 = (await db().collection("devices").doc(devId).collection("incidents").doc(inc.id).get()).data();
  assert.ok(s2.escNextAt > Date.now(), "排好 3 分鐘後升級");

  // 排程：3 分鐘沒人接手 → 通知第 2 位（阿明）；BAD token 失敗不影響
  g.sent.fcm.length = 0;
  const ESC = { escalate: true };
  assert.deepEqual(await scheduled(g.env, g.fetchFn, Date.now() + 60_000, ESC), { escalated: 0 }, "還沒到時間");
  assert.deepEqual(await scheduled(g.env, g.fetchFn, Date.now() + 4 * 60_000, ESC), { escalated: 1 });
  assert.deepEqual(g.sent.fcm.map((m) => m.token), ["tokB"]);

  // 阿明按「我來處理」→ 機器人心跳收到；小美收到「已接手」
  const ack = await app("ackIncident", B, { deviceId: devId, incidentId: inc.id });
  assert.equal(ack.body.by, "阿明");
  const hb2 = await dev("POST", "/api/device/heartbeat", { state: "ALERT" }, key);
  assert.deepEqual(hb2.body.ackedIncidents, [{ id: inc.id, by: "阿明" }]);

  // 結案 → 全家收到「警報已解除」
  g.sent.fcm.length = 0;
  await app("resolveIncident", A, { deviceId: devId, incidentId: inc.id, note: "沒事了" });
  assert.ok(g.sent.fcm.every((m) => /解除/.test(m.notification.title)) && g.sent.fcm.length >= 2);
  const hb3 = await dev("POST", "/api/device/heartbeat", {}, key);
  assert.deepEqual(hb3.body.resolvedIncidents, [inc.id]);

  // 視訊：家人打 → 機器人接聽拿到憑證
  const vc = await app("startVideoCall", A, { deviceId: devId });
  assert.equal(vc.status, 200);
  assert.match(vc.body.token, /^007/);
  const ans = await dev("POST", `/api/device/calls/${vc.body.callId}/answer`, {}, key);
  assert.equal(ans.body.channel, vc.body.channel);
  assert.equal((await app("endVideoCall", A, { deviceId: devId, callId: vc.body.callId })).status, 200);

  // 別人看不到別台機器人
  assert.equal((await app("resolveIncident", "stranger", { deviceId: devId, incidentId: inc.id })).status, 403);
  assert.equal((await app("noSuchAction", A, {})).status, 404);

  // 91 天後清除：事件、照片、骨架、通知紀錄全部刪掉
  const later = Date.now() + 91 * 24 * 3600 * 1000;
  assert.equal((await scheduled(g.env, g.fetchFn, later, { purge: true })).purged, 1);
  assert.ok(![...g.docs.keys()].some((k) => k.startsWith(path)), "子集合也清乾淨");

  // 刪除帳號
  const del = await app("deleteMyAccount", B, {});
  assert.equal(del.body.devicesLeft, 1);
  assert.deepEqual(g.sent.deletedAuth, [B]);
  assert.deepEqual((await db().collection("devices").doc(devId).get()).data().guardianOrder, [A]);
  assert.ok(g.sent.oauth <= 1, "Google 權杖有重複使用");

  // 健康檢查：深度檢查會實際讀資料庫，只回報金鑰有沒有設
  assert.equal((await call("GET", "/health")).status, 200);
  const deep = await (await call("GET", "/health?deep=1")).json();
  assert.equal(deep.firestore, "ok");
  assert.equal(deep.secrets.AGORA_APP_ID, true);
  assert.equal(deep.secrets.GEMINI_KEY, false);
  assert.ok(!JSON.stringify(deep).includes("970CA35d"), "不洩漏金鑰內容");
});

test("排程：每晚摘要分批跑、每台一天只發一次；離線只通知一次", async () => {
  const { g, db } = setup();
  const A = "uA";
  await db().collection("users").doc(A).set({ fcmTokens: ["tokA"], notifyPrefs: { checking: true, cancelled: true, offline: true, daily: true, autoCall: true } });
  for (let i = 0; i < 5; i++) {
    await db().collection("devices").doc(`dev-${i}`).set({ members: [A], guardianOrder: [A], elderName: `長輩${i}`, lastSeen: Date.now() - 3600_000, offlineNotified: false });
  }
  await db().collection("devices").doc("dev-nobody").set({ members: [], lastSeen: 0, offlineNotified: false });
  const now = Date.now();
  const D = { daily: true };
  const r1 = await scheduled(g.env, g.fetchFn, now, D);
  const r2 = await scheduled(g.env, g.fetchFn, now + 60_000, D);
  const r3 = await scheduled(g.env, g.fetchFn, now + 120_000, D);
  assert.deepEqual([r1.daily, r2.daily, r3.daily], [3, 2, 0]);
  assert.equal(g.sent.fcm.filter((m) => /平安摘要/.test(m.notification.title)).length, 5);

  g.sent.fcm.length = 0;
  let total = 0;
  for (let i = 0; i < 3; i++) total += (await scheduled(g.env, g.fetchFn, now, { offline: true })).offline;
  assert.equal(total, 5, "5 台各通知一次，沒有家人的那台不會卡住後面");
  assert.equal(g.sent.fcm.filter((m) => /離線/.test(m.notification.title)).length, 5);
});

test("排程時間表（台灣時間）：每分鐘升級、每 5 分鐘離線、21 點摘要、3 點清除", () => {
  const at = (hh, mm) => Date.UTC(2026, 11, 2, hh - 8, mm); // 台灣時間 → UTC
  assert.deepEqual(jobsAt(at(14, 3)), { escalate: true, offline: false, daily: false, purge: false });
  assert.deepEqual(jobsAt(at(14, 5)), { escalate: true, offline: true, daily: false, purge: false });
  assert.equal(jobsAt(at(21, 0)).daily, true);
  assert.equal(jobsAt(at(21, 30)).daily, false);
  assert.equal(jobsAt(at(3, 10)).purge, true);
  assert.equal(jobsAt(at(4, 0)).purge, false);
});

test("LINE webhook：簽章錯就拒絕；綁定碼正確就綁定並回覆", async () => {
  const { g, env, call, app, db } = setup({ LINE_CHANNEL_SECRET: "sec", LINE_CHANNEL_TOKEN: "tok" });
  const r0 = await call("POST", "/line/webhook", { events: [] }, { "x-line-signature": "bad" });
  assert.equal(r0.status, 401);
  await db().collection("users").doc("u1").set({ displayName: "小美" });
  const code = (await app("createLineLinkCode", "u1", {})).body.code;
  const body = JSON.stringify({ events: [{ type: "message", replyToken: "rt", message: { type: "text", text: code }, source: { userId: "Uxyz" } }] });
  const sig = createHmac("sha256", "sec").update(body).digest("base64");
  const r = await handle(new Request(BASE + "/line/webhook", { method: "POST", headers: { "x-line-signature": sig }, body }), env, g.fetchFn);
  assert.equal(r.status, 200);
  assert.equal((await db().collection("users").doc("u1").get()).data().lineUserId, "Uxyz");
  assert.match(g.sent.lineReply.at(-1).messages[0].text, /綁定成功/);
});

test("守護中心網頁跨網域：自家網域放行，其他網域不給 CORS 標頭", async () => {
  const { call } = setup();
  const ok = await call("OPTIONS", "/api/app/ackIncident", undefined, { origin: "https://neara-care.web.app" });
  assert.equal(ok.status, 204);
  assert.equal(ok.headers.get("access-control-allow-origin"), "https://neara-care.web.app");
  const bad = await call("OPTIONS", "/api/app/ackIncident", undefined, { origin: "https://evil.example" });
  assert.equal(bad.headers.get("access-control-allow-origin"), null);
});

test("試算表 90 天自動刪：只刪最上面整天都過期的列，標題列不動", async () => {
  const g = fakeGoogle();
  const calls = [];
  const rows = [["2026年8月1日 星期六 10:00"], ["2026年8月30日 星期日 09:00"], ["2026年9月20日 星期日 08:00"], ["2026年12月1日 星期二 08:00"]];
  const fetchFn = async (url, init = {}) => {
    const u = String(url);
    if (!u.startsWith("https://sheets.googleapis.com")) return g.fetchFn(url, init);
    calls.push({ u, body: init.body });
    if (u.includes("fields=sheets")) return new Response(JSON.stringify({ sheets: [{ properties: { sheetId: 7, title: "工作表1" } }] }));
    if (u.includes("/values/")) return new Response(JSON.stringify({ values: rows }));
    if (u.endsWith(":batchUpdate")) return new Response("{}");
    return new Response("no", { status: 404 });
  };
  assert.equal(sheetRowDay("2026年12月6日 星期日 20:46"), Date.UTC(2026, 11, 5, 16));
  assert.equal(sheetRowDay("標題"), null);
  const cutoff = Date.UTC(2026, 8, 1); // 9/1 之前的刪
  const n = await sheetPurge(g.env, "SHEET", cutoff, fetchFn);
  assert.equal(n, 2);
  const del = JSON.parse(calls.find((c) => c.u.endsWith(":batchUpdate")).body).requests[0].deleteDimension.range;
  assert.deepEqual(del, { sheetId: 7, dimension: "ROWS", startIndex: 1, endIndex: 3 });
  // 沒有過期的就不呼叫刪除
  calls.length = 0;
  assert.equal(await sheetPurge(g.env, "SHEET", Date.UTC(2026, 6, 1), fetchFn), 0);
  assert.ok(!calls.some((c) => c.u.endsWith(":batchUpdate")));
});

test("即時語音臨時通行證：金鑰放在標頭、只能用一次、會過期；第一種寫法被拒就換第二種", async () => {
  const seen = [];
  const mk = (statuses) => async (url, init) => {
    seen.push({ url: String(url), headers: init.headers, body: JSON.parse(init.body) });
    const st = statuses.shift();
    return st === 200 ? new Response(JSON.stringify({ name: "auth_tokens/xyz" })) : new Response("bad", { status: st });
  };
  const setup = { model: "models/m1", generationConfig: { responseModalities: ["AUDIO"], speechConfig: { v: 1 } }, systemInstruction: { parts: [{ text: "hi" }] }, tools: [] };
  const now = Date.UTC(2026, 11, 6, 12, 0);
  assert.equal(await liveToken({ GEMINI_KEY: "K" }, setup, mk([200]), now), "auth_tokens/xyz");
  assert.equal(seen[0].url, "https://generativelanguage.googleapis.com/v1beta/auth_tokens");
  assert.equal(seen[0].headers["x-goog-api-key"], "K");
  assert.equal(seen[0].body.uses, 1);
  assert.equal(seen[0].body.newSessionExpireTime, "2026-12-06T12:02:00.000Z");
  assert.deepEqual(seen[0].body.bidiGenerateContentSetup, setup);
  seen.length = 0;
  assert.equal(await liveToken({ GEMINI_KEY: "K" }, setup, mk([400, 200]), now), "auth_tokens/xyz");
  assert.equal(seen[1].body.liveConnectConstraints.model, "models/m1");
  assert.deepEqual(seen[1].body.liveConnectConstraints.config.responseModalities, ["AUDIO"]);
  seen.length = 0;
  await assert.rejects(liveToken({ GEMINI_KEY: "K" }, setup, mk([403]), now), /403/);
  assert.equal(seen.length, 1, "金鑰被拒就不用再試");
});
