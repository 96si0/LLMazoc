"""results/*.jsonl を採点し、速度と正確さの表を出す。"""
import json, pathlib, re, statistics as st, sys
sys.stdout.reconfigure(encoding="utf8")
ROOT = pathlib.Path(__file__).resolve().parent.parent
CASES = {c["id"]: c for c in json.loads((ROOT / "app/src/main/assets/cases.json").read_text("utf8"))["cases"]}
KINDS = ["copy", "extract", "extract_long", "tool", "length", "prose"]

def norm(v):
    if isinstance(v, bool): return v
    if isinstance(v, (int, float)): return float(v)
    if isinstance(v, str):
        try: return float(v)
        except ValueError: return v.strip()
    return v

def clean(t):
    return re.sub(r"<think>.*?</think>", "", t or "", flags=re.S).strip()

def judge(c, r):
    """(正解か, 種別) 種別: ok / wrong / format / error"""
    if "error" in r: return "error"
    if c["kind"] == "prose": return "ok" if clean(r["text"]) else "wrong"
    if c["kind"] == "copy": return "ok" if clean(r["text"]) == c["expect"] else "wrong"
    if c["kind"] == "length": return "ok" if "Paris" in clean(r["text"]) else "wrong"
    if c["kind"] == "tool":
        if len(r["calls"]) != 1: return "format"
        k = r["calls"][0]; e = c["expect"]
        same = k["name"] == e["name"] and {a: norm(v) for a, v in k["args"].items()} == {a: norm(v) for a, v in e["args"].items()}
        return "ok" if same else "wrong"
    m = re.search(r"\{.*\}", clean(r["text"]), re.S)
    try: got = json.loads(m.group(0))
    except Exception: return "format"
    return "ok" if {a: norm(v) for a, v in got.items()} == {a: norm(v) for a, v in c["expect"].items()} else "wrong"

show = "-v" in sys.argv
for f in sorted((ROOT / "results").glob("*.jsonl")):
    rows = [json.loads(l) for l in f.read_text("utf8").splitlines()]
    print("##", f.stem)
    sp = [r for r in rows if r["type"] == "speed" and "error" not in r]
    if sp:
        g = lambda k: [r[k] for r in sp]
        print(f"  prefill {st.median(g('prefill_tps')):.0f} t/s ({min(g('prefill_tps')):.0f}-{max(g('prefill_tps')):.0f})  decode {st.median(g('decode_tps')):.1f} t/s ({min(g('decode_tps')):.1f}-{max(g('decode_tps')):.1f})"
              f"  init {g('init_s')[0]:.1f}s→{st.median(g('init_s')[1:] or g('init_s')):.1f}s  peak_rss {max(r['after']['peak_rss_mb'] for r in sp)}MB  電池 {sp[0]['before']['battery_c']}→{sp[-1]['after']['battery_c']}℃ n={len(sp)}")
    cs = [r for r in rows if r["type"] == "case" and "kind" in r]
    if cs:
        for k in KINDS:
            v = [(r, judge(CASES[r["id"]], r)) for r in cs if r["kind"] == k]
            n = {x: sum(j == x for _, j in v) for x in ("ok", "wrong", "format", "error")}
            print(f"  {k:13s} {n['ok']}/{len(v)}  値違い{n['wrong']} 形式不良{n['format']} 実行失敗{n['error']}  平均{st.mean(r['sec'] for r, _ in v):.1f}秒") if v else None
            tps = [r['decode_tps'] for r, _ in v if r.get('decode_tps')]
            if tps: print(f"     生成速度 {st.median(tps):.1f} t/s ({min(tps):.1f}-{max(tps):.1f})")
            if k == "length" and v: print("     入力トークン数:", " ".join(f"{r.get('in_tokens')}{'○' if j == 'ok' else '×'}" for r, j in v))
            if show:
                for r, j in v:
                    if j != "ok": print("     ", r["id"], j, "| 正:", json.dumps(CASES[r["id"]]["expect"], ensure_ascii=False), "| 出:", (r.get("error") or json.dumps(r["calls"], ensure_ascii=False) if k == "tool" else r.get("error") or r["text"])[:260].replace("\n", " "))
    for r in rows:
        if r["type"] == "error" or (r["type"] == "speed" and "error" in r): print("  ERROR", (r.get("message") or r.get("error"))[:300])
