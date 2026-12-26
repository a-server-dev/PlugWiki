# PlugWiki

プラグインから API でページを作れる、atwiki 風の Wiki。Paper サーバーの中で Web サーバー（既定ポート 8080）として動きます。

## モジュール

| モジュール | 役割 |
|:--|:--|
| `plugwiki-api` | 他プラグインが `compileOnly` で使うインターフェース（依存なし） |
| `plugwiki-client` | 各プラグインにコピーして使う送信用の 1 ファイル（`PlugWikiClient.java`）。キー不要で、同じサーバーの PlugWiki に渡す |
| `plugwiki-core` | Wiki 本体。Web サーバー（Ktor）、ページ保存、Markdown 描画、中継モード。Bukkit に依存しない |
| `plugwiki-paper` | Paper プラグイン。core を起動してコマンドとサービスを登録する |
| `plugwiki-velocity` | Velocity プラグイン。Paper 版と同じ config.yml で動き、コマンドは `/vwiki` |
| `plugwiki-standalone` | マイクラなしで起動（見た目の確認用、独自サーバーへの移行用） |

## ビルド

```
./gradlew build
```

できるファイル:

- Paper: `plugwiki-paper/build/libs/PlugWiki-<version>.jar`
- Velocity: `plugwiki-velocity/build/libs/PlugWiki-Velocity-<version>.jar`（`plugins/plugwiki/config.yml` に設定ができる）

見た目だけ確認したいとき（`run/standalone/pages` にデータを作成）:

```
./gradlew :plugwiki-standalone:run
```

## アクセスの制限

荒らしや攻撃で Wiki とサーバーが重くならないように、次の制限があります（`config.yml`）。

| 設定 | 既定 | 内容 |
|:--|:--|:--|
| `rate-limit-per-minute` | 120 | 1 つの IP から 1 分間に開けるページの数。画像・CSS・JS と、API キー付きのプラグインの通信は数えない |
| `preview-limit-per-minute` | 60 | 1 つの IP から 1 分間にできる、編集画面のプレビューと保存の数 |
| `max-concurrent-renders` | 2 | ページを同時にいくつまで描くか。アクセスが集中しても、CPU はこの数のコアまでしか使わない |
| `download-limit-per-minute` | 10 | 1 つの IP が、同じ zip を 1 分間にダウンロードできる数（`/dl/`。ほかの zip は別に数える） |
| `download-require-token` | true | 配る zip は、プラグインが出した一時的な URL（`downloadUrl`）でしか落とせない |

どれも 0 で制限しません。超えたアクセスには `429`（1 分ほど待ってね）を返します。

編集画面とプレビューは、ゲーム内の `/wiki login` のリンクで許可を受けたブラウザーだけが使えます。許可の無い人には、案内だけを出します。

## マイクラと切り離して動かす

Wiki を Paper の外で、別のプロセス（独立サーバー）として動かせます。Wiki が重くなったり落ちたりしても、マイクラを巻き込みません。メモリと CPU にも上限を付けられます。

1. **Wiki 本体**：リリースの `PlugWiki-Standalone.jar`（または `./gradlew :plugwiki-standalone:shadowJar` で作る `plugwiki-standalone/build/libs/PlugWiki-Standalone.jar`）を置き、`java -Xmx1g -XX:ActiveProcessorCount=2 -jar PlugWiki-Standalone.jar` で起動します。
   - メモリは 1GB（`-Xmx1g`）、CPU は 2 コア分（`-XX:ActiveProcessorCount=2`）を目安にします。
   - 起動スクリプトもあります：Windows は [`start.bat`](plugwiki-standalone/scripts/start.bat)、Linux は [`start.sh`](plugwiki-standalone/scripts/start.sh)。jar と同じフォルダーに置いて起動します（メモリ 1GB、CPU 2 コア分）。下の `remote restart` / `update` / `rollback` で終わると、スクリプトが起動し直します。
   - 設定は、起動した場所の `plugwiki.properties` に書きます。初回起動時に、書ける項目の説明つきの雛形ができます。API キーが空なら、作って書き足します。環境変数でも同じ名前で書けて、両方にあればファイルが勝ちます（`PLUGWIKI_CONFIG` でファイルの場所を変えられます）。
   - ログは画面と、起動した場所の `logs/latest.log` の両方に出ます。日が変わるか 20MB を超えると `logs/2026-12-21-1.log.gz` のように縮めて、30 日分（合わせて 1GB まで）残します。置き場所は `-Dplugwiki.logs=フォルダー` で変えられます。
   - データは、今の `plugins/PlugWiki/` の `pages` と `files` を、`PLUGWIKI_DIR` と `PLUGWIKI_FILES_DIR` で指した場所に移します。
2. **Paper 側**：PlugWiki の `config.yml` を `mode: relay` にし、`relay-url` に Wiki 本体の URL（例: `http://127.0.0.1:8090`）、`api-key` に Wiki 本体の `PLUGWIKI_API_KEY` を書きます。プラグインからのページと `/wiki login` のリンクは、Wiki 本体に送られます。

Linux では systemd で動かします。OS で上限を確実に付けられ、下の `remote restart` / `update` / `rollback` で止めたときに起動し直してくれます。

```ini
# /etc/systemd/system/plugwiki.service
[Service]
# マイクラのファイルを書き換えられないユーザーで動かす（jar の入れ替えのため、/srv/plugwiki には書けるようにする）
User=plugwiki
WorkingDirectory=/srv/plugwiki
# 設定は /srv/plugwiki/plugwiki.properties に書く（API キーが入るので、ほかの人が読めないようにする）
ExecStart=/usr/bin/java -Xmx1g -XX:ActiveProcessorCount=2 -jar /srv/plugwiki/PlugWiki-Standalone.jar
# メモリの上限（超えたら Wiki だけが止まる）
MemoryMax=1500M
# CPU は 2 コア分まで
CPUQuota=200%
# CPU の取り合いではマイクラを優先する
Nice=10
# 止まったら（remote restart / update / rollback も）起動し直す
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
```

