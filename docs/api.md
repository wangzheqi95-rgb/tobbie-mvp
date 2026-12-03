# Neara 系統介面規格（v1）

三個端都透過雲端後端（Firebase）溝通：

```
機器人 Android App ──HTTPS（裝置金鑰）──▶ Cloud Functions /api/device/*
                                              │
                                              ├─▶ Firestore（事件、裝置、使用者）
                                              ├─▶ FCM 推播 → 家屬 App
                                              ├─▶ LINE Messaging API → 家屬 LINE
                                              └─▶ 守護中心網頁（Firestore 即時訂閱）
家屬 App／守護中心 ──Firebase Auth＋Firestore 規則──▶ 只看得到自己被授權的裝置
```

機器人不用 Firebase SDK（不需要 google-services.json），用一般 HTTPS 呼叫，像一台 IoT 裝置。

## 裝置驗證

- 第一次開機：`POST /api/device/register` 取得 `deviceKey`（只回傳一次，機器人存在本機）與 6 位數 `pairingCode`。
- 之後每個請求帶標頭：`Authorization: Device <deviceId>:<deviceKey>`。
- 伺服器只存 `deviceKey` 的 SHA-256，資料庫外洩也拿不到原始金鑰。
- 家屬在 App 輸入機器人螢幕上的配對碼 → `bindDevice`（callable）把裝置綁到自己的帳號。配對碼 10 分鐘有效、用過即失效。

## 後端網址

- 目前：Cloudflare Workers 版 `https://neara-api.wangzheqi95.workers.dev`（Firebase 免費方案）
- 備用：Firebase Cloud Functions 版 `https://asia-east1-neara-care.cloudfunctions.net/api`（升級 Blaze 後）
- 兩版的路徑、內容、權限規則完全一樣（共用同一份業務邏輯）。

## 機器人端 API（HTTPS）

| 方法 | 路徑 | 內容 | 回應 |
|---|---|---|---|
| POST | `/api/device/register` | `{deviceId, model, appVersion}` | `{deviceKey, pairingCode, pairingExpiresAt}` |
| POST | `/api/device/pairing-code` | — | `{pairingCode, pairingExpiresAt}`（重新產生） |
| POST | `/api/device/heartbeat` | `{state, chassis, appVersion, integrations:{healthConnect}}` | `{ok, config:{…, callList:[{name, phone}]}, resolvedIncidents:[id], ackedIncidents:[{id, by}]}` |
| GET | `/api/device/config` | — | `{elderName, profile, settings}`（家屬在 App 改的設定） |
| POST | `/api/device/incidents` | 事件 JSON（`neara.incident.v1`）＋ `snapshotJpegBase64?` | `{ok, id}` |
| PATCH | `/api/device/incidents/{id}` | 部分欄位（outcome、end、dialog、post、resolved…） | `{ok}` |
| POST | `/api/device/chat` | `{name, history:[{role, text}]}` | `{reply}`（AI 金鑰只在後端） |
| POST | `/api/device/calls/{id}/answer` | — | `{appId, channel, token, uid:100, fromName}`（視訊接聽） |
| POST | `/api/device/calls/{id}/decline`、`/end` | — | `{ok}` |
| POST | `/api/device/health` | `{hr:[{t, bpm}], stepsToday?}`（手錶，Health Connect） | `{ok, kept}` |

### 活動辨識與主動關心（機器人 → 後端）

- 心跳多帶 `activity`：`ABSENT／STANDING／WALKING／SITTING／LYING`，存在裝置文件 `activity`、`activityAt`（家屬 App 首頁「現在：坐著」）。
- `POST /api/device/activity`：`{hours:[{hourStart, minutes:{SITTING:40, WALKING:5, …}}]}`，hourStart 必須是整點、3 天內。
  存在 `devices/{id}/activity/{台灣日期}`，`hours` 以「當天第幾點」為鍵；一小時一次寫入。
- `POST /api/device/notice`：`{kind:"inactive"|"notSeen", text}` → 一般通知給有開「機器人關心提醒」（notifyPrefs.care，預設開）的家人；同一種 6 小時內只發一次。
- 機器人什麼時候開口（core/Activity.kt）：早上 5–12 點第一次看到說早安；白天 8–20 點坐或躺 2 小時沒動 → 問兩次，沒回應發 inactive；
  半夜 23–6 點站著或走動 15 分鐘 → 提醒小心；白天 6 小時沒看到 → 發 notSeen（不說話）。其他時間安靜。

## 家屬／守護中心 API（需登入）

Workers 版：`POST /api/app/{名稱}`，標頭 `Authorization: Bearer <Firebase 登入憑證 ID token>`，內容就是下表的參數 JSON；
成功回 200＋結果 JSON，失敗回 `{ok:false, error:"中文原因"}`（401 未登入、403 沒權限、404 找不到、429 太頻繁、503 服務未設定）。
Firebase 版：同名的 callable 函式。

