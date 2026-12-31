# 開発の進め方

## ブランチ

```
dev/<機能>  →  dev/main  →  test/release  →  main（タグ vX.Y.Z）
```

- 機能ごとに `dev/<機能>` を切り、終わったら `--no-ff` で `dev/main` に入れる。
- Concept.md では統合用のブランチを `dev` としていたが、Git では `dev` と `dev/*` を同時に作れないので `dev/main` にした。
- `test/release` でクリーンビルド・テスト・lint を通してから `main` に入れる。リリースの詳細は [release.md](release.md)。
- リモートに push するのは `dev/main`、`main`、タグ。ほかの `dev/*` と `test/*` は手元にだけ置く。
- GitHub のデフォルトブランチは `dev/main`。Issue に `agent:run` を付けると octocoder が `agent/issue-<番号>` で作業し、`dev/main` への PR を作る。`main` はリリースのときだけ更新する。

## コミット

- 変更内容ごとに 1 コミット。メッセージは Conventional Commits の形式（`feat(engine): …`、`fix(app): …`、`docs: …`）。
- コミットの前にテストか検証コマンドを通す。

## 検証

| 対象 | コマンド |
|---|---|
| 変換エンジンの単体テスト・精度 | `./gradlew :engine:test` |
| アプリの単体テスト | `./gradlew :app:testDebugUnitTest` |
| lint | `./gradlew :app:lintRelease` |
| 精度の数字 | テスト結果の XML に出る `quality:`（品質回帰テスト）、`mozc evaluation:`（評価セット）、`msime`（手元だけ）の行 |

変換の精度を測るテストの詳細は [conversion.md](conversion.md#評価のしかた)。

アプリの単体テストのうち、キーボードの制御（`KeyboardControllerTest`）は Robolectric で Android のクラスごと動かす。
エミュレーターは要らず、入力欄の開始・終了やキー操作を IME サービスと同じ順で呼んで確かめる（画面の回転で欄が始め直される場合など）。

- 初回の実行で、Robolectric が Android の実行環境（数百 MB）を Maven Central から取得し、`~/.m2/repository` に置く。2 回目からはそれを使う。
  Gradle のキャッシュとは別なので、ネットワークの無い環境でテストを走らせるなら、このディレクトリも用意しておく。
- Android の版は `app/src/test/resources/robolectric.properties` で 35 にしている。36 は JDK 21 が要り、ビルドの JDK 17 では動かないため。
- 判定の規則（どの欄を英字で始めるか、空白を全角にするか）は、`InputFields` と `SymbolInput` の関数としてふつうの単体テストで確かめる。
- 実機での最終確認は、リリース前に [release-checklist.md](release-checklist.md) の項目で行う。

### CI

`.github/workflows/ci.yml` が、`main` への push、`v*` のタグ、PR で、上の表のテストと lint、`:app:assembleRelease` を回す。Actions の画面から手動でも動かせる。

- APK は未署名でビルドできることだけを確かめ、保存しない。署名と配布は手元で行う（[release.md](release.md)）。鍵と `signing.properties` は GitHub に置かない。
- Gradle の依存、mozc のファイル、Robolectric の実行環境はキャッシュする。テストの結果は使い回さない。
- 失敗したときは、テストと lint のレポートを実行結果の Artifacts に 7 日間残す。

## レビュー

- 実装の後に、別系統のモデル（Codex）で敵対的レビューを取る。指摘はそのまま受け入れず、再現や計測で確かめてから直す。
  直さなかった指摘は、理由をコミットか文書に残す（例：[keyboard-design.md](keyboard-design.md) のパネル中の日英ボタン）。
- 署名やパスワードを扱う変更は、外部に送らずローカルのモデルでレビューする。
- 日本語の文書は校正を通し、数値・コマンド・バージョンなどの主張は一次情報で確かめる。
