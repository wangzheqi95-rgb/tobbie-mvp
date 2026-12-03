#!/bin/bash
# 在 Mac 的模擬器上建置並打開 Neara 家屬 App。
#
# 在 Mac 終端機執行：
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
  git -C "$REPO_DIR" pull --ff-only || die "更新程式碼失敗"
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
node "$REPO_DIR/scripts/family-app-patch.mjs" "$APP_DIR" || die "套用設定失敗"
flutter pub get || die "下載 Flutter 套件失敗"

# ------------------------------------------------------------------ 3. 模擬器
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