| 名稱 | 誰能用 | 內容 |
|---|---|---|
| `bindDevice` | 登入者 | `{code, relation}`：配對碼或邀請碼。第一個綁的人＝主要監護人 |
| `createInviteCode` | 該機器人的家人 | `{deviceId}` → `{code, expiresAt}`（6 位數，10 分鐘，用過即失效） |
| `updateGuardians` | 主要監護人／守護中心（退出自己：任何人） | `{deviceId, order?, relations?, remove?}` |
| `updateMyProfile` | 本人 | `{displayName?, phone?, notifyPrefs?:{checking, cancelled, offline, daily, autoCall}}`（緊急警報不能關） |
| `ackIncident` | 該機器人的家人／守護中心 | `{deviceId, incidentId}`：「我來處理」，停止往下通知 |
| `resolveIncident` | 同上 | `{deviceId, incidentId, note}`：結案，機器人停止警報 |
| `updateDeviceConfig` | 同上 | `{deviceId, elderName?, profile?}` |
| `createLineLinkCode` | 登入者 | → `{code}`，傳給 LINE 官方帳號完成綁定 |
| `sendTestAlert` | 該機器人的家人 | `{deviceId}`：只發給自己的測試警報，每分鐘一次 |
| `startVideoCall` | 該機器人的家人／守護中心 | `{deviceId}` → `{callId, appId, channel, token, uid, autoAnswer}` |
| `endVideoCall` | 同上 | `{deviceId, callId}` |
| `deleteMyAccount` | 本人 | 從所有機器人移除（主要監護人由下一位遞補）、刪除資料、LINE 綁定與登入帳號 |

## 通知規則

- 事件建立（偵測到跌倒）：通知家屬「機器人正在確認狀況」（每個人可在 App 關閉）。
- `outcome = ALERTED`：**緊急通知**，守護中心＋第 1 位監護人**同時**收到（FCM 高優先＋LINE）。
  - 試用期間所有家庭都通知守護中心（裝置 `plan` 未設定或 `trial`）；之後若有 `basic` 方案則不通知中心。
  - 每分鐘排程 `escalate`：3 分鐘內沒有人按「我來處理」→ 通知下一位監護人，直到名單通知完。
  - 有人按「我來處理」（`ackIncident`）→ 停止升級，通知已收到的其他人，機器人下次心跳告訴長輩誰在處理。
  - 機器人同時用自己的 SIM 卡撥號（開擴音）：先撥第 1 位，每 3 分鐘沒人接手撥下一位；撥號清單＝有填電話、沒關「自動來電」的監護人，依順序。
- `outcome = CANCELLED`：通知家屬「長者表示沒事」（可關閉）。
- 守護中心或家屬按「結案」：寫入 `resolved`、`resolvedBy`，機器人下次心跳收到，停止警報與撥號。
- 機器人超過 30 分鐘沒心跳：排程 `offlineCheck` 通知家屬一次（可關閉），恢復連線後重置。
- 每晚 9 點 `dailySummary`：今天偵測次數、步數（預設關閉，家人自己開）。

事件上多出的欄位：`escLevel, escNotified[uid], escNextAt, centerNotifiedAt, ackBy, ackByName, ackAt, vitals{hrBefore, hrAfter, source}`。
裝置上多出的欄位：`guardianOrder[uid], relations{uid:稱謂}, memberNames{uid:名稱}, plan, integrations{healthConnect{status, lastSync}}, offlineNotified`。

## 視訊通話（Agora）

- 家人按「視訊通話」→ `startVideoCall` 建立 `devices/{id}/calls/{callId}`（`status: ringing`，45 秒過期），用 FCM 只帶資料的高優先推播叫醒機器人；推播失敗時機器人下次心跳的 `incomingCall` 也會看到。
- 平常：機器人響鈴，長輩按「接聽」才接通；**長輩警報中（有未結案的 ALERTED 事件）**：機器人自動接通。
- 機器人不讓 Agora 自己開鏡頭，而是把姿勢辨識用的同一張畫面推給 Agora（每秒最多 10 張、640 寬），所以通話中**跌倒偵測照常**。通話中不主動聊天（避免搶麥克風）；通話中跌倒時的語音詢問可能聽不到回答，會照規則進入警報。
- 憑證（token）由後端用 App Certificate 產生，2 小時有效；機器人 uid＝100、家人 uid＝1。通話不錄影、不保存。
- 心跳另外回傳：`paired`（有沒有家人綁定，沒有的話機器人顯示配對碼）、`incomingCall`；機器人回報 `lastTalkAt`（上次聊天）、`fcmToken`。

## 智慧裝置（目前：手錶 Health Connect）

- 手錶配對在**機器人那支手機**上；機器人 App 每 5 分鐘（警報中每 1 分鐘）讀心率與今天步數，上傳 `/api/device/health`。
- 後端只保留最近 2 小時心率（`devices/{id}/health/latest`），事件建立與更新時算出 `vitals`：事件前 10 分鐘內最後一筆、事件後 5 分鐘內最高一筆。
- 只讀心率與步數，不寫入、不讀其他健康資料。

## 資料保存

- 事件照片與骨架存在 Firestore 的 `devices/{id}/incidents/{事件}/files` 子集合（免費方案沒有 Storage）：
  - `files/snapshot`：`{jpeg: bytes}`，事件當下一張照片（機器人已縮到 640px），事件欄位 `hasSnapshot: true`
  - `files/detail_0`、`detail_1`…：`{part: 字串}`，完整事件 JSON 切段（每段 30 萬字，單筆資料上限 1MB），事件欄位 `detailParts` 記段數
- 預設保存 90 天，每天凌晨 3 點自動刪除過期事件（連同照片、骨架、通知紀錄）。
- 操作紀錄（誰看了、誰結案）：保存於 `auditLogs`。

## 事件 JSON（neara.incident.v1）

見 `android-robot/core/.../Incident.kt`。主要欄位：
`id, deviceId, reason, start, lastWell, outcome, end, resolved, resolvedBy, profile, chassis, frameW, frameH, dialog[{t,who,text}], pre[{t,deg,p}], post[...]`。
