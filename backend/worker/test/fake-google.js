/**
 * 假的 Google 服務（記憶體版 Firestore REST、OAuth、Firebase 登入公鑰、FCM、LINE、Identity Toolkit），
 * 讓 Worker 能在沒有網路、沒有真金鑰的地方從頭到尾測試。
 */
import { generateKeyPairSync, createSign } from "node:crypto";

const b64url = (buf) => Buffer.from(buf).toString("base64url");

export function fakeGoogle(projectId = "neara-care") {
  const docs = new Map(); // 相對路徑 → fields（Firestore 格式）
  const sent = { fcm: [], line: [], lineReply: [], deletedAuth: [], oauth: 0, requests: 0 };
  const root = `projects/${projectId}/databases/(default)/documents`;

  // 服務帳戶與 Firebase 登入用的兩組金鑰
  const sa = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const auth = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const serviceAccountJson = JSON.stringify({
    type: "service_account", project_id: projectId, client_email: `neara@${projectId}.iam.gserviceaccount.com`,
    private_key: sa.privateKey.export({ type: "pkcs8", format: "pem" }),
  });
  // 每組假服務用不同的金鑰編號（kid），跟真的 Google 輪替金鑰一樣
  const kid = `k${Math.random().toString(36).slice(2)}`;
  const jwk = { ...auth.publicKey.export({ format: "jwk" }), kid, alg: "RS256", use: "sig" };

  function idToken(uid, over = {}) {
    const now = Math.floor(Date.now() / 1000);
    const h = b64url(JSON.stringify({ alg: "RS256", kid, typ: "JWT" }));
    const p = b64url(JSON.stringify({ iss: `https://securetoken.google.com/${projectId}`, aud: projectId, sub: uid, iat: now, exp: now + 3600, ...over }));
    const s = createSign("RSA-SHA256").update(`${h}.${p}`).sign(auth.privateKey);
    return `${h}.${p}.${b64url(s)}`;
  }

  // ---- Firestore 值比較（查詢用）
  const val = (v) => {
    if (!v) return undefined;
    if ("integerValue" in v) return Number(v.integerValue);
    if ("doubleValue" in v) return v.doubleValue;
    if ("stringValue" in v) return v.stringValue;
    if ("booleanValue" in v) return v.booleanValue;
    if ("nullValue" in v) return null;
    if ("arrayValue" in v) return (v.arrayValue.values || []).map(val);
    return JSON.stringify(v);
  };
  const typeOk = (a, b) => a !== null && a !== undefined && typeof a === typeof b; // Firestore 範圍查詢只比同型別
  const test = (f, fields) => {
    const x = val(fields[f.field.fieldPath]);
    const y = val(f.value);
    switch (f.op) {
      case "EQUAL": return x !== undefined && JSON.stringify(x) === JSON.stringify(y);
      case "GREATER_THAN": return typeOk(x, y) && x > y;
      case "GREATER_THAN_OR_EQUAL": return typeOk(x, y) && x >= y;
      case "LESS_THAN": return typeOk(x, y) && x < y;
      case "LESS_THAN_OR_EQUAL": return typeOk(x, y) && x <= y;
      case "ARRAY_CONTAINS": return Array.isArray(x) && x.some((e) => JSON.stringify(e) === JSON.stringify(y));
      default: throw new Error("fake 不支援 " + f.op);
    }
  };

  // ---- 欄位路徑（含反引號）解析與 updateMask 套用
  function splitPath(p) {
    const out = []; let cur = ""; let q = false;
    for (let i = 0; i < p.length; i++) {
      const c = p[i];
      if (q) { if (c === "\\") { cur += p[++i]; } else if (c === "`") q = false; else cur += c; }
      else if (c === "`") q = true; else if (c === ".") { out.push(cur); cur = ""; } else cur += c;
    }
    out.push(cur);
    return out;
  }
  function getAt(fields, segs) {
    let v = { mapValue: { fields } };
    for (const s of segs) { if (!v || !v.mapValue) return undefined; v = (v.mapValue.fields || {})[s]; }
    return v;
  }
  function setAt(fields, segs, value) {
    let f = fields;
    for (const s of segs.slice(0, -1)) {
      if (!f[s] || !f[s].mapValue) f[s] = { mapValue: { fields: {} } };
      f[s].mapValue.fields = f[s].mapValue.fields || {};
      f = f[s].mapValue.fields;
    }
    const last = segs.at(-1);
    if (value === undefined) delete f[last]; else f[last] = value;
  }

  const json = (o, status = 200) => new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json" } });
  const docJson = (path) => ({ name: `${root}/${path}`, fields: structuredClone(docs.get(path)) });

  async function fetchFn(input, init = {}) {
    sent.requests++;
    const url = new URL(typeof input === "string" ? input : input.url);
    const method = (init.method || "GET").toUpperCase();
    const body = init.body ? (typeof init.body === "string" ? init.body : await new Response(init.body).text()) : "";

    if (url.host === "oauth2.googleapis.com") { sent.oauth++; return json({ access_token: "fake-access", expires_in: 3600 }); }
    if (url.pathname.includes("securetoken@system.gserviceaccount.com")) return json({ keys: [jwk] });
    if (url.host === "fcm.googleapis.com") {
      const m = JSON.parse(body).message;
      if (m.token === "BAD") return json({ error: "UNREGISTERED" }, 404);
      sent.fcm.push(m); return json({ name: "msg" });
    }
    if (url.host === "api.line.me") { (url.pathname.endsWith("/reply") ? sent.lineReply : sent.line).push(JSON.parse(body)); return json({}); }
    if (url.host === "identitytoolkit.googleapis.com") { sent.deletedAuth.push(JSON.parse(body).localId); return json({}); }
    if (url.host === "generativelanguage.googleapis.com") return json({ candidates: [{ content: { parts: [{ text: "好的～" }] } }] });

    if (url.host !== "firestore.googleapis.com") throw new Error("fake 沒有這個網址 " + url);
    if (init.headers?.Authorization !== "Bearer fake-access") return json({ error: "unauth" }, 401);
    const full = decodeURIComponent(url.pathname.replace(/^\/v1\//, ""));

    if (full.endsWith(":runQuery")) {
      const parent = full.slice(0, -":runQuery".length);
      const parentRel = parent === root ? "" : parent.slice(root.length + 1);
      const sq = JSON.parse(body).structuredQuery;
      const { collectionId, allDescendants } = sq.from[0];
      const filters = !sq.where ? [] : sq.where.compositeFilter ? sq.where.compositeFilter.filters.map((x) => x.fieldFilter) : [sq.where.fieldFilter];
      let rows = [...docs.keys()].filter((k) => {
        const segs = k.split("/");
        if (segs.length % 2) return false;
        if (segs.at(-2) !== collectionId) return false;
        const docParent = segs.slice(0, -2).join("/");
        return allDescendants ? (parentRel === "" || docParent === parentRel || docParent.startsWith(parentRel + "/")) : docParent === parentRel;
      }).filter((k) => filters.every((f) => test(f, docs.get(k))));
      if (sq.limit) rows = rows.slice(0, sq.limit);
      return json(rows.length ? rows.map((k) => ({ document: docJson(k), readTime: "t" })) : [{ readTime: "t" }]);
    }

    const path = full.slice(root.length + 1);
    if (method === "GET") return docs.has(path) ? json(docJson(path)) : json({ error: "NOT_FOUND" }, 404);
    if (method === "DELETE") { docs.delete(path); return json({}); }
    if (method === "PATCH") {
      const masks = url.searchParams.getAll("updateMask.fieldPaths");
      if (url.searchParams.get("currentDocument.exists") === "true" && !docs.has(path)) return json({ error: "NOT_FOUND" }, 404);
      const incoming = JSON.parse(body).fields || {};
      if (!masks.length) docs.set(path, structuredClone(incoming));
      else {
        const cur = structuredClone(docs.get(path) || {});
        for (const m of masks) { const segs = splitPath(m); setAt(cur, segs, getAt(incoming, segs)); }
        docs.set(path, cur);
      }
      return json(docJson(path));
    }
    throw new Error("fake 不支援 " + method + " " + url);
  }

  return { fetchFn, docs, sent, idToken, env: { FIREBASE_SA: serviceAccountJson, FIREBASE_PROJECT_ID: projectId, ALLOWED_ORIGINS: "https://neara-care.web.app" } };
}
