# Mac 上用的腳本

程式碼放在 `~/Projects/neara`（英文路徑；中文路徑會讓 Xcode 建置失敗）。第一次：
```
git clone https://github.com/wangzheqi95-rgb/tobbie-mvp.git ~/Projects/neara
```
之後每支腳本都會先自動更新程式碼。

| 腳本 | 做什麼 | 指令 |
|---|---|---|
| `deploy-free.sh` | 部署後端（Firebase 免費方案＋Cloudflare Worker）、設定金鑰、自動檢查 | `bash ~/Projects/neara/scripts/deploy-free.sh` |
| `run-family-app.sh` | 家屬 App 開在 Mac 的模擬器（iPhone 用專用的「Neara iPhone」） | `bash ~/Projects/neara/scripts/run-family-app.sh` |
| `run-family-app.sh --phone` | 家屬 App 裝到接上 Mac 的 Android 手機（可收真推播） | `bash ~/Projects/neara/scripts/run-family-app.sh --phone` |
| `run-family-app.sh --iphone` | 家屬 App 裝到接上 Mac 的 iPhone（需付費開發者帳號；可收推播、接機器人打來的視訊） | `bash ~/Projects/neara/scripts/run-family-app.sh --iphone` |
| `check-robot-emulator.sh` | 裝到手機前，先在模擬器把每個畫面打開檢查（抓閃退），截圖存到「機器人」資料夾 | `bash ~/Projects/neara/scripts/check-robot-emulator.sh` |
| `run-robot-app.sh` | 機器人 App 建置、裝到接上 Mac 的 Android 手機 | `bash ~/Projects/neara/scripts/run-robot-app.sh` |
| `pull-vision-log.sh` | 把機器人手機上的辨識紀錄（設定頁開「辨識紀錄」後才有）抓到 `~/Documents/機器人/vision-log/` | `bash ~/Projects/neara/scripts/pull-vision-log.sh` |
| `virtual-robot.mjs` | 在 Mac 假裝一台機器人：配對、跌倒警報、求救、離線測試（不用真機器人） | `node ~/Projects/neara/scripts/virtual-robot.mjs` |
| `set-guardian.sh` | 把已註冊的帳號設成守護中心值班員／管理員 | `bash ~/Projects/neara/scripts/set-guardian.sh` |

金鑰（服務帳戶金鑰、LINE、Agora、Gemini）都只在你的電腦和 Cloudflare 之間，不要貼給任何人。
