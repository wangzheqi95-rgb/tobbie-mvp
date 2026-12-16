// 跌倒原因推測：機器人送來「骨架線索」＋跌倒前後幾張小圖，交給 Gemini 看環境，整理成給家人看的推測。
// 圖片只拿來問 AI，不保存。分類參考 Robinovitch 等人（Lancet 2012）分析 227 段長照機構真實跌倒影片的原因，
// 另外加「腿沒力慢慢滑坐」。跟機器人 core/FallMotion.kt 的 key 一樣。

const CATEGORIES = {
  weight_shift: "重心不穩（轉身、起身、彎腰時）",
  trip: "絆倒",
  hit: "撞到東西",
  support: "扶東西沒扶穩",
  collapse: "突然軟倒（可能暈倒）",
  slip: "滑倒",
  weak: "腿沒力，慢慢滑坐",
  unknown: "看不出來",
};
const BEFORE = { walking: "走路", standing_up: "起身", bending: "彎腰", turning: "轉身", standing: "站著", sitting: "坐著", unknown: "看不出來" };
const ROOMS = { living: "客廳", bedroom: "臥室", bathroom: "浴室", kitchen: "廚房", hallway: "走廊", other: "其他", unknown: "看不出來" };
const HAZARDS = {
  furniture_leg: "桌腳、椅腳", clutter: "地上有雜物", cable: "電線", rug: "地毯、腳踏墊", wet_floor: "地上可能有水", threshold: "門檻、高低差",
  wall: "牆壁", furniture: "家具", poor_light: "光線太暗", footwear: "拖鞋、鞋子", none: "沒看到", unknown: "看不出來",
};
const CONFIDENCE = { high: "高", medium: "中", low: "低" };

/** 每一類原因的改善建議（家屬 App 每月統計用）。 */
const SUGGESTIONS = {
  weight_shift: "轉身、起身時慢一點；床邊、沙發旁加扶手或穩固的家具可以扶。",
  trip: "走道淨空：移開地上雜物、電線，桌腳椅腳靠邊；晚上留夜燈。",
  hit: "家具轉角加防撞條，常走的路線保持寬敞。",
  support: "檢查常扶的家具穩不穩（會不會滑動、翻倒），在需要的地方裝扶手。",
  collapse: "突然軟倒可能是頭暈、血壓或血糖問題，建議回診檢查，起身前先坐一下再站。",
  slip: "浴室、廚房鋪止滑墊，地上有水馬上擦乾，穿止滑的室內鞋。",
  weak: "腿力可能變差，建議請醫師或物理治療師評估，做簡單的腿部運動，必要時用助行器。",
  unknown: "",
};
const HAZARD_SUGGESTIONS = {
  furniture_leg: "桌腳、椅腳靠邊或換位置，常走的路線不要經過。",
  clutter: "地上雜物收起來。",
  cable: "電線沿牆固定，不要橫過走道。",
  rug: "地毯、腳踏墊加止滑底或拿掉。",
  wet_floor: "地上有水馬上擦乾，浴室、廚房鋪止滑墊。",
  threshold: "門檻、高低差貼醒目的顏色或加斜坡。",
  poor_light: "加夜燈或感應燈。",
  footwear: "換有後跟、止滑的室內鞋。",
};

const pickKey = (map, v, fallback = "unknown") => (Object.prototype.hasOwnProperty.call(map, v) ? v : fallback);

/** 機器人送來的骨架線索：只留認得的欄位。 */
function cleanCues(c) {
  if (!c || typeof c !== "object") return null;
  const num = (v) => (Number.isFinite(v) ? Math.round(v) : null);
  return {
    fallStart: num(c.fallStart), fallAt: num(c.fallAt),
    before: pickKey(BEFORE, c.before),
    pattern: c.pattern === "drop_first" ? "drop_first" : "tilt_first",
    speedMs: num(c.speedMs),
    speed: ["sudden", "normal", "slow"].includes(c.speed) ? c.speed : "normal",
    movedAfter: typeof c.movedAfter === "boolean" ? c.movedAfter : null,
    guess: pickKey(CATEGORIES, c.guess),
  };
}

const SPEED_TEXT = { sudden: "很快（不到 0.7 秒）", normal: "一般（約 1 秒）", slow: "很慢（2 秒以上）" };

/** 給 Gemini 的提示：看圖＋骨架線索，回 JSON。 */
function causePrompt(cues) {
  return `你在協助居家照護機器人分析一次長輩跌倒的可能原因，結果會給家人看、用來改善居家環境。
附上的照片是跌倒前後的畫面（照時間順序，每張約間隔 0.5 秒）。機器人從骨架量到：
- 跌倒前在做什麼：${BEFORE[cues.before]}
- 倒法：${cues.pattern === "drop_first" ? "先往下坐（髖部先掉）" : "上身先倒"}
- 倒下速度：${SPEED_TEXT[cues.speed]}
- 倒下後有沒有在動：${cues.movedAfter == null ? "不知道" : cues.movedAfter ? "有" : "沒有"}
- 只看骨架的推測：${CATEGORIES[cues.guess]}
請看照片判斷：長輩腳邊、身體旁邊有沒有東西（桌腳、雜物、電線、地毯、門檻、牆、家具），地面看起來濕不濕、光線夠不夠，在哪個空間。
不確定就說不確定，不要編造；看不到腳或地面就把把握程度設成 low。
只回 JSON，欄位：
category：${Object.keys(CATEGORIES).join("|")}
before：${Object.keys(BEFORE).join("|")}
hazards：陣列，值是 ${Object.keys(HAZARDS).join("|")}
room：${Object.keys(ROOMS).join("|")}
confidence：high|medium|low
summary：一句繁體中文（台灣用語），用「推測」的口氣，例如「推測：走路時被桌腳絆到，往前撲倒。」
suggestion：一句繁體中文改善建議`;
}

