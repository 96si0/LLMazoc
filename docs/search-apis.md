# 組み込める Web 検索 API の比較

調べた日: 2026-12-29。料金と無料枠は各社の公式ページの記載で、変わることがある。使う前に、リンク先で確かめる。

## 結論

- キーなしで始めるなら Exa、控えに Parallel。どちらも LLM 向けの抜粋を返す。アプリの「おまかせ」は、Exa、Parallel、Wikipedia の順に試す
- 続けて使うなら、カードなしで毎月の無料枠がある Exa か Tavily のキーを取るのがよい
- Google の検索結果が要るなら Serper、独自の索引を持つ会社を選ぶなら Brave が候補になる

## アプリに組み込んだもの

| サービス | キー | 無料で使える範囲 | その先の料金 |
|---|---|---|---|
| [Exa](https://exa.ai/pricing) | なくても可 | キーなしは回数制限つき（[資料](https://exa.ai/docs/reference/exa-mcp)）。キーありは毎月10ドル分、カード不要 | 1,000回4ドルから |
| [Parallel](https://docs.parallel.ai/getting-started/pricing) | なくても可 | キーなしは試用と軽い利用向け（[資料](https://docs.parallel.ai/integrations/mcp/search-mcp)） | 1,000回1〜5ドル |
| [Tavily](https://docs.tavily.com/documentation/api-credits) | なくても可 | 毎月1,000クレジット、カード不要 | 1クレジット0.008ドル |
| [Brave Search](https://api-dashboard.search.brave.com/documentation/pricing) | 必要 | 毎月5ドル分（約1,000回）、カードの登録が要る | 1,000回5ドル |
| [Serper](https://serper.dev/) | 必要 | 最初の2,500回だけ | 公式ページを参照 |
| [You.com](https://you.com/pricing) | 必要 | キーなしの窓口は1日100回（[資料](https://you.com/docs/developer-resources/mcp-server)）だが、試すと制限にかかりやすく、使わないことにした | 1,000回5ドル |
| SearXNG | URL | 自分で用意したサーバーなので無料。https で公開し、JSON の応答を許す設定が要る | サーバー代 |
| Wikipedia | 不要 | 無料。百科事典の範囲だけ | なし |

## 組み込まなかったもの

| サービス | 理由 |
|---|---|
| [Perplexity Search](https://docs.perplexity.ai/docs/getting-started/pricing)（1,000回1〜5ドル）、[Firecrawl](https://www.firecrawl.dev/pricing)（毎月1,000クレジット、約500回）、[Staan](https://staan.ai/)（毎月2,000クレジット） | 使えるが、上のものと役割が重なる |
| [SerpApi](https://serpapi.com/pricing)（毎月250回まで無料、1,000回25ドル）、[SearchApi](https://www.searchapi.io/pricing)（月40ドルから） | 個人で使うには割高 |
| [Google の Custom Search JSON API](https://developers.google.com/custom-search/v1/overview)、[Bing Search API](https://learn.microsoft.com/en-us/lifecycle/announcements/bing-search-api-retirement) | Google は新規の受付を終え、2027年1月1日で終了。Bing は2025年8月に終了 |

## キーなしの試し比べ

当たり障りのない日本語の質問5つを、PC から1回ずつ送った。少数の試しなので、優劣の目安にとどまる。

| サービス | 答えの載った結果が返った数 | 1回の時間 |
|---|---:|---:|
| Exa | 5/5 | 約0.3秒 |
| Parallel | 5/5 | 0.6〜0.9秒 |
| You.com | 1/5（4回は制限） | — |

Tavily は、この回線からのキーなしの利用が毎回制限にかかった。携帯の実機で検索が成功したのは Exa だけで、キーを使う呼び出しと、ほかのサービスの応答の読み取りは、公式の資料に沿った偽の応答でのテストまでである。

## 気をつけること

- 検索する語は相手の会社に送られる。語はモデルが会話から作るので、会話の内容が含まれることがある。[Exa の規約](https://exa.ai/privacy-policy)は、検索欄に個人情報を入れないよう求めている
- キーなしの窓口は、予告なく制限や終了がありうる
