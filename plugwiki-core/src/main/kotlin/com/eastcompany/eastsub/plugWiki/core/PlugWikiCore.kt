package com.eastcompany.eastsub.plugWiki.core

import com.eastcompany.eastsub.plugWiki.api.PageInfo
import com.eastcompany.eastsub.plugWiki.api.PlugWikiApi
import org.slf4j.Logger
import java.time.Instant

/**
 * Wiki 本体。Paper / Velocity / 単体起動のどこからでも同じように使う。
 * プラットフォーム側は [start] / [stop] / [reconfigure] を呼ぶだけ。
 */
class PlugWikiCore(config: WikiConfig, internal val log: Logger) : PlugWikiApi {

    @Volatile
    var config: WikiConfig = config
        private set

    @Volatile
    private var store = PageStore(config.pagesDir)

    @Volatile
    private var metas = PageMetaStore(config.pagesDir)

    /** ページの前の版（編集記録から見る・戻す） */
    private var revisions = RevisionStore(config.pagesDir)

    /** ページの中身と編集記録を一緒に書き換えるための鍵 */
    private val writeLock = Any()

    /** プラグインが書いたページとファイルを、どのサーバー（優先度）が書いたか */
    @Volatile
    private var owners = newOwners(config)

    /** このサーバーのプラグインとして書くときの名乗り */
    internal val localWriter: Owners.Writer get() = Owners.Writer(config.serverId, config.priority, local = true)

    /** 優先度の低いサーバーの書き込みを見送ったことをログに出したもの（同じもので何度も出さない） */
    private val loggedSkips: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @Volatile
    private var renderer = newRenderer(config)

    @Volatile
    private var files = newFileStore(config)

    @Volatile
    private var inbox = newInbox(config)

    @Volatile
    private var downloads = newDownloads(config)

    /** URL から画像を取る（テストでは LAN のアドレスも許す） */

    private var server: WikiServer? = null
    private var menuSync: AtwikiMenuSync? = null

    @Volatile
    private var textures: McTextures? = null

    internal fun textures(): McTextures? = textures

    /** リソースパックのアイテムの絵文字（プラグインが配っている zip から作る） */
    @Volatile
    private var packEmoji: ResourcePackEmoji? = null

    internal fun packEmoji(): ResourcePackEmoji? = packEmoji

    @Synchronized
    fun start() {
        if (config.mcEmoji) {
            textures = McTextures(config.resolvedTexturesDir, config.minecraftVersion, log).also { it.start() }
        }
        packEmoji = ResourcePackEmoji({ downloads.list().mapNotNull { downloads.file(it.name) } }, config.resolvedPackEmojiDir, log, { textures }, ::publishPackEmojiPage)
            .also { it.start() }
        if (store.isEmpty()) {
            DefaultPages.install(store)
            log.info("初期ページを {} に作成しました", store.root)
        }
        publishGuides()
        publishCommandList()
        try {
            server = WikiServer(this).also { it.start() }
            webFailed = false
            log.info("PlugWiki を起動しました: {}/", config.baseUrl)
        } catch (e: Exception) {
            server = null
            webFailed = true
            log.error("Web サーバーを起動できませんでした（{}:{}）。ポートが使用中でないか確認してください。" +
                "ほかのサーバーが Wiki を置いているなら、このサーバーは mode: relay にします。それまで zip は配りません", config.host, config.port, e)
        }
        github = newGitHub(config)?.also { it.start() }
        unusedImages = UnusedImages({ files }, { store.list().asSequence().mapNotNull { store.read(it.path) } }, config.pagesDir, log)
            .also { it.start() }
        if (config.atwikiMenuUrl.isNotBlank()) {
            menuSync = AtwikiMenuSync(config.atwikiMenuUrl, config.atwikiMenuIntervalMinutes, store, log).also { it.start() }
        }
    }

    @Synchronized
    fun stop() {
        github?.stop()
        github = null
        unusedImages?.stop()
        unusedImages = null
        menuSync?.stop()
        menuSync = null
        textures?.stop()
        textures = null
        packEmoji?.stop()
        packEmoji = null
        server?.stop()
        server = null
        apps.shutdown()
    }

    /** 設定を読み直して Web サーバーを再起動する */
    @Synchronized
    fun reconfigure(newConfig: WikiConfig) {
        stop()
        config = newConfig
        store = PageStore(newConfig.pagesDir)
        metas = PageMetaStore(newConfig.pagesDir)
        revisions = RevisionStore(newConfig.pagesDir)
        renderer = newRenderer(newConfig)
        files = newFileStore(newConfig)
        inbox = newInbox(newConfig)
        downloads = newDownloads(newConfig)
        owners = newOwners(newConfig)
        start()
    }

    val isRunning: Boolean get() = server != null

    /** 使われていない貼った画像の片付け（start で動かす） */
    @Volatile
    private var unusedImages: UnusedImages? = null

    /** 独立サーバーとして動くときの管理（`/api/admin/...`）。Paper / Velocity の中では null */
    @Volatile
    var remoteAdmin: RemoteAdmin? = null

    // ---- PlugWikiApi ----

    override fun getPage(path: String): String? = PagePaths.normalize(path)?.let { store.read(it) }

    /** プラグインがデータから作るページ（送るたびに丸ごと置き換わる） */
    override fun putPage(path: String, markdown: String) {
        write(path, markdown, Source.LIVE, null, writer = localWriter)
    }

    /**
     * 記法ガイドと開発者向けのページを、この版の内容にする（説明ページと同じ扱いで、人が Web で直していれば上書きしない）。
     * 前の版は最初の起動で作るだけで記録を付けていなかったので、記録に人の編集があれば、人の編集として扱い直す
     */
    private fun publishGuides() {
        for ((path, text) in DefaultPages.guides()) {
            try {
                val m = metas.get(path)
                if (m != null && m.kind != Source.RESOURCE && m.humanEdit == null) {
                    m.history.lastOrNull { it.source == Source.HUMAN }?.let { last ->
                        metas.update(path) { it.copy(kind = Source.RESOURCE, humanEdit = PageMeta.HumanEdit(last.by ?: "不明", MergeMark.truncate(last.at))) }
                    }
                }
                write(path, text, Source.RESOURCE, null)
            } catch (e: Exception) {
                log.warn("「{}」を最新にできませんでした", path, e)
            }
        }
    }

    /** 一覧ページを自動で作るページ（`commands`）の中身が変わったら、作り直す */
    private fun afterChange(path: String) {
        if (CommandList.isCommandPage(path)) publishCommandList()
    }

