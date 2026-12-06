#!/bin/bash
# 在 Android 模擬器上檢查 Neara 機器人 App：每個畫面都打開一次、截圖，有閃退就把當機紀錄存下來。
# 改完程式、裝到真的小米手機之前先跑這支，「畫面一打開就閃退」這種錯誤在這裡就會抓到。
#
# 在 Mac 終端機執行：
#   bash ~/Projects/neara/scripts/check-robot-emulator.sh            # 用第一台虛擬機
#   bash ~/Projects/neara/scripts/check-robot-emulator.sh 虛擬機名稱  # 指定哪一台（名稱見 Android Studio 的 Device Manager）
#
# 結果存在「機器人」資料夾的 emulator-check/日期時間/：每個畫面一張截圖、result.txt、有閃退時的 crash.log。
# 跟 Claude 說「檢查跑完了」，它會直接去讀，不用截圖。
#
# 模擬器測不到的：鏡頭判斷準不準、掃地機器人、打電話接電話。這些還是要用真的手機測。
# 這支腳本自己開的模擬器，跑完會自己關掉；你本來就開著的模擬器不會被關。

set -uo pipefail

REPO_DIR="$HOME/Projects/neara"
ROBOT_DIR="$REPO_DIR/android-robot"
GRADLE_VER="8.9"
TOOLS_DIR="$HOME/.neara-tools"
APP_ID="tw.neara.robot"

bold() { printf "\033[1m%s\033[0m\n" "$*"; }
step() { printf "\n\033[1;36m━━ %s ━━\033[0m\n" "$*"; }
ok()   { printf "\033[32m✔ %s\033[0m\n" "$*"; }
warn() { printf "\033[33m⚠ %s\033[0m\n" "$*"; }
die()  { printf "\033[31m✘ %s\033[0m\n" "$*"; printf "跟 Claude 說一聲，它會讀紀錄。\n"; cleanup; exit 1; }

EMU_SERIAL=""
STARTED_EMU=""
cleanup() {
  # 只關這支腳本自己開的模擬器（用它的序號，不是用名稱去找）
  if [ -n "$STARTED_EMU" ] && [ -n "$EMU_SERIAL" ]; then
    "$ADB" -s "$EMU_SERIAL" emu kill >/dev/null 2>&1 && ok "已關掉這次開的模擬器"
  fi
}

# ------------------------------------------------------------------ 1. 程式碼與工具
step "1/5 程式碼與開發工具"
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
AS_APP="/Applications/Android Studio.app"
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; then
  if [ -x "$AS_APP/Contents/jbr/Contents/Home/bin/java" ]; then
    export JAVA_HOME="$AS_APP/Contents/jbr/Contents/Home"
  else
    JAVA_HOME=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); export JAVA_HOME
  fi
fi
[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ] || die "找不到 Java。請先安裝並打開一次 Android Studio"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ADB="$SDK/platform-tools/adb"
EMU="$SDK/emulator/emulator"
[ -x "$ADB" ] || die "找不到 Android SDK（${SDK}）"
[ -x "$EMU" ] || die "找不到模擬器（${EMU}）。Android Studio → Settings → Android SDK → SDK Tools → 勾 Android Emulator 安裝"
export ANDROID_HOME="$SDK"
printf "sdk.dir=%s\n" "$SDK" > "$ROBOT_DIR/local.properties"
if [ ! -x "$ROBOT_DIR/gradlew" ]; then
  GRADLE_HOME_DIR="$TOOLS_DIR/gradle-$GRADLE_VER"
  if [ ! -x "$GRADLE_HOME_DIR/bin/gradle" ]; then
    bold "第一次執行：下載 Gradle ${GRADLE_VER}…"
    mkdir -p "$TOOLS_DIR"
    curl -fL --progress-bar "https://services.gradle.org/distributions/gradle-$GRADLE_VER-bin.zip" -o "$TOOLS_DIR/gradle.zip" || die "下載 Gradle 失敗"
    unzip -q -o "$TOOLS_DIR/gradle.zip" -d "$TOOLS_DIR" || die "解壓縮 Gradle 失敗"
    rm -f "$TOOLS_DIR/gradle.zip"
  fi
  (cd "$ROBOT_DIR" && "$GRADLE_HOME_DIR/bin/gradle" wrapper --gradle-version "$GRADLE_VER" --no-daemon -q) || die "產生 Gradle wrapper 失敗"
fi
ok "程式碼、Java、Android SDK、Gradle 都好了"

# 結果資料夾（「機器人」資料夾 Claude 讀得到）
BASE="$HOME/Documents/機器人"; [ -d "$BASE" ] || BASE="$REPO_DIR"
OUT="$BASE/emulator-check/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"
RESULT="$OUT/result.txt"
: > "$RESULT"
note() { printf "%s\n" "$*" | tee -a "$RESULT"; }

# ------------------------------------------------------------------ 2. 模擬器
step "2/5 模擬器"
"$ADB" start-server >/dev/null 2>&1
EMU_SERIAL=$("$ADB" devices | awk '$1 ~ /^emulator-/ && $2=="device" {print $1; exit}')
if [ -n "$EMU_SERIAL" ]; then
  ok "用已經開著的模擬器：${EMU_SERIAL}（跑完不會關掉）"
