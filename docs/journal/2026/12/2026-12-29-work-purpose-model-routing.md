# 仕事の目的・難易度と送信先別モデル選択 — 2026-12-29

## 共通契約案 v1

対象は textus-ai-core d7619db5（0.2.4-SNAPSHOT）と sm-workflow 51942593。以下は開発仕様。モデルの利用資格は運用設定と実際のプロバイダー能力で確認する。

sm-workflow が仕事を判定し、AI Core が送信先・モデル・推論強度を選ぶ。既存の WorkKind と公開の Record 境界を生かし、内部は型付きの値にする。以下は新規依頼の論理フィールド例。既存の業務目的文 purpose は別に保持する。

```json
{
  "workKind": "independent-review",
  "workPurpose": "integration",
  "executionClass": "advanced-thinking",
  "independenceRequired": true
}
```

workKind は処理、workPurpose は判断対象、executionClass はこの依頼に必要な判断の難しさ。independenceRequired は実装者からの独立性制約。既存の実装担当・候補・証跡の照合を併用する。モデル名の相違だけで独立性を立証しない。Step、Phase、Session、候補、前回指摘は呼出元が管理する。

| workKind | workPurpose と標準の実行クラス |
| --- | --- |
| strategic-design | phase-strategy D、step-strategy A、implementation-design A |
| implementation | new-code W、modify-code W |
| compiler-repair | compiler-diagnostic S |
| program-repair | test-failure W、review-finding W、unexplained-failure A |
| independent-review | implementation W、design A、integration A、focused-rereview W、merge W、architecture A |
| scoped-analysis | root-cause A、impact W |
| classification / extraction | classification L / extraction L |
| task-instruction-generation | work-instruction W |

L = simple-work、S = simple-thinking、W = standard-work、A = advanced-thinking、D = deep-thinking。既存の5段階を使う。難易度は目的ごとの初期値から実際の依頼で補正する。未知の欠陥探索、互換性・永続化・トランザクション境界に及ぶレビューは最低 A。限定再レビューは指摘・修正範囲・確認方法が閉じた場合だけ。新しい影響があれば元の目的で再分類する。

新規の不正な組み合わせは送信前に具体的に拒否。旧 review / independent-review は既知の目的・クラスを復元し、判断不能なら高難度扱いで Terra を除外する。旧 repair / generic は従来の契約を維持する。既存の発行済み依頼、会計、受理済み結果を再解釈しない。実際の wire 名・版と移行例は AI Core の納品時に両者で照合する。

## 0.2.4 の初期対応表

ローカル LLM は現行の適用条件・先行順・制限時間を維持する。次表はその後に試せる候補。列順は日次100万、日次1,000万、プリペイド、Claude Code CLI。各列は有効なプロファイル・利用許可・能力の範囲でのみ試す。

| 仕事 | 100万 | 1,000万 | プリペイド | CLI |
| --- | --- | --- | --- | --- |
| 実装レビュー、限定再レビュー、マージレビュー（L〜W） | Astra | Terra | W相当 | Sonnet |
| 設計・統合・アーキテクチャレビュー、全目的のA/Dレビュー | Astra | 無効 | A/D相当 | Opus |
| コンパイル・テスト・指摘・障害修正 | 無効 | Terra | 実行クラスに従う | Sonnet |
| 戦略・実装方式設計 | Astra | 無効 | 無効 | Opus（許可時） |
| 実装、分析、分類、抽出、指示生成 | 既存設定 | 既存設定 | 既存設定 | 既存設定 |

Astra は gpt-6-astra、Terra は gpt-5.6-terra。100万枠の 6.1 Sol は実際の API ID、対象資格、トークン計数と利用側の受理を確認後に選択可能とする。6.2/6.3 Astra を日次枠に代入しない。既存の保存済みモデル名は読み取れること。W の既定は 6.2 Sol medium、A は high、D は xhigh を想定し、openai-prepaid.execution-classes の実設定を参照する。固定モデルとクラス参照を同一セルで二重管理しない。限定再レビューは原則 medium。戦略設計の API は Astra のみ。CLI を許可しない依頼ではそこで終了する。