### マイクラから管理する（`/plugwiki remote`）

中継モードの Paper（Velocity は `/vwiki remote`）から、独立サーバーを管理できます。権限は `plugwiki.admin` で、API キーを付けて頼むので、新しい設定は要りません。

| コマンド | 独立サーバーで起きること |
|:--|:--|
| `/plugwiki remote status` | 版、動いている時間、メモリ、ページ数、最新のリリース、前の版が残っているか |
| `/plugwiki remote reload` | `plugwiki.properties` を読み直し、Web サーバーだけを立ち上げ直す（プロセスは止めない。数秒） |
| `/plugwiki remote restart` | 起動し直す（下の「起動し直すしくみ」） |
| `/plugwiki remote update` | GitHub の最新のリリースの `PlugWiki-Standalone.jar` に入れ替えて、起動し直す |
| `/plugwiki remote rollback` | 1 つ前の jar（`PlugWiki-Standalone.old.jar`）に戻して、起動し直す。もう一度すると戻した先から戻る |

- `update` は、`a-server-dev/PlugWiki`（`PLUGWIKI_UPDATE_REPO` で変えられる）の最新のリリースだけを取り、GitHub が出す SHA-256 と合うときだけ入れ替えます。API キーを知っている人でも、公式のリリース以外のプログラムは入れられません。リリース前の版を試すときは、jar を手で置いて `remote restart` します。
- 起動し直すしくみ：どの起動のしかたでも、`restart` / `update` / `rollback` が使えます。起動して 1 分たつまでは断ります（起動し直しのくり返しを防ぐ）。
  - systemd、起動スクリプト（`start.bat` / `start.sh`）、`PLUGWIKI_SUPERVISED=true`（Docker の restart など）のときは、終了コード 75 で終わり、そちらに起動し直してもらいます。
  - それ以外（`java -jar` で直に起動したときなど）は、同じ java、同じ引数（`-Xmx` など）、同じ jar で新しいプロセスを立ち上げてから終わります。新しいプロセスは、前のプロセスが終わってポートが空くのを待ってから起動します。
- 1 つの jar で動いていないとき（`installDist` や `gradlew run`）は、`update` と `rollback` は使えません。
- Paper / Velocity の中で動く Wiki には効きません。そちらは `/plugwiki reload` を使います。

## ページの置き方

`plugins/PlugWiki/pages/` 以下のファイルがそのままページになります。置けばすぐに反映され、再起動は不要です。

| ファイル | URL |
|:--|:--|
| `index.md` | `/`（トップページ） |
| `shop/weapons.md` | `/pages/shop/weapons` |
| `メモ.txt` | `/pages/メモ`（.txt も可、UTF-8 で保存） |
| `_menu.md` | 左カラムの「記事メニュー」 |
| `_rightmenu.md` | 記事メニューの下に出る追加のメニュー（任意） |

1 行目の `# 見出し` がページのタイトルになります。`#contents` だけの行で目次、`#region` 〜 `#endregion` で折りたたみになります（どちらも atwiki と同じ書き方）。記法の詳細は Wiki 内の「記法ガイド」ページを見てください。

## atwiki の記事メニューを取り込む

`config.yml` に atwiki のメニュー用ページの URL を書くと、記事メニューを定期的に取得して `_menu.md` に書き込みます。

```yaml
atwiki-menu-url: "https://w.atwiki.jp/alphabbs/pages/2.html"
atwiki-menu-interval-minutes: 5
```

- リンク先は atwiki のページのままです。`+` で開く折りたたみ（`#region`）もそのまま再現します
- 中身が変わったときだけ書き込み、取得に失敗したときは今のメニューを残します
- 有効にしている間は `_menu.md` を手で編集しても上書きされます

## 他プラグインから使う

プラグインは同じサーバーの PlugWiki にページを渡すだけで、API キーも Wiki の URL も持ちません。ゲーム内のデータ（ショップ、座標など）が変わったときに送れば、Wiki がその場で更新されます。

1. `plugwiki-client/.../PlugWikiClient.java`（Wiki の `/download/PlugWikiClient.java` からも取れる）を自分のプラグインにコピーし、`package` を書き換える。依存の追加は不要で、plugin.yml / paper-plugin.yml のどちらでも動く
2. 説明のページは `src/main/resources/wiki/*.md` に置くと、起動時にまとめて送られる（`wiki/index.md` → root、`wiki/更新履歴.md` → root/更新履歴）
3. データが変わったら `putPage`

```java
wiki = new PlugWikiClient(this, getConfig().getString("wiki-root", "MyPlugin"));
wiki.publishResources();
wiki.putPage("ショップ", buildShopMarkdown()); // MyPlugin/ショップ。すぐ戻り、裏で送る
```

`PlugWikiApi`（`plugwiki-api`）を ServicesManager から直接使うこともできますが、plugin.yml 形式のプラグインからはクラスが見えない場合があるので、通常は PlugWikiClient を使ってください。

### PlugWikiApi のメソッド

`plugwiki-api`（Wiki の `/download/plugwiki-api.jar` からも取れる）を `compileOnly` にして使います。Paper では `server.servicesManager.load(PlugWikiApi::class.java)`、Velocity では下の「Velocity のプラグインから使う」の方法で取り出します。中継モードのサーバーでも同じように使え、メインの Wiki に送られます。

