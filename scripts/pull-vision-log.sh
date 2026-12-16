#!/bin/bash
# 把機器人手機上的「辨識紀錄」抓到 Mac：~/Documents/機器人/vision-log/
#
# 先在機器人 App 設定頁打開「辨識紀錄（除錯用）」，測一段時間，再用 USB 接上手機執行：
#   bash ~/Projects/neara/scripts/pull-vision-log.sh
#
# 會抓：vision-日期.csv（每秒最多 5 筆數字）＋ vision-日期-wake.csv（叫名字的收音音量，每秒一筆）＋ vision-日期-時間-事件.jpg（狀態改變時的小圖）＋ vision-日期-app.log（一行一行的狀態：聽到小安、開始聊天、警報…）
# 只複製，不會刪手機上的檔案（手機只留 3 天，會自己清）。
set -u
ok()  { printf "✅ %s\n" "$1"; }
die() { printf "❌ %s\n" "$1"; exit 1; }

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ADB="$SDK/platform-tools/adb"
[ -x "$ADB" ] || ADB="$(command -v adb || true)"
[ -n "$ADB" ] && [ -x "$ADB" ] || die "找不到 adb（${SDK}/platform-tools/adb）。請先打開 Android Studio 走完初始設定"

"$ADB" get-state >/dev/null 2>&1 || die "沒有連到手機：用 USB 接上機器人手機，手機上允許 USB 偵錯後再試"

PKG="tw.neara.robot"
SRC="/sdcard/Android/data/$PKG/files/vision-log"
DEST="$HOME/Documents/機器人/vision-log"
mkdir -p "$DEST"

FILES=$("$ADB" shell "ls $SRC 2>/dev/null" | tr -d '\r')
if [ -z "$FILES" ]; then
  # 有些手機不讓 adb 直接讀 Android/data，改用 App 自己的身分讀（debug 版才行）
  FILES=$("$ADB" shell "run-as $PKG ls $SRC 2>/dev/null" | tr -d '\r')
  [ -n "$FILES" ] || die "手機上還沒有辨識紀錄。請確認設定頁的「辨識紀錄（除錯用）」有打開，而且主畫面有顯示「📝 紀錄中」"
  for f in $FILES; do "$ADB" exec-out "run-as $PKG cat $SRC/$f" > "$DEST/$f"; done
else
  for f in $FILES; do "$ADB" pull "$SRC/$f" "$DEST/$f" >/dev/null || die "複製 $f 失敗"; done
fi

CSV=$(ls "$DEST"/vision-*.csv 2>/dev/null | wc -l | tr -d ' ')
JPG=$(ls "$DEST"/vision-*.jpg 2>/dev/null | wc -l | tr -d ' ')
LOGS=$(ls "$DEST"/vision-*-app.log 2>/dev/null | wc -l | tr -d ' ')
ok "已複製到 ${DEST}（CSV ${CSV} 個、小圖 ${JPG} 張、狀態紀錄 ${LOGS} 天）"
echo "回到 Claude 說「紀錄抓好了」，我會從這個資料夾分析。"
