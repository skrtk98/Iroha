# 配布と署名

## 配布経路

Google Play、F-Droid、直接配布（GitHub Releases）の 3 つで配る方針。2026-10-27 時点で出しているのは直接配布だけ。

## Google Play の掲載に使うプライバシーポリシー

本文は [PRIVACY.md](../PRIVACY.md)。Play Console のプライバシーポリシーの欄には次の URL を入れる。
`main` はリリース時に更新するので、初めて使えるのは PRIVACY.md を含むリリースの後。

```
https://github.com/skrtk98/Iroha/blob/main/PRIVACY.md
```

データセーフティは「ユーザーデータを収集も共有もしない」と申告する。端末内だけで処理するデータは、Play の定義では収集にあたらない。
権限、保存するデータ、外部への受け渡しを変えるときは、PRIVACY.md と申告の内容を合わせて見直す。

## 署名の方針：3 つの経路を同じ署名にそろえる

Android は署名の違うアプリによる上書き更新を受け付けない。経路ごとに署名が違うと、利用者が経路を乗り換えるには
アンインストールが要り、ユーザー辞書と学習結果が消える。そこでアプリ署名鍵を 1 本にし、全経路の APK の署名をそろえる。

| 経路 | 署名のしかた |
|---|---|
| 直接配布 | アプリ署名鍵（`app`）で署名した APK を GitHub Releases に置く。リリースノートに APK と証明書の SHA-256 を載せる |
| Google Play | Play App Signing で「自分のアプリ署名鍵を使う」を選び、最初にこの鍵を PEPK ツールで暗号化して預ける。普段の提出はアップロード鍵（`upload`）で署名した AAB で行う |
| F-Droid | 再現可能ビルド。F-Droid が同じソースからビルドし、中身が私たちの APK と一致すれば、私たちが署名した APK をそのまま配る。メタデータに `Binaries:` と `AllowedAPKSigningKeys:` を書く |

- Play で「自分の鍵を使う」かどうかは、Play に最初に登録するときにしか選べない。
- 代わりの案として、F-Droid には F-Droid 自身の鍵で署名させる方法もある。手軽だが、F-Droid の利用者は他の経路に移れない
  （ユーザー辞書は書き出し機能で持ち出せる）。**どちらにするかは未決**（[roadmap.md](roadmap.md)）。

アプリ署名鍵の証明書 SHA-256（公開してよい値）:

```
73:0B:B1:3F:31:F0:02:BD:F8:42:F4:86:2F:60:8A:8E:5F:27:E0:4B:6F:CC:49:1D:98:17:4E:28:EC:E4:E6:FA
```

## 鍵の扱い

- 鍵は 2 本。設定は `signing.properties`（書式は [signing.properties.example](../signing.properties.example)）に書き、
  鍵の作成（`scripts/create-signing-key.sh`）と release の署名の両方がこのファイルを読む。
  - `app`：アプリ署名鍵。直接配布と F-Droid の APK に署名し、Play にも預ける。なくすと直接配布と F-Droid の更新が二度とできない。
  - `upload`：アップロード鍵。Play に出す AAB に署名する。なくしても Google に申請して差し替えられる。
- `signing.properties` と鍵ファイル（`*.p12`、`*.jks`、`*.keystore`）は `.gitignore` 済み。リポジトリに入れない。
- 2 本の鍵には別々のパスワードを付ける。アップロード鍵は CI などに渡すことがあり、同じだとそこからアプリ署名鍵のパスワードも分かる。
- 鍵ファイルと `signing.properties` は 2 か所以上にバックアップする（パスワードマネージャーと、オフラインの媒体など）。
  鍵の置き場所のディレクトリは本人だけが読める権限にする。
- 作成スクリプトの安全策：`signing.properties` を他のユーザーが読めるとき、鍵ストアがすでにあるとき、項目が足りないとき、
  パスワードが 6 文字未満のときは止まる。パスワードは環境変数で keytool に渡し、プロセス一覧に出さない。
- `signing.properties` が無ければ release は未署名で出力する（F-Droid のビルドサーバー向け）。デバッグ鍵には頼らない。

```bash
./gradlew clean :app:assembleRelease                           # 直接配布・F-Droid 用の APK（app で署名）
./gradlew clean :app:bundleRelease -Piroha.signing.key=upload  # Play 用の AAB（upload で署名）
```

## 再現可能ビルド

F-Droid で私たちの署名を使うには、同じソースから同じ APK ができる必要がある。

- APK に Google の依存関係情報ブロックを入れない（`app/build.gradle.kts` の `dependenciesInfo`）。Google が署名したブロックで、
  F-Droid は中身を確かめられない。Play に出す AAB には残す。