else
  AVD="${1:-}"
  if [ -z "$AVD" ]; then AVD=$("$EMU" -list-avds 2>/dev/null | grep -v "^INFO" | head -1); fi
  [ -n "$AVD" ] || die "沒有任何虛擬機。Android Studio → Device Manager → ＋ 建一台（Pixel、Android 14）"
  bold "開啟虛擬機「${AVD}」（第一次可能要 1–2 分鐘）…"
  BEFORE=$("$ADB" devices | awk '$1 ~ /^emulator-/ {print $1}')
  "$EMU" -avd "$AVD" -no-snapshot-save -no-boot-anim >"$OUT/emulator.log" 2>&1 &
  STARTED_EMU="yes"
  for _ in $(seq 1 60); do
    sleep 3
    EMU_SERIAL=$("$ADB" devices | awk '$1 ~ /^emulator-/ {print $1}' | grep -vxF "$BEFORE" | head -1)
    [ -n "$EMU_SERIAL" ] && break
  done
  [ -n "$EMU_SERIAL" ] || die "模擬器沒有開起來（紀錄在 ${OUT}/emulator.log）"
fi
A() { "$ADB" -s "$EMU_SERIAL" "$@"; }
for _ in $(seq 1 80); do
  [ "$(A shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] && break
  sleep 3
done
[ "$(A shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] || die "模擬器開機太久"
A shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
A shell wm dismiss-keyguard >/dev/null 2>&1
ok "模擬器就緒：${EMU_SERIAL}"

# ------------------------------------------------------------------ 3. 建置
step "3/5 建置 App"
(cd "$ROBOT_DIR" && ./gradlew :app:assembleDebug) 2>&1 | tee "$OUT/build.log"
[ "${PIPESTATUS[0]}" -eq 0 ] || { note "建置失敗（build.log）"; die "建置失敗（紀錄在 ${OUT}/build.log）"; }
APK="$ROBOT_DIR/app/build/outputs/apk/debug/app-debug.apk"
[ -f "$APK" ] || die "找不到建好的 App：${APK}"
ok "建置成功"

# ------------------------------------------------------------------ 4. 安裝、打開每個畫面
step "4/5 安裝並打開每個畫面"
A install -r -g "$APK" >"$OUT/install.log" 2>&1 || die "安裝到模擬器失敗（紀錄在 ${OUT}/install.log）"
A logcat -c >/dev/null 2>&1
A logcat -b crash -c >/dev/null 2>&1
CRASHED=0

shot() { A exec-out screencap -p > "$OUT/$1.png" 2>/dev/null; }
alive() { [ -n "$(A shell pidof "$APP_ID" 2>/dev/null | tr -d '\r')" ]; }
crashes() { A logcat -d -b crash 2>/dev/null | grep -c "FATAL EXCEPTION" | tr -d ' '; }
check() { # 畫面名稱
  local n; n=$(crashes)
  if [ "${n:-0}" -gt "$CRASHED" ] || ! alive; then
    note "✘ ${1}：閃退"
    CRASHED=${n:-1}
    return 1
  fi
  note "✔ ${1}：正常"
}
scroll() { A shell input swipe 540 1700 540 500 400 >/dev/null 2>&1; sleep 1; }

A shell am start -W -n "$APP_ID/.MainActivity" >/dev/null 2>&1
sleep 10; shot "01-表情臉"; check "表情臉（主畫面）"

A shell am start -n "$APP_ID/.MainActivity" --es neara_open debug >/dev/null 2>&1
sleep 3; shot "02-維護面板"; check "維護面板"

A shell am start -n "$APP_ID/.MainActivity" --es neara_open settings >/dev/null 2>&1
sleep 4; shot "03-設定-常用-1"; check "設定（常用）"
scroll; shot "04-設定-常用-2"; scroll; shot "05-設定-常用-3"; check "設定（常用，往下捲）"
A shell input keyevent KEYCODE_BACK >/dev/null 2>&1; sleep 2

A shell am start -n "$APP_ID/.MainActivity" --es neara_open settings_advanced >/dev/null 2>&1
sleep 4
for i in 1 2 3 4 5; do scroll; done
shot "06-設定-進階-1"; scroll; scroll; shot "07-設定-進階-2"; scroll; scroll; shot "08-設定-進階-3"
check "設定（進階）"
A shell input keyevent KEYCODE_BACK >/dev/null 2>&1; sleep 2

A shell am start -n "$APP_ID/.HealthRationaleActivity" >/dev/null 2>&1
sleep 3; shot "09-手錶資料說明"; check "手錶資料使用說明"
A shell input keyevent KEYCODE_BACK >/dev/null 2>&1; sleep 1

# 當機紀錄與一般紀錄（Neara 的部分）
A logcat -d -b crash > "$OUT/crash.log" 2>/dev/null
A logcat -d -s Neara:* AndroidRuntime:E > "$OUT/app.log" 2>/dev/null
[ -s "$OUT/crash.log" ] || rm -f "$OUT/crash.log"

# ------------------------------------------------------------------ 5. 結果
step "5/5 結果"
cleanup
STARTED_EMU=""
if [ -f "$OUT/crash.log" ]; then
  warn "有畫面閃退。結果在：${OUT}"
  echo "跟 Claude 說「模擬器檢查有閃退」，它會直接讀 crash.log。"
  exit 2
fi
ok "每個畫面都正常打開。截圖在：${OUT}"
echo "跟 Claude 說「檢查跑完了」，它可以看截圖確認畫面；沒問題再裝到小米手機："
echo "  bash ~/Projects/neara/scripts/run-robot-app.sh"
