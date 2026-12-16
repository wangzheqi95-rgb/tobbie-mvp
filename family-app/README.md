# Neara 家屬 App（Flutter，iOS＋Android）

功能：
- 登入／註冊（Email）
- 輸入機器人畫面上的 6 位數配對碼，綁定長輩的機器人
- 首頁看每台機器人是否在線、最近事件
- 推播：緊急（長輩可能跌倒且沒回應，最高優先、會響鈴）與一般（確認中、已取消、已結案）；點通知直接打開事件報告
- 事件報告：摘要、最後正常活動時間、事件照片、問答紀錄、骨架動作重播、長輩資料；警報中可一鍵撥 119、結案（機器人會停止警報）
- 編輯長輩稱呼與資料（年齡、用藥、過敏、緊急聯絡人），機器人一分鐘內同步
- 綁定 LINE：手機沒開 App 也能在 LINE 收到警報
- **通知與監護人**：多位家人依順序通知（守護中心＋第 1 位同時，3 分鐘沒人接手通知下一位）、邀請家人（邀請碼）、調整順序、移除／退出；
  我的稱呼、電話（機器人 SIM 卡自動撥號用）、通知偏好（確認中、已取消、離線、每日摘要、自動來電；緊急警報不能關）
- 事件報告上的「**我來處理**」：按下後停止往下通知，其他家人與機器人都會知道是誰在處理；顯示「已通知誰、幾分鐘後通知誰」
- **智慧裝置**：手錶（Health Connect）連線狀態、最新心率、今天步數；事件報告附事件前後心率
- 配色照設計稿（沉穩青綠＋米白）
- **新手引導**三步驟、首頁長輩卡片、底部選單（長輩／通知／裝置／我的）、長輩資料表單、傳送測試警報
- **視訊通話**（Agora）：首頁「視訊通話」、警報中「視訊看現場」（機器人自動接通）
- **跌倒原因推測**：事件報告多「可能原因」（絆倒、滑倒、軟倒、腿沒力…＋環境因素、地點、把握程度）；
  機器人頁「跌倒原因統計」看這個月的次數和改善建議（只算有拍到跌倒過程的，測試不算）
- **機器人打視訊給家人**：長輩跟機器人說「打給女兒」→ 女兒手機收到推播「○○打視訊給你」→ 點開 App 出現接聽畫面（接聽／拒接），響 45 秒沒接自動結束。
  App 開著時直接跳出接聽畫面。（沒有做 CallKit，手機鎖定時是一般通知＋點開接聽，不是全螢幕來電。）
- 「我的」：服務條款、隱私權政策、刪除帳號

## 建置

**最簡單：一鍵在模擬器打開**（Mac 終端機）：
```
git clone https://github.com/wangzheqi95-rgb/tobbie-mvp.git ~/Projects/neara ; bash ~/Projects/neara/scripts/run-family-app.sh
```
它會補上 Android／iOS 外殼（`flutter create`）、套用 `scripts/family-app-patch.mjs` 的設定（App ID `tw.neara.family`、名稱、權限、最低版本），
偵測 iPhone／Android 模擬器後建置並打開。Firebase 連線設定已在 `lib/firebase_options.dart`（公開資訊），不用跑 flutterfire。下面是手動版：


1. 安裝 Flutter（https://docs.flutter.dev/get-started/install）。
2. 在這個資料夾執行 `flutter create --platforms=android,ios --org tw.neara --project-name neara_family .`（補上 android/ios 專案外殼，不會覆蓋 lib/），再執行 `node ../scripts/family-app-patch.mjs .`。
3. 視訊需要的權限（`flutter create` 之後加）：
   - `android/app/src/main/AndroidManifest.xml`：`CAMERA`、`RECORD_AUDIO`、`MODIFY_AUDIO_SETTINGS`、`INTERNET`
   - `ios/Runner/Info.plist`：`NSCameraUsageDescription`、`NSMicrophoneUsageDescription`（寫「視訊通話時讓長輩看到你、聽到你」）
4. Firebase 連線設定已經在 `lib/firebase_options.dart`（Firebase 已註冊 Android 與 iOS 版 `tw.neara.family`），不用再跑 flutterfire。
5. `flutter run`（條款網址預設 `https://neara-care.web.app`，Firebase 專案名稱不同時加 `--dart-define=NEARA_WEB=https://你的專案.web.app`）。

> 注意：這個環境裝不了 Flutter，**家屬 App 還沒有編譯過**。第一次 `flutter run` 如果有錯誤，把訊息貼給我修。

## 裝到 iPhone（實機，可收推播）

需要：付費的 Apple 開發者帳號、Mac 上的 Xcode（Settings → Accounts 登入開發者帳號）、CocoaPods。

1. **一次性：把推播金鑰交給 Firebase**（金鑰檔 .p8 只上傳到 Firebase，不要傳給任何人，包括 Claude）
   1. https://developer.apple.com/account → Certificates, Identifiers & Profiles → **Keys** → ＋
   2. 名稱隨意（例如 Neara Push），勾 **Apple Push Notifications service (APNs)** → Continue → Register → **Download**（只能下載一次，存好）。記下 **Key ID**
   3. Firebase 主控台 → 專案設定（齒輪）→ **雲端通訊（Cloud Messaging）** → Apple 應用程式設定（tw.neara.family）→ **APNs 驗證金鑰 → 上傳**：選剛下載的 .p8、填 Key ID 和團隊 ID
2. iPhone 用傳輸線接 Mac，執行 `bash ~/Projects/neara/scripts/run-family-app.sh --iphone`
   - 第一次會問「團隊 ID」（開發者網站 → Membership details，10 碼英數字，不是密碼），存在 `~/.neara-ios-team`
   - iPhone 要打開「設定 → 隱私權與安全性 → 開發者模式」
   - 用正式版安裝，拔掉傳輸線後 App 照樣能用
3. App 打開 → 登入 → 允許通知。之後跟機器人說「打給〇〇」就會收到推播。

## 上架前要做

- iOS：Apple 開發者帳號；在 Xcode 開啟 Push Notifications 與 Background Modes（Remote notifications）；上傳 APNs 金鑰到 Firebase。
- iOS 緊急通知（Critical Alerts，勿擾模式也會響）要向 Apple 另外申請權限。
- Android：Google Play 開發者帳號；隱私權政策網址；資料安全表單。
