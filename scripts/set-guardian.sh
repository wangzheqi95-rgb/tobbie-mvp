#!/bin/bash
# 把一個「已經註冊」的帳號設成守護中心值班員（或管理員），才能登入 https://neara-care.web.app。
#
# 在 Mac 終端機執行：
#   bash ~/Projects/neara/scripts/set-guardian.sh
#
# 先決條件：那個 Email 已經在家屬 App 註冊過（守護中心用同一套帳號系統）。
# 需要 Firebase 服務帳戶金鑰（只在你電腦上用，不會上傳、不會顯示內容）；用完可以移到垃圾桶。

set -uo pipefail

REPO_DIR="$HOME/Projects/neara"
PROJECT_ID="neara-care"

bold() { printf "\033[1m%s\033[0m\n" "$*"; }
ok()   { printf "\033[32m✔ %s\033[0m\n" "$*"; }
warn() { printf "\033[33m⚠ %s\033[0m\n" "$*"; }
die()  { printf "\033[31m✘ %s\033[0m\n" "$*"; exit 1; }
ask()  { local a; read -r -p "$1 " a; printf "%s" "$a"; }
yes_no() { local a; a=$(ask "$1 (y/n)"); [[ "$a" == "y" || "$a" == "Y" ]]; }

command -v node >/dev/null || die "找不到 Node.js"
if [ -d "$REPO_DIR/.git" ]; then
  NEARA_OLD=$(git -C "$REPO_DIR" rev-parse HEAD 2>/dev/null || true)
  git -C "$REPO_DIR" pull --ff-only -q || die "更新程式碼失敗"
  # 程式碼有更新：改跑新版的這支腳本
  if [ "$NEARA_OLD" != "$(git -C "$REPO_DIR" rev-parse HEAD)" ] && [ -z "${NEARA_REEXEC:-}" ]; then
    NEARA_REEXEC=1 exec bash "$REPO_DIR/scripts/$(basename "$0")" "$@"
  fi
else git clone -q https://github.com/wangzheqi95-rgb/tobbie-mvp.git "$REPO_DIR" || die "下載程式碼失敗"; fi

# 1. 要設定誰
EMAIL=$(ask "值班員的 Email（要先在家屬 App 註冊過）：")
[[ "$EMAIL" == *@* ]] || die "Email 格式不對"
NAME=$(ask "顯示名稱（例如：值班員小林）：")
ROLE="guardian"
if yes_no "要設成「管理員」嗎？（一般值班員按 n）"; then ROLE="admin"; fi

# 2. 服務帳戶金鑰
bold "需要 Firebase 服務帳戶金鑰。即將打開「服務帳戶」頁面：按「產生新的私密金鑰」→「產生金鑰」。"
if yes_no "現在打開頁面嗎？（已經下載過可以按 n）"; then
  open "https://console.firebase.google.com/project/$PROJECT_ID/settings/serviceaccounts/adminsdk"
  ask "下載完成後按 Enter…" >/dev/null
fi
SA_FILE=""
for f in "$HOME/Downloads/$PROJECT_ID"-firebase-adminsdk-*.json; do [ -f "$f" ] && SA_FILE="$f"; done
if [ -z "$SA_FILE" ] || ! yes_no "找到金鑰檔：$(basename "$SA_FILE")，用這個嗎？"; then
  SA_FILE=$(ask "請把金鑰 JSON 檔拖進這個視窗，再按 Enter：")
  SA_FILE="${SA_FILE%\"}"; SA_FILE="${SA_FILE#\"}"; SA_FILE="${SA_FILE%\'}"; SA_FILE="${SA_FILE#\'}"; SA_FILE="${SA_FILE% }"; SA_FILE="${SA_FILE//\\ / }"
fi
[ -f "$SA_FILE" ] || die "找不到檔案：$SA_FILE"
node -e '
const j = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"));
if (j.type !== "service_account" || j.project_id !== process.argv[2]) { console.error("不是 " + process.argv[2] + " 的服務帳戶金鑰"); process.exit(1); }
' "$SA_FILE" "$PROJECT_ID" || die "金鑰檔不對"

# 3. 設定角色（用後端的管理工具）
(cd "$REPO_DIR/backend/functions" && npm ci --no-audit --no-fund --silent) || die "安裝後端套件失敗"
(cd "$REPO_DIR/backend" && GOOGLE_APPLICATION_CREDENTIALS="$SA_FILE" node scripts/set-role.js "$EMAIL" "$ROLE" "$NAME") \
  || die "設定失敗：最常見的原因是這個 Email 還沒在家屬 App 註冊"
ok "$EMAIL 已設為$([ "$ROLE" = admin ] && echo 管理員 || echo 守護中心值班員)"
echo "現在可以用這個帳號登入 https://neara-care.web.app"

# 4. 金鑰檔收尾
if yes_no "要把金鑰檔移到垃圾桶嗎？（建議 y）"; then
  mv "$SA_FILE" "$HOME/.Trash/" && ok "已移到垃圾桶"
else
  warn "金鑰檔留在：${SA_FILE}（請別上傳或傳給別人）"
fi
