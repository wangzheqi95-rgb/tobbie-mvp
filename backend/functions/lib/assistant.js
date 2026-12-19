"use strict";
/**
 * 機器人聽懂指令（第 4 批）：聊天時讓 Gemini 判斷長輩這句話是「聊天」還是「要做事」。
 * 要做事時 Gemini 回傳函式呼叫（function calling），後端把它整理成機器人看得懂的動作：
 *   打電話 call、傳 LINE line、新增提醒 reminder_add、取消提醒 reminder_cancel；天氣直接在後端查好回答。
 * 時間、日期、農曆不用工具：寫進系統提示，Gemini 直接回答。
 * 打電話、傳 LINE 一定由機器人先問長輩「要…嗎？」，長輩說好才做（後端只回傳要做什麼）。
 */
const C = require("./core");

const TZ = "Asia/Taipei";
const WEEK = ["日", "一", "二", "三", "四", "五", "六"];
const CN_NUM = ["", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"];

/** 農曆日：1 → 初一、20 → 二十、21 → 廿一、30 → 三十。 */
function lunarDay(n) {
  if (n <= 10) return "初" + CN_NUM[n];
  if (n < 20) return "十" + CN_NUM[n - 10];
  if (n === 20) return "二十";
  if (n < 30) return "廿" + CN_NUM[n - 20];
  return "三十";
}

/** 台灣現在的日期、時間、星期、農曆（給 Gemini 直接回答「今天幾號」）。 */
function taipeiNow(ms) {
  const d = new Date(ms);
  const p = Object.fromEntries(new Intl.DateTimeFormat("en-CA", {
    timeZone: TZ, year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false, weekday: "short",
  }).formatToParts(d).map((x) => [x.type, x.value]));
  const hour = Number(p.hour) % 24;
  const wd = new Date(Date.UTC(+p.year, +p.month - 1, +p.day)).getUTCDay();
  let lunar = "";
  try {
    const lp = Object.fromEntries(new Intl.DateTimeFormat("zh-TW-u-ca-chinese", { timeZone: TZ, month: "long", day: "numeric" })
      .formatToParts(d).map((x) => [x.type, x.value]));
    if (lp.month && lp.day) lunar = `農曆${lp.month.replace(/^一月$/, "正月")}${lunarDay(Number(lp.day))}`;
  } catch (_) { /* 沒有農曆資料的環境就不說農曆 */ }
  return {
    date: `${p.year}-${p.month}-${p.day}`, hour, minute: Number(p.minute),
    text: `${Number(p.year)}年${Number(p.month)}月${Number(p.day)}日 星期${WEEK[wd]} ${String(hour).padStart(2, "0")}:${p.minute}${lunar ? "，" + lunar : ""}`,
  };
}

/** Gemini 可以呼叫的工具（函式宣告）。 */
const TOOLS = [{
  functionDeclarations: [
    {
      name: "call_family",
      description: "長輩要打電話或視訊給某位家人（例如「打給女兒」「打電話給小美」「跟兒子視訊」）。",
      parameters: { type: "OBJECT", properties: { who: { type: "STRING", description: "長輩說的對象，名字或稱謂，例如「女兒」「小美」" } }, required: ["who"] },
    },
    {
      name: "send_line",
      description: "長輩要傳訊息給某位家人（例如「跟兒子說我晚點吃飯」「傳 LINE 給女兒說…」）。",
      parameters: {
        type: "OBJECT",
        properties: {
          who: { type: "STRING", description: "對象的名字或稱謂" },
          message: { type: "STRING", description: "要傳的內容，用長輩的口吻整理成一句完整的話" },
        },
        required: ["who", "message"],
      },
    },
    {
      name: "set_reminder",
      description: "長輩要機器人在某個時間提醒他做事（例如「每天早上八點提醒我吃藥」「明天下午兩點提醒我看醫生」）。",
      parameters: {
        type: "OBJECT",
        properties: {
          text: { type: "STRING", description: "要提醒的事，簡短，例如「吃藥」「看醫生」" },
          hour: { type: "INTEGER", description: "24 小時制的小時（0–23）" },
          minute: { type: "INTEGER", description: "分鐘（0–59）" },
          repeat: { type: "STRING", enum: ["daily", "once"], description: "daily 每天；once 只有一次" },
          date: { type: "STRING", description: "只有一次時的日期 YYYY-MM-DD（今天或之後）" },
        },
        required: ["text", "hour", "minute", "repeat"],
      },
    },
    {
      name: "cancel_reminder",
      description: "長輩要取消某個提醒（例如「吃藥的提醒不用了」）。",
      parameters: { type: "OBJECT", properties: { text: { type: "STRING", description: "要取消的提醒內容" } }, required: ["text"] },
    },
    {
      name: "end_chat",
      description: "長輩不想聊了、要結束對話（例如「不要說了」「你可以停了」「我先去忙」）。",
      parameters: { type: "OBJECT", properties: {} },
    },
    {
      name: "get_weather",
      description: "長輩問天氣、會不會下雨、要不要帶傘、冷不冷。",
      parameters: { type: "OBJECT", properties: { day: { type: "STRING", enum: ["today", "tomorrow"] } } },
    },
  ],
}];

/** 系統提示：原本的聊天個性＋現在時間＋可以聯絡的家人＋已有的提醒＋什麼時候用工具。 */
/**
 * 給 Gemini 的系統提示，順序：身分 → 團隊的說話方式 → 家人填的注意事項 → 團隊的指令規則 → 系統自動資訊 → 固定安全規則。
 * ctx.rules＝守護中心網頁設定的規則（沒有就用預設）；ctx.notes＝家人在家屬 App 填的「跟長輩聊天要注意的事」。
 */
function assistantPrompt(name, ctx) {
  const rules = { ...C.DEFAULT_AI_RULES, ...(ctx.rules || {}) };
  // 標明每位家人能不能打電話、傳 LINE，AI 才不會答應做不到的事
  const contacts = (ctx.contacts || []).map((c) => {
    const can = [c.app ? "有裝家屬 App，可以打視訊" : c.phone === false ? "沒有電話號碼，也沒裝家屬 App，不能打給他" : null, c.line === false ? "還沒綁 LINE，不能傳 LINE" : c.line ? "已綁 LINE" : null].filter(Boolean);
    return `${c.name}（${c.relation}${can.length ? "，" + can.join("，") : ""}）`;
  }).join("、") || "（還沒有家人加入）";
  const cs = ctx.contacts || [];
  const limits = [cs.every((c) => c.line === false) ? "目前沒有任何家人綁 LINE，所以不能傳 LINE。" : "",
    cs.every((c) => c.phone === false && c.app !== true) ? "目前沒有任何家人的電話號碼、也沒有人裝家屬 App，所以不能打電話。" : ""].join("");
  const reminders = (ctx.reminders || []).map((r) => `${r.repeat === "daily" ? "每天" : r.date || ""} ${String(r.hour).padStart(2, "0")}:${String(r.minute).padStart(2, "0")} ${r.text}`).join("；") || "（沒有）";
  const notes = String(ctx.notes || "").trim();
  return [
    C.identityLine(name),
    rules.persona,
    notes ? `家人提醒你跟${name}聊天時要注意：${notes}` : "",
    rules.commands,
    `現在是台灣時間 ${ctx.now.text}。長輩住在${ctx.city || "臺北市"}。`,
    `可以聯絡的家人：${contacts}。${limits}`,
    `目前的提醒：${reminders}。`,
    C.SAFETY_RULES,
  ].filter(Boolean).join("\n");
}

/** 呼叫 Gemini（帶工具）。回傳 { text, call }，call = { name, args } 或 null。 */
/**
 * 只給 AI 現在真的能用的功能：沒有任何家人綁 LINE 就不給「傳 LINE」，沒有任何電話號碼就不給「打電話」。
 * （光在說明裡寫「不能傳」，AI 還是會主動說可以；沒有這個功能，它就不會以為自己做得到。）
 * ctx.contacts 沒標 line／phone（舊資料）時照舊都給。
 */
function toolsFor(ctx, tools) {
  const cs = (ctx && ctx.contacts) || [];
  const noLine = cs.every((c) => c.line === false);
  const noPhone = cs.every((c) => c.phone === false && c.app !== true); // 沒電話也沒裝 App 才不能打
  return [{ functionDeclarations: tools[0].functionDeclarations.filter((f) =>
    !(f.name === "send_line" && noLine) && !(f.name === "call_family" && noPhone)) }];
}

async function geminiAssist({ key, fetchFn, name, history, ctx }) {
  if (!key) return { text: "", call: null };
  for (const model of ["gemini-flash-lite-latest", "gemini-flash-latest"]) {
    const r = await fetchFn(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-goog-api-key": key },
      body: JSON.stringify({
        systemInstruction: { parts: [{ text: assistantPrompt(name, ctx) }] },
        contents: history.map((h) => ({ role: h.role, parts: [{ text: h.text }] })),
        tools: toolsFor(ctx, TOOLS),
        generationConfig: { temperature: 0.7, maxOutputTokens: 1024 },
      }),
    });
    if (r.status === 404 || r.status === 400) continue;
    if (!r.ok) { console.warn("gemini error", r.status); return { text: "", call: null }; }
    const j = await r.json();
    const parts = (j.candidates && j.candidates[0] && j.candidates[0].content && j.candidates[0].content.parts) || [];
    const fc = parts.find((p) => p.functionCall);
    const text = parts.map((p) => p.text || "").join("").replace(/[*#>`]/g, "").trim();
    return { text, call: fc ? { name: fc.functionCall.name, args: fc.functionCall.args || {} } : null };
  }
  return { text: "", call: null };
}

// ------------------------------------------------------------------ 天氣（中央氣象署開放資料 F-C0032-001：各縣市 36 小時預報）
const CITIES = ["臺北市", "新北市", "基隆市", "桃園市", "新竹市", "新竹縣", "苗栗縣", "臺中市", "彰化縣", "南投縣", "雲林縣",
  "嘉義市", "嘉義縣", "臺南市", "高雄市", "屏東縣", "宜蘭縣", "花蓮縣", "臺東縣", "澎湖縣", "金門縣", "連江縣"];
const normCity = (c) => { const x = String(c || "").replace(/台/g, "臺").trim(); return CITIES.includes(x) ? x : "臺北市"; };

/**
 * 查天氣並整理成一兩句話。
 * 預報分三段（每段 12 小時）；「今天」用第一段，「明天」找開始時間是明天早上 6 點的那段。
 */
async function weatherText({ key, fetchFn, city, day, now }) {
  const c = normCity(city);
  if (!key) return "天氣功能還沒設定好，請家人幫忙設定喔。";
  const url = `https://opendata.cwa.gov.tw/api/v1/rest/datastore/F-C0032-001?Authorization=${encodeURIComponent(key)}&locationName=${encodeURIComponent(c)}`;
  let j;
  try {
    const r = await fetchFn(url);
    if (!r.ok) throw new Error("HTTP " + r.status);
    j = await r.json();
  } catch (e) {
    console.warn("weather error", e.message);
    return "我現在查不到天氣，等一下再問我一次好嗎？";
  }
  const loc = j && j.records && j.records.location && j.records.location[0];
  if (!loc) return "我現在查不到天氣，等一下再問我一次好嗎？";
  const el = Object.fromEntries((loc.weatherElement || []).map((e) => [e.elementName, e.time || []]));
  const times = el.Wx || [];
  let i = 0;
  if (day === "tomorrow") {
    const t = times.findIndex((x) => String(x.startTime || "").replace("T", " ").startsWith(`${nextDate(now.date)} 06:00`));
    i = t >= 0 ? t : Math.min(times.length - 1, 1);
  }
  const val = (k) => { const t = (el[k] || [])[i]; return t && t.parameter ? t.parameter.parameterName : null; };
  const wx = val("Wx"), pop = val("PoP"), lo = val("MinT"), hi = val("MaxT"), ci = val("CI");
  if (!wx) return "我現在查不到天氣，等一下再問我一次好嗎？";
  const when = day === "tomorrow" ? "明天" : (now.hour >= 18 || now.hour < 6 ? "今晚" : "今天");
  let s = `${c}${when}${wx}`;
  if (lo && hi) s += `，${lo}到${hi}度`;
  if (ci) s += `，${ci}`;
  s += "。";
  const p = Number(pop);
  if (!Number.isNaN(p)) s += p >= 50 ? `下雨機率${p}%，出門記得帶傘喔。` : p >= 30 ? `下雨機率${p}%，帶把傘比較保險。` : "應該不會下雨。";
  return s;
}
function nextDate(ymd) {
  const [y, m, d] = ymd.split("-").map(Number);
  const t = new Date(Date.UTC(y, m - 1, d + 1));
  return `${t.getUTCFullYear()}-${String(t.getUTCMonth() + 1).padStart(2, "0")}-${String(t.getUTCDate()).padStart(2, "0")}`;
}

// ------------------------------------------------------------------ 找家人
/** 用名字或稱謂找家人（「女兒」「小美」「美美」都行）；找到多位同稱謂時取順序第一位。 */
function findContact(contacts, who) {
  const w = String(who || "").replace(/\s/g, "");
  if (!w) return null;
  return contacts.find((c) => c.name === w) ||
    contacts.find((c) => c.relation === w) ||
    contacts.find((c) => w.includes(c.name) || c.name.includes(w)) ||
    contacts.find((c) => w.includes(c.relation)) || null;
}

/** 把 Gemini 的工具呼叫變成機器人要做的事＋要說的話。 */
async function resolveCall(call, { contacts, text, weather }) {
  const a = call.args || {};
  switch (call.name) {
    case "call_family": {
      const c = findContact(contacts, a.who);
      if (!c) return { reply: `我找不到${a.who || "這位家人"}，請家人先在 App 加入喔。` };
      // 家人有裝家屬 App：打視訊（不用電話卡）；沒有的話才用這支手機的電話卡撥號
      if (c.hasApp) return { reply: `要打視訊給${c.name}嗎？`, action: { type: "video", name: c.name, to: c.uid } };
      if (!c.phone) return { reply: `${c.name}還沒有裝家屬 App，也沒有填電話，我沒辦法打給他。` };
      // to／app：機器人沒辦法打電話（沒有 SIM 卡）時，可以改問要不要打視訊
      return { reply: `要打電話給${c.name}嗎？`, action: { type: "call", name: c.name, phone: c.phone, to: c.uid, app: !!c.hasApp } };
    }
    case "send_line": {
      const c = findContact(contacts, a.who);
      const msg = String(a.message || "").trim().slice(0, 200);
      if (!c) return { reply: `我找不到${a.who || "這位家人"}，請家人先在 App 加入喔。` };
      if (!msg) return { reply: `要跟${c.name}說什麼呢？` };
      if (!c.hasLine) return { reply: c.hasApp
        ? `${c.name}還沒有加 LINE 通知，我沒辦法傳 LINE 給他。不過我可以用小安打視訊給他，要打嗎？`
        : `${c.name}還沒有加 LINE 通知，我沒辦法傳 LINE 給他。請家人先在家屬 App 設定。` };
      return { reply: `要傳給${c.name}：「${msg}」，對嗎？`, action: { type: "line", to: c.uid, name: c.name, text: msg } };
    }
    case "set_reminder": {
      const hour = Math.trunc(Number(a.hour)), minute = Math.trunc(Number(a.minute || 0));
      const t = String(a.text || "").trim().slice(0, 30);
      if (!t || !(hour >= 0 && hour <= 23) || !(minute >= 0 && minute <= 59)) return { reply: "要在幾點提醒您做什麼呢？" };
      const repeat = a.repeat === "once" ? "once" : "daily";
      const date = repeat === "once" && /^\d{4}-\d{2}-\d{2}$/.test(String(a.date || "")) ? a.date : null;
      const hh = `${hour < 12 ? "早上" : hour < 18 ? "下午" : "晚上"}${hour % 12 === 0 ? 12 : hour % 12}點${minute ? minute + "分" : ""}`;
      return {
        reply: `好，${repeat === "daily" ? "每天" : date ? "那天" : ""}${hh}提醒您${t}。`,
        action: { type: "reminder_add", text: t, hour, minute, repeat, ...(date ? { date } : {}) },
      };
    }
    case "cancel_reminder": {
      const t = String(a.text || "").trim().slice(0, 30);
      return { reply: `好，${t}的提醒取消了。`, action: { type: "reminder_cancel", text: t } };
    }
    case "end_chat":
      return { reply: "好，有事再叫我。", action: { type: "end" } };
    case "get_weather":
      return { reply: await weather(a.day === "tomorrow" ? "tomorrow" : "today") };
    default:
      return { reply: text || "嗯嗯，我有在聽喔。" };
  }
}

// ------------------------------------------------------------------ 即時語音（Gemini Live）
/** 即時語音預設用的模型（依序試，第一個能用的）。部署時可用 LIVE_MODEL 指定。 */
const LIVE_MODELS = ["gemini-3.1-flash-live-preview", "gemini-2.5-flash-native-audio-preview-12-2025"];
/** 給長輩挑的聲音（Gemini 內建聲音的名字）。 */
const LIVE_VOICES = { Aoede: "輕快女聲", Kore: "穩重女聲", Charon: "沉穩男聲" };

/** 即時語音的工具：跟一般聊天一樣，另外加「回報緊急狀況」；打電話、傳 LINE 要長輩說好才帶 confirmed。 */
const LIVE_TOOLS = [{
  functionDeclarations: [
    ...TOOLS[0].functionDeclarations.map((f) => (f.name === "call_family" || f.name === "send_line")
      ? { ...f, parameters: { ...f.parameters, properties: { ...f.parameters.properties, confirmed: { type: "BOOLEAN", description: "長輩已經親口說好（確認過）才填 true" } } } }
      : f),
    {
      name: "report_emergency",
      description: "回報緊急狀況：長輩說救命、跌倒了、好痛、起不來、喘不過氣、很不舒服。立刻呼叫，不要先問。",
      parameters: { type: "OBJECT", properties: { what: { type: "STRING", description: "長輩說了什麼（簡短）" } } },
    },
  ],
}];

const LIVE_STYLE = `這是即時語音對話：你說的話會直接念出來。請說台灣華語、用台灣的用詞，口氣溫暖、慢一點，每次只說一兩句。
長輩隨時可能打斷你，被打斷就停下來聽他說。不要念出符號、網址或英文縮寫。
要打電話或傳 LINE：先用一句話跟長輩確認（例如「要打給小美嗎？」），長輩說好，才用 confirmed=true 呼叫功能。
打給家人時，照功能回傳的那句問長輩（可能是「打電話」也可能是「打視訊」），不要自己改成別的說法。
長輩沒說話時就安靜等，不要自己找話題。
長輩只說中文（台灣華語或台語）：如果聽到的是韓文、日文等其他語言，那是雜音聽錯了，請用中文說「我剛剛沒聽清楚，可以再說一次嗎？」，不要用那種語言回答。
長輩說不聊了、要去忙、晚安，就呼叫「結束聊天」。`;

/** 即時語音的系統提示＝一般聊天的提示（AI 規則、家人注意事項、安全規則都在）＋即時語音的說話方式（放在安全規則前面）。 */
function livePrompt(name, ctx) {
  const base = assistantPrompt(name, ctx);
  return base.slice(0, base.length - C.SAFETY_RULES.length) + LIVE_STYLE + "\n" + C.SAFETY_RULES;
}

/** 即時語音的完整設定（鎖在臨時通行證裡，機器人改不了）。 */
function liveSetup({ model, name, ctx, voice, handle }) {
  return {
    model: `models/${model}`,
    generationConfig: {
      responseModalities: ["AUDIO"],
      speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: LIVE_VOICES[voice] ? voice : "Aoede" } } },
    },
    systemInstruction: { parts: [{ text: livePrompt(name, ctx) }] },
    tools: toolsFor(ctx, LIVE_TOOLS),
    inputAudioTranscription: {},
    outputAudioTranscription: {},
    sessionResumption: handle ? { handle } : {},
  };
}

