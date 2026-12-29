"""端末で計測を実行し、結果を PC に集める。

例: python tools/run_bench.py gemma-cpu gemma-gpu --phases speed
端末は1台なので、互いの負荷で数値が狂わないよう、必ず1組ずつ順番に測る。
"""
import argparse, json, os, pathlib, subprocess, sys, time

ROOT = pathlib.Path(__file__).resolve().parent.parent
ADB = os.path.join(os.environ["LOCALAPPDATA"], "Android/Sdk/platform-tools/adb.exe")
PKG = "com.mobilellm.bench"
DEV = "/data/local/tmp/llmbench"
RES = f"/sdcard/Android/data/{PKG}/files/results"
GEMMA12 = "gemma-4-12B-it.litertlm"
GEMMA, QWEN = "gemma-4-E2B-it.litertlm", "Qwen3-0.6B.litertlm"
QWEN_NPU = "Qwen3-0.6B.mediatek.mt6993.litertlm"
CONFIGS = {
    "gemma-cpu": (GEMMA, "CPU", {}),
    "gemma-gpu": (GEMMA, "GPU", {}),
    "gemma-gpu-mtp": (GEMMA, "GPU", {"mtp": True}),
    "gemma12-gpu": (GEMMA12, "GPU", {}),
    "gemma12-gpu-mtp": (GEMMA12, "GPU", {"mtp": True}),
    "gemma-cpu-mtp": (GEMMA, "CPU", {"mtp": True}),
    "gemma-gpu-constrained": (GEMMA, "GPU", {"constrained": True}),
    "gemma-cpu-constrained": (GEMMA, "CPU", {"constrained": True}),
    "qwen-cpu": (QWEN, "CPU", {}),
    "qwen-gpu": (QWEN, "GPU", {}),
    "qwen-npu": (QWEN_NPU, "NPU", {}),
    "qwen-npu-hw": (QWEN_NPU, "NPU", {"hw": True}),
    "qwen-npu-nohw": (QWEN_NPU, "NPU", {"hw": False}),
}


def adb(*a, check=True):
    for _ in range(10):
        r = subprocess.run([ADB, *a], capture_output=True, text=True, encoding="utf8", errors="replace")
        # USB の接続が一瞬切れることがある
        if "no devices" not in r.stderr and "offline" not in r.stderr: break
        time.sleep(2)
    if check and r.returncode:
        sys.exit(f"adb {' '.join(a)}\n{r.stdout}{r.stderr}")
    return r.stdout


def battery_temp():
    for line in adb("shell", "dumpsys battery").splitlines():
        if "temperature:" in line:
            return int(line.split(":")[1]) / 10
    return 0.0


def cool_down(limit, max_wait):
    t0 = time.time()
    while battery_temp() > limit and time.time() - t0 < max_wait:
        time.sleep(5)
    print(f"  開始時の電池温度 {battery_temp():.1f}℃（待機 {time.time() - t0:.0f} 秒）", flush=True)


def run(name, args):
    model, backend, flags = CONFIGS[name]
    adb("shell", "am", "force-stop", PKG)
    cool_down(args.cool, args.max_wait)
    tag = f"{name}-{args.phases.replace(',', '+')}"
    cmd = ["shell", "am", "start", "-n", f"{PKG}/.BenchActivity", "--es", "model", f"{DEV}/{model}",
           "--es", "backend", backend, "--es", "tag", tag, "--es", "phases", args.phases,
           "--ei", "runs", str(args.runs), "--ei", "prefill", str(args.prefill),
           "--ei", "decode", str(args.decode), "--ei", "max_tokens", str(args.max_tokens)]
    for k, v in flags.items():
        cmd += ["--ez", k, str(v).lower()]
    if args.full:
        cmd += ["--ez", "full", "true"]
    if args.limit:
        cmd += ["--ei", "limit", str(args.limit)]
    if args.tool_only:
        cmd += ["--ez", "tool_only", "true"]
        tag += "-tool"
        cmd[cmd.index("tag") + 1] = tag
    if args.kinds:
        cmd += ["--es", "kinds", args.kinds]
        tag += "-" + args.kinds.replace(",", "+")
        cmd[cmd.index("tag") + 1] = tag
    adb("shell", "rm", "-f", f"{RES}/{tag}.jsonl")
    adb(*cmd)
    t0, text = time.time(), ""
    while time.time() - t0 < args.timeout:
        time.sleep(2)
        text = adb("shell", "cat", f"{RES}/{tag}.jsonl", check=False)
        if '"type":"done"' in text:
            break
        if not adb("shell", "pidof", PKG, check=False).strip():
            text += json.dumps({"type": "error", "where": "process", "message": "process died"}) + "\n"
            break
    else:
        text += json.dumps({"type": "error", "where": "driver", "message": f"timeout {args.timeout}s"}) + "\n"
    adb("shell", "am", "force-stop", PKG)
    dst = ROOT / "results" / f"{tag}.jsonl"
    dst.parent.mkdir(exist_ok=True)
    dst.write_text(text, encoding="utf8")
    print(f"{tag}: {time.time() - t0:.0f} 秒 → {dst.name}", flush=True)
    for line in text.splitlines():
        r = json.loads(line)
        if r["type"] == "speed":
            print("  ", {k: (round(v, 2) if isinstance(v, float) else v) for k, v in r.items() if k not in ("before", "after", "type")},
                  "rss", r["after"]["peak_rss_mb"], "℃", r["after"]["battery_c"], "thermal", r["after"]["thermal"])
        elif r["type"] == "error":
            print("  ERROR", r["where"], r["message"][:400])


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("configs", nargs="+", choices=CONFIGS)
    p.add_argument("--phases", default="speed,quality")
    p.add_argument("--kinds", help="問題の種類を絞る（copy,extract,extract_long,tool,length）")
    p.add_argument("--runs", type=int, default=3)
    p.add_argument("--prefill", type=int, default=1024)
    p.add_argument("--decode", type=int, default=256)
    p.add_argument("--max-tokens", type=int, default=4096)
    p.add_argument("--timeout", type=int, default=420)
    p.add_argument("--cool", type=float, default=36.0, help="この電池温度以下になるまで待つ")
    p.add_argument("--max-wait", type=int, default=60)
    p.add_argument("--full", action="store_true", help="問題を全部解く。省くと半分だけ")
    p.add_argument("--limit", type=int, help="先頭から何問だけ解くか")
    p.add_argument("--tool-only", action="store_true", help="design のうちツールの往復だけを測る")
    a = p.parse_args()
    for c in a.configs:
        run(c, a)
