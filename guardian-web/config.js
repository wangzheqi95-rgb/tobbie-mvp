// Neara 正式環境設定（Firebase 網頁應用程式「Neara 守護中心」）
window.NEARA_FIREBASE = {
  // Firebase 網頁設定是公開資訊（每個造訪網頁的人都看得到），安全靠 firestore.rules 權限規則
  apiKey: "AIzaSyDbzwVGRlVx_TmKnzcBRpKtTSCRxrv6T64",
  authDomain: "neara-care.firebaseapp.com",
  projectId: "neara-care",
  messagingSenderId: "131364085181",
  appId: "1:131364085181:web:7823467be7f360ed4506d4",
};
window.NEARA_REGION = "asia-east1";
// 後端網址（Cloudflare Workers 版）。留空字串就改用 Firebase Cloud Functions 版。
window.NEARA_API = "https://neara-api.wangzheqi95.workers.dev";