| メソッド | 内容 |
|:--|:--|
| `getPage(path)` | ページの本文（Markdown）。無ければ null |
| `putPage(path, markdown)` | ページを作る・上書きする（リアルタイムのページ。Web では編集できない） |
| `publishPage(path, markdown)` | 説明ページを送る（人が Web で編集していれば、そちらを優先して上書きしない） |
| `deletePage(path)` | ページを消す |
| `listPages()` | ページの一覧（`_` で始まる特別なページを除く） |
| `pageUrl(path)` | ページの公開 URL |
| `putFile(path, data)` | 画像を置く（png / jpg / gif / webp。1 枚 5MB まで） |
| `deleteFile(path)` / `listFiles()` / `fileUrl(path)` | 画像を消す・一覧・公開 URL |
| `putDownload(name, file)` | 配布する zip を置く（1.2.3 から。下の「zip を配る」） |
| `downloadUrl(name, maxUses, validFor[, player])` | プレイヤーに渡す一時的なダウンロードの URL（回数と期限つき。通信しない）。player を付けると、落とされたときに知らせる |
| `addDownloadListener(listener)` / `removeDownloadListener(listener)` | プレイヤー用の URL で zip が落とされたら知らせる（`DownloadEvent`：プレイヤー、落とした版の SHA-1、最後まで送れたか） |
| `getDownload(name)` / `listDownloads()` / `deleteDownload(name)` | 配布している zip の情報・一覧・配布をやめる |
| `registerApp(name, app)` / `unregisterApp(name)` / `appUrl(name)` | Wiki の `/app/<名前>/` に、プラグインの画面を出す（1.2.3 から。下の「プラグインの画面」） |

ページ名は `/` 区切りで階層にできます（例: `shop/weapons`）。ページ名や画像が不正なときは `IllegalArgumentException` になります。

### zip を配る（リソースパックなど）

プラグインが作った zip を PlugWiki に渡すと、PlugWiki が `/dl/<サーバー ID>/<プラグイン名>/<ファイル名>.zip` で配ります。プラグインは自分で Web サーバーを持たなくて済みます。

プレイヤーには、その人用の**一時的な URL**（`downloadUrl`）を渡します。決めた回数（既定 3 回）と期限（既定 30 分）までしか落とせず、署名が入っているので、ほかの zip には使えず、書き換えることもできません。既定では、この URL でしか落とせません（URL を知っているだけの人には配りません）。API キーで署名するので、中継モードのサーバーでも通信せずに作れます。

PlugWikiClient（版 6 から）を使うなら、ファイル名だけを渡します。頭にプラグイン名が付き、裏のスレッドで送られます。

```java
// パックを作り直したとき
wiki.putDownload("pack.zip", packFile).thenAccept(d -> {
    if (d == null) return;                              // PlugWiki が無い → 自分で配る
    packHash = HexFormat.of().parseHex(d.sha1());       // リソースパックを送るときのハッシュ
}).exceptionally(e -> { /* 古い PlugWiki・送れない → 自分で配る */ return null; });

// プレイヤーに送るたびに（メインスレッドでよい）
String url = wiki.downloadUrl("pack.zip", player.getUniqueId()); // 3 回・30 分まで。PlugWiki が無い・古ければ null
if (url != null) player.setResourcePack(url, packHash);
```

プレイヤーを付けて作った URL で落とされると、PlugWiki が知らせます（PlugWikiClient 版 7 から）。ゲーム内で送ったパックだけでなく、チャットにリンクを出して、ブラウザーで落としてもらった人もわかります。落とした版の SHA-1 が入るので、パックを入れ替えたときに、古い版を手で入れている人にだけ「更新があります」と教えられます。

```java
wiki.onDownloaded(e -> {
    // e.player()、e.file()（"pack.zip"）、e.sha1()、e.completed()（最後まで送れたか）、e.at()
    // PlugWiki のスレッドから呼ばれるので、プレイヤーに何かするときはメインスレッドに移す
});
```

- わかるのは「その人に出した URL が使われた」までです。リンクを貼られれば、別の人が使っても本人として届きます（回数と期限があるので広まりません）
- メインの Wiki が別のサーバー（独立サーバーなど）なら、中継のサーバーが 3 秒ごとに問い合わせるので、数秒遅れて届きます。メインは 1 時間分を覚えておき、中継のサーバーを起動し直した直後は、同じ知らせがもう一度届くことがあります

PlugWikiApi を直接使う場合は次のとおりです。

```kotlin
val wiki = server.servicesManager.load(PlugWikiApi::class.java) ?: return
// ファイルを写して SHA-1 を計算するので、メインスレッドでは呼ばない
server.scheduler.runTaskAsynchronously(this, Runnable {
    val info = wiki.putDownload("ResourcePackFlow/pack.zip", dataFolder.toPath().resolve("pack.zip"))
    // info.sha1 … 中身の SHA-1。リソースパックなら、そのままプレイヤーに送れる
    server.scheduler.runTask(this, Runnable {
        val hash = java.util.HexFormat.of().parseHex(info.sha1) // SHA-1 を 20 バイトにする
        for (p in server.onlinePlayers) {
            // その人用の一時的な URL（3 回まで、30 分の間）
            val url = wiki.downloadUrl("ResourcePackFlow/pack.zip", 3, java.time.Duration.ofMinutes(30))
            p.setResourcePack(url, hash)
        }
    })
})
```

