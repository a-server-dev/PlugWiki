package com.eastcompany.eastsub.plugWiki.core

import com.eastcompany.eastsub.plugWiki.api.AppRequest
import com.eastcompany.eastsub.plugWiki.api.AppResponse
import com.eastcompany.eastsub.plugWiki.api.Viewer
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** /app/<名前>/ と、中継のサーバーからの線（/api/apps/connect） */
internal fun Route.appRoutes(wiki: PlugWikiCore, limiter: RateLimiter) {
    val grants = AppGrants(isLive = { wiki.editAccess.isLive(it) })

    // 中継のサーバーが、自分の画面へのアクセスを受け取るためにつなぐ線
    webSocket(AppProtocol.CONNECT_PATH) {
        if (!call.authorized(wiki)) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "api-key"))
            return@webSocket
        }
        val out = Channel<String>(Channel.UNLIMITED)
        val link = AppLink(call.request.queryParameters["server"]?.take(64) ?: "?") { out.trySend(it) }
        val writer = launch { for (s in out) outgoing.send(Frame.Text(s)) }
        wiki.apps.addLink(link)
        try {
            for (f in incoming) {
                if (f is Frame.Text) runCatching { link.receive(Json.parseToJsonElement(f.readText()).jsonObject) }
            }
        } finally {
            wiki.apps.removeLink(link)
            out.close()
            writer.cancel()
        }
    }

    route("${AppProtocol.PREFIX}{name}/{path...}") {
        webSocket { appSocket(wiki, grants) }
        handle {
            if (!limiter.tryAcquire(call.clientIp())) {
                call.response.headers.append(HttpHeaders.RetryAfter, "60")
                return@handle call.respondText("アクセスが多すぎます", status = HttpStatusCode.TooManyRequests)
            }
            call.respondApp(wiki, grants)
        }
    }
}

/** /app/<名前>/@<印>/<残り> を分ける。印が無ければ token は null */
private class AppPath(val name: String, val token: String?, val rest: String)

private fun ApplicationCall.appPath(): AppPath? {
    val name = parameters["name"]?.takeIf(AppProtocol::validName) ?: return null
    val prefix = AppProtocol.PREFIX + name
    val raw = request.path()
    if (!raw.startsWith(prefix)) return null
    val after = raw.substring(prefix.length)
    if (after.startsWith("/@")) {
        val token = after.substring(2).substringBefore('/')
        val rest = after.substring(2 + token.length).ifEmpty { "/" }
        return AppPath(name, token, rest)
    }
    return AppPath(name, null, after)
}

/** ログイン（クッキー）から見ている人 */
private fun ApplicationCall.cookieViewer(wiki: PlugWikiCore): Pair<Viewer, String>? {
    val cookie = request.cookies[EditAccess.COOKIE] ?: return null
    val s = wiki.editAccess.session(cookie) ?: return null
    return wiki.viewer(s) to wiki.editAccess.hash(cookie)
}

private fun ApplicationCall.appHeaders() {
    // 移る許可は、埋め込む枠（iframe）のほうにも付いているとき（画面だけを出すページ）だけ効く。
    // 画面を Wiki から切り離す。Wiki のログインを使って Wiki を書き換えられないように
    response.headers.append("Content-Security-Policy", "sandbox ${AppProtocol.SANDBOX_FULL}")
    // 切り離した画面は「どこでもない場所」から読み込むので、読めるようにする（ログインは付かない）
    response.headers.append(HttpHeaders.AccessControlAllowOrigin, "*")
    // URL の印をほかのサイトに渡さない
    response.headers.append("Referrer-Policy", "no-referrer")
    response.headers.append("X-Content-Type-Options", "nosniff")
}

