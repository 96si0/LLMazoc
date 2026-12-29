#!/bin/bash
# 使い方: stream_model.sh <Hugging Face のリポジトリ> <ファイル名>。所有者を省くと litert-community とみなす
# PC に保存せず、取得しながら端末へ書き込む。途中で切れたら、端末側の長さから続ける。最後に端末で SHA-256 を照合する
set -e
export MSYS_NO_PATHCONV=1
ADB="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"; D=/data/local/tmp/llmbench; R=$1; [[ $R == */* ]] || R=litert-community/$R; U="https://huggingface.co/$R/resolve/main/$2"
read -r size want < <(curl -sf "https://huggingface.co/api/models/$R/tree/main" | python -I -c "import json,sys;f=next(f for f in json.load(sys.stdin) if f['path']==sys.argv[1]);print(f['size'],f['lfs']['oid'])" "$2" | tr -d '\r')
"$ADB" shell "mkdir -p $D; touch $D/$2.part"
for try in $(seq 1 30); do
  have=$("$ADB" shell "stat -c %s $D/$2.part" | tr -d '\r'); echo "$((have/1048576)) / $((size/1048576)) MiB ($SECONDS s)"
  [ "$have" -ge "$size" ] && break
  end=$((have+1073741824-1)); [ $end -ge "$size" ] && end=$((size-1))
  curl -sfL -r "$have-$end" "$U" | "$ADB" exec-in "cat >> $D/$2.part" || sleep 3
done
got=$("$ADB" shell "sha256sum $D/$2.part" | cut -d' ' -f1)
[ "$want" = "$got" ] || { echo "NG checksum $got"; exit 1; }
"$ADB" shell "mv $D/$2.part $D/$2; chmod 644 $D/$2"; echo "OK $2 $got ($SECONDS s)"