- 名前は `プラグイン名/ファイル名.zip` の形です（例: `ResourcePackFlow/pack.zip`、`Casino/addon.zip`）。どちらも英数字と `.` `_` `-` だけです。フォルダーの無い名前（`pack.zip`）は断ります
- PlugWiki が、送ったサーバーの ID（`config.yml` の `server-id`）を頭に付けて、`downloads/<サーバー ID>/<プラグイン名>/<ファイル名>.zip` に置きます。別のサーバーや別のプラグインが同じ名前で送っても、上書きしません。プラグインはサーバー ID を知らなくて構いません
- `server-id` は、空なら初回起動時に自動で作ります（`srv-7f3a9c` など。Velocity は `proxy-…`）。`lobby` や `main` のような名前に変えて構いません。ほかのサーバーと同じ ID にすると上書きし合うので、メインの Wiki が気づいたらログと `/plugwiki downloads` で知らせます
- `getDownload` と `deleteDownload` は、このサーバーが送った zip だけを扱います。`listDownloads` は、ほかのサーバーが送ったものも含めて返します（`server` で見分けます）
- 中身が zip でなければ断ります
- 同じ名前で置くと入れ替わります。一時ファイルに写してから入れ替えるので、ダウンロードの途中で壊れた zip を渡すことはありません
- 1 つあたりの上限は `max-download-size-mb`（既定 100MB）、置き場は `downloads-dir`（既定 `plugins/PlugWiki/downloads`。中にプラグインごとのフォルダーができる）です
- 何を配っているかは、ゲーム内の `/plugwiki downloads` で、サーバーとプラグインごとに確かめられます
- `info.url`（`/dl/...?v=...`）は署名の無い URL で、既定では落とせません。`download-require-token: false` にすると、署名の無い URL でも誰でも落とせるようになります
- 同じ IP が同じ zip を 1 分間に落とせるのは `download-limit-per-minute` 回（既定 10）までです。ほかの zip は別に数えるので、パックをいくつも落とす人は引っかかりません。何度も入り直して URL を集め、くり返し落とすことへの備えです
- `/plugwiki downloads` の [ダウンロード] は、その場で作った一時的な URL です
- 中継モードでは、zip をその場でメインの Wiki へ送ります（送信待ちにはしません）。戻ってきたときにはメインで配れる状態なので、URL をすぐプレイヤーに送れます。送れなければ `IllegalStateException` になります
- PlugWiki 1.2.2 以前では、このメソッドはありません（呼ぶと `AbstractMethodError`）。使うプラグインは、PlugWiki 1.2.3 以上を前提にしてください
- Wiki の Web サーバーが起動できなかったとき（ポートが使用中など）は、`downloadUrl` と `getDownload` が null を返し、`putDownload` は `IllegalStateException` になります。プラグインは自分で配ってください

#### GitHub から配る（回線の節約）

メインの Wiki の `config.yml` に `github-repo` と `github-token` を書くと、配る zip を GitHub のリリースにも上げて、プレイヤーにはそこから落としてもらいます。プラグインの側は何も変えなくて構いません。

1. zip 専用のリポジトリを作ります（private がおすすめ）。空のリポジトリには上げられないので、README などのコミットを 1 つ入れておきます
2. GitHub の Settings → Developer settings → Fine-grained tokens で、そのリポジトリだけ（Repository access）、Contents: Read and write のトークンを作ります。期限は短めにして、切れたら作り直します
3. `github-repo: owner/packs` と `github-token: ...` を書いて、`/plugwiki reload` します

- **どこに上げるか**：リリースは Wiki（ネットワーク）ごとに 1 つで、タグは `plugwiki-<host-id>` です。`host-id` は初回起動時に自動で作ります（`host-8f3a21` など）。1 つのリポジトリをほかのネットワークと使っても混ざりません
- **名前**：`<サーバー ID>__<プラグイン名>__<ファイル名>-<SHA-1 の頭 12 文字>.zip`。どれが同じ版かは SHA-1 で決めます
- **上げるとき**：zip が置かれると数秒後に上げます。上げている途中に中身が変わったら、終わってから最新の 1 つだけを上げ直します。新しい版を上げたら、`github-keep`（既定 2。今の版を含む）個まで残して古いものを消します
- **確かめる**：`github-check-hours`（既定 5）時間ごとに、GitHub が最新か確かめて、違えば上げ直します。すぐ確かめるなら `/plugwiki downloads sync` です。今どちらから配っているかは `/plugwiki downloads` に出ます
- **配り方**：プレイヤーに渡すのは、今までどおり PlugWiki の一時的な URL です。PlugWiki が署名と回数を確かめてから、GitHub の数分だけ使える URL へ転送します（private のリポジトリでも落とせます）。中身は GitHub から届くので、この Wiki の回線は使いません。回数の制限と、落とした知らせ（`onDownloaded`）も今までどおり効きます。ただし転送した時点で知らせるので、`completed` はいつも true です
- **GitHub にまだ無いとき**：上げ終わる前や、GitHub に届かないときは、今までどおりこの Wiki から配ります。3 回続けて失敗するとログに目立つように出します
- **http:// の Wiki では、ゲームの中のパックは転送しません**：マイクラ（Java）は `http://` から `https://` への転送をたどれないので、`public-url` が `http://` のときは、ゲームが落とすパックはこの Wiki から配ります（チャットのリンクからブラウザーで落とす人は GitHub へ送ります）。ゲームの中のパックも GitHub から配るには、Wiki を `https://` で公開してください（Cloudflare や Caddy などを前に置く）
- **トークン**：書き込みのできるキーなので、人に見せないでください。リポジトリを public にしても動きますが、URL を知った人は誰でも何回でも落とせます

### プラグインの画面（`/app/<名前>/`）

プラグインが、自分の画面（HTML・JavaScript・CSS）を Wiki の URL に出せます。中身も、クリックや入力の処理も、すべてプラグインが決めます。Wiki はアクセスを中身を見ずにプラグインへ渡し、誰が見ているかを教えるだけです。

```kotlin
wiki.registerApp("minkai", object : WikiApp {
    override fun handle(request: AppRequest): AppResponse = when (request.path) {
        "/" -> AppResponse.html(html)                       // 画面
        "/save" -> { save(request.viewer, request.bodyText); AppResponse.text("ok") }
        else -> AppResponse.notFound()
    }
    // 画面の JavaScript の new WebSocket("live") がつながる（リアルタイムのやりとり）
    override fun onSocket(socket: AppSocket) {
        socket.onMessage { text -> /* 入力が届いた */ }
        socket.send("""{"type":"added"}""")
    }
})
// onDisable で wiki.unregisterApp("minkai")
```

