package com.eastcompany.eastsub.plugWiki.core

import com.eastcompany.eastsub.plugWiki.api.AppRequest
import com.eastcompany.eastsub.plugWiki.api.AppResponse
import com.eastcompany.eastsub.plugWiki.api.AppSocket
import com.eastcompany.eastsub.plugWiki.api.Viewer
import com.eastcompany.eastsub.plugWiki.api.WikiApp
import org.slf4j.helpers.NOPLogger
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppTest {
    private val log = NOPLogger.NOP_LOGGER
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    /** 見ている人をそのまま返し、WebSocket では受けた文に「echo:」を付けて返す画面 */
    private class EchoApp : WikiApp {
        @Volatile var last: AppRequest? = null
        override fun handle(request: AppRequest): AppResponse {
            last = request
            if (request.path == "/style.css") return AppResponse.css("body{}")
            if (request.method == "POST") return AppResponse.text("got " + request.params()["x"])
            return AppResponse(200, "text/html; charset=utf-8", "<p>${request.viewer?.name ?: "anon"} ${request.path}</p>".toByteArray(),
                mapOf("Set-Cookie" to "plugwiki_session=evil", "X-App" to "1"))
        }

        override fun onSocket(socket: AppSocket) {
            socket.onMessage { socket.send("echo:" + it + ":" + (socket.viewer?.name ?: "anon") + ":" + socket.path) }
        }
    }

    private fun get(url: String, cookie: String? = null): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI.create(url)).apply { cookie?.let { header("Cookie", it) } }.GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun main(port: Int) = PlugWikiCore(
        WikiConfig(pagesDir = Files.createTempDirectory("plugwiki-app"), apiKey = "key", port = port, host = "127.0.0.1", mcEmoji = false),
        log,
    )

    @Test
    fun relayAppThroughWiki() {
        val port = ServerSocket(0).use { it.localPort }
        val main = main(port).also { it.start() }
        val node = PlugWikiNode(
            WikiConfig(mode = WikiConfig.Mode.RELAY, relayUrl = "http://127.0.0.1:$port", apiKey = "key",
                pagesDir = Files.createTempDirectory("plugwiki-app-relay"), mcEmoji = false, serverId = "lobby"),
            log,
        )
        node.start()
        val app = EchoApp()
        try {
            node.registerApp("echo", app)
            repeat(100) { if (main.apps.has("echo")) return@repeat; Thread.sleep(50) }
            assertTrue(main.apps.has("echo"), "中継のサーバーの画面がメインの Wiki に届く")
            val base = "http://127.0.0.1:$port"

            // ログインしていない人：印「-」の URL に移して、見ている人は null
            val first = get("$base/app/echo/sub?a=1")
            assertEquals(302, first.statusCode())
            assertEquals("/app/echo/@-/sub?a=1", first.headers().firstValue("Location").get())
            val anon = get("$base/app/echo/@-/sub?a=1")
            assertEquals(200, anon.statusCode())
            assertEquals("<p>anon /sub</p>", anon.body())
            assertEquals("a=1", app.last!!.query)
            // 切り離し・クッキーを外す・ほかのヘッダーは通す
            assertContains(anon.headers().firstValue("Content-Security-Policy").get(), "sandbox")
            assertNull(anon.headers().firstValue("Set-Cookie").orElse(null))
            assertEquals("1", anon.headers().firstValue("X-App").get())
            assertEquals("*", anon.headers().firstValue("Access-Control-Allow-Origin").get())

            // ログインした人：印を作り、その URL では見ている人がわかる（クッキーなしでも）
            val uuid = UUID.randomUUID()
            val link = node.issueEditLink("Alex", admin = true, uuid = uuid)
            val sid = main.editAccess.redeem(link.url!!.substringAfter(EditAccess.TOKEN_PREFIX))!!.first
            val withLogin = get("$base/app/echo/", "${EditAccess.COOKIE}=$sid")
            assertEquals(302, withLogin.statusCode())
            val loc = withLogin.headers().firstValue("Location").get()
            assertTrue(loc.startsWith("/app/echo/@") && !loc.startsWith("/app/echo/@-/"), loc)
            val page = get(base + loc)
            assertEquals("<p>Alex /</p>", page.body())
            val v = assertNotNull(app.last!!.viewer)
            assertEquals(uuid, v.uuid)
            assertTrue(v.admin)
            // 相対パスの読み込み（CSS）にも印が付いて届く
            val css = get(base + loc + "style.css")
            assertEquals("body{}", css.body())
            assertEquals("Alex", app.last!!.viewer!!.name)
            // 知らない印でページを開くと、印を付け直す
            assertEquals("/app/echo/x", get("$base/app/echo/@nope/x").headers().firstValue("Location").get())

            // ログインする前に開いた URL（印が "-"）も、ログインしてから開き直すと印を付け直す
            val reopened = get("$base/app/echo/@-/sub?a=1", "${EditAccess.COOKIE}=$sid")
            assertEquals(302, reopened.statusCode())
            assertEquals("/app/echo/sub?a=1", reopened.headers().firstValue("Location").get())
            // 切れたログインでは付け直さない（転送がくり返さない）
            assertEquals(200, get("$base/app/echo/@-/sub?a=1", "${EditAccess.COOKIE}=old").statusCode())

            // POST のフォーム
            val post = http.send(
                HttpRequest.newBuilder(URI.create(base + loc + "buy")).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("x=%E3%81%82")).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals("got あ", post.body())

            // WebSocket：画面の JavaScript → Wiki → 中継のサーバー → 画面のプラグイン、と返り
            val got = LinkedBlockingQueue<String>()
            val ws = http.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:$port${loc}live"), object : WebSocket.Listener {
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage<*>? {
                    got.add(data.toString())
                    webSocket.request(1)
                    return null
                }
            }).get(10, TimeUnit.SECONDS)
            ws.sendText("hi", true).get(5, TimeUnit.SECONDS)
            assertEquals("echo:hi:Alex:/live", got.poll(10, TimeUnit.SECONDS))
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS)

            // ログアウトすると、それまでの印の URL では見ている人がわからなくなる
            main.editAccess.revoke(sid)
            assertEquals("/app/echo/", get(base + loc).headers().firstValue("Location").get())

            // 画面をやめると、使えない画面になる
            node.unregisterApp("echo")
            repeat(100) { if (!main.apps.has("echo")) return@repeat; Thread.sleep(50) }
            assertEquals(503, get("$base/app/echo/@-/").statusCode())
        } finally {
            node.stop(); main.stop()
        }
    }

    @Test
    fun grantEndsWithLogin() {
        val access = EditAccess()
        val grants = AppGrants(isLive = { access.isLive(it) })
        fun login(name: String) = access.redeem(access.issue(name))!!.first
        fun mint(sid: String) = grants.mint("echo", Viewer("x", null, false), access.hash(sid))
        val (a, b, c) = listOf(login("Alex"), login("Alex"), login("Steve"))
        val (ta, tb, tc) = listOf(mint(a), mint(b), mint(c))
        assertNotNull(grants.viewer("echo", ta))
        assertNull(grants.viewer("other", ta))
        // ログアウトしたブラウザーの印だけ、すぐ使えなくなる
        access.revoke(a)
        assertNull(grants.viewer("echo", ta))
        assertNotNull(grants.viewer("echo", tb))
        // 管理者がその人をログアウトさせたときも
        access.revokePlayer("Alex")
        assertNull(grants.viewer("echo", tb))
        assertNotNull(grants.viewer("echo", tc))
        // ログインの期限が切れたときも
        assertTrue(!access.isLive(access.hash(c), java.time.Instant.now().plus(java.time.Duration.ofDays(8))))
    }

    @Test
    fun localAppAndPageMarker() {
        val port = ServerSocket(0).use { it.localPort }
        val main = main(port).also { it.start() }
        try {
            main.registerApp("shop", EchoApp())
            val r = get("http://127.0.0.1:$port/app/shop/@-/x")
            assertEquals("<p>anon /x</p>", r.body())
            assertEquals(302, get("http://127.0.0.1:$port/app/shop").statusCode())

            // ページの #app は、切り離した枠で埋め込む
            main.putPage("店", "# 店\n\n#app(shop/品物, 300)\n")
            val html = get("http://127.0.0.1:$port/pages/%E5%BA%97").body()
            assertContains(html, """<iframe src="/app/shop/%E5%93%81%E7%89%A9"""")
            assertContains(html, """sandbox="${AppProtocol.SANDBOX}"""")
            assertContains(html, "height:300px")

            // full のページは、画面だけを出す（Wiki のヘッダー・メニュー・本文は出さない）
            main.putPage("全画面", "# 全画面\n\nほかの文章\n\n#app(shop/品物, full)\n")
            val fullUrl = "http://127.0.0.1:$port/pages/%E5%85%A8%E7%94%BB%E9%9D%A2"
            val full = get(fullUrl).body()
            assertContains(full, """src="/app/shop/%E5%93%81%E7%89%A9"""")
            assertContains(full, """sandbox="${AppProtocol.SANDBOX_FULL}"""")
            assertContains(full, "<title>全画面 - ")
            for (s in listOf("headbar", "left-column", "footer", "wiki.css", "ほかの文章")) assertTrue(s !in full, s)
            // ?wiki を付けると、ふつうのページとして出す（枠の許可は増やさない）
            val normal = get("$fullUrl?wiki").body()
            for (s in listOf("headbar", "ほかの文章", "/history/", """sandbox="${AppProtocol.SANDBOX}"""")) assertContains(normal, s)
            // コードの中に書いただけなら、ふつうのページ
            main.putPage("書き方", "```\n#app(shop, full)\n```\n")
            assertContains(get("http://127.0.0.1:$port/pages/%E6%9B%B8%E3%81%8D%E6%96%B9").body(), "headbar")
        } finally {
            main.stop()
        }
    }

    @Test
    fun badKeyCannotConnect() {
        val port = ServerSocket(0).use { it.localPort }
        val main = main(port).also { it.start() }
        try {
            val closed = CompletableFuture<Int>()
            http.newWebSocketBuilder().header("Authorization", "Bearer wrong")
                .buildAsync(URI.create("ws://127.0.0.1:$port${AppProtocol.CONNECT_PATH}"), object : WebSocket.Listener {
                    override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): java.util.concurrent.CompletionStage<*>? {
                        closed.complete(statusCode); return null
                    }
                }).get(10, TimeUnit.SECONDS)
            assertEquals(1008, closed.get(10, TimeUnit.SECONDS))
        } finally {
            main.stop()
        }
    }
}