// ------------------------------------------------------------------ 跌倒詢問（即時語音：長輩可以插話）
/** 跌倒詢問只有一個工具：回報長輩的狀況。最後要不要警報由機器人程式決定，AI 只負責聽懂。 */
const CONFIRM_TOOLS = [{
  functionDeclarations: [{
    name: "report_status",
    description: "聽到長輩的回答後立刻呼叫。ok＝長輩說沒事、沒有跌倒、很好；help＝跌倒了、會痛、不舒服、起不來、沒力氣、要幫忙、救命；unclear＝聽不清楚、答非所問、沒回答。",
    parameters: {
      type: "OBJECT",
      properties: {
        status: { type: "STRING", enum: ["ok", "help", "unclear"], description: "長輩的狀況" },
        said: { type: "STRING", description: "長輩說了什麼（簡短）" },
      },
      required: ["status"],
    },
  }],
}];

/** 跌倒詢問的系統提示：只問狀況、不聊別的；不確定就不要當作沒事。 */
function confirmPrompt(name, reason) {
  return `你是居家照護機器人，正在確認長輩（稱呼：${name}）的安全。剛剛偵測到：${reason || "疑似跌倒"}。
請說台灣華語，口氣溫暖、冷靜，一次只說一句短話。
第一句：用很短的話問${name}還好嗎。長輩隨時可能打斷你，被打斷就停下來聽。
聽到回答就立刻呼叫 report_status。只要有一點不確定長輩是不是真的沒事，就用 help 或 unclear，絕對不要猜 ok。
長輩說會痛、不舒服、起不來、沒力氣、頭暈、喘，都算 help。
長輩只說中文：聽到韓文、日文等其他語言是雜音聽錯了，用 unclear，不要猜。
呼叫 report_status 之後，照工具回給你的話說，不要自己決定要不要通知家人。
不要聊其他事情，不要提到打電話、LINE 或其他功能。`;
}