- **URL**：`<Wiki の URL>/app/minkai/` に出ます。Wiki のページに `#app(minkai)` と書くと、そこに埋め込めます（`#app(minkai/下のパス, 高さ)` も）。最後に `, wide` を付けると（`#app(minkai, 820, wide)`）、そのページでは左の記事メニューなどを出さず、画面を横いっぱいに使います。`#app(minkai, full)` なら、ヘッダー・メニュー・題名も含めて Wiki のものを何も出さず、画面だけをブラウザーいっぱいに出します（ふつうのページとして開くときは、URL の最後に `?wiki`）。
- **ポート**：中継モードの Paper でも、Paper の方からメインの Wiki へ WebSocket でつなぐので、ポートを開ける必要はありません。Wiki は今のポート（8080 など）だけで答えます。Paper が止まっているあいだは「サーバーにつながっていません」と出ます。
- **見ている人**：`request.viewer` / `socket.viewer` に、名前・UUID・管理者か（`plugwiki.admin`。「Web での管理者」）が入ります。ゲームの `/wiki login` のリンクを開いたブラウザーだけで、それ以外は `null` です。何を見せるか、誰に入力させるかは、プラグインが決めます。
- **画面の中の URL は相対パスで書く**（`api/save`、`./style.css`、`new WebSocket("live")`）。最初に開いたとき、Wiki が URL を `/app/minkai/@<印>/` に移し、その印で見ている人を見分けます。ログアウトすると印も使えなくなりますが、ログイン中の `@` 付きの URL を人に渡すと、その画面では自分として扱われるので、渡すときは `/app/minkai/` までにしてください。`/app/minkai/...` のように `/` で始めると、印が外れて `viewer` が `null` になります。
- **切り離し**：画面は Wiki から切り離して（sandbox）出します。画面の JavaScript からは Wiki のログインが使えず、Wiki のページを書き換えられません。プレイヤーの名前やチャットの文をそのまま HTML に入れてしまっても、Wiki は乗っ取られません（画面の中は、プラグインが気をつけます）。そのため、画面の中ではクッキーと localStorage が使えません。答えの `Set-Cookie` と `Content-Security-Policy` は Wiki が外します。
- **大きさと時間**：送られてくる中身は 8 MB、答えは 16 MB まで。答えは 30 秒で打ち切ります。WebSocket は文字だけです。
- `handle` と `onSocket` は PlugWiki のスレッドから呼びます。プレイヤーやワールドに触るときは、メインスレッドに移してください。
- PlugWikiClient（版 8 から）にも `registerApp(name, app)` があり、plugin.yml のプラグインでも同じように使えます（`PlugWikiClient.App` / `Request` / `Response` / `Socket`）。試せる見本は、テキストボックスをみんなでリアルタイムに書くデモ（WikiAppDemo）です。

### Velocity のプラグインから使う

PlugWikiClient は Paper 用なので、Velocity では `plugwiki-api` を `compileOnly` にして、velocity-plugin.json で `plugwiki` に依存し、PlugWiki のインスタンスを `PlugWikiApi` として使います。

```kotlin
val wiki = proxy.pluginManager.getPlugin("plugwiki").get().instance.get() as PlugWikiApi
wiki.putPage("MyPlugin/ネットワーク", markdown)
```

### 中継モード（Wiki を置かないサーバー）

ロビーやミニゲームなど別のサーバーにも PlugWiki を入れ、`mode: relay` にすると、そのサーバーのプラグインが送ったページを PlugWiki がメインの Wiki へ転送します。API キーを持つのは中継の PlugWiki だけです。

```yaml
mode: relay
relay-url: "https://wiki.example.com"   # メインと同じマシンなら "http://localhost:8080"
public-url: "https://wiki.example.com"  # ゲーム内に出すリンク（空なら relay-url）
api-key: "メインの api-key"
```

メインに届かない間の書き込みは覚えておき、`relay-retry-seconds` ごとに送り直します（同じページは最新の内容だけ。サーバーを止めると送信待ちは消えます）。

同じページ（や画像）を複数のサーバーのプラグインが書いたときは、**優先度（各サーバーの `config.yml` の `priority`。整数で、大きいほど優先）の大きいサーバーの内容が残ります**。レシピ一覧、説明ページ、自動更新のページ、部品、画像など、プラグインからの書き込みすべてが対象です。

- 優先度が同じなら、メインのサーバー（Wiki のあるサーバー）のプラグインが勝ちます。中継のサーバーどうしなら、後から送った方です
- 優先度の大きいサーバーが止まっていても、その内容は残ります（低いサーバーからの書き込みと削除は見送り、ログに 1 回出します）。そのサーバーのプラグインがページを消すか、Web でページを消すと、ほかのサーバーが書けるようになります
- どのサーバーが書いたかは、Wiki のデータの隣の `owners.json` に覚えるので、Wiki を起動し直しても変わりません。優先度を変えたら、そのサーバーから次に何か届いた時点で、前に書いたものにも新しい優先度を使います
- API キーで直接書き込んだもの（中継を通さないもの）は対象外です

## ページの編集

Web で編集するには、まずマイクラで `/wiki login`（プロキシでは `/vwiki login`）を実行し、チャットに出たリンクを開きます。そのブラウザーでは 7 日間（`edit-session-days` で変えられる）、各ページの「編集」から書いて「保存」すると、すぐにその人の名前でページに反映されます（荒らし対策。編集記録にマイクラの名前が残ります）。

- リンクのトークンは推測できない長さで、10 分以内に 1 回だけ使え、開くとすぐ使い切ってクッキーに置き換えます。トークンの入った URL は履歴に残らないよう、すぐ別の URL に移ります
- 許可はサーバーを再起動しても続きます（`pages/.plugwiki/sessions.json`。許可の値そのものではなく、ハッシュだけを保存するので、ファイルを見られてもなりすましには使えません）
- 共用の PC などでは、`/session` の「このブラウザーの許可をやめる」で消せます。管理者は `/plugwiki logout <プレイヤー>` で、その人の許可をすべてやめられます
- 許可の無いブラウザーでは、編集画面もプレビューも使えません（案内だけを出します）。書いている途中で許可が切れたときは、保存できなかった本文を消さずに画面に戻します
- 書いている間にほかの人が同じページを保存していたら、上書きせずに止めます

