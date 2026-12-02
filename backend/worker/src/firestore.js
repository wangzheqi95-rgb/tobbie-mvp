/**
 * 精簡版 Firestore 用戶端（REST API），提供 handlers.js 用到的 firebase-admin 寫法：
 *   db.collection(x).doc(id).get() / set(obj, {merge}) / update(obj) / delete() / collection(sub)
 *   db.collection(x).where(f, op, v).limit(n).get()、db.collectionGroup(x).where(...).get()
 * 寫入時可掛一個 onWrite(path, before, after) 鉤子，用來模擬 Firebase 的「資料寫入觸發器」。
 */
import { Buffer } from "node:buffer";

const OPS = { "==": "EQUAL", "!=": "NOT_EQUAL", "<": "LESS_THAN", "<=": "LESS_THAN_OR_EQUAL", ">": "GREATER_THAN", ">=": "GREATER_THAN_OR_EQUAL", "array-contains": "ARRAY_CONTAINS", in: "IN" };

const isPlainObject = (v) => v !== null && typeof v === "object" && !Array.isArray(v) && !(v instanceof Uint8Array) && !(v instanceof Date);

// ---------------------------------------------------------------- 值的轉換（JS ⇄ Firestore 格式）
export function encodeValue(v) {
  if (v === null || v === undefined) return { nullValue: null };
  if (typeof v === "boolean") return { booleanValue: v };
  if (typeof v === "number") return Number.isSafeInteger(v) ? { integerValue: String(v) } : { doubleValue: v };
  if (typeof v === "string") return { stringValue: v };
  if (v instanceof Date) return { timestampValue: v.toISOString() };
  if (v instanceof Uint8Array) return { bytesValue: Buffer.from(v).toString("base64") };
  if (Array.isArray(v)) return { arrayValue: { values: v.map(encodeValue) } };
  if (typeof v === "object") return { mapValue: { fields: encodeFields(v) } };
  throw new Error(`不支援的資料型別：${typeof v}`);
}

export function encodeFields(obj) {
  const out = {};
  for (const [k, v] of Object.entries(obj)) if (v !== undefined) out[k] = encodeValue(v);
  return out;
}

export function decodeValue(v) {
  if ("nullValue" in v) return null;
  if ("booleanValue" in v) return v.booleanValue;
  if ("integerValue" in v) return Number(v.integerValue);
  if ("doubleValue" in v) return Number(v.doubleValue);
  if ("stringValue" in v) return v.stringValue;
  if ("timestampValue" in v) return v.timestampValue;
  if ("bytesValue" in v) return Buffer.from(v.bytesValue, "base64");
  if ("referenceValue" in v) return v.referenceValue;
  if ("geoPointValue" in v) return v.geoPointValue;
  if ("arrayValue" in v) return (v.arrayValue.values || []).map(decodeValue);
  if ("mapValue" in v) return decodeFields(v.mapValue.fields || {});
  return null;
}

export const decodeFields = (fields) => Object.fromEntries(Object.entries(fields || {}).map(([k, v]) => [k, decodeValue(v)]));

