package com.eastcompany.eastsub.plugWiki.core

import com.eastcompany.eastsub.plugWiki.api.AppRequest
import com.eastcompany.eastsub.plugWiki.api.AppResponse
import com.eastcompany.eastsub.plugWiki.api.AppSocket
import com.eastcompany.eastsub.plugWiki.api.Viewer
import com.eastcompany.eastsub.plugWiki.api.WikiApp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.slf4j.Logger
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/*
 * プラグインの画面（/app/<名前>/）。
 *
 * Wiki はアクセスを中身を見ずにプラグインへ渡す。プラグインが同じプロセスにあれば直接呼び（[AppHub.local]）、
 * 中継のサーバーにあれば、そのサーバーからつないできた WebSocket（/api/apps/connect）で渡す（[AppLink]）。
 *
 * やりとりは JSON の文字のフレーム。
 *   Wiki → プラグイン: req（HTTP のアクセス）、open / msg / close（画面の WebSocket）
 *   プラグイン → Wiki: apps（持っている画面の名前）、res（HTTP の答え）、msg / close
 */
object AppProtocol {
    const val CONNECT_PATH = "/api/apps/connect"
    const val PREFIX = "/app/"

    /** HTTP の答えを待つ長さ */
    val TIMEOUT: Duration = Duration.ofSeconds(30)
    const val MAX_REQUEST_BYTES = 8 * 1024 * 1024
    const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024

    private val NAME = Regex("[A-Za-z0-9_-]{1,32}")
    fun validName(name: String) = NAME.matches(name)
    fun requireName(name: String) = require(validName(name)) { "画面の名前は英数字と _ - だけ（1〜32 文字）にしてください: $name" }

    private val b64e = Base64.getEncoder()
    private val b64d = Base64.getDecoder()

    fun viewerJson(v: Viewer?): JsonElement = if (v == null) JsonNull else buildJsonObject {
        put("name", v.name)
        v.uuid?.let { put("uuid", it.toString()) }
        put("admin", v.admin)
    }

    fun viewer(e: JsonElement?): Viewer? {
        val o = (e as? JsonObject) ?: return null
        val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val uuid = o["uuid"]?.jsonPrimitive?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return Viewer(name, uuid, o["admin"]?.jsonPrimitive?.booleanOrNull == true)
    }

    fun requestFrame(id: Long, app: String, r: AppRequest) = buildJsonObject {
        put("t", "req"); put("id", id); put("app", app)
        put("method", r.method); put("path", r.path); put("query", r.query)
        put("headers", JsonObject(r.headers.mapValues { JsonPrimitive(it.value) }))
        put("body", b64e.encodeToString(r.body))
        put("viewer", viewerJson(r.viewer))
    }

