# 第三者の部品と素材

このプロジェクトのソースは [Apache License 2.0](LICENSE) です。ビルドしたアプリと、このリポジトリには、次の部品と素材が含まれます。それぞれに、元のライセンスが当てはまります。

## 組み込んだ部品

| 名前 | ライセンス | 著作権者など |
|---|---|---|
| [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) | Apache License 2.0 と、同梱する部品の各ライセンス | Google LLC。言語モデルを動かすエンジン |
| [LiteRT](https://github.com/google-ai-edge/LiteRT) | Apache License 2.0 と、同梱する部品の各ライセンス | Google LLC。LiteRT-LM が使う計算の部品 |
| [llama.cpp](https://github.com/ggml-org/llama.cpp) b13792 | MIT License と、同梱する部品の各ライセンス | Copyright (c) 2023-2026 The ggml authors。GGUF 形式のモデルを動かすエンジン。GPU 用の部品には Shaderc、SPIRV-Tools、glslang、SPIRV-Headers を含む。全文は app/src/main/assets/licenses/llama.cpp.txt |
| [Kotlin](https://github.com/JetBrains/kotlin) | Apache License 2.0 | JetBrains s.r.o. と Kotlin の開発者 |
| [kotlinx.coroutines、kotlinx.serialization](https://github.com/Kotlin) | Apache License 2.0 | JetBrains s.r.o. と開発者 |
| [AndroidX（SQLite ほか）](https://developer.android.com/jetpack/androidx) | Apache License 2.0。SQLite 本体は著作権を放棄したもの（パブリックドメイン） | The Android Open Source Project |
| [Gson](https://github.com/google/gson) | Apache License 2.0 | Google Inc. |
| [Guava、Error Prone annotations、J2ObjC annotations](https://github.com/google/guava) | Apache License 2.0 | The Guava Authors、The Error Prone Authors、Google Inc. |
| [JSpecify](https://jspecify.dev) | Apache License 2.0 | The JSpecify Authors |
| [jsoup](https://jsoup.org) | MIT License | Copyright (c) 2009-2026 Jonathan Hedley。Web のページを読む部品 |
| [RaTeX](https://github.com/erweixin/RaTeX) 0.1.16 | MIT License。数式の書体（KaTeX）は SIL Open Font License 1.1 | Copyright (c) erweixin、The KaTeX authors。数式を描く部品。全文は app/src/main/assets/licenses/ratex.txt |

## デザインの素材

| 名前 | ライセンス | 著作権者など |
|---|---|---|
| [Spectrum Tokens 15.9.1](https://github.com/adobe/spectrum-design-data) | Apache License 2.0 | Copyright Adobe。色と寸法に使用 |
| [Spectrum CSS Workflow Icons 5.0.0](https://github.com/adobe/spectrum-css) | Apache License 2.0 | Copyright Adobe。Android の形式に変換して使用 |
| [Source Code Pro](https://github.com/adobe-fonts/source-code-pro) | SIL Open Font License 1.1 | Copyright 2023 Adobe。コードの書体 |

## リポジトリにだけ含まれるもの

| 名前 | ライセンス | 著作権者など |
|---|---|---|
| [Gradle Wrapper](https://github.com/gradle/gradle) | Apache License 2.0 | The Gradle authors。`gradlew`、`gradlew.bat`、`gradle/wrapper/` |

## 全文の場所

- Apache License 2.0、jsoup（MIT）、Source Code Pro（SIL OFL 1.1）: [app/src/main/assets/licenses/](app/src/main/assets/licenses/)
- LiteRT-LM と LiteRT が使っている部品の表記: ビルドのときに、ライブラリの配布物（AAR）から取り出してアプリに入れます。アプリの「設定」→「ライセンス」で読めます
- 配布元が別の表記を添えている場合は、そちらが優先します

## 変更した点

- Spectrum のアイコンは、Android の VectorDrawable 形式に変換しました（[design/spectrum.py](design/spectrum.py)）
- Spectrum のトークンは、使う色と寸法だけを Android のリソースに変換しました

## 言語モデル

モデルのファイルは、リポジトリにもアプリにも含めていません。初めから登録してある [Gemma 4 12B](https://huggingface.co/litert-community/gemma-4-12B-it-litert-lm) と [Gemma 4 E2B](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) は、配布元で Apache License 2.0 とされています。自分で加えたモデルには、それぞれのライセンスが当てはまります。

## 商標など

Adobe、Spectrum、Source は Adobe の、Gemma、LiteRT、Android は Google LLC の、Hugging Face は Hugging Face, Inc. の商標または登録商標です。このプロジェクトは、これらの会社や、機能の参考にした Open WebUI が作ったものでも、認めたものでもありません。Open WebUI のコードは使っていません。
