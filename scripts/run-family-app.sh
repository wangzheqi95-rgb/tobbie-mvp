#!/bin/bash
# 在 Mac 的模擬器上建置並打開 Neara 家屬 App。
#
# 用法（Mac 終端機）：
#   模擬器：bash ~/Projects/neara/scripts/run-family-app.sh
#   裝到用傳輸線接上的 Android 手機（可以收真的推播）：bash ~/Projects/neara/scripts/run-family-app.sh --phone
#   裝到用傳輸線接上的 iPhone（需要付費的 Apple 開發者帳號；可以收推播、接機器人打來的視訊）：
#     bash ~/Projects/neara/scripts/run-family-app.sh --iphone
#
# 第一次在 Mac 終端機執行：
#   git clone https://github.com/wangzheqi95-rgb/tobbie-mvp.git ~/Projects/neara ; bash ~/Projects/neara/scripts/run-family-app.sh
#
# 做的事：
#   1. 檢查 Flutter、更新程式碼
#   2. 第一次執行時補上 Android／iOS 專案外殼（flutter create），套用 Neara 的 App ID、權限、版本設定
#   3. 偵測模擬器（iPhone 模擬器／Android 模擬器），兩個都有就問你
#   4. 開模擬器、建置、安裝、打開 App（第一次約 5–15 分鐘）
# 模擬器收不到推播，其他功能（登入、配對、事件報告、設定）都能看。
# App 打開後，在這個視窗按 r 重新載入、q 結束。

set -uo pipefail

# 程式碼放英文路徑：Xcode 的套件工具（Swift Package Manager）遇到中文路徑會找不到檔案
REPO_DIR="$HOME/Projects/neara"
APP_DIR="$REPO_DIR/family-app"

bold() { printf "\033[1m%s\033[0m\n" "$*"; }
step() { printf "\n\033[1;36m━━ %s ━━\033[0m\n" "$*"; }
ok()   { printf "\033[32m✔ %s\033[0m\n" "$*"; }
warn() { printf "\033[33m⚠ %s\033[0m\n" "$*"; }
die()  { printf "\033[31m✘ %s\033[0m\n" "$*"; printf "把上面的錯誤訊息（不含任何金鑰）貼給 Claude 就好。\n"; exit 1; }
ask()  { local a; read -r -p "$1 " a; printf "%s" "$a"; }

# ------------------------------------------------------------------ 1. 工具與程式碼
step "1/4 檢查工具、更新程式碼"
command -v flutter >/dev/null || die "找不到 Flutter。安裝方式：brew install --cask flutter（或 https://docs.flutter.dev/get-started/install/macos），裝好重新開終端機再執行"
command -v node >/dev/null || die "找不到 Node.js（部署時用過，應該已經裝好）"
if [ -d "$REPO_DIR/.git" ]; then
  NEARA_OLD=$(git -C "$REPO_DIR" rev-parse HEAD 2>/dev/null || true)
  git -C "$REPO_DIR" pull --ff-only || die "更新程式碼失敗"
  # 程式碼有更新：改跑新版的這支腳本（不然這次會跑到舊版，新加的步驟不會出現）
  if [ "$NEARA_OLD" != "$(git -C "$REPO_DIR" rev-parse HEAD)" ] && [ -z "${NEARA_REEXEC:-}" ]; then
    NEARA_REEXEC=1 exec bash "$REPO_DIR/scripts/$(basename "$0")" "$@"
  fi
else
  git clone https://github.com/wangzheqi95-rgb/tobbie-mvp.git "$REPO_DIR" || die "下載程式碼失敗"
fi
case "$REPO_DIR" in *[!\ -~]*) die "程式碼路徑含中文或特殊字元（${REPO_DIR}），Xcode 會建置失敗";; esac
ok "Flutter $(flutter --version 2>/dev/null | head -1 | awk '{print $2}')、程式碼已是最新版"

# ------------------------------------------------------------------ 2. 專案外殼與設定
step "2/4 準備 App 專案"
cd "$APP_DIR" || die "找不到 family-app 資料夾"
if [ ! -d android ] || [ ! -d ios ]; then
  flutter create --platforms=android,ios --org tw.neara --project-name neara_family . || die "flutter create 失敗"
  ok "已補上 Android／iOS 專案外殼"