## 実装手順

1. AiDispatchContract でクラスを一度解決し、通常・日次・クレジット・CLI に同じ型付き記述を渡す。旧 reasoning と新クラスの矛盾を黙って降格しない。既存の prepaidExecutionClass だけに閉じ込めない。
2. AiProfileConfig で組み込み表を読み、Home の ~/.textus/config.json から指定セルのみ上書きする。設定例（キー案）は次の通り。省略は継承、enabled=false は明示スキップ。モデル・強度は組で検証し、プロバイダー既定を使う場合も provider-default として区別する。

```json
{
  "textus.ai.work-routing.independent-review.focused-rereview.standard-work.claude-cli": {
    "enabled": true, "model": "sonnet", "effort": "provider-default"
  }
}
```

3. 選択は workKind、workPurpose、実行クラス、送り先の順に解決する。ComponentFactory の candidatePriority、mini/air 設定の dailyPreferredModel、OpenAiBoundedRecordBinding の groupPriority が表を上書きする経路を解消する。TextusAiRunner の requestedModel は明示された厳密指定だけに使う。各セルのモデルを次列への完全一致条件に持ち越さない。ClaudeCodeStructuredExecution は解決した --model を argv で渡し、強度の指定は対応する方式だけを使う。
4. 高難度レビューの1,000万セル有効化、プリペイドを含む Terra 系の割当は設定エラー。クラス参照を展開した後と送信直前にも確認する。明示モデル、別名、代替経路、再試行にも適用する。許可された候補が尽きたら理由付きで呼出元に返す。
5. OpenAiLedgerBackedAllowance と OpenAiRuntimeProvider で、最終リクエストの入力実測値と出力上限で予約する。計数非対応・失敗は推定方法かスキップ理由を明示する。両機50%・余裕10%なら100万枠の各機の実効量は45万。UTC日替わり、既存予約、返却時の精算を維持する。
6. 日次不足は適格な次列へ進む。難しいレビューでは1,000万枠の残高をプリペイドの前提にしない。TextusAiRunner の dailyExhausted を適格枠だけで判定する。残高不明、認証失敗、送信後の結果不明と枠不足を区別し、無料限定やクレジットの制約を守る。送信済みの可能性がある失敗を別列に重複送信しない。
7. 結果に実際の provider、利用区分、日次 pool、モデル、強度、試行参照を返す。provider-routing.jsonl に仕事・目的・クラス、各列の選択/除外理由、予約量、実使用量、評価器の判定を対応付ける。キー、本文、ソースを出力しない。

## 受入れ

- Given 通常レビュー、When 両枠に余裕、Then Astra。100万不足なら Terra。高難度なら同じ残高で Terra 呼出し0、許可済みプリペイド、次いで許可済み Opus、候補なしなら理由付き終了。
- Given 難しい Step、When 厳密指定やクレジット上書きが Terra、Then 送信前拒否。全レビュー目的 × 5クラス × 残高・許可の組合せで禁止モデル呼出し0をプロパティテストする。
- 修正の100万消費0、戦略の API は Astra 限定、CLI argv、単一セル変更の局所性、ローカル優先、タイムアウト、日次境界、選択・除外ログ、旧入力の読取を検証する。
- AiRuntimeProfileSpec、AiDispatchContractSpec、TextusAiRunnerSpec、OpenAiLedgerBackedAllowanceSpec、OpenAiDailyLocalPolicySpec、ClaudeCodeStructuredExecutionSpec を起点に、公開 Record 入力から送信直前と返却まで通す。実プロバイダーの利用資格が未確認の項目は明記する。
- Claude Code 担当者へ実際の入力・結果例、設定キー、理由コード、変更版、検証結果を返す。sm-workflow 側の設計は同日同名の journal を参照。