    fun request(o: JsonObject) = AppRequest(
        o.str("method") ?: "GET",
        o.str("path") ?: "/",
        o.str("query").orEmpty(),
        (o["headers"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty(),
        o.str("body")?.let(b64d::decode) ?: ByteArray(0),
        viewer(o["viewer"]),
    )

    fun responseFrame(id: Long, r: AppResponse) = buildJsonObject {
        put("t", "res"); put("id", id)
        put("status", r.status); put("type", r.contentType)
        put("headers", JsonObject(r.headers.mapValues { JsonPrimitive(it.value) }))
        put("body", b64e.encodeToString(r.body))
    }

    fun response(o: JsonObject) = AppResponse(
        o["status"]?.jsonPrimitive?.intOrNull ?: 502,
        o.str("type") ?: "application/octet-stream",
        o.str("body")?.let(b64d::decode) ?: ByteArray(0),
        (o["headers"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty(),
    )

    fun openFrame(sid: Long, app: String, path: String, query: String, viewer: Viewer?) = buildJsonObject {
        put("t", "open"); put("sid", sid); put("app", app); put("path", path); put("query", query)
        put("viewer", viewerJson(viewer))
    }

    fun msgFrame(sid: Long, text: String) = buildJsonObject { put("t", "msg"); put("sid", sid); put("text", text) }
    fun closeFrame(sid: Long) = buildJsonObject { put("t", "close"); put("sid", sid) }

    fun JsonObject.str(k: String): String? = this[k]?.jsonPrimitive?.contentOrNull
    fun JsonObject.long(k: String): Long? = this[k]?.jsonPrimitive?.longOrNull

    /** プラグインに渡さない（Wiki のログインを守る）ヘッダー */
    val HIDDEN_REQUEST_HEADERS = setOf("cookie", "authorization", "proxy-authorization", "host", "connection", "upgrade",
        "content-length", "transfer-encoding", "sec-websocket-key", "sec-websocket-version", "sec-websocket-extensions")

    /** プラグインの答えから外すヘッダー（Wiki が付ける・Wiki のログインを守る） */
    val DROPPED_RESPONSE_HEADERS = setOf("set-cookie", "content-security-policy", "content-security-policy-report-only",
        "content-type", "content-length", "transfer-encoding", "connection", "access-control-allow-origin",
        "access-control-allow-credentials", "access-control-allow-methods", "access-control-allow-headers")

    /** 画面を Wiki から切り離す（Wiki と別の場所として扱われ、Wiki のログインを使えない） */
    const val SANDBOX = "allow-scripts allow-forms allow-popups allow-popups-to-escape-sandbox allow-modals allow-downloads"

    /** 画面だけを出すページ（`#app(名前, full)`）の枠。Wiki へ戻るリンクを画面が自分で置けるよう、押したときだけ、同じタブでほかのページへ移れる */
    const val SANDBOX_FULL = "$SANDBOX allow-top-navigation-by-user-activation"
}

/**
 * プラグインの WebSocket 1 本（[AppSocket] の中身）。どちら向きの線でも使う。
 * 届いた文は、ソケットごとに届いた順に、PlugWiki のスレッドでプラグインに渡す。
 */
internal class BridgeSocket(
    override val path: String,
    override val query: String,
    override val viewer: Viewer?,
    private val pool: ExecutorService,
    private val sendOut: (String) -> Unit,
    private val closeOut: () -> Unit,
) : AppSocket {
    private val open = AtomicBoolean(true)
    private val messageListeners = java.util.concurrent.CopyOnWriteArrayList<Consumer<String>>()
    private val closeListeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
    /** 届いた順に 1 つずつ渡すための列 */
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
    private val draining = AtomicBoolean(false)

    override val isOpen: Boolean get() = open.get()

    override fun send(text: String) {
        if (open.get()) sendOut(text)
    }

    override fun close() {
        if (open.compareAndSet(true, false)) {
            runCatching(closeOut)
            enqueue { closeListeners.forEach { runCatching { it.run() } } }
        }
    }

    override fun onMessage(listener: Consumer<String>) { messageListeners += listener }
    override fun onClose(listener: Runnable) { closeListeners += listener }

    /** 向こうから文が届いた */
    fun deliver(text: String) {
        if (open.get()) enqueue { messageListeners.forEach { runCatching { it.accept(text) } } }
    }

    /** 向こうが閉じた（こちらからは閉じたと知らせない） */
    fun closedByPeer() {
        if (open.compareAndSet(true, false)) enqueue { closeListeners.forEach { runCatching { it.run() } } }
    }

    private fun enqueue(r: Runnable) {
        queue.add(r)
        drain()
    }

    private fun drain() {
        if (!draining.compareAndSet(false, true)) return
        pool.execute {
            try {
                while (true) queue.poll()?.run() ?: break
            } finally {
                draining.set(false)
                if (queue.isNotEmpty()) drain()
            }
        }
    }
}

/** 中継のサーバーからつないできた線（Wiki の側）。送るのは [send]（順番どおり送る）。 */
internal class AppLink(val server: String, private val send: (String) -> Unit) {
    @Volatile var apps: Set<String> = emptySet()
    private val pending = ConcurrentHashMap<Long, java.util.concurrent.CompletableFuture<AppResponse>>()
    /** この線の先にある、ブラウザーとつないだ WebSocket（sid → ブラウザーへ送る・閉じる） */
    val sockets = ConcurrentHashMap<Long, BrowserEnd>()
    private val ids = java.util.concurrent.atomic.AtomicLong()

    class BrowserEnd(val sendText: (String) -> Unit, val close: () -> Unit)

    fun request(app: String, r: AppRequest): java.util.concurrent.CompletableFuture<AppResponse> {
        val id = ids.incrementAndGet()
        val f = java.util.concurrent.CompletableFuture<AppResponse>()
        pending[id] = f
        f.whenComplete { _, _ -> pending.remove(id) }
        send(AppProtocol.requestFrame(id, app, r).toString())
        return f.orTimeout(AppProtocol.TIMEOUT.seconds, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun openSocket(app: String, path: String, query: String, viewer: Viewer?, end: BrowserEnd): Long {
        val sid = ids.incrementAndGet()
        sockets[sid] = end
        send(AppProtocol.openFrame(sid, app, path, query, viewer).toString())
        return sid
    }

    fun browserMessage(sid: Long, text: String) = send(AppProtocol.msgFrame(sid, text).toString())

    fun browserClosed(sid: Long) {
        if (sockets.remove(sid) != null) send(AppProtocol.closeFrame(sid).toString())
    }

    /** 中継のサーバーから届いたフレーム */
    fun receive(o: JsonObject) {
        with(AppProtocol) {
            when (o.str("t")) {
                "apps" -> apps = (o["apps"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(::validName) }?.toSet().orEmpty()
                "res" -> o.long("id")?.let { pending[it] }?.complete(response(o))
                "msg" -> o.long("sid")?.let { sockets[it] }?.let { end -> o.str("text")?.let(end.sendText) }
                "close" -> o.long("sid")?.let { sockets.remove(it) }?.close?.invoke()
            }
        }
    }

    /** 線が切れた：待っている答えはあきらめ、ブラウザーの WebSocket も閉じる */
    fun disconnected() {
        pending.values.forEach { it.completeExceptionally(IllegalStateException("サーバーとの線が切れました")) }
        pending.clear()
        sockets.values.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}

/** この Wiki にある画面（同じプロセスのプラグイン [local] と、中継のサーバーの [links]）。 */
class AppHub(private val log: Logger) {
    private val local = ConcurrentHashMap<String, WikiApp>()
    private val links = java.util.concurrent.CopyOnWriteArrayList<AppLink>()
    internal val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "PlugWiki-app").apply { isDaemon = true }
    }

    fun register(name: String, app: WikiApp) {
        AppProtocol.requireName(name)
        local[name] = app
    }

    fun unregister(name: String) {
        local.remove(name)
    }

    fun localApp(name: String): WikiApp? = local[name]

    /** その名前の画面を持つ線（新しくつないだものが優先） */
    internal fun link(name: String): AppLink? = links.lastOrNull { name in it.apps }

    fun has(name: String) = local.containsKey(name) || link(name) != null

    /** 今出せる画面の名前（/plugwiki status など） */
    fun names(): Set<String> = local.keys + links.flatMap { it.apps }

    internal fun addLink(l: AppLink) {
        links += l
        log.info("画面のサーバー {} がつながりました", l.server)
    }

    internal fun removeLink(l: AppLink) {
        if (links.remove(l)) log.info("画面のサーバー {} との線が切れました", l.server)
        l.disconnected()
    }

    /** Web サーバーを止めるとき：中継のサーバーとの線を切る（同じプロセスの画面は登録したまま） */
    fun shutdown() {
        links.forEach { it.disconnected() }
        links.clear()
    }
}

/**
 * 画面の URL に入れる「見ている人」の印（/app/<名前>/@<印>/...）。
 * 画面は Wiki から切り離すので、画面から来るアクセスには Wiki のログイン（クッキー）が付かない。
 * そこで、最初に開いたときにログインから見ている人を調べて、URL に印を入れる。相対パスの URL なら印が引き継がれる。
 * 印はその画面の中だけで使え、[ttl] で切れる。元のログインが終わったとき（ログアウト・期限切れ）も使えなくなる。
 *
 * @param isLive ログインの値のハッシュから、そのログインがまだ生きているか
 */
internal class AppGrants(
    private val ttl: Duration = Duration.ofHours(12),
    private val max: Int = 20000,
    private val isLive: (String) -> Boolean,
) {
    private data class Grant(val app: String, val viewer: Viewer, val sessionKey: String, val expiresAt: Instant) {
        val key get() = "$sessionKey/$app"
    }

    private val random = SecureRandom()
    private val grants = LinkedHashMap<String, Grant>()
    /** 同じログインで同じ画面を開き直したら、同じ印を使う（ログインの値のハッシュ + 画面 → 印） */
    private val byKey = HashMap<String, String>()

    @Synchronized
    fun mint(app: String, viewer: Viewer, sessionKey: String, now: Instant = Instant.now()): String {
        expire(now)
        val key = "$sessionKey/$app"
        byKey[key]?.let { t -> grants[t]?.takeIf { it.viewer == viewer && it.expiresAt > now.plus(ttl.dividedBy(2)) }?.let { return t } }
        while (grants.size >= max) grants.keys.first().let { t -> grants.remove(t)?.let { byKey.remove(it.key) } }
        val b = ByteArray(18).also(random::nextBytes)
        val t = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        grants[t] = Grant(app, viewer, sessionKey, now.plus(ttl))
        byKey[key] = t
        return t
    }

    /** 印から見ている人（その画面のものでない・切れた・ログアウトした・知らない印は null） */
    @Synchronized
    fun viewer(app: String, token: String, now: Instant = Instant.now()): Viewer? =
        grants[token]?.takeIf { it.app == app && it.expiresAt > now && isLive(it.sessionKey) }?.viewer

    private fun expire(now: Instant) {
        val it = grants.values.iterator()
        while (it.hasNext()) {
            val g = it.next()
            if (g.expiresAt <= now) { it.remove(); byKey.remove(g.key) }
        }
    }

    companion object {
        /** 見ている人がいない（ログインしていない）ときの印 */
        const val ANONYMOUS = "-"
    }
}

/**
 * 中継のサーバーの側：メインの Wiki へ線をつなぎ、来たアクセスをこのサーバーの画面に渡す。
 * 画面が 1 つも無いあいだはつながない。切れたら、つなぎ直す。
 */
internal class AppConnector(
    baseUrl: String,
    private val apiKey: String,
    private val server: String,
    private val log: Logger,
) {
    private val url = java.net.URI.create(
        baseUrl.trim().trimEnd('/').replaceFirst(Regex("^http"), "ws") + AppProtocol.CONNECT_PATH + "?server=" +
            java.net.URLEncoder.encode(server, Charsets.UTF_8),
    )
    private val apps = ConcurrentHashMap<String, WikiApp>()
    private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "PlugWiki-app").apply { isDaemon = true } }
    /** 送るのは 1 本ずつ（java.net.http.WebSocket は、前の送信が終わるまで次を送れない） */
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "PlugWiki-app-send").apply { isDaemon = true } }
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "PlugWiki-app-connect").apply { isDaemon = true } }
    private val http = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val sockets = ConcurrentHashMap<Long, BridgeSocket>()

