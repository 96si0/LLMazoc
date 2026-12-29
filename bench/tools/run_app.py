"""アプリ本体（com.mobilellm.app のデバッグ版）を端末で確かめ、結果を bench/results/app-*.jsonl に集める。

例: python tools/run_app.py quality e2b --kinds copy,tool / python tools/run_app.py scenario e2b --steps cancel,tools
"""
import argparse, json, time
import run_bench as b

APP = "com.mobilellm.app"
p = argparse.ArgumentParser()
p.add_argument("mode", choices=["quality", "scenario", "switch", "calendar", "tools", "talk", "calls", "deny", "tune", "hard", "ctx", "seeds", "thought", "image", "agent", "voice", "chat"])
p.add_argument("model", choices=["e2b", "12b", "gguf", "gguf-cpu"])
p.add_argument("--kinds", default="copy,extract,extract_long,tool")
p.add_argument("--steps"); p.add_argument("--tune", help="例: k=1,p=1,think=512。省くと初期値"); p.add_argument("--limit", type=int)
p.add_argument("--full", action="store_true", help="問題を全部解く。省くと半分だけ")
p.add_argument("--timeout", type=int, default=420)
p.add_argument("--cool", type=float, default=40.0); p.add_argument("--max-wait", type=int, default=300)
a = p.parse_args()
tag = "-".join(["app", a.model, a.mode] + ([a.kinds.replace(",", "+")] if a.mode == "quality" else []) + ([a.steps.replace(",", "+").replace(":", "_")] if a.steps else []) + ([a.tune.replace(",", "+").replace("=", "")] if a.tune else []) + (["full"] if a.full else []))
res = f"/sdcard/Android/data/{APP}/files/results/{tag}.jsonl"
for pkg in (b.PKG, APP): b.adb("shell", "am", "force-stop", pkg)
b.cool_down(a.cool, a.max_wait)
b.adb("shell", "rm", "-f", res)
cmd = ["shell", "am", "start", "-n", f"{APP}/.CheckActivity", "--es", "mode", a.mode, "--es", "model", a.model, "--es", "tag", tag, "--es", "kinds", a.kinds]
if a.steps: cmd += ["--es", "steps", a.steps]
if a.tune: cmd += ["--es", "tune", a.tune]
if a.full: cmd += ["--ez", "full", "true"]
if a.limit: cmd += ["--ei", "limit", str(a.limit)]
b.adb(*cmd)
t0, text = time.time(), ""
low, gpu = 10**9, 0
def sample():
    """空きメモリの最小値と、アプリが使う GPU メモリの最大値を記録する。"""
    global low, gpu
    o = b.adb("shell", f"grep MemAvailable /proc/meminfo; echo Proc $(pidof {APP}) total; dumpsys gpu --gpumem | grep Proc", check=False).splitlines()
    low = min([low] + [int(l.split()[1]) // 1024 for l in o if l.startswith("MemAvailable")])
    pid = next((l.split()[1] for l in o if l.endswith("total") and len(l.split()) == 3), None)
    gpu = max([gpu] + [int(l.split()[-1]) // 2**20 for l in o if pid and l.startswith(f"Proc {pid} total:")])
while True:
    time.sleep(2)
    text = b.adb("shell", "cat", res, check=False)
    if a.mode in ("ctx", "image", "agent"): sample()
    if '"type":"done"' in text: break
    dead = not b.adb("shell", "pidof", APP, check=False).strip()
    if dead or time.time() - t0 > a.timeout:
        text = "\n".join(l for l in text.splitlines() if l.startswith("{")) + "\n" + json.dumps({"type": "error", "where": "driver", "message": "process died" if dead else f"timeout {a.timeout}s"}) + "\n"
        break
b.adb("shell", "am", "force-stop", APP)
(b.ROOT / "results" / f"{tag}.jsonl").write_text(text, encoding="utf8")
print(f"{tag}: {time.time() - t0:.0f} 秒" + (f"  空きメモリの最小 {low}MB、GPU の最大 {gpu}MB" if a.mode in ("ctx", "image", "agent") else ""))
for l in text.splitlines():
    r = json.loads(l)
    if r["type"] in ("step", "error", "engine"): print("  ", {k: round(v, 2) if isinstance(v, float) else v for k, v in r.items() if k != "type" and v != ""})