/** AI 的回答（或沒有）＋骨架線索 → 存在事件上的推測。 */
function normalize(ai, cues, now) {
  if (!ai || typeof ai !== "object") return poseOnly(cues, now);
  const category = pickKey(CATEGORIES, ai.category, cues.guess);
  const hazards = [...new Set((Array.isArray(ai.hazards) ? ai.hazards : []).map((h) => pickKey(HAZARDS, h)))].filter((h) => h !== "none" && h !== "unknown").slice(0, 4);
  const room = pickKey(ROOMS, ai.room);
  const confidence = pickKey(CONFIDENCE, ai.confidence, "low");
  const clip = (s, n) => String(s || "").replace(/\s+/g, " ").trim().slice(0, n);
  return {
    by: "ai", at: now, category, categoryLabel: CATEGORIES[category],
    before: pickKey(BEFORE, ai.before, cues.before), hazards, hazardLabels: hazards.map((h) => HAZARDS[h]),
    room, roomLabel: ROOMS[room], confidence, confidenceLabel: CONFIDENCE[confidence],
    summary: clip(ai.summary, 80) || `推測：${CATEGORIES[category]}。`,
    suggestion: clip(ai.suggestion, 80) || SUGGESTIONS[category],
    cues,
  };
}

/** AI 連不上：只用骨架，把握程度一律「低」。 */
function poseOnly(cues, now) {
  const category = cues.guess;
  return {
    by: "pose", at: now, category, categoryLabel: CATEGORIES[category], before: cues.before, hazards: [], hazardLabels: [],
    room: "unknown", roomLabel: ROOMS.unknown, confidence: "low", confidenceLabel: CONFIDENCE.low,
    summary: category === "unknown" ? "看不出跌倒原因。" : `推測：${BEFORE[cues.before]}時${CATEGORIES[category]}（只根據動作判斷）。`,
    suggestion: SUGGESTIONS[category], cues,
  };
}

/** 呼叫 Gemini 看圖（回 JSON）；失敗回 null。 */
async function geminiVision({ key, fetchFn, prompt, images }) {
  if (!key) return null;
  for (const model of ["gemini-flash-latest", "gemini-flash-lite-latest"]) {
    try {
      const r = await fetchFn(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "x-goog-api-key": key },
        body: JSON.stringify({
          contents: [{ role: "user", parts: [...images.map((b64) => ({ inlineData: { mimeType: "image/jpeg", data: b64 } })), { text: prompt }] }],
          generationConfig: { temperature: 0.2, maxOutputTokens: 800, responseMimeType: "application/json" },
        }),
      });
      if (r.status === 404 || r.status === 400) continue;
      if (!r.ok) { console.warn("gemini vision error", r.status); return null; }
      const j = await r.json();
      const text = ((((j.candidates || [])[0] || {}).content || {}).parts || []).map((p) => p.text || "").join("");
      return JSON.parse(text.replace(/^```(json)?|```$/g, "").trim());
    } catch (e) { console.warn("gemini vision failed", e.message); return null; }
  }
  return null;
}

/** 台灣時間這個月 1 號 0 點（毫秒）。 */
function taipeiMonthStart(now) {
  const d = new Date(now + 8 * 3600_000);
  return Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), 1) - 8 * 3600_000;
}

/**
 * 每月統計：只算有拍到跌倒過程（有 cause）、不是測試的事件；長輩說沒事被取消的也算（真的跌了一跤）。
 * 回傳各原因、空間、環境因素的次數，和照次數排好的改善建議。
 */
function monthlyStats(incidents, now) {
  const from = taipeiMonthStart(now);
  const list = incidents.filter((x) => x.cause && !x.test && (x.start || 0) >= from);
  const count = (arr) => arr.reduce((m, k) => ((m[k] = (m[k] || 0) + 1), m), {});
  const byCategory = count(list.map((x) => x.cause.category));
  const byRoom = count(list.map((x) => x.cause.room || "unknown"));
  const byHazard = count(list.flatMap((x) => x.cause.hazards || []));
  const label = (map) => (o) => Object.entries(o).sort((a, b) => b[1] - a[1]).map(([k, n]) => ({ key: k, label: map[k] || k, count: n }));
  const suggestions = [
    ...label(CATEGORIES)(byCategory).filter((x) => SUGGESTIONS[x.key]).map((x) => ({ because: `${x.label} ${x.count} 次`, text: SUGGESTIONS[x.key], count: x.count })),
    ...label(HAZARDS)(byHazard).filter((x) => HAZARD_SUGGESTIONS[x.key]).map((x) => ({ because: `${x.label} ${x.count} 次`, text: HAZARD_SUGGESTIONS[x.key], count: x.count })),
  ].sort((a, b) => b.count - a.count).slice(0, 5);
  const month = new Date(now + 8 * 3600_000);
  return {
    month: `${month.getUTCFullYear()}-${String(month.getUTCMonth() + 1).padStart(2, "0")}`,
    total: list.length,
    byCategory: label(CATEGORIES)(byCategory), byRoom: label(ROOMS)(byRoom), byHazard: label(HAZARDS)(byHazard),
    suggestions,
    recent: list.sort((a, b) => b.start - a.start).slice(0, 10).map((x) => ({ id: x.id, start: x.start, summary: x.cause.summary, confidence: x.cause.confidenceLabel })),
  };
}

module.exports = { CATEGORIES, BEFORE, ROOMS, HAZARDS, SUGGESTIONS, HAZARD_SUGGESTIONS, cleanCues, causePrompt, normalize, poseOnly, geminiVision, monthlyStats, taipeiMonthStart };