/** 跌倒詢問的即時語音設定（鎖在臨時通行證裡）。 */
function liveConfirmSetup({ model, name, reason, voice }) {
  return {
    model: `models/${model}`,
    generationConfig: {
      responseModalities: ["AUDIO"],
      speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: LIVE_VOICES[voice] ? voice : "Aoede" } } },
    },
    systemInstruction: { parts: [{ text: confirmPrompt(name, reason) }] },
    tools: CONFIRM_TOOLS,
    inputAudioTranscription: {},
    outputAudioTranscription: {},
  };
}

// ------------------------------------------------------------------ 警報中陪伴（即時語音：長輩隨時可以說話）
/** 警報中可以用的功能：叫救護車、打給家人、記下長輩的狀況、長輩說沒事（只通知家人，不解除警報）。 */
const ALERT_TOOLS = [{
  functionDeclarations: [
    {
      name: "call_ambulance",
      description: "長輩要叫救護車、要打 119、說快不行了、喘不過氣、胸口很痛、意識不清。立刻呼叫，不要先問。",
      parameters: { type: "OBJECT", properties: { said: { type: "STRING", description: "長輩說了什麼（簡短）" } } },
    },
    LIVE_TOOLS[0].functionDeclarations.find((f) => f.name === "call_family"),
    {
      name: "report_condition",
      description: "長輩說了自己的狀況（哪裡痛、怎麼跌的、頭暈、流血、能不能動），記下來給家人看。",
      parameters: { type: "OBJECT", properties: { what: { type: "STRING", description: "長輩的狀況（簡短）" } }, required: ["what"] },
    },
    {
      name: "elder_says_ok",
      description: "長輩說自己沒事了、不用擔心。只會通知家人，不會解除警報。",
      parameters: { type: "OBJECT", properties: { said: { type: "STRING", description: "長輩說了什麼（簡短）" } } },
    },
  ].filter(Boolean),
}];