| ページの種類 | 編集 | プラグインが送ってきたとき |
|:--|:--|:--|
| プラグインの説明ページ（`wiki/*.md` を `publishResources` で送ったもの） | できる | 人の編集があれば上書きしない（新しい版は取っておく）。`<!-- plugwiki: <人の編集の日時> の人の編集まで取り込み済み -->` の印がある版（または人の編集と同じ内容）が届いたら、それを反映する |
| リアルタイムのページ（`putPage` で送ったもの） | できない | いつも上書き |
| 人が作ったページ | できる | — |

編集画面は、出来上がりに近い見た目で書ける編集欄です（見出し・色・大きさ・表・画像・部品などが、その見た目で出ます。色・大きさ・太字・斜体・取り消し線の記号は隠れ、見出しの `#` は薄く残ります。リンクも文字だけで出て、クリックすると表示文字とリンク先を直せます）。保存前の出来上がりは「👁 出来上がりを見る」で、編集欄と入れ替えて見られます。許可のあるブラウザーでは、画像を本文にコピー＆ペースト（またはドラッグ）で貼れます。貼った画像は `画像-<プレイヤー>-<番号>` という名前で一時置き場に入り、保存するまでは許可のある人にしか見えません。保存しなければ 1 日で消えます。保存したあとでも、どのページでも使われなくなってから 1 日たつと消えます（今のページの本文だけを見るので、編集記録で古い版に戻しても、消えた画像は出ません。プラグインやゲームから入れた画像は消しません）。大きい画像はブラウザー側で縮小してから送り、1 人 1 時間 60 枚・一時置き場は 1 人 20 枚までに抑えます。一時置き場の場所は `image-inbox-dir` で変えられます（容量に余裕のある HDD がおすすめ）。

画像は、編集欄にドラッグするか、貼り付け（Ctrl+V）、または右クリック →「🖼 画像を貼る」でパソコンのファイルを選んで入れます（ゲームから URL で入れる仕組みは、やめました）。編集欄の画像を左右にドラッグすると、大きさ（`![説明|200](...)`）が変わります。保存すると、使った画像が `/files/<ページ名>/<名前>.png` に保存されます。

ページの「編集記録」で、誰がいつ編集したかを見られます。AI は `GET /api/human-edits?root=<階層>` で人の編集を見つけ、プラグインの `wiki/*.md` に取り込みます（指示書に手順があります）。

## Minecraft の絵文字

本文に `:diamond:` のように書くと、Minecraft のアイテム・ブロックの画像が文字の大きさで表示されます（名前は Material の ID の小文字）。使える名前は `/emoji` で一覧できます。

画像はリポジトリには含めません。初回起動時に Mojang の公式配布元からサーバーと同じバージョンのクライアント jar を取得し、`item` と `block` の画像だけを `plugins/PlugWiki/textures/<バージョン>/` に取り出します（jar は消します）。取得は裏で行うので起動は遅くならず、2 回目以降はダウンロードしません。`config.yml` の `mc-emoji: false` で無効にできます。

### リソースパックのアイテム

サーバーのリソースパックにあるアイテム（`assets/<名前空間>/items/<ID>.json`、`item_model` で使うもの）も絵文字にできます。書き方は `:名前空間.ID:` です（`casino:chips/red` → `:casino.chips.red:`）。
見た目を `custom_model_data` の文字で分けているアイテムは、分けた先ごとに `:名前空間.ID.文字:` でも使えます（名札の `app_chat` → `:minecraft.name_tag.app_chat:`）。ゲームのアイテムを上書きしたものでも使えます。

- プラグインが PlugWiki に配ってもらっている **zip**（`putDownload`。「zip の配布」）を読みます。リソースパックを配るプラグイン（ResourcePackFlow など）を入れておけば、設定は要りません。中継のサーバーから配った zip も、メインの Wiki が読みます
- zip が届いたとき・差し替えられたとき・配るのをやめたときに、自動で読み直します。同じアイテムが複数の zip にあるときは、名前（`サーバー ID/プラグイン名/ファイル名.zip`）の順で先のものを使います
- PlugWiki は zip を**読むだけ**で、何も書き込みません。描いた絵は `plugins/PlugWiki/pack-emoji/` に保存します
- 裏で名前の一覧を作り、全部の絵を用意します（Web サーバーの起動は待たせません）。描いた絵は保存して次からはそれを使うので、2 回目からはほとんど時間がかかりません。zip が変わったときだけ描き直します
- 以前の `resource-pack-dirs`（独立サーバーは `PLUGWIKI_RESOURCE_PACKS`）のフォルダーは読まなくなりました。設定に残っていても無視します
- 用意が済むと、全部の絵文字を名前空間ごとに表で並べたページ「リソースパックの絵文字」を自動で作ります（パックが変わると作り直します。編集はできません）。描けなかったアイテムもそのページの最後に並びます
- 複数のモデルを重ねるもの（`composite`）は重ねて描き、条件で変わるもの（`select` など）はインベントリでの見た目かふだんの見た目を描きます
- 立体のモデル（`elements`）は、インベントリと同じ向き（`display.gui`）で描きます
- `minecraft` の名前空間のアイテムはゲームの絵文字のまま（パックで変えない）です。古い形式（`custom_model_data` の `overrides`）には対応していません

## インベントリ（GUI）

```` ```inventory ```` のブロックで、チェスト（1〜6 段）・作業台・ホッパー・ディスペンサー／ドロッパー・醸造台・金床（名前の欄に文字を入れられる）の画面を、マイクラと同じ見た目で表示できます。マスの左上に番号を付け、GUI のすぐ下の番号付きリストに説明を書くと、番号と説明が結び付きます。番号のマスは番号ごとの色の枠で囲まれ、並んだ同じ番号は（間の空きマスも含めて）1 つの枠になります。マスに `-> 画面` と書くと、押したときに別の GUI（またはページ）へ移るので、何枚も続くメニューも表せます（書き方は Wiki の「記法ガイド」）。画像は作らず HTML で描くので、軽く、どの大きさでもくっきり表示されます。

## 部品（`#part`）

