# Neara 雲端後端（台灣區域 asia-east1）

後端有兩個版本，**業務邏輯共用** `functions/lib/`，只有「接線」不同：

| 版本 | 位置 | 什麼時候用 |
|---|---|---|
| **Cloudflare Workers 版（目前使用）** | `worker/` | Firebase 維持免費方案（Spark）。Worker 用 REST API 讀寫 Firestore、發 FCM 推播 |
| Firebase Cloud Functions 版 | `functions/index.js` | 之後 Firebase 升級 Blaze 方案時可以切回來，程式不用改 |

| 項目 | 內容 |
|---|---|
| `worker/src/index.js` | Workers 版入口：機器人 API、家屬 App API（`/api/app/動作`）、LINE webhook、每分鐘排程 |
| `worker/src/firestore.js` | 精簡版 Firestore 用戶端（REST），寫法跟 firebase-admin 一樣；事件文件一寫入就觸發通知 |
| `worker/src/google.js` | 服務帳戶換權杖、驗證家屬登入憑證（ID token）、FCM 推播、刪除帳號 |
| `worker/test/` | 用假的 Google 服務從頭到尾測試：`cd worker && npm test` |
| `functions/index.js` | 接上 Firebase：機器人 API、callable、LINE webhook、事件觸發通知、排程（每分鐘升級通知、每 5 分鐘離線檢查、每晚 9 點平安摘要、每天清除過期資料） |
| `functions/lib/handlers.js` | 業務邏輯（可在沒有網路的環境測試） |
| `functions/lib/core.js` | 純邏輯：驗證、事件檢查、通知規則、LINE 簽章 |
| `functions/test/` | 單元與流程測試：`npm test`（含監護人升級、我來處理、手錶心率、離線與每日摘要） |
| `firestore.rules` | 權限：所有寫入經伺服器；家屬只看得到自己綁定的機器人；角色由管理員設定 |
| `scripts/set-role.js` | 把帳號設成守護中心人員或管理員 |

介面規格見 `../docs/api.md`。

## 第一次部署：Cloudflare Workers 版（需要你的帳號，金鑰都只在你自己電腦上操作）

Firebase 專案 `neara-care` 維持免費方案即可（Authentication Email 登入、Firestore asia-east1 已開好）。

**最簡單：一鍵部署腳本**（在 Mac 終端機貼上，跟著畫面做，約 15 分鐘；可以重複執行）：
```
git clone https://github.com/wangzheqi95-rgb/tobbie-mvp.git ~/Projects/neara ; bash ~/Projects/neara/scripts/deploy-free.sh
```
腳本做的事跟下面 1–4 步一樣，最後會自動檢查（`/health?deep=1` 會實際讀一次資料庫，並列出哪些金鑰還沒設）。下面是手動版：

1. **下載服務帳戶金鑰**（Worker 用它代表後端讀寫資料庫、發推播）：
   Firebase 主控台 → 專案設定 → 服務帳戶 → 「產生新的私密金鑰」→ 下載 JSON。
   這個檔案等於後端的萬用鑰匙：不要上傳 GitHub、不要傳給任何人（包括 Claude），設定完可以刪掉。
2. **部署資料庫權限、索引與守護中心網頁**（免費方案就能用）：
   ```
   npm install -g firebase-tools
   firebase login
   cd backend
   firebase deploy --only firestore,hosting      # 會先把 ../guardian-web 複製到 hosting-dist 再上傳
   ```
3. **部署 Worker**：
   ```
   cd backend/worker
   npm install
   npx wrangler login                                   # 瀏覽器登入 Cloudflare
   npx wrangler secret put FIREBASE_SA < 下載的金鑰.json
   npx wrangler secret put GEMINI_KEY                   # 以下每個指令會請你貼上值
   npx wrangler secret put LINE_CHANNEL_TOKEN
   npx wrangler secret put LINE_CHANNEL_SECRET
   npx wrangler secret put AGORA_APP_ID
   npx wrangler secret put AGORA_APP_CERT
   npx wrangler deploy
   ```
   部署完成網址是 `https://neara-api.wangzheqi95.workers.dev`（機器人 App、家屬 App、守護中心網頁都已預設連這裡）。
   打開 `https://neara-api.wangzheqi95.workers.dev/health` 看到 `{"ok":true}` 就代表活著。
4. **LINE**：LINE Developers → Messaging API → Webhook URL 填 `https://neara-api.wangzheqi95.workers.dev/line/webhook`，開啟「Use webhook」。
5. **守護中心帳號**：先在 Authentication 新增使用者，再
   `GOOGLE_APPLICATION_CREDENTIALS=下載的金鑰.json node scripts/set-role.js 值班員Email guardian 值班員姓名`

### 免費方案的上限（試用夠用，量產前要注意）

- Firestore 免費版每天 2 萬次寫入、5 萬次讀取。機器人每分鐘回報一次（心跳），一台一天約 1,440 次寫入，**約 10 台就到上限**。
- Workers 免費版每天 10 萬次請求；每次執行最多 50 個對外請求，所以排程工作（升級通知、離線檢查、每晚摘要、清除舊資料）都拆成每分鐘一小批。
- 整個 Cloudflare 帳號的排程數有上限，所以 Neara 只用一個「每分鐘」排程，程式裡再依台灣時間分派。

## 改回 Firebase Cloud Functions 版（升級 Blaze 之後）

```
cd backend
firebase functions:secrets:set GEMINI_KEY   # LINE_CHANNEL_TOKEN、LINE_CHANNEL_SECRET、AGORA_APP_ID、AGORA_APP_CERT 同樣設定
firebase deploy --only functions,firestore
```
然後：機器人「設定 → 後端網址」填 `https://asia-east1-neara-care.cloudfunctions.net/api`；
家屬 App 建置時加 `--dart-define=NEARA_API=`（空字串＝用 Firebase）；守護中心網頁 `config.js` 的 `NEARA_API` 改成空字串；
LINE Webhook 改成 `lineWebhook` 函式的網址。

## 安全與隱私設計

- 機器人用「裝置金鑰」驗證，伺服器只存雜湊；配對碼 10 分鐘有效、用過即失效。
- 骨架與照片存在事件底下的 `files` 子集合（不跟摘要放一起，家屬清單不會載入）；預設 90 天連同子集合自動刪除。
- AI、LINE、Agora 金鑰與服務帳戶金鑰只在後端（Cloudflare secrets／Secret Manager），不在機器人或 App 裡。
- 所有綁定、結案、改資料都寫入 `auditLogs`。
- 守護中心結案後，機器人再上傳也不會覆蓋結案資訊。
