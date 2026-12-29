#!/bin/bash
# 実機での確認を、大事な順に1つずつ行う。bench/README.md の「実行方法」も参照
cd "$(dirname "$0")/.." || exit 1
export MSYS_NO_PATHCONV=1 PYTHONIOENCODING=utf8
A="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
"$A" install -r ../app/build/outputs/apk/debug/app-debug.apk | tail -1 | grep -q Success || { echo "アプリを入れられない"; exit 1; }
run() {
  "$A" get-state >/dev/null 2>&1 || { echo "端末が外れたので中止"; exit 1; }
  echo "== $*"; "$A" logcat -c; python tools/run_app.py "$@" | tail -40
  "$A" logcat -d -v time | grep -E " [IWE]/(Harness|Check)" | grep -E "下ろす|problem|failed|異常" | cut -c1-300
}
run talk 12b --limit 30 --timeout 1500
run talk e2b --limit 45 --timeout 400
run calls 12b --steps fresh --timeout 900
run quality e2b --timeout 400
run quality 12b --timeout 2400