fi
IOS_TEAM=""
if [ "${1:-}" = "--iphone" ]; then
  # Team ID 不是密碼：Apple 開發者網站 → 帳號 → 會員資格詳細資料（Membership details）的「團隊 ID」，10 碼英數字。存在這台 Mac，下次不用再輸入
  TEAM_FILE="$HOME/.neara-ios-team"
  [ -f "$TEAM_FILE" ] && IOS_TEAM=$(tr -d ' \n' < "$TEAM_FILE")
  if [ -z "$IOS_TEAM" ]; then
    bold "需要你的 Apple 開發者「團隊 ID（Team ID）」（不是密碼）："
    echo "  打開 https://developer.apple.com/account → 往下找「會員資格詳細資料（Membership details）」→「團隊 ID」，10 碼英數字"
    IOS_TEAM=$(ask "貼上團隊 ID 後按 Enter：" | tr -d ' ' | tr '[:lower:]' '[:upper:]')
    printf "%s" "$IOS_TEAM" > "$TEAM_FILE"
  fi
fi
node "$REPO_DIR/scripts/family-app-patch.mjs" "$APP_DIR" $IOS_TEAM || { rm -f "$HOME/.neara-ios-team"; die "套用設定失敗"; }
flutter pub get || die "下載 Flutter 套件失敗"

