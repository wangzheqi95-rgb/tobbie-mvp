#!/bin/bash
# 檢查腳本：macOS 內建 bash 3.2 會把緊接在變數後面的中文字當成變數名稱的一部分，變數後面接中文時要加大括號 ${NAME}。
bad=$(grep -nP '\$[A-Za-z_]\w*[^\x00-\x7f]' --exclude=check-scripts.sh "$(dirname "$0")"/*.sh || true)
if [ -n "$bad" ]; then echo "這些地方要改成 \${變數}："; echo "$bad"; exit 1; fi
echo "腳本檢查通過"
