#!/bin/bash
# 建置 Neara 機器人 App，裝到用傳輸線接上 Mac 的 Android 手機並打開。
#
# 在 Mac 終端機執行：
#   git clone https://github.com/wangzheqi95-rgb/tobbie-mvp.git ~/Projects/neara ; bash ~/Projects/neara/scripts/run-robot-app.sh
#
# 做的事：
#   1. 更新程式碼、找 Android Studio 附的 Java 與 Android SDK
#   2. 第一次執行時準備 Gradle（建置工具）
#   3. 把 Firebase 的機器人設定檔 google-services.json 放到位（視訊來電推播用）
#   4. 等你接上手機（教你開 USB 偵錯）→ 建置 → 安裝 → 打開
# 可以重複執行：改了程式碼之後再跑一次就會更新手機上的 App。

set -uo pipefail

REPO_DIR="$HOME/Projects/neara"       # 英文路徑（中文路徑會讓建置工具出錯）
ROBOT_DIR="$REPO_DIR/android-robot"
GRADLE_VER="8.9"                      # Android Gradle Plugin 8.5 需要 Gradle 8.7 以上
TOOLS_DIR="$HOME/.neara-tools"
APP_ID="tw.neara.robot"

bold() { printf "\033[1m%s\033[0m\n" "$*"; }
step() { printf "\n\033[1;36m━━ %s ━━\033[0m\n" "$*"; }
ok()   { printf "\033[32m✔ %s\033[0m\n" "$*"; }
warn() { printf "\033[33m⚠ %s\033[0m\n" "$*"; }
die()  { printf "\033[31m✘ %s\033[0m\n" "$*"; printf "把上面的錯誤訊息（不含任何金鑰）貼給 Claude 就好。\n"; exit 1; }
ask()  { local a; read -r -p "$1 " a; printf "%s" "$a"; }
yes_no() { local a; a=$(ask "$1 (y/n)"); [[ "$a" == "y" || "$a" == "Y" ]]; }

# ------------------------------------------------------------------ 1. 程式碼與工具
step "1/4 程式碼與開發工具"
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
ok "程式碼已是最新版：$REPO_DIR"

AS_APP="/Applications/Android Studio.app"
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; then
  if [ -x "$AS_APP/Contents/jbr/Contents/Home/bin/java" ]; then
    export JAVA_HOME="$AS_APP/Contents/jbr/Contents/Home"
  else
    JAVA_HOME=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); export JAVA_HOME
  fi
fi
[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ] || die "找不到 Java。請安裝 Android Studio（https://developer.android.com/studio），打開一次走完初始設定，再執行這支腳本"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ADB="$SDK/platform-tools/adb"
[ -x "$ADB" ] || die "找不到 Android SDK（${SDK}）。請打開 Android Studio 走完初始設定（會下載 SDK），再執行這支腳本"
export ANDROID_HOME="$SDK"
printf "sdk.dir=%s\n" "$SDK" > "$ROBOT_DIR/local.properties"
ok "Java：$("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
ok "Android SDK：$SDK"

# ------------------------------------------------------------------ 2. Gradle
step "2/4 建置工具（Gradle）"
if [ ! -x "$ROBOT_DIR/gradlew" ]; then
  GRADLE_HOME_DIR="$TOOLS_DIR/gradle-$GRADLE_VER"
  if [ ! -x "$GRADLE_HOME_DIR/bin/gradle" ]; then
    bold "第一次執行：下載 Gradle ${GRADLE_VER}（官方網站 services.gradle.org，約 130 MB）…"
    mkdir -p "$TOOLS_DIR"
    curl -fL --progress-bar "https://services.gradle.org/distributions/gradle-$GRADLE_VER-bin.zip" -o "$TOOLS_DIR/gradle.zip" || die "下載 Gradle 失敗"
    unzip -q -o "$TOOLS_DIR/gradle.zip" -d "$TOOLS_DIR" || die "解壓縮 Gradle 失敗"
    rm -f "$TOOLS_DIR/gradle.zip"
  fi
  (cd "$ROBOT_DIR" && "$GRADLE_HOME_DIR/bin/gradle" wrapper --gradle-version "$GRADLE_VER" --no-daemon -q) || die "產生 Gradle wrapper 失敗"
fi
ok "Gradle 已就緒"

# ------------------------------------------------------------------ 3. Firebase 設定檔
step "3/4 Firebase 設定檔（google-services.json）"
GS="$ROBOT_DIR/app/google-services.json"
if [ -f "$GS" ] && grep -q "\"$APP_ID\"" "$GS"; then
  ok "已經放好了"
