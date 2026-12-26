package com.eastcompany.eastsub.plugWiki.core

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import org.slf4j.helpers.NOPLogger
import java.net.URLEncoder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** 上のバーのログアウトボタンと、新しいページを作る画面 */
class HeadbarTest {
    private fun wiki() = PlugWikiCore(
        WikiConfig(pagesDir = Files.createTempDirectory("plugwiki-headbar").resolve("pages"), apiKey = "key", port = 8080, host = "127.0.0.1", mcEmoji = false),
        NOPLogger.NOP_LOGGER,
    )

    private fun q(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

    @Test
    fun logoutButtonReturnsToThePage() = testApplication {
        val w = wiki()
        application { wikiModule(w) }
        val c = createClient { followRedirects = false }
        val cookie = w.sessionCookie("Steve")

        val out = c.get("/list").bodyAsText()
        assertContains(out, "ログイン")
        assertFalse(out.contains("ログアウト"))

        val page = c.get("/list") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
        assertContains(page, "Steve")
        assertContains(page, "ログアウト")

        val r = c.submitForm("/session/logout", parameters { append("back", "/list") }) { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.Found, r.status)
        assertEquals("/list", r.headers[HttpHeaders.Location])
        assertNull(w.editAccess.session(cookie.substringAfter('=')), "許可は消える")

        // よそのサイトには戻さない
        val cookie2 = w.sessionCookie("Alex")
        val r2 = c.submitForm("/session/logout", parameters { append("back", "//evil.example/") }) { header(HttpHeaders.Cookie, cookie2) }
        assertEquals("/session", r2.headers[HttpHeaders.Location])
    }

    @Test
    fun newPageGoesToTheEditor() = testApplication {
        val w = wiki()
        application { wikiModule(w) }
        val c = createClient { followRedirects = false }
        w.write("あるページ", "# あるページ", Source.HUMAN, "Steve")
        assertContains(c.get("/new").bodyAsText(), "作るページの名前")
        assertContains(c.get("/new?parent=" + q("ショップ")).bodyAsText(), "value=\"ショップ/\"")

        val ok = c.get("/new?name=" + q(" ショップ/使い方 "))
        assertEquals(HttpStatusCode.Found, ok.status)
        assertEquals(editUrl("ショップ/使い方"), ok.headers[HttpHeaders.Location])

        assertContains(c.get("/new?name=" + q("a:b")).bodyAsText(), "この名前は使えません")
        assertContains(c.get("/new?name=" + q("_menu")).bodyAsText(), "特別なページ")
        assertContains(c.get("/new?name=" + q("あるページ")).bodyAsText(), "もうあります")
    }
}

/** #app(名前, 高さ, wide) は、そのページの左の列を消す印を付ける */
class AppWideTest {
    @Test
    fun parsesWide() {
        val a = AppBlock.parse("#app(minkai, 820, wide)")!!
        kotlin.test.assertTrue(a.wide)
        assertEquals(820, a.height)
        val b = AppBlock.parse("#app(minkai, wide)")!!
        kotlin.test.assertTrue(b.wide)
        assertEquals(480, b.height)
        assertFalse(AppBlock.parse("#app(minkai/議題, 600)")!!.wide)
        assertNull(AppBlock.parse("#app(minkai, wider)"))
        val f = AppBlock.parse("#app(minkai/議題, full)")!!
        kotlin.test.assertTrue(f.full && !f.wide)
        assertFalse(a.full)
    }
}