プラグインが最新に保つ部分（GUI の絵、はじめの値・値段の表、画像など）を「部品」として送り、人が書くページに `#part(SmartChat/設定画面)` の 1 行で差し込めます。部品は Web では編集できず、いつもプラグインの内容になります。周りの文章は人が自由に直せるので、「事実は部品、文章は人」と分けられます。

- 部品のページ名は `<階層>/_parts/<名前>`（`_` を含むので一覧に出ず、Web では編集できない）。PlugWikiClient の `putPart(名前, 概要, 本文)` か、jar の `wiki/_parts/名前.md`（先頭に `---` / `summary: 概要` / `---`）で送る（どちらもいつも置き換える）
- 概要は必須の一言で、編集画面の右クリック →「＋ 入れる」→「🧩 部品…」の一覧に出る。一覧はプラグイン（ページ名の先頭の階層）ごとに自動で分ける
- `#part(名前)` だけなら、そのページから上の階層へ順に `_parts/名前` を探す。`#part(階層/名前)` なら `階層/_parts/名前`
- 差し込みは Markdown を読む前に行うので、部品の GUI のすぐ下にページ側で番号付きリストを書くと、番号の説明になる
- ページ一覧（`/list`）の下に、部品ごとに「使っているページ」を並べる。どのページからも使われていない部品は赤く出るので、すぐ気づける（編集画面の部品の窓にも、使っているページを出す）

## コマンド一覧・レシピ一覧

- **コマンド一覧**（`/commands`）: 各プラグインが `commands/プラグイン名/コマンド名` に作ったコマンドのページを、プラグインごとの表にまとめて自動で作ります。1 ページに `/shop` と `/shop ~` のサブコマンドをまとめ、長くなれば下に分けます（下に分けたページは一覧に出ません）。表には、ページのタイトル（コマンドの書き方）と、タイトルのすぐ下の 1 段落目（短い説明）が載ります。どのコマンドを載せ、どう説明するかはプラグインが決めます。PlugWikiClient なら jar の `wiki/commands/shop.md` に置くだけです
- **レシピ一覧**（`/recipes`、Paper のみ）: プラグインが足した作業台のレシピ（名前空間が `minecraft` 以外）を、作業台の GUI で並べたページを自動で作ります。独自モデル（`item_model`）のアイテムはリソースパックの絵文字で表示します。かまどなどのレシピとバニラのレシピは載せません。config.yml の `recipe-list: false` で止められます。複数のサーバーがあるときは、優先度（`priority`）の大きいサーバーのレシピが載ります（同じなら、メインのサーバー、中継どうしなら最後に送ったサーバー）

## HTTP API

書き込みには `config.yml` の `api-key` が必要です（初回起動時に自動で作成されます）。

| メソッド | パス | 内容 |
|:--|:--|:--|
| GET | `/api/pages` | ページ一覧（JSON） |
| GET | `/api/pages/{ページ名}` | 本文（Markdown） |
| PUT | `/api/pages/{ページ名}` | 作成・上書き（本文を Markdown で送る）。作成は 201、上書きは 204 |
| DELETE | `/api/pages/{ページ名}` | 削除 |
| GET | `/api/files` | 画像の一覧（JSON） |
| GET | `/api/emoji` | 使える絵文字の名前（JSON: `ready` / `version` / `names`、リソースパックのアイテムは `packNames`） |
| PUT | `/api/files/{ファイル名}` | 画像を送る（png / jpg / gif / webp、1 枚 5 MB まで） |
| DELETE | `/api/files/{ファイル名}` | 画像を削除 |
| GET | `/dl/{サーバー ID}/{プラグイン名}/{ファイル名}.zip?t=...` | 配布している zip のダウンロード（`downloadUrl` の一時的な URL。キー不要。同じ IP・同じ zip の回数の制限あり） |
| GET | `/api/downloads/events?server=&after=` | プレイヤー用の URL で落とされた知らせ（要キー。中継のサーバーが問い合わせる） |
| GET | `/api/downloads/github` | GitHub の状態と、zip ごとにどこから配っているか（要キー。中継のサーバーの `/plugwiki downloads`） |
| POST | `/api/downloads/github/sync` | GitHub を今すぐ確かめて、古いものを上げ直す（要キー。JSON `lines`） |
| GET | `/api/downloads` | 配布している zip の一覧（要キー。JSON `server` / `name` / `url` / `sha1` / `size` / `updatedAt`） |
| GET | `/api/admin/status` | 独立サーバーの状態（要キー。JSON `ok` / `lines`。Paper / Velocity の中の Wiki では 404） |
| POST | `/api/admin/{reload\|restart\|update\|rollback}` | 独立サーバーの読み直し・起動し直し・更新・巻き戻し（要キー。できないときは 409 と理由） |
| PUT | `/api/downloads/{サーバー ID}/{プラグイン名}/{ファイル名}.zip` | zip を置く・入れ替える（要キー。本文に zip をそのまま送る。応答は上と同じ形の JSON） |
| DELETE | `/api/downloads/{サーバー ID}/{プラグイン名}/{ファイル名}.zip` | 配布をやめる（要キー） |
| GET | `/download/PlugWiki.jar` | PlugWiki 本体の jar（Paper で動いているときだけ。連携するプラグインのテストサーバー用） |
| GET | `/download/PlugWikiClient.java` | 各プラグインにコピーする送信用のソース |
| GET | `/api/human-edits?root=<階層>` | 人が編集して、プラグインがまだ取り込んでいない説明ページ |
| GET | `/api/history/<ページ名>` | ページの編集記録 |
| GET | `/api/ai-guide/version` | 指示書と PlugWikiClient.java の今の版（AI が手元の指示書が最新か確かめる） |
| GET | `/download/plugwiki-api.jar` | 他プラグイン用の API の jar |
| GET | `/ai` | AI に貼る案内文（コピーボタン付き）。AI はこの文に従って、下の全文を curl で取る |
| GET | `/ai-guide.md` | AI 向けの連携ガイドの全文（いつも最新。ブラウザでもそのまま読める） |
| GET | `/download/ai-guide.md` | 案内文＋取得できないとき用の現在版（URL を読めない AI に添付する） |

