#!/bin/bash
# Neara 一鍵部署（Firebase 免費方案＋Cloudflare Workers）
#
# 在 Mac 終端機執行：
#   git clone https://github.com/wangzheqi95-rgb/tobbie-mvp.git ~/Projects/neara ; bash ~/Projects/neara/scripts/deploy-free.sh
#
# 做的事：
#   1. 檢查 Node.js、git
#   2. 下載或更新程式碼到 ~/Projects/neara（英文路徑）
#   3. 登入 Firebase → 部署資料庫權限、索引、守護中心網頁
#   4. 登入 Cloudflare → 部署 Worker → 下載服務帳戶金鑰並設定 → 依序貼上其他 5 個金鑰
#   5. 自動檢查網址是否活著、金鑰是否都設好
# 金鑰只在你的電腦和 Cloudflare 之間傳，不會顯示在畫面上，也不會存進程式碼。
# 可以重複執行：已經做過的步驟會跳過或直接覆蓋成最新版。

set -uo pipefail

PROJECT_ID="neara-care"
REPO_URL="https://github.com/wangzheqi95-rgb/tobbie-mvp.git"
# 程式碼放英文路徑：Xcode 的套件工具（Swift Package Manager）遇到中文路徑會找不到檔案
REPO_DIR="$HOME/Projects/neara"
WORKER_URL="https://neara-api.wangzheqi95.workers.dev"
WEB_URL="https://neara-care.web.app"
FIREBASE="npx -y firebase-tools@15.36.0"

bold() { printf "\033[1m%s\033[0m\n" "$*"; }
step() { printf "\n\033[1;36m━━ %s ━━\033[0m\n" "$*"; }
ok()   { printf "\033[32m✔ %s\033[0m\n" "$*"; }
warn() { printf "\033[33m⚠ %s\033[0m\n" "$*"; }
die()  { printf "\033[31m✘ %s\033[0m\n" "$*"; printf "修好之後重新執行這支腳本即可，做過的步驟不會壞掉。\n"; exit 1; }
ask()  { local a; read -r -p "$1 " a; printf "%s" "$a"; }
yes_no() { local a; a=$(ask "$1 (y/n)"); [[ "$a" == "y" || "$a" == "Y" ]]; }

# ------------------------------------------------------------------ 1. 工具
step "1/5 檢查工具"
command -v git >/dev/null || die "找不到 git。請先執行：xcode-select --install"
command -v node >/dev/null || die "找不到 Node.js。請先到 https://nodejs.org 安裝 LTS 版（22 以上）"
NODE_MAJOR=$(node -p 'process.versions.node.split(".")[0]')
[ "$NODE_MAJOR" -ge 22 ] || die "Node.js 版本太舊（現在 $(node -v)，需要 22 以上）。請到 https://nodejs.org 安裝新版"
ok "git、Node.js $(node -v)"

# ------------------------------------------------------------------ 2. 程式碼
step "2/5 下載程式碼"
if [ -d "$REPO_DIR/.git" ]; then
  NEARA_OLD=$(git -C "$REPO_DIR" rev-parse HEAD 2>/dev/null || true)
  git -C "$REPO_DIR" pull --ff-only || die "更新程式碼失敗（資料夾裡可能有你改過的檔案）：$REPO_DIR"
  # 程式碼有更新：改跑新版的這支腳本（不然這次會跑到舊版，新加的步驟不會出現）
  if [ "$NEARA_OLD" != "$(git -C "$REPO_DIR" rev-parse HEAD)" ] && [ -z "${NEARA_REEXEC:-}" ]; then
    NEARA_REEXEC=1 exec bash "$REPO_DIR/scripts/$(basename "$0")" "$@"
  fi
  ok "已更新到最新版：$REPO_DIR"
else
  mkdir -p "$(dirname "$REPO_DIR")"
  git clone "$REPO_URL" "$REPO_DIR" || die "下載程式碼失敗"
  ok "已下載到：$REPO_DIR"
fi

# ------------------------------------------------------------------ 3. Firebase
step "3/5 Firebase：資料庫權限、索引、守護中心網頁"
cd "$REPO_DIR/backend" || die "找不到 backend 資料夾"
bold "等一下會打開瀏覽器，請用 wangzheqi95@gmail.com 登入 Firebase（已登入會直接跳過）。"
$FIREBASE login || die "Firebase 登入失敗"
$FIREBASE deploy --only firestore,hosting --project "$PROJECT_ID" --non-interactive || die "Firebase 部署失敗（上面的紅字是原因）"
ok "資料庫權限、索引、守護中心網頁已部署"