# ------------------------------------------------------------------ 3. 裝置
if [ "${1:-}" = "--phone" ]; then
  step "3/4 接 Android 手機"
  DEVICE=""
  while true; do
    DEVICE=$(flutter devices --machine 2>/dev/null | node -e '
      let s = ""; process.stdin.on("data", (d) => (s += d)).on("end", () => {
        try { const d = JSON.parse(s).find((x) => !x.emulator && String(x.targetPlatform).startsWith("android")); if (d) process.stdout.write(d.id); } catch {}
      });')
    [ -n "$DEVICE" ] && break
    bold "還沒偵測到 Android 手機。請確認："
    echo "  1. 手機「設定 → 關於手機」連點「版本號碼」7 次 →「開發人員選項」打開「USB 偵錯」"
    echo "  2. 用可以傳資料的傳輸線接上 Mac，手機跳出「允許 USB 偵錯嗎？」→ 允許"
    echo "  （iPhone 請改用 --iphone）"
    ask "做好之後按 Enter 再偵測一次（要放棄按 Ctrl+C）…" >/dev/null
  done
  ok "手機已連線（${DEVICE}）"
  step "4/4 建置並安裝到手機（第一次約 5–10 分鐘）"
  echo "裝好後 App 會自動打開；之後拔掉傳輸線，App 照樣留在手機上、可以收推播。"
  flutter run -d "$DEVICE" || die "建置或安裝失敗"
  exit 0
fi

if [ "${1:-}" = "--iphone" ]; then
  step "3/4 接 iPhone"
  command -v pod >/dev/null || die "iPhone 需要 CocoaPods：brew install cocoapods，裝好再執行"
  DEVICE=""
  while true; do
    DEVICE=$(flutter devices --machine 2>/dev/null | node -e '
      let s = ""; process.stdin.on("data", (d) => (s += d)).on("end", () => {
        try { const d = JSON.parse(s).find((x) => !x.emulator && String(x.targetPlatform).startsWith("ios")); if (d) process.stdout.write(d.id); } catch {}
      });')
    [ -n "$DEVICE" ] && break
    bold "還沒偵測到 iPhone。請確認："
    echo "  1. 用傳輸線接上 Mac、iPhone 解鎖，跳出「要信任這部電腦嗎？」→ 信任"
    echo "  2. iPhone「設定 → 隱私權與安全性 → 開發者模式」打開（會要求重新開機）"
    echo "     （看不到「開發者模式」：先執行一次這支腳本或用 Xcode 連過手機，選項才會出現）"
    echo "  3. Xcode → Settings → Accounts 已登入你的 Apple 開發者帳號"
    ask "做好之後按 Enter 再偵測一次（要放棄按 Ctrl+C）…" >/dev/null
  done
  ok "iPhone 已連線（${DEVICE}）"
  step "4/4 建置並安裝到 iPhone（第一次約 10–20 分鐘）"
  echo "用正式版（release）安裝：拔掉傳輸線後 App 照樣能打開、能收推播。"
  echo "如果 iPhone 顯示「未受信任的開發者」：設定 → 一般 → VPN 與裝置管理 → 點你的開發者帳號 → 信任。"
  flutter run --release -d "$DEVICE" || die "建置或安裝失敗（簽署錯誤：確認 Xcode 已登入開發者帳號、團隊 ID 正確；要重新輸入團隊 ID 就刪掉 ~/.neara-ios-team）"
  exit 0
fi

step "3/4 選模擬器"
HAS_IOS=0; HAS_ANDROID=0
if command -v xcrun >/dev/null && xcrun simctl list devices available 2>/dev/null | grep -q "iPhone"; then HAS_IOS=1; fi
ANDROID_EMU=$(flutter emulators 2>/dev/null | grep -i "android" | grep "•" | head -1 | awk -F"•" '{gsub(/ /,"",$1); print $1}')
[ -n "$ANDROID_EMU" ] && HAS_ANDROID=1

TARGET=""
if [ $HAS_IOS = 1 ] && [ $HAS_ANDROID = 1 ]; then
  a=$(ask "要用哪個模擬器？ 1) iPhone  2) Android  （輸入 1 或 2）")
  [ "$a" = "2" ] && TARGET=android || TARGET=ios
elif [ $HAS_IOS = 1 ]; then TARGET=ios
elif [ $HAS_ANDROID = 1 ]; then TARGET=android
else
  die "找不到模擬器。iPhone：安裝 App Store 的 Xcode，打開一次同意條款，再到 Xcode → Settings → Components 下載 iOS 模擬器。Android：打開 Android Studio → Device Manager → 建立一台虛擬手機"
fi

SIM_NAME="Neara iPhone"
if [ "$TARGET" = ios ]; then
  command -v pod >/dev/null || die "iPhone 模擬器需要 CocoaPods：brew install cocoapods，裝好再執行"
  # Neara 專用一台模擬器，不跟其他專案搶（其他專案正在用的模擬器不會被動到）
  SIM_UDID=$(xcrun simctl list devices available -j | node -e '
    let s = ""; process.stdin.on("data", (d) => (s += d)).on("end", () => {
      const all = Object.values(JSON.parse(s).devices).flat();
      const d = all.find((x) => x.name === process.argv[1]);
      if (d) process.stdout.write(d.udid);
    });' "$SIM_NAME")
  if [ -z "$SIM_UDID" ]; then
    # 用最新的 iOS 版本、該版本支援的最新一款 iPhone 建立
    read -r RUNTIME DEVTYPE < <(xcrun simctl list runtimes -j | node -e '
      let s = ""; process.stdin.on("data", (d) => (s += d)).on("end", () => {
        const rt = JSON.parse(s).runtimes.filter((r) => r.isAvailable && r.platform === "iOS")
          .sort((a, b) => a.version.localeCompare(b.version, undefined, { numeric: true })).pop();
        if (!rt) return;
        const phones = (rt.supportedDeviceTypes || []).filter((t) => t.productFamily === "iPhone");
        if (phones.length) process.stdout.write(rt.identifier + " " + phones[phones.length - 1].identifier);
      });')
    [ -n "${DEVTYPE:-}" ] || die "找不到可用的 iOS 模擬器版本。請到 Xcode → Settings → Components 下載 iOS"
    SIM_UDID=$(xcrun simctl create "$SIM_NAME" "$DEVTYPE" "$RUNTIME") || die "建立模擬器失敗"
    ok "已建立 Neara 專用模擬器「${SIM_NAME}」"
  fi
  bold "打開「${SIM_NAME}」模擬器…（其他專案的模擬器不會被關掉）"
  xcrun simctl boot "$SIM_UDID" 2>/dev/null || true   # 已經開著會回報錯誤，忽略
  open -a Simulator --args -CurrentDeviceUDID "$SIM_UDID"
else
  bold "打開 Android 模擬器（${ANDROID_EMU}）…"
  flutter emulators --launch "$ANDROID_EMU" >/dev/null 2>&1 &
fi

# 等模擬器開好（最多 3 分鐘）
DEVICE=""
for _ in $(seq 1 36); do
  DEVICE=$(flutter devices --machine 2>/dev/null | node -e '
    let s = ""; process.stdin.on("data", (d) => (s += d)).on("end", () => {
      try {
        const want = process.argv[1];
        const list = JSON.parse(s);
        const d = want === "ios" ? list.find((x) => x.id === process.argv[2])
          : list.find((x) => x.emulator && String(x.targetPlatform).startsWith("android"));
        if (d) process.stdout.write(d.id);
      } catch {}
    });' "$TARGET" "${SIM_UDID:-}")
  [ -n "$DEVICE" ] && break
  sleep 5
done
[ -n "$DEVICE" ] || die "等了 3 分鐘模擬器還沒開好。等它完全開機後再執行一次這支腳本"
ok "模擬器已就緒（${DEVICE}）"

# ------------------------------------------------------------------ 4. 建置並打開
step "4/4 建置並打開 App（第一次比較久，請耐心等）"
echo "App 打開後：註冊一個帳號 → 新手引導 → 輸入機器人畫面上的 6 位數配對碼（還沒有機器人可以先看畫面）。"
echo "在這個視窗按 r 重新載入、q 結束。"
flutter run -d "$DEVICE" || die "建置失敗（第一次編譯有錯很正常）"