/** 警報中陪伴的系統提示：安撫、聽狀況、需要就叫救護車；不聊別的。 */
function alertPrompt(name, reason) {
  return `你是居家照護機器人。${name}剛剛發生緊急狀況（${reason || "需要幫忙"}），機器人已經通知家人，現在你要陪著${name}，直到家人來。
請說台灣華語，口氣溫暖、冷靜，一次只說一兩句短話，然後安靜聽。長輩隨時可能打斷你，被打斷就停下來聽。
第一句：告訴${name}已經通知家人了，請先不要亂動，有什麼狀況都可以跟你說。
長輩要叫救護車、打 119，或聽起來很危險（喘不過氣、胸口痛、說不清楚話、大量流血），立刻呼叫 call_ambulance，不要先問。
長輩說哪裡痛、怎麼跌的、能不能動，呼叫 report_condition 記下來，再簡短安撫。
長輩說要打給某位家人，用 call_family（先問一句「要打給○○嗎？」，說好再 confirmed=true）。
長輩說沒事了，呼叫 elder_says_ok，然後告訴他「好，我跟家人說了。警報要按畫面上的『我沒事了』或等家人來才會關。」
長輩只說中文：聽到韓文、日文等其他語言是雜音聽錯了，請長輩再說一次。
長輩沒說話時就安靜陪著，每次最多問一句「${name}，還好嗎？」，不要一直講話。不要聊其他事情。`;
}