/** 欄位名稱含特殊字元（例如數字開頭的 uid）時要用反引號包起來。 */
export const quoteField = (k) => (/^[A-Za-z_][A-Za-z_0-9]*$/.test(k) ? k : "`" + k.replace(/\\/g, "\\\\").replace(/`/g, "\\`") + "`");

/** set(obj, {merge:true}) 跟 firebase-admin 一樣做「深層合併」：只動到 obj 裡每一個葉子欄位。 */
export function mergeMask(obj, prefix = "") {
  const paths = [];
  for (const [k, v] of Object.entries(obj)) {
    if (v === undefined) continue;
    const p = prefix + quoteField(k);
    if (isPlainObject(v) && Object.keys(v).length) paths.push(...mergeMask(v, p + "."));
    else paths.push(p);
  }
  return paths;
}

const randomId = () => {
  const abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
  return Array.from(crypto.getRandomValues(new Uint8Array(20)), (b) => abc[b % abc.length]).join("");
};

// ---------------------------------------------------------------- 用戶端
export function createDb({ projectId, getToken, fetchFn = fetch, onWrite = null }) {
  const root = `projects/${projectId}/databases/(default)/documents`;
  const base = `https://firestore.googleapis.com/v1/${root}`;

  async function call(method, url, body) {
    const r = await fetchFn(url, {
      method,
      headers: { Authorization: `Bearer ${await getToken()}`, ...(body ? { "Content-Type": "application/json" } : {}) },
      body: body ? JSON.stringify(body) : undefined,
    });
    if (r.status === 404 && method === "GET") return null;
    if (!r.ok) {
      const e = new Error(`Firestore ${method} 失敗 ${r.status}: ${(await r.text()).slice(0, 300)}`);
      e.status = r.status;
      throw e;
    }
    return r.status === 204 ? {} : r.json();
  }

  const relPath = (name) => name.slice(name.indexOf("/documents/") + "/documents/".length);
  const snapOf = (path, doc) => {
    const data = doc ? decodeFields(doc.fields) : undefined;
    return { exists: !!doc, id: path.split("/").pop(), ref: docRef(path), data: () => data && structuredClone(data) };
  };

  // 鉤子：寫入前先讀舊資料，寫入後把新舊資料交給 onWrite（模擬 Firestore 觸發器）
  async function hooked(path, write) {
    const watch = onWrite && onWrite.matches(path);
    const before = watch ? snapOf(path, await call("GET", `${base}/${path}`)) : null;
    const res = await write();
    if (watch) await onWrite.run(path, before.exists ? before.data() : null, res && res.fields ? decodeFields(res.fields) : null);
    return res;
  }

  function docRef(path) {
    const ref = {
      id: path.split("/").pop(),
      path,
      get ref() { return ref; },
      collection: (name) => collectionRef(`${path}/${name}`),
      async get() { return snapOf(path, await call("GET", `${base}/${path}`)); },
      async set(obj, opt = {}) {
        let url = `${base}/${path}`;
        if (opt.merge) {
          const mask = mergeMask(obj);
          if (!mask.length) return;
          url += "?" + mask.map((m) => `updateMask.fieldPaths=${encodeURIComponent(m)}`).join("&");
        }
        await hooked(path, () => call("PATCH", url, { fields: encodeFields(obj) }));
      },
      async update(obj) {
        const keys = Object.keys(obj).filter((k) => obj[k] !== undefined);
        if (!keys.length) return;
        const url = `${base}/${path}?currentDocument.exists=true&` + keys.map((k) => `updateMask.fieldPaths=${encodeURIComponent(quoteField(k))}`).join("&");
        await hooked(path, () => call("PATCH", url, { fields: encodeFields(obj) }));
      },
      async delete() { await hooked(path, () => call("DELETE", `${base}/${path}`)); },
    };
    return ref;
  }

  function query(parentPath, collectionId, allDescendants, filters = [], limit = null) {
    return {
      where: (f, op, v) => {
        if (!OPS[op]) throw new Error(`不支援的查詢條件 ${op}`);
        return query(parentPath, collectionId, allDescendants, [...filters, { fieldFilter: { field: { fieldPath: f }, op: OPS[op], value: encodeValue(v) } }], limit);
      },
      limit: (n) => query(parentPath, collectionId, allDescendants, filters, n),
      async get() {
        const sq = { from: [{ collectionId, allDescendants }] };
        if (filters.length === 1) sq.where = filters[0];
        if (filters.length > 1) sq.where = { compositeFilter: { op: "AND", filters } };
        if (limit) sq.limit = limit;
        const url = `https://firestore.googleapis.com/v1/${parentPath}:runQuery`;
        const rows = await call("POST", url, { structuredQuery: sq });
        const docs = (rows || []).filter((x) => x.document).map((x) => snapOf(relPath(x.document.name), x.document));
        return { empty: !docs.length, size: docs.length, docs };
      },
    };
  }

  function collectionRef(path) {
    const parts = path.split("/");
    const collectionId = parts.pop();
    const parentPath = parts.length ? `${root}/${parts.join("/")}` : root;
    const q = query(parentPath, collectionId, false);
    return { ...q, id: collectionId, path, doc: (id) => docRef(`${path}/${id || randomId()}`) };
  }

  return {
    collection: (name) => collectionRef(name),
    collectionGroup: (name) => query(root, name, true),
  };
}