else
  FOUND=""
  for f in "$HOME/Downloads"/google-services*.json; do   # 檔名可能是「google-services (1).json」
    [ -f "$f" ] || continue
    grep -q "\"$APP_ID\"" "$f" && { FOUND="$f"; break; }
  done
  if [ -n "$FOUND" ] && yes_no "在「下載」找到機器人設定檔 $(basename "$FOUND")，要移到專案裡嗎？"; then
    mv "$FOUND" "$GS" && ok "已移到 android-robot/app/google-services.json（不會上傳 GitHub）"
  else
    warn "沒有放設定檔：App 照樣能用，只是視訊來電要等下一次心跳（最多 1 分鐘）才會響"
    echo "  之後要補：Firebase 主控台 → 專案設定 → 一般 →「Neara 機器人」→ 下載 google-services.json，再重跑這支腳本"
  fi
fi

# ------------------------------------------------------------------ 4. 手機、建置、安裝
step "4/4 接手機、建置、安裝"
"$ADB" start-server >/dev/null 2>&1
SERIAL=""
while true; do
  LIST=$("$ADB" devices | tail -n +2 | grep -v "^emulator-" | grep -v "^$" || true)
  SERIAL=$(echo "$LIST" | awk '$2=="device"{print $1; exit}')
  [ -n "$SERIAL" ] && break
  if echo "$LIST" | grep -q "unauthorized"; then
    bold "手機上應該跳出「允許 USB 偵錯嗎？」→ 勾「一律允許這部電腦」→ 按「允許」。"
  else
    bold "還沒偵測到手機。請照這樣做："
    echo "  1. 手機「設定 → 關於手機」→ 連點「版本號碼」7 次，直到出現「你已成為開發人員」"
    echo "     （三星在「軟體資訊」裡；小米是連點「MIUI／HyperOS 版本」）"
    echo "  2. 「設定 → 系統 → 開發人員選項」→ 打開「USB 偵錯」"
    echo "  3. 用可以傳資料的傳輸線接上 Mac（只能充電的線不行）"
    echo "  4. 手機跳出「允許 USB 偵錯嗎？」→ 允許"
  fi
  ask "做好之後按 Enter 再偵測一次（要放棄按 Ctrl+C）…" >/dev/null
done
MODEL=$("$ADB" -s "$SERIAL" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
ANDROID_VER=$("$ADB" -s "$SERIAL" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')
ok "手機：${MODEL}（Android ${ANDROID_VER}）"
[ "${ANDROID_VER%%.*}" -ge 8 ] 2>/dev/null || die "這支手機的 Android 版本太舊（需要 8.0 以上）"

bold "建置並安裝（第一次會下載很多套件和姿勢辨識模型，約 5–15 分鐘）…"
# 完整紀錄存到「機器人」資料夾（Claude 讀得到，出錯時不用截圖）
LOG_DIR="$HOME/Documents/機器人"; [ -d "$LOG_DIR" ] || LOG_DIR="$REPO_DIR"
LOG="$LOG_DIR/robot-build.log"
(cd "$ROBOT_DIR" && ANDROID_SERIAL="$SERIAL" ./gradlew :app:installDebug) 2>&1 | tee "$LOG"
[ "${PIPESTATUS[0]}" -eq 0 ] || die "建置或安裝失敗（完整紀錄在 ${LOG}，跟 Claude 說一聲它會直接讀）"
"$ADB" -s "$SERIAL" shell am start -n "$APP_ID/.MainActivity" >/dev/null 2>&1 || warn "自動打開失敗，請在手機上點「Neara 照護機器人」"
ok "已安裝並打開 Neara 機器人 App"

step "接下來在手機上"
echo "1. 允許相機、麥克風、通知（用 Tobbie 還要允許「附近的裝置／藍牙」）"
echo "2. 手機要連 Wi-Fi；表情臉下方會顯示「家屬配對碼」（10 分鐘有效，過期在「設定 → 產生家屬配對碼」）→ 在家屬 App 新手引導輸入"
echo "3. 長按畫面上方狀態列 → 維護面板（鏡頭畫面、骨架、「模擬跌倒」、「設定」）"
echo "4. 設定 → 底盤："
echo "   - Tobbie II：選「Tobbie II（藍牙）」，Tobbie 開機放旁邊，存檔後 App 會自己找"
echo "   - 石頭 S6：要先拿到 IP 和 32 位金鑰（照 s6/README.md），還沒拿到就先選「無底盤」"
echo "5. 這支手機沒有 SIM 卡：警報時不會自動打電話給家人（家人仍會收到推播和 LINE），但「打 119」沒有 SIM 卡也能撥"