# ------------------------------------------------------------------ 4. Cloudflare Worker
step "4/5 Cloudflare Worker"

# 4a 部署
cd "$REPO_DIR/backend/worker" || die "找不到 backend/worker 資料夾"
npm ci --no-audit --no-fund || die "安裝 Worker 套件失敗"
if npx wrangler whoami 2>&1 | grep -qi "not authenticated"; then
  bold "等一下會打開瀏覽器，請登入 Cloudflare 並按「Allow」。"
  npx wrangler login || die "Cloudflare 登入失敗"
fi
DEPLOY_LOG=$(mktemp)
npx wrangler deploy 2>&1 | tee "$DEPLOY_LOG"
[ "${PIPESTATUS[0]}" -eq 0 ] || die "Worker 部署失敗（上面是原因）"
grep -q "neara-api.wangzheqi95.workers.dev" "$DEPLOY_LOG" || warn "部署網址跟預期的 $WORKER_URL 不一樣，請把上面的網址告訴 Claude"
rm -f "$DEPLOY_LOG"
ok "Worker 已部署"

# 已經設好的金鑰（只拿名稱，看不到內容）
SECRETS=$(npx wrangler secret list 2>/dev/null || true)
has_secret() { echo "$SECRETS" | grep -q "\"$1\""; }

# 4b 服務帳戶金鑰（第一次一定要設；重新執行時可以略過）
NEED_SA=1
if has_secret FIREBASE_SA && ! yes_no "FIREBASE_SA 已經設定過，要換成新的金鑰嗎？（一般按 n）"; then NEED_SA=0; fi
if [ "$NEED_SA" = 1 ]; then
  bold "需要 Firebase 服務帳戶金鑰（後端讀寫資料庫、發推播用）。"
  echo "即將打開 Firebase 的「服務帳戶」頁面：請按「產生新的私密金鑰」→「產生金鑰」，會下載一個 JSON 檔。"
  if yes_no "現在打開頁面嗎？（已經下載過可以按 n）"; then
    open "https://console.firebase.google.com/project/$PROJECT_ID/settings/serviceaccounts/adminsdk"
    ask "下載完成後按 Enter…" >/dev/null
  fi
  SA_FILE=$(ls -t "$HOME/Downloads/$PROJECT_ID"-firebase-adminsdk-*.json 2>/dev/null | head -1)
  if [ -n "$SA_FILE" ] && yes_no "找到金鑰檔：$(basename "$SA_FILE")，用這個嗎？"; then :; else
    SA_FILE=$(ask "請把金鑰 JSON 檔拖進這個視窗，再按 Enter：")
    SA_FILE="${SA_FILE%\"}"; SA_FILE="${SA_FILE#\"}"; SA_FILE="${SA_FILE%\'}"; SA_FILE="${SA_FILE#\'}"; SA_FILE="${SA_FILE% }"
    SA_FILE="${SA_FILE//\\ / }"
  fi
  [ -f "$SA_FILE" ] || die "找不到檔案：$SA_FILE"
  # 只檢查格式，不印出內容
  node -e '
  const j = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"));
  if (j.type !== "service_account" || !j.private_key || !/iam\.gserviceaccount\.com$/.test(j.client_email || "")) { console.error("這不是服務帳戶金鑰檔"); process.exit(1); }
  if (j.project_id !== process.argv[2]) { console.error("這把金鑰屬於專案 " + j.project_id + "，不是 " + process.argv[2]); process.exit(1); }
  ' "$SA_FILE" "$PROJECT_ID" || die "金鑰檔不對，請重新下載 $PROJECT_ID 的金鑰"
  ok "金鑰檔格式正確（內容不會顯示）"
  npx wrangler secret put FIREBASE_SA < "$SA_FILE" >/dev/null || die "設定 FIREBASE_SA 失敗"
  ok "FIREBASE_SA 已設定"
  if yes_no "服務帳戶金鑰已存進 Cloudflare。要把下載的金鑰檔移到垃圾桶嗎？（建議 y）"; then
    mv "$SA_FILE" "$HOME/.Trash/" && ok "已移到垃圾桶（要徹底刪除請清空垃圾桶）"
  else
    warn "金鑰檔留在：${SA_FILE}（請別上傳或傳給別人）"
  fi
else
  ok "FIREBASE_SA 沿用已設定的"
fi

# 4c 其他金鑰