    /** コマンド一覧のページを作る（中身が変わったときだけ書く） */
    internal fun publishCommandList() {
        try {
            val entries = store.list().map { it.path }.filter(CommandList::isCommandPage)
                .mapNotNull { p -> store.read(p)?.let { CommandList.entry(p, it) } }
            val md = CommandList.page(entries) { store.find(it) != null }
            if (store.read(CommandList.PAGE) == md) return
            write(CommandList.PAGE, md, Source.LIVE, null)
        } catch (e: Exception) {
            log.warn("コマンド一覧のページを作れませんでした", e)
        }
    }

    /** プラグインに同梱した説明ページ（人の編集があればそちらを優先） */
    override fun publishPage(path: String, markdown: String) {
        write(path, markdown, Source.RESOURCE, null, writer = localWriter)
    }

    override fun deletePage(path: String): Boolean = deletePage(path, localWriter)

    /**
     * @param writer 消したプラグインのサーバー。優先度の高いサーバーが書いたページは消さない。
     *   null は人（Web や管理のコマンド）で、いつでも消せる
     */
    internal fun deletePage(path: String, writer: Owners.Writer?): Boolean = PagePaths.normalize(path)?.let { p ->
        val owner = writer?.let { owners.blocker(Owners.page(p), it) }
        if (owner != null) return skipLower(p, owner, writer)
        synchronized(writeLock) { store.delete(p).also { if (it) { metas.remove(p); revisions.removeAll(p) } } }
            .also { owners.release(Owners.page(p)); if (it) afterChange(p) }
    } ?: false

    /** 優先度の低いサーバーからの書き込みを見送る */
    private fun skipLower(what: String, owner: Owners.Writer, writer: Owners.Writer): Boolean {
        if (loggedSkips.add("$what|${writer.server}")) {
            log.info(
                "「{}」は優先度の高いサーバー {}（{}）のプラグインが書いているので、{}（{}）から届いた内容は反映しません",
                what, owner.server, owner.priority, writer.server, writer.priority,
            )
        }
        return false
    }

    override fun listPages(): List<PageInfo> =
        store.list()
            .filterNot { PagePaths.isSpecial(it.path) }
            .map { PageInfo(it.path, titleOf(it.path, store.read(it.path)), it.lastModified) }

    override fun pageUrl(path: String): String = config.baseUrl + PagePaths.urlPath(PagePaths.require(path))

    override fun putFile(path: String, data: ByteArray) {
        putFile(path, data, localWriter)
    }

    override fun deleteFile(path: String): Boolean = deleteFile(path, localWriter)

    /** @return 書いたか（優先度の高いサーバーが書いたファイルなら書かない）。[writer] が null なら人で、いつでも書ける */
    internal fun putFile(path: String, data: ByteArray, writer: Owners.Writer?): Boolean {
        val key = Owners.file(files.normalize(path) ?: path)
        if (writer != null) owners.blocker(key, writer)?.let { return skipLower(path, it, writer) }
        files.write(path, data)
        if (writer != null) owners.claim(key, writer)
        return true
    }

    internal fun deleteFile(path: String, writer: Owners.Writer?): Boolean {
        val key = Owners.file(files.normalize(path) ?: path)
        if (writer != null) owners.blocker(key, writer)?.let { return skipLower(path, it, writer) }
        return files.delete(path).also { owners.release(key) }
    }

    override fun listFiles(): List<String> = files.list().map { it.path }

    override fun fileUrl(path: String): String =
        config.baseUrl + PagePaths.fileUrlPath(files.normalize(path) ?: throw IllegalArgumentException("不正なファイル名です: $path"))

    internal fun fileStore(): FileStore = files

    // ---- 配布する zip ----

    /** このプロセスの印（同じ server-id のサーバーが 2 つあるのを見つけるため。起動のたびに変わる） */
    internal val instanceId: String = java.util.UUID.randomUUID().toString()

    /**
     * Web サーバーを起動しようとして失敗した（ポートが使用中など）。そのあいだは zip を配らない
     * （URL を渡すと、同じポートで答えている別の Wiki に行って 404 になる）
     */
    @Volatile
    internal var webFailed = false

    private fun checkServing() =
        check(!webFailed) { "PlugWiki の Web サーバーが起動していないので、zip を配れません（${config.host}:${config.port} が使用中など）" }

    override fun putDownload(name: String, file: java.nio.file.Path): com.eastcompany.eastsub.plugWiki.api.DownloadInfo {
        require(DownloadStore.validApiName(name)) { DownloadStore.NAME_RULE + ": " + name }
        checkServing()
        noteServer(config.serverId, instanceId)
        val full = config.serverId + "/" + name
        return java.nio.file.Files.newInputStream(file).use { info(downloads.put(full, it)) }.also { github?.changed(full); packEmoji?.refresh() }
    }

    /** HTTP で届いた zip を置く（中継モードのサーバーから。[fullName] は `サーバー ID/プラグイン名/ファイル名.zip`） */
    internal fun putDownloadFrom(fullName: String, input: java.io.InputStream, instance: String?): com.eastcompany.eastsub.plugWiki.api.DownloadInfo {
        require(DownloadStore.validName(fullName)) { DownloadStore.NAME_RULE + ": " + fullName }
        if (instance != null) noteServer(fullName.substringBefore('/'), instance)
        return info(downloads.put(fullName, input)).also { github?.changed(fullName); packEmoji?.refresh() }
    }

    override fun getDownload(name: String): com.eastcompany.eastsub.plugWiki.api.DownloadInfo? =
        if (DownloadStore.validApiName(name) && !webFailed) downloads.get(config.serverId + "/" + name)?.let(::info) else null

    override fun deleteDownload(name: String): Boolean =
        DownloadStore.validApiName(name) && deleteDownloadFull(config.serverId + "/" + name)

    override fun downloadUrl(name: String, maxUses: Int, validFor: java.time.Duration): String? = downloadUrl(name, maxUses, validFor, null)

    override fun downloadUrl(name: String, maxUses: Int, validFor: java.time.Duration, player: java.util.UUID?): String? {
        require(DownloadStore.validApiName(name)) { DownloadStore.NAME_RULE + ": " + name }
        if (webFailed) return null
        return signedDownloadUrl(config.serverId + "/" + name, maxUses, validFor, player)
    }