- mozc から取得するファイル（2026-10-27 時点で 35 個、うち 2 個はテスト用）の SHA-256 を `MozcImporter.FILE_SHA256` に固定している。書き換えられていたらビルドが止まる。
- 言語モデルはスクリプトから作り直せる（[engine/lm/README.md](../engine/lm/README.md)）。ただし Tatoeba は最新版しか配布されず、
  2026-10-29 に取り直したものはモデルを作ったとき（2026-10-23）と中身が違った。ウィキニュースと ABEJA-CC-JA の文は同じだった。
  今の `iroha.lm` をそのまま作り直すことはもうできない。次に作り直すときは、コーパス（Tatoeba は既定で CC BY 2.0 FR〔文ごとに CC0 などの例外あり〕、ウィキニュースは CC BY 4.0 で、どちらも再配布できる）を
  GitHub Releases などに保存しておく。
- **差分ビルドでは APK が一致しない**（R8 の出力が変わる）。release は必ず `clean` から、リリースはタグからまっさらに clone してビルドする。
- 確認済み（2026-10-27）：パスの違う 2 か所に clone し、Gradle のキャッシュを使わずにビルドした APK はバイト単位で一致した。
  Baseline Profile のファイル（`baseline.prof` / `.profm`）も一致した。
- v0.2.0 では、版を上げるコミットの前の作業ツリーでビルドしたため、APK の `META-INF/version-control-info.textproto` に
  別のコミットが入り、タグからの再ビルドと一致しなかった。タグからビルドし直した APK に差し替えた（差し替え前のダウンロード数は 0）。

## F-Droid の審査で問題になりそうな点（2026-12-31 に確認）

fdroidserver 2.4.6 のソーススキャナー（`scanner.scan_source`。内蔵の定義のまま）をこのリポジトリにかけ、
掲載基準（[Inclusion Policy](https://f-droid.org/docs/Inclusion_Policy/)）は検索で分かる範囲で調べた。
基準の原文の確認と、F-Droid への問い合わせはしていない。

| 点 | 判断 |
|---|---|
| foojay の JDK 自動取得プラグイン（`settings.gradle.kts`） | スキャナーが問題として検出したので外した。ビルドする環境に JDK 17 を用意する |
| `gradlew`、`gradlew.bat`、`gradle-wrapper.jar` | スキャナーがビルド前に取り除くだけで、問題には数えない |
| mozc の辞書をビルド中に GitHub から取得 | レシピ側で対応できる（下記）。リポジトリは変えず、サブモジュールにもしない |
| 生成済みの `iroha.lm` をリポジトリに置く | スキャナーは検出しない。元データのライセンスに懸念が残る（下記） |

**mozc の辞書**：`BuildDictionary` は、`.mozc/<MOZC_COMMIT>/` にファイルがあれば取得せず、SHA-256 の照合だけをする。
fdroiddata のレシピで mozc を `srclibs` に指定し、`prebuild` で `src/data` の中身をそこへコピーすれば、ビルド中の取得はなくなる。
サブモジュールと違い、大きな mozc のリポジトリを利用者や開発者の clone に持ち込まない。
`.mozc` にファイルを先に置いた新しい clone で `assembleRelease` が取得なしで通ることは確かめた。`srclibs` を使うレシピそのものは試していない。

**言語モデル**：テキストの元データから `engine` のツールで作ったもので、実行コードではない。ただし次の 2 点は審査で指摘されうる。

- 元データの ABEJA-CC-JA は Common Crawl Terms of Use の下にあり、自由なライセンスではない。
  この利用条件が派生した統計にどう及ぶかは確かめられていない。非自由と判断されると、Anti-Feature（NonFreeAssets）が付くか、
  掲載を断られる可能性がある。避けるには ABEJA-CC-JA を使わずに作り直すことになり、変換の精度が下がる
  （`corpus.txt` だけのモデルとの比較は [engine/lm/README.md](../engine/lm/README.md)）。
- 今の `iroha.lm` は元データから作り直せない（[再現可能ビルド](#再現可能ビルド)）。コーパスを GitHub Releases に保存しても、
  意味があるのは次にモデルを作り直すときから。

## F-Droid で残っている作業

- fdroidserver と同じ環境（Docker イメージ）でビルドし、APK が一致するか確かめる。JDK や build-tools の版で変わることがある。
- fdroiddata に出すメタデータ（レシピ、fastlane 形式の説明文と画面写真）を作る。レシピには mozc の `srclibs` を含める。
  説明文の下書きは `fastlane/metadata/android/` にある（Google Play でも使う）。機能、権限、データの扱いを変えるときは合わせて見直す。
- 言語モデルの元データ（ABEJA-CC-JA）の扱いを決める（上記）。
- 署名の方式を決める（上記）。