put_secret() { # 名稱 說明
  echo
  bold "$1"
  printf "  去哪裡拿：%s\n" "$2"
  local q="  現在設定嗎？（還沒拿到可以按 n，之後重新執行腳本再設）"
  has_secret "$1" && q="  已經設定過，要換新的嗎？（不用換按 n）"
  if yes_no "$q"; then
    echo "  貼上後按 Enter（畫面不會顯示你貼的內容）："
    npx wrangler secret put "$1" || warn "$1 設定失敗，之後重新執行腳本再設"
  else
    if has_secret "$1"; then ok "$1 沿用已設定的"; else warn "略過 $1"; fi
  fi
}
put_secret GEMINI_KEY          "AI 聊天。Google AI Studio → https://aistudio.google.com/apikey → 建立或複製 API 金鑰"
put_secret LINE_CHANNEL_TOKEN  "LINE 通知。LINE Developers → Neara 的 Messaging API channel →「Messaging API」分頁最下面 Channel access token（long-lived）→ Issue／複製"
put_secret LINE_CHANNEL_SECRET "LINE 簽章。同一個 channel →「Basic settings」分頁 → Channel secret"
put_secret AGORA_APP_ID        "視訊。Agora 主控台 → Projects → Neara → App ID"
put_secret AGORA_APP_CERT      "視訊。同一頁 → Primary Certificate（App Certificate）"
put_secret CWA_KEY             "天氣（選用）。中央氣象署氣象資料開放平臺 https://opendata.cwa.gov.tw → 右上角登入／加入會員（免費）→ 會員資訊 → 取得授權碼"
put_secret CHAT_SHEET_ID       "對話紀錄試算表（選用）。打開試算表，網址 /d/ 和 /edit 中間那一長串就是 ID（試算表要先分享給下面檢查結果顯示的服務帳戶 Email，權限「編輯者」）"

# ------------------------------------------------------------------ 5. 檢查
step "5/5 檢查"
HEALTH=""
# 剛存的金鑰要幾秒到幾十秒才會生效：等到「Cloudflare 上有的金鑰」在檢查結果裡都是已設定，最多等 2 分鐘
SET_NOW=$(npx wrangler secret list 2>/dev/null | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{try{console.log(JSON.parse(s).map(x=>x.name).join(" "))}catch{}})' || true)
for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do
  HEALTH=$(curl -s -m 15 "$WORKER_URL/health?deep=1" || true)
  READY=1
  echo "$HEALTH" | grep -q '"firestore":"ok"' || READY=0
  for k in $SET_NOW; do echo "$HEALTH" | grep -q "\"$k\":true" || READY=0; done
  [ "$READY" = "1" ] && break
  sleep 10
done
if echo "$HEALTH" | grep -q '"firestore":"ok"'; then ok "後端活著，也連得上資料庫：$WORKER_URL"; else warn "後端檢查沒過，回應：$HEALTH"; fi
echo "$HEALTH" | node -e '
let s = ""; process.stdin.on("data", (d) => (s += d)).on("end", () => {
  try {
    const j = JSON.parse(s);
    for (const [k, v] of Object.entries(j.secrets || {})) console.log(`  ${v ? "✔" : "✘ 尚未設定"}  ${k}`);
    if (j.chatSheet) console.log(`  對話紀錄試算表：${j.chatSheet === "ok" ? "✔ 可以寫入" : "✘ " + j.chatSheet}`);
    if (j.serviceAccount) console.log(`  服務帳戶 Email（分享試算表給它）：${j.serviceAccount}`);
    if (j.live) console.log(`  即時語音（Gemini Live）：${j.live.startsWith("ok") ? "✔ " + j.live : "✘ " + j.live + "（機器人會自動改用一般聊天）"}`);
  } catch {}
});'
WEB=$(curl -s -o /dev/null -w "%{http_code}" -m 15 "$WEB_URL/" || true)
[ "$WEB" = "200" ] && ok "守護中心網頁：$WEB_URL" || warn "守護中心網頁回應 ${WEB}：$WEB_URL"

step "完成！還有一件事要你手動做"
echo "LINE Developers → Neara 的 Messaging API channel →「Messaging API」分頁："
bold "  Webhook URL 填：$WORKER_URL/line/webhook"
echo "  然後打開「Use webhook」，按「Verify」應該顯示 Success。"
echo
echo "把這個視窗最後的檢查結果（✔／✘ 那幾行）告訴 Claude 就可以了，不要貼任何金鑰。"