    @Volatile private var ws: java.net.http.WebSocket? = null
    @Volatile private var connecting = false
    @Volatile private var stopped = false
    @Volatile private var failures = 0
    @Volatile var lastError: String? = null
        private set

    val connected: Boolean get() = ws != null
    fun names(): Set<String> = apps.keys

    fun register(name: String, app: WikiApp) {
        AppProtocol.requireName(name)
        apps[name] = app
        if (ws == null) connectSoon(0) else sendApps()
    }

    fun unregister(name: String) {
        if (apps.remove(name) != null) sendApps()
    }

    fun stop() {
        stopped = true
        ws?.let { runCatching { it.sendClose(java.net.http.WebSocket.NORMAL_CLOSURE, "stop") } }
        ws = null
        closeSockets()
        timer.shutdownNow()
        sender.shutdown()
        pool.shutdownNow()
    }

    private fun connectSoon(delaySeconds: Long) {
        if (stopped || connecting || apps.isEmpty()) return
        connecting = true
        timer.schedule({ connect() }, delaySeconds, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun connect() {
        val text = StringBuilder()
        http.newWebSocketBuilder()
            .header("Authorization", "Bearer $apiKey")
            .connectTimeout(Duration.ofSeconds(10))
            .buildAsync(url, object : java.net.http.WebSocket.Listener {
                override fun onOpen(webSocket: java.net.http.WebSocket) {
                    ws = webSocket
                    connecting = false
                    if (failures > 0) log.info("メインの Wiki に画面の線をつなぎ直しました")
                    failures = 0
                    lastError = null
                    sendApps()
                    webSocket.request(1)
                }

                override fun onText(webSocket: java.net.http.WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage<*>? {
                    text.append(data)
                    if (last) {
                        val s = text.toString()
                        text.setLength(0)
                        runCatching { receive(kotlinx.serialization.json.Json.parseToJsonElement(s).jsonObject) }
                            .onFailure { log.warn("メインの Wiki から読めない知らせが届きました: {}", it.toString()) }
                    }
                    webSocket.request(1)
                    return null
                }

                override fun onClose(webSocket: java.net.http.WebSocket, statusCode: Int, reason: String): java.util.concurrent.CompletionStage<*>? {
                    lost(if (statusCode == 1008) "API キーを断られました（config.yml の api-key を確かめてください）" else "メインの Wiki が線を閉じました（$statusCode $reason）")
                    return null
                }

                override fun onError(webSocket: java.net.http.WebSocket, error: Throwable) {
                    lost(error.toString())
                }
            })
            .whenComplete { _, e -> if (e != null) lost((e.cause ?: e).toString()) }
    }

    private fun lost(why: String) {
        ws = null
        connecting = false
        closeSockets()
        if (stopped) return
        failures++
        lastError = why
        // 最初の 1 回と、その後はときどきだけ書く（つながらないあいだログを埋めない）
        if (failures == 1 || failures % 20 == 0) log.warn("メインの Wiki に画面の線をつなげません（つなぎ直します）: {}", why)
        connectSoon(minOf(30L, 2L * failures))
    }

    private fun closeSockets() {
        sockets.values.forEach { it.closedByPeer() }
        sockets.clear()
    }

    private fun sendApps() {
        send(buildJsonObject {
            put("t", "apps")
            put("apps", kotlinx.serialization.json.JsonArray(apps.keys.map { JsonPrimitive(it) }))
        }.toString())
    }

    private fun send(s: String) {
        val w = ws ?: return
        runCatching { sender.execute { runCatching { w.sendText(s, true).join() } } }
    }

    private fun receive(o: JsonObject) {
        with(AppProtocol) {
            when (o.str("t")) {
                "req" -> {
                    val id = o.long("id") ?: return
                    val app = apps[o.str("app")]
                    val req = request(o)
                    pool.execute {
                        val res = if (app == null) AppResponse.notFound() else try {
                            app.handle(req)
                        } catch (e: Exception) {
                            log.warn("画面「{}」が {} {} でエラー: {}", o.str("app"), req.method, req.path, e.toString())
                            AppResponse(500, "text/plain; charset=utf-8", "画面のプラグインでエラーが起きました".toByteArray())
                        }
                        send(responseFrame(id, res).toString())
                    }
                }
                "open" -> {
                    val sid = o.long("sid") ?: return
                    val app = apps[o.str("app")]
                    if (app == null) { send(closeFrame(sid).toString()); return }
                    val s = BridgeSocket(o.str("path") ?: "/", o.str("query").orEmpty(), viewer(o["viewer"]), pool,
                        sendOut = { send(msgFrame(sid, it).toString()) },
                        closeOut = { sockets.remove(sid); send(closeFrame(sid).toString()) })
                    sockets[sid] = s
                    pool.execute { runCatching { app.onSocket(s) }.onFailure { log.warn("画面「{}」の WebSocket でエラー: {}", o.str("app"), it.toString()); s.close() } }
                }
                "msg" -> o.long("sid")?.let { sockets[it] }?.let { s -> o.str("text")?.let(s::deliver) }
                "close" -> o.long("sid")?.let { sockets.remove(it) }?.closedByPeer()
            }
        }
    }
}