/** 警報中陪伴的即時語音設定（鎖在臨時通行證裡）。 */
function liveAlertSetup({ model, name, reason, voice, handle }) {
  return {
    model: `models/${model}`,
    generationConfig: {
      responseModalities: ["AUDIO"],
      speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: LIVE_VOICES[voice] ? voice : "Aoede" } } },
    },
    systemInstruction: { parts: [{ text: alertPrompt(name, reason) }] },
    tools: ALERT_TOOLS,
    inputAudioTranscription: {},
    outputAudioTranscription: {},
    sessionResumption: handle ? { handle } : {},
  };
}

/** 即時語音的工具呼叫 → 要回給 AI 的結果（result）＋機器人要做的事（action）。 */
async function resolveLiveCall(call, deps) {
  const a = call.args || {};
  if ((call.name === "call_family" || call.name === "send_line") && a.confirmed !== true) {
    const r = await resolveCall(call, deps);
    if (!r.action) return { result: r.reply };
    return { result: `還沒執行。請先用一句話問長輩：「${r.reply}」長輩說好，再用 confirmed=true 呼叫一次。` };
  }
  if (call.name === "report_emergency") return { result: "已經通知，機器人正在處理。", action: { type: "emergency", what: String(a.what || "").slice(0, 50) } };
  const r = await resolveCall(call, deps);
  return { result: r.reply, ...(r.action ? { action: r.action } : {}) };
}

module.exports = { toolsFor, LIVE_MODELS, LIVE_VOICES, LIVE_TOOLS, livePrompt, liveSetup, resolveLiveCall, CONFIRM_TOOLS, confirmPrompt, liveConfirmSetup, ALERT_TOOLS, alertPrompt, liveAlertSetup,
  taipeiNow, lunarDay, TOOLS, assistantPrompt, geminiAssist, weatherText, normCity, CITIES, findContact, resolveCall, nextDate };