private suspend fun ApplicationCall.respondApp(wiki: PlugWikiCore, grants: AppGrants) {
    val p = appPath() ?: return respond(HttpStatusCode.NotFound)
    val query = request.queryString()
    val q = if (query.isEmpty()) "" else "?$query"
    // /app/名前 → /app/名前/（相対パスが正しく効くように）
    if (p.token == null && p.rest.isEmpty()) return respondRedirect(AppProtocol.PREFIX + p.name + "/" + q)
    appHeaders()
    val method = request.httpMethod
    if (method == HttpMethod.Options) {
        response.headers.append(HttpHeaders.AccessControlAllowMethods, "GET, POST, PUT, PATCH, DELETE")
        request.headers[HttpHeaders.AccessControlRequestHeaders]?.let { response.headers.append(HttpHeaders.AccessControlAllowHeaders, it) }
        response.headers.append(HttpHeaders.AccessControlMaxAge, "600")
        return respond(HttpStatusCode.NoContent)
    }
    if (!wiki.apps.has(p.name)) return respondAppDown(wiki, p.name)

    val readOnly = method == HttpMethod.Get || method == HttpMethod.Head
    val viewer: Viewer? = when (p.token) {
        null -> {
            if (readOnly) {
                // 最初に開いたとき：ログインから見ている人を調べて、URL に印を入れる
                val token = cookieViewer(wiki)?.let { (v, key) -> grants.mint(p.name, v, key) } ?: AppGrants.ANONYMOUS
                response.headers.append(HttpHeaders.CacheControl, "no-store")
                return respondRedirect(AppProtocol.PREFIX + p.name + "/@" + token + p.rest + q)
            }
            cookieViewer(wiki)?.first
        }
        AppGrants.ANONYMOUS -> {
            // ログインする前に開いた画面を、ログインしてから開き直したとき：印を付け直す。
            // 画面の中からの fetch などにはログイン（クッキー）が付かないので、ここには来ない
            if (readOnly && cookieViewer(wiki) != null) {
                response.headers.append(HttpHeaders.CacheControl, "no-store")
                return respondRedirect(AppProtocol.PREFIX + p.name + p.rest + q)
            }
            null
        }
        else -> grants.viewer(p.name, p.token) ?: run {
            // 切れた・知らない印：ページを開き直すときは、印を付け直す
            if (readOnly) {
                response.headers.append(HttpHeaders.CacheControl, "no-store")
                return respondRedirect(AppProtocol.PREFIX + p.name + p.rest + q)
            }
            null
        }
    }

    if ((request.contentLength() ?: 0) > AppProtocol.MAX_REQUEST_BYTES) return respond(HttpStatusCode.PayloadTooLarge)
    val body = if (readOnly) ByteArray(0) else receive<ByteArray>()
    if (body.size > AppProtocol.MAX_REQUEST_BYTES) return respond(HttpStatusCode.PayloadTooLarge)
    val headers = request.headers.entries()
        .filter { it.key.lowercase() !in AppProtocol.HIDDEN_REQUEST_HEADERS }
        .associate { it.key.lowercase() to it.value.joinToString(", ") }
    val req = AppRequest(method.value, p.rest, query, headers, body, viewer)

    val res: AppResponse = try {
        val local = wiki.apps.localApp(p.name)
        withTimeout(AppProtocol.TIMEOUT.toMillis()) {
            if (local != null) withContext(Dispatchers.IO) { local.handle(req) }
            else (wiki.apps.link(p.name) ?: return@withTimeout null)?.request(p.name, req)?.await()
        } ?: return respondAppDown(wiki, p.name)
    } catch (e: TimeoutCancellationException) {
        return respondText("画面のプラグインが答えませんでした（${AppProtocol.TIMEOUT.seconds} 秒）", status = HttpStatusCode.GatewayTimeout)
    } catch (e: java.util.concurrent.TimeoutException) {
        return respondText("画面のプラグインが答えませんでした（${AppProtocol.TIMEOUT.seconds} 秒）", status = HttpStatusCode.GatewayTimeout)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        wiki.log.warn("画面「{}」の {} {} でエラー: {}", p.name, req.method, req.path, e.toString())
        return respondText("画面のプラグインでエラーが起きました", status = HttpStatusCode.BadGateway)
    }
    if (res.body.size > AppProtocol.MAX_RESPONSE_BYTES) return respondText("画面の答えが大きすぎます", status = HttpStatusCode.BadGateway)
    for ((k, v) in res.headers) {
        if (k.lowercase() in AppProtocol.DROPPED_RESPONSE_HEADERS) continue
        runCatching { response.headers.append(k, v) }
    }
    val type = runCatching { ContentType.parse(res.contentType) }.getOrDefault(ContentType.Application.OctetStream)
    respondBytes(res.body, type, HttpStatusCode.fromValue(res.status.coerceIn(100, 599)))
}

private suspend fun ApplicationCall.respondAppDown(wiki: PlugWikiCore, name: String) {
    val html = """<!DOCTYPE html><html lang="ja"><head><meta charset="utf-8"><title>$name</title>
        |<style>body{font-family:sans-serif;color:#666;display:flex;align-items:center;justify-content:center;min-height:90vh;margin:0}</style></head>
        |<body><p>「$name」の画面は、今は使えません（その画面のサーバーにつながっていません）。少したってから開き直してください。</p></body></html>""".trimMargin()
    respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8), HttpStatusCode.ServiceUnavailable)
    wiki.log.debug("画面「{}」は今は使えません", name)
}

/** 画面の JavaScript がつないできた WebSocket を、その画面のプラグインへつなぐ */
private suspend fun DefaultWebSocketServerSession.appSocket(wiki: PlugWikiCore, grants: AppGrants) {
    val p = call.appPath()
    if (p == null) { close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "not found")); return }
    val viewer = when (p.token) {
        null -> call.cookieViewer(wiki)?.first
        AppGrants.ANONYMOUS -> null
        else -> grants.viewer(p.name, p.token)
    }
    val query = call.request.queryString()
    val out = Channel<String>(Channel.UNLIMITED)
    // プラグインが閉じたら（out を閉じたら）、ブラウザーとの線も閉じる
    val writer = launch {
        for (s in out) outgoing.send(Frame.Text(s))
        close(CloseReason(CloseReason.Codes.NORMAL, ""))
    }
    val local = wiki.apps.localApp(p.name)
    try {
        if (local != null) {
            val s = BridgeSocket(p.rest, query, viewer, wiki.apps.pool, sendOut = { out.trySend(it) }, closeOut = { out.close() })
            wiki.apps.pool.execute {
                runCatching { local.onSocket(s) }.onFailure { wiki.log.warn("画面「{}」の WebSocket でエラー: {}", p.name, it.toString()); s.close() }
            }
            try {
                for (f in incoming) if (f is Frame.Text) s.deliver(f.readText())
            } finally {
                s.closedByPeer()
            }
        } else {
            val link = wiki.apps.link(p.name)
            if (link == null) {
                out.close()
                return
            }
            val sid = link.openSocket(p.name, p.rest, query, viewer, AppLink.BrowserEnd({ out.trySend(it) }, { out.close() }))
            try {
                for (f in incoming) if (f is Frame.Text) link.browserMessage(sid, f.readText())
            } finally {
                link.browserClosed(sid)
            }
        }
    } finally {
        out.close()
        writer.join()
    }
}
