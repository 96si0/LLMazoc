"""正確さの計測に使う問題を作る。乱数の種は固定なので、毎回同じ問題になる。"""
import json, random, pathlib
R = random.Random(20261227)
date = lambda: f"2026-{R.randint(1,12):02d}-{R.randint(1,28):02d}"
time = lambda: f"{R.randint(6,23):02d}:{R.choice(range(0,60,5)):02d}"
phone = lambda: f"0{R.randint(3,9)}-{R.randint(1000,9999)}-{R.randint(1000,9999)}"
cases = []
def add(kind, n, system, prompt, expect):
    cases.append(dict(id=f"{kind}-{n:02d}", kind=kind, system=system, prompt=prompt, expect=expect))

# 1. 書き写し: 数字・日付をそのまま返す
for i in range(10):
    s = ", ".join([f"{R.randint(1000,99999)/10:.1f}", date(), str(R.randint(10**6, 10**8)), time(), phone()])
    add("copy", i, "指示された文字列だけを正確に出力してください。", f"次の1行を、一文字も変えずにそのまま出力してください。\n{s}", s)

# 2. 抽出: 文章から JSON を作る。long は前に無関係な記録を置いて文脈を長くする
SHOP = ["青葉書店", "みなと薬局", "大沢電器", "ひかり食堂", "北町クリニック", "森下自転車"]
SYS = "文章から情報を取り出し、JSONだけを出力してください。説明は不要です。"
FMT = 'キーは shop（文字列）, date（YYYY-MM-DD）, time（HH:MM）, amount（円の整数、カンマなし）, phone（文字列）です。'
def record():
    d = dict(shop=R.choice(SHOP), date=date(), time=time(), amount=R.randint(1000, 98000), phone=phone())
    return d, f"{d['shop']}を {d['date']} の {d['time']} に予約しました。支払額は {d['amount']:,}円、電話番号は {d['phone']} です。"
for i in range(12):
    d, t = record()
    add("extract", i, SYS, f"{FMT}\n\n文章: {t}", d)
for i in range(12):
    log = "\n".join(f"記録{n}: {date()} {time()} 気温{R.randint(-5,36)}度、歩数{R.randint(900,19000)}歩、読書{R.randint(5,120)}分。" for n in range(1, 41))
    d, t = record()
    add("extract_long", i, SYS, f"以下は日々の記録と、最後に予約の文章です。\n{log}\n\n{FMT} 予約の文章だけを対象にしてください。\n\n予約の文章: {t}", d)

# 3. ツール呼び出し: 名前と引数がすべて合えば正解
S = lambda d: {"type": "string", "description": d}
N = lambda d: {"type": "integer", "description": d}
def tool(name, desc, props):
    return dict(name=name, description=desc, parameters=dict(type="object", properties=props, required=list(props)))
tools = [
    tool("set_timer", "タイマーを設定する", dict(minutes=N("分数"))),
    tool("search_notes", "端末内のメモをキーワードで検索する", dict(query=S("検索キーワード"))),
    tool("record_expense", "支出を家計簿に記録する", dict(item=S("品目"), amount=N("金額（円）"), date=S("日付 YYYY-MM-DD"))),
    tool("add_event", "カレンダーに予定を追加する", dict(title=S("予定の名前"), date=S("日付 YYYY-MM-DD"), start=S("開始時刻 HH:MM"), end=S("終了時刻 HH:MM"))),
]
TS = "あなたは携帯の操作を手伝うアシスタントです。依頼に合うツールを1つ呼び出してください。"
for i in range(20):
    k = i % 4
    if k == 0:
        m = R.randint(3, 170); p, a = f"{m}分のタイマーをかけて", dict(minutes=m)
    elif k == 1:
        q = R.choice(["確定申告", "合宿", "レシピ", "証明写真", "引っ越し"]); p, a = f"「{q}」についてのメモを探して", dict(query=q)
    elif k == 2:
        a = dict(item=R.choice(["電球", "切手", "米", "参考書", "洗剤"]), amount=R.randint(200, 30000), date=date())
        p = f"{a['date']} に{a['item']}を{a['amount']}円で買ったので記録して"
    else:
        h = R.randint(8, 19)
        a = dict(title=R.choice(["歯医者", "打ち合わせ", "面談", "練習"]), date=date(), start=f"{h:02d}:{R.choice(['00','15','30','45'])}", end=f"{h+R.randint(1,3):02d}:{R.choice(['00','15','30','45'])}")
        p = f"{a['date']} の {a['start']} から {a['end']} まで「{a['title']}」の予定を入れて"
    add("tool", i, TS, p, dict(name=tools[k]["name"], args=a))

# 4. 長さの境目: 答えは同じで、前に置く文だけを1文ずつ長くする
for i in range(12):
    pad = "The sky is blue and the grass is green. " * (i * 3)
    add("length", i, "You are a helpful assistant.", f"{pad}\n\nWhat is the capital of France? Answer with one word.", "Paris")

# 5. 文章生成: 採点せず、実際の文章を書かせたときの速度を見る
for i, t in enumerate(["朝の散歩の効用", "図書館の歴史", "雨の日の過ごし方", "味噌汁の作り方"]):
    add("prose", i, "あなたは親切なアシスタントです。", f"「{t}」について、300字程度で説明してください。", None)

dst = pathlib.Path(__file__).parent.parent / "app/src/main/assets/cases.json"
dst.write_text(json.dumps(dict(tools=tools, cases=cases), ensure_ascii=False, indent=1), encoding="utf8")
print(len(cases), "cases")
