#!/usr/bin/env bash
# Кладе на сервер оновлень словники Tesseract для пошуку тексту (tessdata_fast: укр + англ).
# Застосунок качає їх звідти один раз, при першому пошуку. Потрібно лише раз (або при зміні мов).
#
#   tools/upload-tessdata.sh
set -euo pipefail

HOST=wms-oracle
DIR=/opt/inertia-dist/pdfshoot/tessdata
URL=https://92-5-101-235.sslip.io/pdfshoot/tessdata/
SRC=https://github.com/tesseract-ocr/tessdata_fast/raw/main/

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
ssh "$HOST" "mkdir -p $DIR"
for lang in ukr eng; do
  curl -fsSL -o "$TMP/$lang.traineddata" "$SRC$lang.traineddata"
  scp -q "$TMP/$lang.traineddata" "$HOST:$DIR/$lang.traineddata.tmp"
  ssh "$HOST" "mv $DIR/$lang.traineddata.tmp $DIR/$lang.traineddata"
  size=$(curl -fsI "$URL$lang.traineddata" | tr -d '\r' | awk 'tolower($1)=="content-length:"{print $2}')
  [ "$size" = "$(wc -c <"$TMP/$lang.traineddata" | tr -d ' ')" ] || { echo "$lang: роздається $size байтів" >&2; exit 1; }
  echo "$lang.traineddata: $size байтів — $URL$lang.traineddata"
done
