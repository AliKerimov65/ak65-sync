#!/usr/bin/env bash
# R421: доставка headless-jar на VPS из релиза headless-latest (приватный репо).
# Токен читается из /opt/cryptobot/.deploy-token (chmod 600), в чат/лог не печатается.
set -euo pipefail

REPO="AliKerimov65/ak65-sync"
DEST="/opt/cryptobot/cryptobot-headless.jar"
TOKEN_FILE="/opt/cryptobot/.deploy-token"

TOKEN="$(cat "$TOKEN_FILE")"
ASSET_URL="$(curl -sf -H "Authorization: Bearer $TOKEN" \
  "https://api.github.com/repos/$REPO/releases/tags/headless-latest" \
  | grep -o '"browser_download_url": *"[^"]*cryptobot-headless.jar"' \
  | cut -d'"' -f4)"
[ -n "$ASSET_URL" ] || { echo "FAIL: asset url не найден"; exit 1; }

curl -sfL -H "Authorization: Bearer $TOKEN" -H "Accept: application/octet-stream" \
  -o "$DEST.new" "$ASSET_URL"
# Проверка целостности zip БЕЗ запуска (java -jar запустил бы движок и повесил деплой)
python3 -c "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1]); sys.exit(0 if z.testzip() is None else 1)" "$DEST.new" && echo "JAR_ЦЕЛ"
mv "$DEST.new" "$DEST"
chown bot:bot "$DEST" && chmod 640 "$DEST"
systemctl restart cryptobot-headless
sleep 3
systemctl --no-pager --full status cryptobot-headless | head -12
echo "DEPLOY_OK"
