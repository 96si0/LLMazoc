# LLMazoc

言語モデルを Android 端末の中だけで動かす、ツールを使えるアシスタントです。推論には [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) を使い、公式の Gemma 4 12B と E2B を切り替えて動かします。GGUF 形式のモデルは [llama.cpp](https://github.com/ggml-org/llama.cpp) で動かします。

会話、メモ、添付は端末の中だけに保存します。通信するのは、モデルを探して取得するときと、「Web」を入れて調べものをするときだけです。

## できること

- 会話: 作り直し、枝分かれ、検索、フォルダー、履歴に残さない会話、書き出しと取り込み
- ツール: メモの検索と保存、タイマー、予定の参照と追加。タイマーと予定の追加は、利用者が許可するまで実行しません
- じっくり: 考えてから答え、その答えを自分で見直します
- 表示: Markdown の主な記法と表、LaTeX の数式。端末の中だけで描きます
- 添付: 画像、PDF、テキスト
- Web: 8つの検索サービスから選べます。キーが要るものは、自分のキーを入れて使います
- モデルの取り込み: Hugging Face から探すか、端末にある `.litertlm` か `.gguf` を選びます。形式に合わせて推論エンジンが切り替わります。`.gguf` も GPU（Vulkan）で動きますが、画像は読めません
- バックグラウンド: 画面を消しても返答を続けます。常駐を選ぶと、通知から話しかけられます
- 返答の設定: temperature、top_p、top_k、thinking_budget、context_length など

## 動作に必要なもの

- Android 14 以降の arm64 端末
- 12B はメモリ16GB の端末でだけ確かめました（context_length は4096か8192）。モデルを載せると GPU だけで約7.7GB を使います。E2B は約2.8GB です
- 確認した機種は OPPO Find X9（Dimensity 9500）だけです

## 入れ方

1. [Releases](https://github.com/ku6si0/LLMazoc/releases) から `LLMazoc-<版>.apk` を端末に取得します
2. ファイルを開き、求められたら、開いたアプリ（ブラウザーなど）に「不明なアプリのインストール」を許可します。Google Play を通さないアプリなので、確認や警告が出ることがあります
3. LLMazoc を開き、上の「12B」を押して「モデル」の画面へ進み、モデルを取得します。初めは E2B（2.48GB）が向いています。12B は6.88GB で、メモリ16GB の端末向けです

新しい版は、上書きで入れれば会話もモデルも残ります。自分でビルドした版とは署名が違うので、上書きできません。入れ替えるときは、先に会話を書き出してからアンインストールしてください。

## ビルド

JDK 17 以降と Android SDK（API 35）が必要です。`local.properties` に SDK の場所を書くか、環境変数 `ANDROID_HOME` を設定してください。

```
./gradlew :app:assembleDebug
```

最初のビルドでは、llama.cpp のビルド済みの部品（89MB）を GitHub から取得し、SHA-256 を照合します。GPU 用の部品は配布されていないため、同じ版のソースから作ったものを `engine/src/main/jniLibs` に入れてあります。作り直すときは `engine/vulkan/build.sh` を使います。

テストは PC 上で動きます。

```
./gradlew :core:test :data:test :models:test :web:test :engine:testDebugUnitTest checkNoNetwork
```

できた APK を入れて開き、「モデル」の画面からモデルを取得すると使えます。

配布用の APK は `./gradlew :app:assembleRelease` で作ります。署名の鍵は、ユーザーフォルダーの `.android/llmazoc/signing.properties`（`file`、`alias`、`password`）から読みます。なければ、署名のない APK ができます。`-Ptrial` を付けると別のアプリとして入るので、普段の版を残したまま試せます。

## 構成

| 場所 | 役割 |
|---|---|
| `app` | 画面、サービス、部品の組み立て |
| `core` | エージェントのループ、文脈の管理、ツールの検査。Android に依存しません |
| `engine` | LiteRT-LM と llama.cpp による推論 |
| `tools` | メモ、タイマー、カレンダー |
| `data` | SQLite への保存と検索 |
| `models` | モデルの検索、見分け、ダウンロード、照合 |
| `web` | Web の検索とページの読み取り |
| `bench` | 実機での計測の道具と結果 |
| `design` | Spectrum の公開データから色とアイコンを作る道具 |

詳しくは [設計書](docs/design.md)、[計測の結果](bench/README.md)、[検索 API の比較](docs/search-apis.md) を見てください。

## 注意

- 言語モデルは誤った答えを返すことがあります。大事なことは、元の情報で確かめてください
- 「Web」を入れている間は、検索する語が選んだサービスに送られます。語はモデルが会話から作るので、会話の内容が含まれることがあります
- 書き出したファイルは暗号化されません

## ライセンス

[Apache License 2.0](LICENSE) です。含まれる部品と素材は [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) にまとめました。モデルのファイルは含めていません。
