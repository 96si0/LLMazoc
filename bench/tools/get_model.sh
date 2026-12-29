#!/bin/bash
# 使い方: get_model.sh <litert-community のリポジトリ> <ファイル名>  取得 → SHA-256 照合 → 端末へ転送
set -e
cd "$(dirname "$0")/.."; mkdir -p models
ADB="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
want=$(curl -sf "https://huggingface.co/api/models/litert-community/$1/tree/main" | python -I -c "import json,sys;print(next(f['lfs']['oid'] for f in json.load(sys.stdin) if f['path']==sys.argv[1]))" "$2")
curl -sfL -C - --retry 5 --retry-all-errors -o "models/$2" "https://huggingface.co/litert-community/$1/resolve/main/$2"
got=$(sha256sum "models/$2" | cut -d' ' -f1)
[ "$want" = "$got" ] || { echo "NG checksum $2"; exit 1; }
export MSYS_NO_PATHCONV=1
"$ADB" shell 'mkdir -p /data/local/tmp/llmbench; chmod 755 /data/local/tmp/llmbench'
"$ADB" push "models/$2" "/data/local/tmp/llmbench/$2" | tail -1
"$ADB" shell "chmod 644 /data/local/tmp/llmbench/$2"
echo "OK $2 $got ($SECONDS s)"
