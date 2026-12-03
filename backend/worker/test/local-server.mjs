// 本機測試伺服器：用假的 Google 服務跑 Worker，讓虛擬機器人等工具不用連真後端就能測。
//   node test/local-server.mjs 8790
import http from "node:http";
import { handle } from "../src/index.js";
import { fakeGoogle } from "./fake-google.js";

const g = fakeGoogle();
const port = Number(process.argv[2] || 8790);
// 先放一個家屬帳號，配對時用
const env = { ...g.env, AGORA_APP_ID: "970CA35de60c44645bbae8a215061b33", AGORA_APP_CERT: "5CFd2fd1755d40ecb72977518be15d3b" };
import { makeDeps } from "../src/index.js";
http.createServer(async (req, res) => {
  // 只有本機測試伺服器才有：產生家屬登入憑證、建立家屬帳號資料
  if (req.url.startsWith("/__token")) {
    const uid = new URL(req.url, "http://x").searchParams.get("uid");
    await makeDeps(env, g.fetchFn).db.collection("users").doc(uid).set({ displayName: "測試家人", fcmTokens: ["tok-" + uid] }, { merge: true });
    res.end(g.idToken(uid)); return;
  }
  const chunks = []; for await (const ch of req) chunks.push(ch);
  const body = chunks.length ? Buffer.concat(chunks) : undefined;
  const r = await handle(new Request(`http://127.0.0.1:${port}${req.url}`, { method: req.method, headers: req.headers, body: ["GET", "HEAD"].includes(req.method) ? undefined : body }), env, g.fetchFn);
  res.writeHead(r.status, Object.fromEntries(r.headers)); res.end(Buffer.from(await r.arrayBuffer()));
}).listen(port, "127.0.0.1", () => console.log(`local worker on ${port}`));
// 給測試用：印出狀態
process.on("SIGUSR2", () => console.log(JSON.stringify({ fcm: g.sent.fcm.map((m) => m.notification && m.notification.title), docs: [...g.docs.keys()].filter((k) => k.includes("incidents")) })));
export { g, env };