AI に貼る文には、Wiki に届かないとき用に GitHub の共通版（`raw.githubusercontent.com/a-server-dev/PlugWiki/<版>/plugwiki-core/src/main/resources/plugwiki/ai-guide.md`）も書かれます。リリース版の jar はタグ `v<version>`、開発版（`-SNAPSHOT`）は `master` を指すので、リリースするときは `gradle.properties` の `version` とタグを合わせてください。

画像は `plugins/PlugWiki/files` に保存され、`/files/{ファイル名}` で配信されます。ページには `![説明](/files/サッカー/ball.png)` と書いて貼ります。SVG はスクリプトを含められるため受け付けません。

```
curl -X PUT -H "Authorization: Bearer <api-key>" -H "Content-Type: text/markdown; charset=utf-8" --data-binary @weapons.md http://localhost:8080/api/pages/shop/weapons
```

Windows の curl は、コマンドラインに直接書いた日本語を Shift_JIS で送ってしまいます。本文はファイルに保存して `--data-binary @ファイル` で送ってください。

## コマンド

| コマンド | 権限 | 内容 |
|:--|:--|:--|
| `/plugwiki`（`/wiki`） | 誰でも | Wiki の URL をクリックできる形で表示 |
| `/plugwiki status` | `plugwiki.admin` | 起動状態とページ数 |
| `/plugwiki remote <status\|reload\|restart\|update\|rollback>` | `plugwiki.admin` | メインの Wiki が独立サーバーなら、その状態を見る・読み直す・起動し直す・最新のリリースに替える・1 つ前に戻す（「マイクラから管理する」） |
| `/plugwiki downloads` | `plugwiki.admin` | 配っている zip（サーバーとプラグインごとに、名前・大きさ・SHA-1・更新日時）と、どこから配っているか（GitHub かこの Wiki か）。同じ server-id のサーバーが 2 つあれば知らせる。クリックでダウンロードできる |
| `/plugwiki downloads sync` | `plugwiki.admin` | GitHub が最新か今すぐ確かめて、古いものを上げ直す（「GitHub から配る」） |
| `/plugwiki reload` | `plugwiki.admin` | config.yml を読み直して再起動 |
| `/plugwiki login`（前の名前の `/plugwiki edit` と、`/plugwiki image` も同じ） | `plugwiki.edit`（初期値: 全員） | Web で編集できるようにするリンクを出す。開いたブラウザーでは 7 日間、保存がそのまま自分の名前で反映され、画像もコピー＆ペーストで貼れる |
| `/plugwiki logout <プレイヤー>` | `plugwiki.admin` | その人の Web で編集する許可を、どのブラウザーの分もすべてやめる |
| `/plugwiki revert <プレイヤー> [時間] [confirm]` | `plugwiki.admin` | その人が Web で書いた編集（時間を省くと 24 時間以内）をまとめて戻す。`confirm` なしは、戻す・消す・そのままのページの一覧を見せるだけ |

### Web での管理者

`/plugwiki login` のリンクを出すとき、その人が `plugwiki.admin` を持っていれば、リンクに「管理者」の印が付きます（チャットの文の頭に【管理者】と出ます）。リンクを開いたブラウザーは、Web でも管理者として扱われます（「編集の許可」の画面に出ます）。

- 独立サーバーの Wiki はゲームの権限を知らないので、中継のサーバーが API キーを付けて「この人は管理者」と伝えます。ゲームの権限は、LuckPerms でも OP でもかまいません。
- 権限を外した人は、次にリンクを出したときから管理者ではなくなります。今のブラウザーの分は `/plugwiki logout <プレイヤー>` で切れます。
- つながるサーバーがないときの予備として、独立サーバーの `PLUGWIKI_ADMINS`（`,` 区切りのプレイヤー名）に書いた人は、いつも管理者です。
- 今はまだ、管理者だけができる Web の操作はありません。これから足すボタンなどで使います。

荒らしにページを何枚も書き換えられたときは、`/plugwiki revert <プレイヤー>` で何が戻るかを確かめてから、`confirm` を付けて実行します。その人の後に誰も書いていないページは、その人が編集する前の版に戻ります。その人が作ったページは消えます。その人の後に別の人やプラグインが書き換えたページは戻さないので、編集記録から手で戻してください。戻した操作も編集記録に残ります。

Velocity 版では、バックエンドの Paper 版と区別するために `/vwiki`、`/vwiki status`、`/vwiki downloads`、`/vwiki reload`、`/vwiki login`、`/vwiki revert`、`/vwiki logout` などです（権限は同じ `plugwiki.admin`）。

## 公開するとき

- ポート 8080 を外部に開けるか、nginx や Cloudflare Tunnel を前に置いて HTTPS にしてください
- 外から見た URL を `public-url` に設定すると、`/plugwiki` や API が返すリンクがその URL になります
- **家の中から入る人には `local-url`**：家庭用ルーターは、家の中から自分の外向きの URL（`public-url`）に入れないことが多く、サーバー主などがリソースパックを落とせなかったり、Wiki のリンクを開けなかったりします。Paper／Velocity の config.yml に `local-url: "http://192.168.1.10:8080"`（家の中から見た Wiki の住所）を書くと、接続元が家の中（127.x・192.168.x・10.x など）のプレイヤーにだけ、リソースパック（`downloadUrl` にプレイヤーを渡したもの）と `/wiki`・`/wiki login` のリンクをこちらで渡します。Velocity を通すなら、転送（forwarding）でプレイヤーの住所が Paper に届いている必要があります
- `api-key` は他人に教えないでください