    /** 一時的な URL（[fullName] は `サーバー ID/プラグイン名/ファイル名.zip`） */
    internal fun signedDownloadUrl(fullName: String, maxUses: Int, validFor: java.time.Duration, player: java.util.UUID? = null): String {
        val path = downloads.get(fullName)?.let { DownloadStore.urlPath(fullName, it.sha1) } ?: (DownloadStore.PREFIX + fullName)
        return DownloadToken.append(config.baseUrl + path, DownloadToken.create(config.apiKey, fullName, maxUses, validFor, player))
    }

    // ---- 落とされた知らせ ----

    internal val downloadEvents = DownloadEvents()
    private val downloadListeners = java.util.concurrent.CopyOnWriteArrayList<java.util.function.Consumer<com.eastcompany.eastsub.plugWiki.api.DownloadEvent>>()
    private val notifier: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "PlugWiki-download-events").apply { isDaemon = true } }
    }

    override fun addDownloadListener(listener: java.util.function.Consumer<com.eastcompany.eastsub.plugWiki.api.DownloadEvent>) {
        downloadListeners.addIfAbsent(listener)
    }

    override fun removeDownloadListener(listener: java.util.function.Consumer<com.eastcompany.eastsub.plugWiki.api.DownloadEvent>) {
        downloadListeners.remove(listener)
    }

    /** /dl/ でプレイヤーの URL から送り終えた（切れた）。このサーバーの zip なら、同じプロセスのプラグインにすぐ知らせる */
    internal fun recordDownload(fullName: String, player: java.util.UUID, sha1: String, completed: Boolean, bytes: Long) {
        val e = com.eastcompany.eastsub.plugWiki.api.DownloadEvent(
            fullName.substringBefore('/'), fullName.substringAfter('/'), player, sha1, completed, bytes, java.time.Instant.now(),
        )
        downloadEvents.add(e)
        if (e.server == config.serverId && downloadListeners.isNotEmpty()) {
            notifier.execute {
                for (l in downloadListeners) runCatching { l.accept(e) }.onFailure { log.warn("ダウンロードの知らせを受けたプラグインでエラー", it) }
            }
        }
    }

    /** `サーバー ID/プラグイン名/ファイル名.zip` で消す（中継モードのサーバーから） */
    internal fun deleteDownloadFull(fullName: String): Boolean = downloads.delete(fullName).also { if (it) { github?.deleted(fullName); packEmoji?.refresh() } }

    // ---- GitHub に上げて、そこから配る ----

    @Volatile
    private var github: GitHubMirror? = null

    private fun newGitHub(c: WikiConfig): GitHubMirror? {
        if (c.githubRepo.isBlank()) return null
        if (!WikiConfig.GITHUB_REPO.matches(c.githubRepo)) {
            log.error("github-repo「{}」は owner/name の形で書いてください。GitHub には上げません", c.githubRepo)
            return null
        }
        if (c.githubToken.isBlank()) {
            log.error("github-token がありません。GitHub には上げません")
            return null
        }
        log.info("配る zip を GitHub（{} のリリース plugwiki-{}）にも上げて、そこから配ります", c.githubRepo, c.hostId)
        return GitHubMirror(c.githubRepo, c.githubToken, c.hostId, c.githubKeep.coerceIn(1, 20), c.githubCheckHours.coerceIn(1, 24 * 7), { downloads }, log)
    }

    /** 今の版が GitHub にあれば、プレイヤーを送る先（数分だけ使える URL）。通信するので、メインスレッドでは呼ばない */
    internal fun githubRedirect(fullName: String, sha1: String): String? = github?.redirectUrl(fullName, sha1)

    /** どこから配っているか（GitHub を使っていなければ null） */
    internal fun githubState(fullName: String, sha1: String): GitHubMirror.State? = github?.state(fullName, sha1)

    /** `/plugwiki downloads sync`。GitHub を使っていなければ、そう返す */
    internal fun githubSync(): List<String> {
        val g = github ?: return listOf("GitHub には上げていません（config.yml の github-repo と github-token を書くと使えます）")
        return try {
            g.syncNow()
        } catch (e: Exception) {
            listOf("GitHub を確かめられませんでした: " + (g.lastError ?: (e.cause ?: e).toString()))
        }
    }

    /** `/plugwiki downloads` の頭に出す、GitHub の状態の 1 行（使っていなければ null） */
    internal fun githubSummary(): String? = github?.let { g ->
        val time = java.time.format.DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(java.time.ZoneId.systemDefault())
        "GitHub: ${config.githubRepo} のリリース ${g.tag}" + (g.lastCheck?.let { "（${time.format(it)} に確かめました）" } ?: "") +
            (g.lastError?.let { " ⚠ $it" } ?: "")
    }

    override fun listDownloads(): List<com.eastcompany.eastsub.plugWiki.api.DownloadInfo> = downloads.list().map(::info)

    internal fun downloadStore(): DownloadStore = downloads

    private fun info(e: DownloadStore.Entry) = com.eastcompany.eastsub.plugWiki.api.DownloadInfo(
        e.name.substringBefore('/'), e.name.substringAfter('/'),
        config.baseUrl + DownloadStore.urlPath(e.name, e.sha1), e.sha1, e.size, e.updatedAt,
    )

    /** server-id → (今の印, 1 つ前の印)。印が前のものに戻ったら、同じ ID のサーバーが 2 つある（再起動なら戻らない） */
    private val serverInstances = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String?>>()
    private val warnedServers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal fun noteServer(serverId: String, instance: String) {
        val prev = serverInstances[serverId]
        when {
            prev == null -> serverInstances[serverId] = instance to null
            prev.first == instance -> {}
            prev.second == instance -> {
                serverInstances[serverId] = instance to prev.first
                if (warnedServers.add(serverId)) {
                    log.warn("server-id が「{}」のサーバーが 2 つあるようです。配る zip が上書きし合うので、片方の config.yml の server-id を変えてください", serverId)
                }
            }
            else -> serverInstances[serverId] = instance to prev.first
        }
    }

    /** 同じ server-id のサーバーが 2 つあると分かった ID */
    internal fun duplicateServerIds(): Set<String> = warnedServers.toSet()

    internal fun inbox(): ImageInbox = inbox

    /** Web で編集してよい人（ゲーム内の `/plugwiki login` で出すリンクで許可する。許可は再起動しても続く） */
    internal val editAccess = EditAccess(
        java.time.Duration.ofDays(config.editSessionDays.coerceIn(1, 365).toLong()),
        config.pagesDir.toAbsolutePath().normalize().resolve(".plugwiki").resolve("sessions.json"),
    )

    // ---- 画像の一時置き場 ----

    data class ImageResult(val ok: Boolean, val message: String, val url: String? = null)

    /**
     * ゲーム内の `/plugwiki login`（`/plugwiki image` も同じ）。開くとそのブラウザーで Web から編集できるようになるリンクを作る。
     * リンクは 1 回だけ使え、すぐ切れる
     */
    fun issueEditLink(by: String, admin: Boolean = false, uuid: java.util.UUID? = null): ImageResult = try {
        // Web サーバーが無いと、リンクは同じポートで答えている別の Wiki に行って「使えません」になる
        check(!webFailed) {
            "Wiki の Web サーバーが起動していないので、編集のリンクを出せません（${config.host}:${config.port} が使用中など）。管理者に知らせてください"
        }
        val token = editAccess.issue(by, admin, uuid)
        ImageResult(
            true,
            (if (admin) "【管理者】" else "") +
            "このリンクを開くと、そのブラウザーで ${editAccess.sessionLabel}、Wiki を編集できます（保存するとすぐ反映され、$by の名前が残ります。画像も貼れます）" +
                "。リンクは ${editAccess.tokenMinutes} 分以内に 1 回だけ使えます。人に渡さないでください",
            config.baseUrl + EditAccess.TOKEN_PREFIX + token,
        )
    } catch (e: IllegalStateException) {
        ImageResult(false, e.message ?: "リンクを作れませんでした")
    }

    /** 管理者の `/plugwiki logout <プレイヤー>`。その人の Web で編集する許可を全部やめる */
    fun logoutPlayer(player: String): ImageResult {
        val n = editAccess.revokePlayer(player)
        return ImageResult(true, if (n == 0) "$player の許可はありませんでした" else "$player の許可を $n 件やめました（どのブラウザーからも編集できなくなりました）")
    }

    /**
     * 編集画面に貼った画像を一時置き場に入れる。保存しなければ [PASTE_LIFE] で消える。
     * @throws IllegalArgumentException 画像でない・大きすぎる・多すぎる（メッセージは利用者向け）
     */
    internal fun pasteImage(data: ByteArray, player: String, now: Instant = Instant.now()): ImageInbox.Entry {
        editAccess.countPaste(player, now)
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        // 名前に貼った人を入れる（画像-<プレイヤー>-<番号>）。使われなくなったら UnusedImages が 1 日で消す
        val who = player.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(32).ifEmpty { "someone" }
        return inbox.add(data, player, "${UnusedImages.PREFIX}$who-$id", ImageInbox.PASTED, now, PASTE_LIFE)
    }

    /** 貼った画像を保存せずに置いておける時間（書くのに時間がかかっても消えないよう、長めにする） */
    private val PASTE_LIFE: java.time.Duration = java.time.Duration.ofDays(1)

    /** 本文で使っている一時画像のうち、置き場に無いもの（無ければ null） */
    internal fun missingInboxImage(text: String): String? = ImageInbox.REFERENCE.findAll(text)
        .map { m -> runCatching { java.net.URLDecoder.decode(m.groupValues[1].replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(m.groupValues[1]) }
        .firstOrNull { inbox.get(it) == null }

    /**
     * 本文の中の一時画像（/inbox/...）を、ページのファイル（/files/<ページ名>/<名前>.png）として本保存し、リンクを書き換える。
     * 期限切れで消えている画像があればエラーにする。
     */
    private fun promoteInboxImages(path: String, text: String): Result<String> {
        val replacements = mutableMapOf<String, String>()
        for (m in ImageInbox.REFERENCE.findAll(text)) {
            val encoded = m.groupValues[1]
            if (encoded in replacements) continue
            val key = runCatching { java.net.URLDecoder.decode(encoded.replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(encoded)
            val entry = inbox.get(key)
                ?: return Result.failure(IllegalStateException("本文で使っている一時画像「$key」が消えています（期限切れ）。画像を貼り直してから保存してください"))
            val data = inbox.read(entry) ?: return Result.failure(IllegalStateException("一時画像「$key」を読めません"))
            // 同じ名前の別の画像がページにあれば、番号を付けて分ける
            var target = "$path/${entry.name}.${entry.ext}"
            var n = 2
            while (files.read(target)?.contentEquals(data) == false) target = "$path/${entry.name}_${n++}.${entry.ext}"
            files.write(target, data)
            replacements[encoded] = PagePaths.fileUrlPath(target)
        }
        if (replacements.isEmpty()) return Result.success(text)
        return Result.success(ImageInbox.REFERENCE.replace(text) { m -> replacements[m.groupValues[1]] ?: m.value })
    }

    // ---- 編集記録 ----

    /** 書き込んだか、人の編集を優先して書き込まなかったか */
    enum class WriteResult { WRITTEN, UNCHANGED, KEPT_HUMAN_EDIT, KEPT_OTHER_SERVER }

    /**
     * ページを書き込み、誰が書いたかを記録する。
     * - LIVE: いつでも上書きする
     * - RESOURCE: 人の編集があれば書き込まず、新しい内容を [PageMeta.pluginPending] に取っておく。
     *   人の編集と同じ中身が届いたら「取り込まれた」とみなし、また普通に更新する
     * - HUMAN: 書き込み、プラグインの説明ページなら人の編集として記録する
     *
     * @param writer 書いたプラグインのサーバー（null は Wiki 自身や人）。優先度の高いサーバーが書いたページなら書き込まない
     */
    internal fun write(
        path: String, text: String, source: Source, by: String?, now: Instant = Instant.now(),
        /** 人の書き込みの、編集記録に残す説明（null なら「作成」「編集」） */
        note: String? = null,
        writer: Owners.Writer? = null,
    ): WriteResult {
        val p = PagePaths.require(path)
        val w = writer?.takeIf { source != Source.HUMAN }
        if (w != null) {
            owners.blocker(Owners.page(p), w)?.let {
                skipLower(p, it, w)
                return WriteResult.KEPT_OTHER_SERVER
            }
        }
        return writeNow(p, text, source, by, now, note).also {
            if (w != null) owners.claim(Owners.page(p), w)
            if (it == WriteResult.WRITTEN) {
                // 編集記録から外れた（古くなった）版のファイルを消す
                revisions.prune(p, metas.get(p)?.history?.mapNotNull { e -> e.rev }?.toSet().orEmpty())
                afterChange(p)
            }
        }
    }

    /** 保存した版の本文（無ければ null） */
    internal fun revision(path: String, id: String): String? {
        val p = PagePaths.normalize(path) ?: return null
        if (metas.get(p)?.history?.none { it.rev == id } != false) return null
        return revisions.read(p, id)
    }

    private fun writeNow(path: String, text: String, source: Source, by: String?, now: Instant, humanNote: String? = null): WriteResult {
        val p = PagePaths.require(path)
        synchronized(writeLock) {
            val current = store.read(p)
            val currentHash = current?.let(PageMetaStore::hash)
            val newHash = PageMetaStore.hash(text)
            var meta = metas.get(p) ?: PageMeta()
            val history = meta.history.toMutableList()
            fun note(s: Source, who: String?, n: String) { history += PageMeta.HistoryEntry(now, s, who, n) }

            /**
             * 本文が変わる書き込みの記録。書き込む本文を版として保存し、記録の行から引けるようにする。
             * 今の本文がまだ版として残っていなければ（記録を始める前の本文や、ファイルを直接直したもの）、先にそれも残す
             */
            fun noteWithRevision(s: Source, who: String?, n: String, newText: String) {
                if (current != null) {
                    val lastRev = history.lastOrNull { it.rev != null }?.rev
                    if (lastRev == null || RevisionStore.hashOf(lastRev) != currentHash) {
                        val before = now.minusMillis(1)
                        history += PageMeta.HistoryEntry(before, meta.kind ?: Source.HUMAN, null, "それまでの版", revisions.save(p, current, before))
                    }
                }
                history += PageMeta.HistoryEntry(now, s, who, n, revisions.save(p, newText, now))
            }

            when (source) {
                Source.LIVE -> {
                    store.write(p, text)
                    // 自動更新は頻繁なので、続いたら 1 件にまとめる
                    if (history.lastOrNull()?.source == Source.LIVE) history.removeLast()
                    note(Source.LIVE, null, "プラグインが自動で更新")
                    metas.update(p) { meta.copy(kind = Source.LIVE, hash = newHash, humanEdit = null, pluginPending = null, history = history) }
                    return if (currentHash == newHash) WriteResult.UNCHANGED else WriteResult.WRITTEN
                }

                Source.RESOURCE -> {
                    // 「○○の人の編集まで取り込み済み」の印は取り除いて保存する（ページには出さない）
                    val (body, mergedUpTo) = MergeMark.parse(text)
                    val bodyHash = PageMetaStore.hash(body)
                    // 記録した後にファイルが手で直されていたら、それも人の編集とみなす
                    if (current != null && meta.hash != null && currentHash != meta.hash && meta.humanEdit == null) {
                        note(Source.HUMAN, "ファイル", "ファイルを直接編集")
                        meta = meta.copy(humanEdit = PageMeta.HumanEdit("ファイル", MergeMark.truncate(now)))
                    }
                    val human = meta.humanEdit
                    if (human != null) {
                        when {
                            // 人の編集と同じ中身が届いた
                            currentHash == bodyHash -> {
                                note(Source.RESOURCE, null, "人の編集を取り込んだ版が届いた（ここからはプラグインの内容で更新）")
                                metas.update(p) { meta.copy(kind = Source.RESOURCE, hash = bodyHash, humanEdit = null, pluginPending = null, history = history) }
                                return WriteResult.UNCHANGED
                            }
                            // 最後の人の編集まで読んで取り込んだ、という印がある → その内容（取り込んだうえでの変更も含む）を反映する
                            mergedUpTo != null && !mergedUpTo.isBefore(MergeMark.truncate(human.at)) -> {
                                store.write(p, body)
                                noteWithRevision(Source.RESOURCE, null, "${human.by} さんの編集（${MergeMark.format(human.at)}）を取り込んだ版で更新", body)
                                metas.update(p) { meta.copy(kind = Source.RESOURCE, hash = bodyHash, humanEdit = null, pluginPending = null, history = history) }
                                return WriteResult.WRITTEN
                            }
                            else -> {
                                if (meta.pluginPending?.let(PageMetaStore::hash) != bodyHash) {
                                    note(Source.RESOURCE, null, "プラグインの新しい版が届いたが、人の編集を優先して反映していない")
                                }
                                metas.update(p) { meta.copy(kind = Source.RESOURCE, pluginPending = body, history = history) }
                                return WriteResult.KEPT_HUMAN_EDIT
                            }
                        }
                    }
                    store.write(p, body)
                    if (currentHash != bodyHash) noteWithRevision(Source.RESOURCE, null, if (current == null) "プラグインが作成" else "プラグインが更新", body)
                    metas.update(p) { meta.copy(kind = Source.RESOURCE, hash = bodyHash, pluginPending = null, history = history) }
                    return if (currentHash == bodyHash) WriteResult.UNCHANGED else WriteResult.WRITTEN
                }

                Source.HUMAN -> {
                    store.write(p, text)
                    if (currentHash != newHash) noteWithRevision(Source.HUMAN, by, humanNote ?: if (current == null) "作成" else "編集", text)
                    val human = if (meta.kind == Source.RESOURCE) PageMeta.HumanEdit(by ?: "不明", MergeMark.truncate(now)) else meta.humanEdit
                    metas.update(p) { meta.copy(hash = newHash, humanEdit = human, history = history) }
                    return if (currentHash == newHash) WriteResult.UNCHANGED else WriteResult.WRITTEN
                }
            }
        }
    }

    internal fun meta(path: String): PageMeta? = metas.get(path)

    /** 人が編集して、プラグインがまだ取り込んでいない説明ページ（prefix で絞れる） */
    internal fun humanEdits(prefix: String? = null): List<Pair<String, PageMeta>> =
        metas.all().filter { (path, m) ->
            m.humanEdit != null && (prefix.isNullOrBlank() || path == prefix || path.startsWith("$prefix/"))
        }.toList().sortedBy { it.first }

    /** Web で編集できないときは、その理由 */
    /** Web のこの許可の人が管理者か（リンクを出したときの plugwiki.admin か、設定の admins） */
    fun isAdmin(session: EditAccess.Session?): Boolean =
        session != null && (session.admin || config.admins.any { it.equals(session.player, ignoreCase = true) })

    /** 画面（/app/）に渡す、見ている人 */
    fun viewer(session: EditAccess.Session): com.eastcompany.eastsub.plugWiki.api.Viewer =
        com.eastcompany.eastsub.plugWiki.api.Viewer(session.player, session.uuid, isAdmin(session))

    // ---- プラグインの画面（/app/<名前>/） ----

    /** この Wiki の画面（同じプロセスのプラグインと、中継のサーバーからつないできたもの） */
    val apps = AppHub(log)

    override fun registerApp(name: String, app: com.eastcompany.eastsub.plugWiki.api.WikiApp) = apps.register(name, app)
    override fun unregisterApp(name: String) = apps.unregister(name)
    override fun appUrl(name: String): String = config.baseUrl + AppProtocol.PREFIX + name + "/"

    internal fun notEditableReason(path: String): String? = when {
        PagePaths.isSpecial(path) -> "「_」で始まる特別なページは、Web からは編集できません"
        metas.get(path)?.kind == Source.LIVE -> "このページはプラグインがゲーム内のデータから自動で作っているので、編集しても次の更新で消えます"
        else -> null
    }

    // ---- Web からの保存 ----

    data class SaveResult(val ok: Boolean, val message: String)

    /**
     * Web の編集画面の保存。許可のある [by] の名前で、そのままページに反映する。
     * @param baseHash 書き始めたときのページの中身（null は新しいページ）。保存するまでに別の人が変えていたら反映しない
     */
    internal fun saveEdit(path: String, text: String, baseHash: String?, by: String): SaveResult {
        notEditableReason(path)?.let { return SaveResult(false, it) }
        synchronized(writeLock) {
            val currentHash = store.read(path)?.let(PageMetaStore::hash)
            if (currentHash != baseHash) {
                return SaveResult(false, "書いている間に、ほかの人が「$path」を変更しました。下の本文をコピーしてから編集画面を開き直し、今の内容に書き足してください")
            }
            val saved = promoteInboxImages(path, text).getOrElse {
                return SaveResult(false, it.message ?: "画像を保存できませんでした")
            }
            write(path, saved, Source.HUMAN, by)
        }
        return SaveResult(true, "「$path」を保存しました")
    }

    // ---- 荒らしの編集をまとめて戻す ----

    /** まとめて戻すときの、ページごとの扱い */
    enum class RevertAction { RESTORE, DELETE, SKIP }

    data class RevertItem(val path: String, val action: RevertAction, val reason: String)

    data class RevertResult(val ok: Boolean, val message: String, val items: List<RevertItem> = emptyList())

    /**
     * [player] が [since] より後に Web で書いた編集を、ページごとにまとめて戻す（荒らし対策。ゲーム内の管理者のコマンド）。
     * - その人の編集の後に誰も書いていないページ → その人が編集する前の版に戻す（[by] の名前で、記録にも残る）
     * - その人が作ったページ → 消す
     * - その人の後に別の人やプラグインが書き換えたページ → 戻さない（編集記録から手で戻す）
     * @param apply false なら何をするかだけを返す（確認用）
     */
    fun revertPlayer(player: String, since: Instant, by: String, apply: Boolean, now: Instant = Instant.now()): RevertResult {
        val name = player.trim()
        if (name.isEmpty()) return RevertResult(false, "プレイヤーの名前を指定してください")
        val items = ArrayList<RevertItem>()
        val plans = ArrayList<Triple<String, String?, Boolean>>() // ページ, 戻す本文（null は消す）, プラグインの版に戻るか
        for ((p, meta) in metas.all().toSortedMap()) {
            val h = meta.history
            val first = h.indexOfFirst { it.source == Source.HUMAN && it.by.equals(name, ignoreCase = true) && it.at.isAfter(since) }
            if (first < 0) continue
            // その人の編集より後に、本文を変えた別の書き込みがあるか
            val later = h.drop(first + 1).firstOrNull { it.rev != null && !(it.source == Source.HUMAN && it.by.equals(name, ignoreCase = true)) }
            if (later != null) {
                items += RevertItem(p, RevertAction.SKIP, "後から ${later.by ?: "プラグイン"} が書き換えています（編集記録から手で戻してください）")
                continue
            }
            val before = h.take(first).lastOrNull { it.rev != null }
            if (before == null) {
                val created = h.firstOrNull { it.rev != null }?.let { it.source == Source.HUMAN && it.by.equals(name, ignoreCase = true) } ?: true
                if (created) {
                    items += RevertItem(p, RevertAction.DELETE, "$name が作ったページなので消します（元に戻せません）")
                    plans += Triple(p, null, false)
                } else {
                    items += RevertItem(p, RevertAction.SKIP, "編集する前の版が残っていません（古すぎて記録から消えています）")
                }
                continue
            }
            val text = revisions.read(p, before.rev!!)
            if (text == null) {
                items += RevertItem(p, RevertAction.SKIP, "編集する前の版のファイルが見つかりません")
                continue
            }
            items += RevertItem(p, RevertAction.RESTORE, "${MergeMark.format(before.at)} の版に戻します")
            plans += Triple(p, text, before.source == Source.RESOURCE)
        }
        if (items.isEmpty()) return RevertResult(false, "$name が書いた編集は見つかりませんでした")
        if (!apply) return RevertResult(true, "${items.count { it.action != RevertAction.SKIP }} ページを戻せます", items)

        var done = 0
        for ((p, text, pluginVersion) in plans) {
            if (text == null) {
                if (deletePage(p, writer = null)) done++
            } else {
                write(p, text, Source.HUMAN, by, now, note = "$name さんの編集をまとめて戻した")
                // プラグインの説明ページがプラグインの版に戻ったなら、「人の編集あり」の印は外す
                if (pluginVersion) metas.update(p) { it.copy(humanEdit = null, hash = PageMetaStore.hash(text)) }
                done++
            }
        }
        return RevertResult(true, "$name の編集を $done ページ戻しました", items)
    }


    // ---- 表示用 ----

    internal data class RenderedPage(
        val path: String, val title: String, val html: String, val lastModified: Instant, val fullApp: AppBlock? = null,
    )

    internal data class Chrome(
        val siteTitle: String,
        val menuHtml: String,
        val rightMenuHtml: String?,
        val recent: List<PageInfo>,
    )

    /**
     * ダウンロード用の AI 指示書。`_aiguide` ページがあればそれを、無ければ同梱のひな形を使い、
     * {{WIKI_URL}} / {{WIKI_TITLE}} / {{PAGES}} を埋める。API キーは入れない。
     */
    internal fun aiGuide(): String {
        // GitHub で読まれたときだけの説明（{{WIKI_URL}} の読み替えなど）は、この Wiki から配るときは消す
        val template = aiGuideTemplate().replace(GITHUB_ONLY, "")
        val pages = listPages().sortedBy { it.path }
            .joinToString("\n") { "- `${it.path}` … ${it.title}" }
            .ifEmpty { "（まだありません）" }
        return template
            .replace("{{WIKI_URL}}", config.baseUrl)
            .replace("{{WIKI_TITLE}}", config.title)
            .replace("{{PLUGIN_JAR}}", pluginJar()?.let { "`${config.baseUrl}${PagePaths.PLUGIN_JAR_DOWNLOAD}`（この Wiki と同じ版）か `${PagePaths.GITHUB_RELEASE_JAR}`" }
                ?: "`${PagePaths.GITHUB_RELEASE_JAR}`")
            .replace("{{PAGES}}", pages)
            .replace("{{GUIDE_VERSION}}", aiGuideVersion())
            .replace("{{CLIENT_VERSION}}", clientVersion() ?: "?")
    }

    /**
     * AI に貼る短い案内文。指示書は URL から全文を取らせる（いつも最新を読むので、版がずれない）。
     */
    internal fun aiBootstrap(): String {
        val url = config.baseUrl + PagePaths.AI_GUIDE_RAW
        val main = """
            |Wiki「${config.title}」${if (config.title == "PlugWiki") "" else "（PlugWiki）"}に、このプラグインを対応させてください。
            |Wiki の URL: ${config.baseUrl}
            |手順は指示書にあります。次のコマンドで指示書の全文をそのまま取得して読み、その「進め方」に従ってください。
            |Web を読む機能は内容を要約することがあるので使わず、コマンドで全文を取ってください。
            |
            |curl -s $url
            |
            |（Windows の PowerShell では curl.exe -s $url）
        """.trimMargin()
        // Wiki が独自の指示書（_aiguide）を使っているときは、GitHub の共通版は中身が違うので出さない
        val github = githubGuideUrl() ?: return main
        return main + "\n\n" + """
            |上の URL から取得できないとき（Wiki が止まっている、http や 8080 番に繋げないなど）は、GitHub にある共通版を取って従ってください。
            |共通版は、どの Wiki でも使えるように URL などが目印のまま書いてあります。先頭の説明に従って、上の Wiki の URL に読み替えてください。
            |
            |curl -s $github
        """.trimMargin()
    }

    /** GitHub にある、この jar と同じ版の指示書（独自の _aiguide を使っているときは null） */
    internal fun githubGuideUrl(): String? =
        if (store.read(PagePaths.AI_GUIDE) != null) null else PagePaths.githubGuideUrl(DefaultPages.githubRef)

    /**
     * ダウンロード用の指示書。案内文の下に、取得できないとき用の現在版を付ける
     * （http の URL を読めない・コマンドを使えない AI でも、添付すれば進められる）。
     */
    internal fun aiGuideBundle(now: Instant = Instant.now()): String {
        val date = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd").format(now.atZone(java.time.ZoneId.systemDefault()))
        return buildString {
            append("# ${config.title} 連携ガイド（AI 向け）の読み方\n\n")
            append(aiBootstrap()).append("\n\n")
            append("どちらからも取得できない場合（ネットワークが使えない、コマンドを使えないなど）だけ、")
            append("下に付けた現在版（版 ${aiGuideVersion()}、$date 時点）に従ってください。")
            append("取得できた場合は、下の現在版は古い可能性があるので読まずに、取得した方に従ってください。\n\n")
            append("----- ここから現在版 -----\n\n")
            append(aiGuide())
        }
    }

    private fun aiGuideTemplate(): String = store.read(PagePaths.AI_GUIDE) ?: DefaultPages.aiGuideTemplate()

    /**
     * 指示書の版。ひな形の中身から作るので、文面が変わったときだけ変わる
     * （「今あるページ」の一覧や URL が変わっても変わらない）。
     */
    internal fun aiGuideVersion(): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(aiGuideTemplate().replace("\r\n", "\n").toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(it) }

    /** 配っている PlugWikiClient.java の VERSION */
    internal fun clientVersion(): String? = DefaultPages.clientSource()?.let {
        Regex("""VERSION\s*=\s*"([^"]+)"""").find(it)?.groupValues?.get(1)
    }

    /** 配れる PlugWiki 本体の jar（Paper で動いているときだけ） */
    internal fun pluginJar(): java.nio.file.Path? =
        config.pluginJar?.takeIf { java.nio.file.Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }

    internal fun pageExists(path: String): Boolean = store.find(path) != null

    /**
     * 編集画面のプレビュー用。[path] があれば、その場所から見た `#part` の部品も入れる。
     * [lineMarks] なら、かたまりに元の本文の行の印（data-line）を付ける（カーソルのある所をプレビューで追いかける）
     */
    internal fun renderText(text: String, path: String? = null, lineMarks: Boolean = false): MarkdownRenderer.Rendered {
        val (expanded, origin) = Parts.expandWithLines(text, path) { store.read(it) }
        return renderer.render(expanded, takeTitle = true, lineOrigin = if (lineMarks) origin else null)
    }

    /** ページを描く処理を流す先。同時に [WikiConfig.maxConcurrentRenders] 個までしか動かさない（待つ間はスレッドを塞がない） */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val renderDispatcher: kotlinx.coroutines.CoroutineDispatcher =
        config.maxConcurrentRenders.takeIf { it > 0 }?.let { kotlinx.coroutines.Dispatchers.Default.limitedParallelism(it) }
            ?: kotlinx.coroutines.Dispatchers.Default

    /** 重い描画は、これを通して動かす（アクセスが集中しても CPU を使い切らない） */
    internal suspend fun <T> rendering(block: () -> T): T = kotlinx.coroutines.withContext(renderDispatcher) { block() }

    internal fun renderPage(path: String): RenderedPage? {
        val text = store.read(path) ?: return null
        val rendered = renderer.render(Parts.expand(text, path) { store.read(it) }, takeTitle = true)
        return RenderedPage(
            path = path,
            title = rendered.title ?: defaultTitle(path),
            html = rendered.html,
            lastModified = store.lastModified(path) ?: Instant.now(),
            fullApp = rendered.fullApp,
        )
    }

    internal fun chrome(): Chrome {
        val menu = store.read(PagePaths.MENU)?.let { renderer.render(it, takeTitle = false).html }
            ?: renderer.render(DefaultPages.FALLBACK_MENU, takeTitle = false).html
        val right = store.read(PagePaths.RIGHT_MENU)?.let { renderer.render(it, takeTitle = false).html }
        val recent = listPages().sortedByDescending { it.lastModified }.take(config.recentCount)
        return Chrome(config.title, menu, right, recent)
    }

    /**
     * 部品の一覧（編集画面の「部品を入れる」用）。
     * @property group どのプラグインの部品か（ページ名の先頭の階層。無ければ「共通」）
     * @property ref `#part(...)` に書く名前
     * @property usedIn この部品を `#part` で使っているページ（空ならどこでも使われていない）
     * @property used [listParts] に渡したページで、もう使っているか
     */
    data class PartInfo(
        val path: String, val group: String, val name: String, val ref: String, val summary: String?,
        val usedIn: List<String>, val used: Boolean,
    )

    /** 全ページを読んで、部品のページ名 → それを使っているページ（名前順）を作る */
    private fun partUsage(all: List<String>): Map<String, List<String>> {
        val usage = HashMap<String, MutableList<String>>()
        for (p in all) {
            if (PagePaths.isSpecial(p)) continue
            val text = store.read(p) ?: continue
            if (!text.contains("#part(")) continue
            Parts.references(text, p) { store.find(it) != null }.mapNotNull { it.resolved }.toSet()
                .forEach { usage.getOrPut(it) { mutableListOf() } += p }
        }
        return usage.mapValues { it.value.sorted() }
    }

    /** 部品の一覧（プラグインごと・名前順）と、それぞれを使っているページ */
    internal fun listParts(pagePath: String? = null): List<PartInfo> {
        val all = store.list().map { it.path }
        val parts = all.filter(PagePaths::isPart)
        if (parts.isEmpty()) return emptyList()
        val usage = partUsage(all)
        return parts.map { path ->
            val ref = Parts.refOf(path)
            val group = path.substringBefore("/${PagePaths.PARTS_DIR}/", "").substringBefore('/').ifEmpty { "共通" }
            val usedIn = usage[path].orEmpty()
            PartInfo(path, group, path.substringAfterLast('/'), ref, store.read(path)?.let(Parts::summary), usedIn, pagePath != null && pagePath in usedIn)
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, PartInfo::group).thenBy(String.CASE_INSENSITIVE_ORDER, PartInfo::name))
    }

    /** どのページの `#part` からも使われていない部品（プラグインが送ったが、人がページから外したものなど） */
    internal fun unusedParts(): List<String> = listParts().filter { it.usedIn.isEmpty() }.map { it.path }.sorted()

    private fun titleOf(path: String, text: String?): String =
        text?.let(MarkdownRenderer::extractTitle) ?: defaultTitle(path)

    /** リソースパックの絵文字を全部並べたページを作る（中身が変わったときだけ書く） */
    private fun publishPackEmojiPage(packs: ResourcePackEmoji) {
        val names = packs.names()
        if (names.isEmpty() && packs.failedNames().isEmpty()) return
        val md = packEmojiPage(names, packs.failedNames(), packs.packNames())
        if (store.read(PagePaths.PACK_EMOJI) == md) return
        try {
            putPage(PagePaths.PACK_EMOJI, md)
            log.info("「{}」のページを作りました（{} 個）", PagePaths.PACK_EMOJI, names.size)
        } catch (e: Exception) {
            log.warn("「{}」のページを作れませんでした", PagePaths.PACK_EMOJI, e)
        }
    }

    private fun defaultTitle(path: String): String =
        if (path == PagePaths.INDEX) "トップページ" else path.substringAfterLast('/')

    private fun newFileStore(c: WikiConfig) = FileStore(c.resolvedFilesDir, c.maxFileMb.toLong() * 1024 * 1024)

    private fun newOwners(c: WikiConfig) = Owners(c.pagesDir.toAbsolutePath().normalize().resolveSibling("owners.json"))

    private fun newDownloads(c: WikiConfig) = DownloadStore(c.resolvedDownloadsDir, c.maxDownloadMb.toLong() * 1024 * 1024)

    private fun newInbox(c: WikiConfig) = ImageInbox(c.resolvedInboxDir, c.maxFileMb.toLong() * 1024 * 1024)

    private fun newRenderer(c: WikiConfig) =
        MarkdownRenderer(c.allowHtml, pageExists = { pageExists(it) }, emojiExists = { textures?.has(it) == true || packEmoji?.has(it) == true },
            pagePaths = { store.list().map { it.path }.filterNot(PagePaths::isSpecial) },
        )
}

/** 指示書のひな形のうち、GitHub で読まれたときだけ要る部分 */
private val GITHUB_ONLY = Regex("""<!-- github-only -->[\s\S]*?<!-- /github-only -->\s*""")

/** リソースパックの絵文字のページの本文（名前空間ごとに、2 列の表で並べる（名前が長いので）） */
internal fun packEmojiPage(names: List<String>, failed: List<String>, packs: List<String>): String = buildString {
    appendLine("# ${PagePaths.PACK_EMOJI}")
    appendLine()
    appendLine("このページは、プラグインが配っているリソースパック（zip）から PlugWiki が自動で作っています（zip が変わると作り直すので、編集はできません）。")
    appendLine()
    appendLine("本文に `:名前空間.ID:` と書くと、そのアイテムの絵文字になります" +
        (names.firstOrNull()?.let { "（例: `:$it:` → :$it:）" } ?: "") + "。[絵文字一覧](/emoji) ではクリックで名前をコピーできます。")
    appendLine()
    appendLine("全 ${names.size} 個（リソースパック: ${packs.joinToString("、")}）")
    appendLine()
    appendLine("#contents")
    for ((ns, list) in names.groupBy { it.substringBefore('.') }) {
        appendLine()
        appendLine("## $ns（${list.size}）")
        appendLine()
        appendLine("| | |")
        appendLine("|:--|:--|")
        list.chunked(2).forEach { row ->
            appendLine("| " + (row + List(2 - row.size) { "" }).joinToString(" | ") { if (it.isEmpty()) "" else ":$it: `$it`" } + " |")
        }
    }
    if (failed.isNotEmpty()) {
        appendLine()
        appendLine("## 描けなかったアイテム（${failed.size}）")
        appendLine()
        appendLine("ゲームのプログラムが特別に描くもの（`builtin/entity` など）や、画像やモデルが見つからないものです。本文に書いても文字のまま表示されます。")
        appendLine()
        failed.forEach { appendLine("- `$it`") }
    }
}
