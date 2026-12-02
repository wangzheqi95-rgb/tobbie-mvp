// 複製成 config.js，填入 Firebase 專案設定（Firebase 主控台 → 專案設定 → 一般 → 你的應用程式 → 網頁）
window.NEARA_FIREBASE = {
  apiKey: "",
  authDomain: "your-project.firebaseapp.com",
  projectId: "your-project",
  messagingSenderId: "",
  appId: "",
};
window.NEARA_REGION = "asia-east1";
// 後端網址（Cloudflare Workers 版）。留空字串就改用 Firebase Cloud Functions 版。
window.NEARA_API = "https://neara-api.wangzheqi95.workers.dev";
