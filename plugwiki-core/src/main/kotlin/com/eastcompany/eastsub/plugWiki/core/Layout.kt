package com.eastcompany.eastsub.plugWiki.core

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.uri
import kotlinx.html.DIV
import kotlinx.html.FlowContent
import kotlinx.html.h3
import kotlinx.html.dialog
import kotlinx.html.FormMethod
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.pre
import kotlinx.html.ButtonType
import kotlinx.html.hiddenInput
import kotlinx.html.strong
import kotlinx.html.textArea
import kotlinx.html.InputType
import kotlinx.html.code
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.script
import kotlinx.html.span
import kotlinx.html.classes
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.div
import kotlinx.html.footer
import kotlinx.html.h1
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.id
import kotlinx.html.iframe
import kotlinx.html.lang
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.style
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.time
import kotlinx.html.title
import kotlinx.html.tr
import kotlinx.html.ul
import kotlinx.html.unsafe
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val DATE_TIME = DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm")

private fun Instant.format(f: DateTimeFormatter): String = f.format(atZone(ZoneId.systemDefault()))

/** 「3日前」のような相対表示 */
internal fun Instant.ago(now: Instant = Instant.now()): String {
    val d = Duration.between(this, now)
    return when {
        d.toMinutes() < 1 -> "たった今"
        d.toHours() < 1 -> "${d.toMinutes()}分前"
        d.toDays() < 1 -> "${d.toHours()}時間前"
        else -> "${d.toDays()}日前"
    }
}

/** パンくず（サイト名 > 親ページ > このページ） */
private class Crumb(val label: String, val href: String?)

/**
 * atwiki 風の 2 カラムレイアウト。
 *
 * ```
 * ヘッドバー（暗い帯）
 * サイト名ヘッダー
 * パンくず
 * ┌左カラム──────┐┌本文カード───────────┐
 * │記事メニュー     ││ページ情報（タイトル・更新日）│
 * │最近更新されたページ││本文                  │
 * └──────────┘└──────────────┘
 * フッター
 * ```
 */
private suspend fun ApplicationCall.respondWiki(
    wiki: PlugWikiCore,
    pageTitle: String,
    crumbs: List<Crumb>,
    status: HttpStatusCode = HttpStatusCode.OK,
    main: DIV.() -> Unit,
) {
    val chrome = wiki.rendering { wiki.chrome() }
    val now = Instant.now()
    val session = editSession(wiki)
    val here = request.uri
    respondHtml(status) {
        lang = "ja"
        head {
            meta(charset = "utf-8")
            meta(name = "viewport", content = "width=device-width, initial-scale=1")
            title { +"$pageTitle - ${chrome.siteTitle}" }
            link(rel = "stylesheet", href = "/static/wiki.css")
            script(src = "/static/inventory.js") { defer = true }
        }
        body {
            header {
                id = "headbar"
                nav {
                    a(href = "/", classes = "brand") { +chrome.siteTitle }
                    ul("headbar-menu") {
                        li { a(href = "/list") { +"ページ一覧" } }
                        li { a(href = PagePaths.urlPath("記法ガイド")) { +"ヘルプ" } }
                        li { a(href = "/emoji") { +"絵文字" } }
                    }
                    // 右端：新しいページと、編集の許可（ログイン・ログアウト）
                    div("headbar-user") {
                        a(href = "/new", classes = "headbar-new") { +"＋ 新しいページ" }
                        if (session != null) {
                            a(href = "/session", classes = "headbar-name") { +session.player }
                            form(action = "/session/logout", method = FormMethod.post, classes = "headbar-logout") {
                                hiddenInput(name = "back") { value = here }
                                button { +"ログアウト" }
                            }
                        } else {
                            a(href = "/session") { +"ログイン" }
                        }
                    }
                }
            }
            div {
                id = "site-header"
                a(href = "/", classes = "site-icon") { +chrome.siteTitle.take(1) }
                a(href = "/", classes = "site-name") { +chrome.siteTitle }
                div("shortcuts") {
                    a(href = "/list") { +"ページ一覧" }
                }
            }
            div {
                id = "breadcrumb"
                ul {
                    crumbs.forEach { c ->
                        li { if (c.href != null) a(href = c.href) { +c.label } else +c.label }
                    }
                }
            }
            div {
                id = "page-bg"
                div {
                    id = "container"
                    div {
                        id = "main-column"
                        div("card") { main() }
                    }
                    div {
                        id = "left-column"
                        div("card") {
                            div("list-title") { +"記事メニュー" }
                            div("wiki-body") {
                                id = "menubar"
                                unsafe { +chrome.menuHtml }
                            }
                        }
                        chrome.rightMenuHtml?.let { html ->
                            div("card") {
                                div("wiki-body") {
                                    id = "submenu"
                                    unsafe { +html }
                                }
                            }
                        }
                        div("card") {
                            div("list-title icon-update") { +"最近更新されたページ" }
                            ul("recent-list") {
                                chrome.recent.forEach { page ->
                                    li {
                                        a(href = PagePaths.urlPath(page.path)) {
                                            p { +page.lastModified.ago(now) }
                                            +page.title
                                        }
                                    }
                                }
                            }
                            div("more-button") { a(href = "/list") { +"もっと見る" } }
                        }
                    }
                }
            }
            footer {
                id = "footer"
                ul {
                    li { a(href = "/") { +"このWikiのTOPへ" } }
                    li { a(href = "/list") { +"全ページ一覧" } }
                }
                p { +"Powered by PlugWiki" }
            }
        }
    }
}

/** ページ上部の情報欄（サイト名・タイトル・最終更新） */
private fun DIV.pageInfo(siteTitle: String, title: String, updated: Instant?) {
    div("page-info") {
        p("small") { +siteTitle }
        h1("page-name") { +title }
        if (updated != null) {
            p("small") {
                +"最終更新："
                time { +updated.format(DATE_TIME) }
            }
        }
    }
}

/** ページの編集・編集記録へのリンクと、誰が書いているページかの表示（人の編集を優先していることは編集記録に出す） */
private fun DIV.pageTools(wiki: PlugWikiCore, path: String) {
    val meta = wiki.meta(path)
    when (meta?.kind) {
        Source.LIVE -> span("badge live") { +"プラグインが自動で更新するページ" }
        Source.RESOURCE -> span("badge resource") { +"プラグインの説明ページ" }
        else -> {}
    }
    if (wiki.notEditableReason(path) == null) a(href = editUrl(path)) { +"編集" }
    if (meta != null) a(href = historyUrl(path)) { +"編集記録" }
    if (!PagePaths.isSpecial(path)) a(href = "/new?parent=" + java.net.URLEncoder.encode(path, Charsets.UTF_8)) { +"この下にページを作る" }
}

/** 新しいページを作る画面（ページ名を入れると、その編集画面へ移る） */
internal suspend fun ApplicationCall.respondNewPage(wiki: PlugWikiCore, name: String, error: String? = null, existing: String? = null) {
    val crumbs = listOf(Crumb(wiki.config.title, "/"), Crumb("新しいページ", null))
    respondWiki(wiki, "新しいページ", crumbs, if (error != null) HttpStatusCode.BadRequest else HttpStatusCode.OK) {
        pageInfo(wiki.config.title, "新しいページ", null)
        div("wiki-body") {
            id = "wikibody"
            if (error != null) p("error") {
                +error
                if (existing != null) {
                    +" "
                    a(href = PagePaths.urlPath(existing)) { +"そのページを開く" }
                }
            }
            form(action = "/new", method = FormMethod.get, classes = "new-page") {
                p { +"作るページの名前を入れてください。" }
                input(type = InputType.text, name = "name", classes = "new-page-name") {
                    value = name
                    placeholder = "例: ショップ/使い方"
                    attributes["autofocus"] = "autofocus"
                    attributes["maxlength"] = "200"
                    attributes["required"] = "required"
                }
                +" "
                button(classes = "small-button") { +"作る" }
            }
            ul {
                li { code { +"/" }; +" で区切ると、その下のページになります（例: "; code { +"ショップ/使い方" }; +"）" }
                li { +"使えない文字: "; code { +"\\ : * ? \" < > |" }; +"。「_」で始まる名前は特別なページなので作れません" }
                li { +"保存するには、マイクラで "; code { +"/wiki login" }; +" を実行して出たリンクを開いておく必要があります" }
            }
        }
    }
}

private fun crumbsFor(wiki: PlugWikiCore, path: String, title: String): List<Crumb> {
    val site = Crumb(wiki.config.title, "/")
    if (path == PagePaths.INDEX) return listOf(site)
    val segments = path.split('/')
    val parents = (1 until segments.size).map { i ->
        val parent = segments.take(i).joinToString("/")
        Crumb(segments[i - 1], if (wiki.pageExists(parent)) PagePaths.urlPath(parent) else null)
    }
    return listOf(site) + parents + Crumb(title, null)
}

internal suspend fun ApplicationCall.respondPage(wiki: PlugWikiCore, path: String) {
    val page = wiki.rendering { wiki.renderPage(path) } ?: return respondNotFound(wiki, path)
    // ?wiki を付けて開くと、画面だけのページもふつうの形で出す（編集ボタンなどを使いたいとき）
    if (page.fullApp != null && "wiki" !in request.queryParameters) return respondFullApp(wiki, page.title, page.fullApp)
    respondWiki(wiki, page.title, crumbsFor(wiki, path, page.title)) {
        pageInfo(wiki.config.title, page.title, page.lastModified)
        div("wiki-body") {
            id = "wikibody"
            unsafe { +page.html }
        }
        // 編集ボタンや「誰が書いているページか」は、本文を読み終えたところ（一番下）に出す
        div("page-tools page-foot") { pageTools(wiki, path) }
    }
}

/** 画面だけのページ（`#app(名前, full)`）。Wiki のヘッダー・メニュー・題名・CSS は何も出さない */
private suspend fun ApplicationCall.respondFullApp(wiki: PlugWikiCore, pageTitle: String, app: AppBlock) {
    respondHtml {
        lang = "ja"
        head {
            meta(charset = "utf-8")
            meta(name = "viewport", content = "width=device-width, initial-scale=1")
            title { +"$pageTitle - ${wiki.config.title}" }
            style { unsafe { +"html,body{margin:0;height:100%;overflow:hidden}iframe{display:block;border:0;width:100%;height:100%}" } }
        }
        body {
            iframe {
                src = app.src
                attributes["title"] = pageTitle
                attributes["sandbox"] = AppProtocol.SANDBOX_FULL
            }
        }
    }
}

internal suspend fun ApplicationCall.respondNotFound(wiki: PlugWikiCore, path: String) {
    respondWiki(wiki, path, crumbsFor(wiki, path, path), HttpStatusCode.NotFound) {
        pageInfo(wiki.config.title, path, null)
        div("wiki-body") {
            id = "wikibody"
            p { +"このページはまだ作成されていません。" }
            if (wiki.notEditableReason(path) == null) {
                p { a(href = editUrl(path)) { +"このページを作る" } }
            }
            p("note") { +"pages フォルダに「$path.md」を置くか、API で送っても作成されます。" }
        }
    }
}

internal suspend fun ApplicationCall.respondPageList(wiki: PlugWikiCore) {
    val pages = wiki.listPages().sortedBy { it.path }
    val crumbs = listOf(Crumb(wiki.config.title, "/"), Crumb("ページ一覧", null))
    respondWiki(wiki, "ページ一覧", crumbs) {
        pageInfo(wiki.config.title, "ページ一覧", null)
        div("wiki-body") {
            id = "wikibody"
            p { +"全 ${pages.size} ページ" }
            table {
                thead { tr { th { +"ページ" }; th { +"ページ名" }; th { +"最終更新" } } }
                tbody {
                    pages.forEach { p ->
                        tr {
                            td { a(href = PagePaths.urlPath(p.path)) { +p.title } }
                            td("path") { +p.path }
                            td { +p.lastModified.format(DATE_TIME) }
                        }
                    }
                }
            }
            val parts = wiki.listParts()
            if (parts.isNotEmpty()) {
                val unused = parts.count { it.usedIn.isEmpty() }
                h2 { id = "parts"; +"部品（${parts.size}）" }
                p("note") {
                    +"プラグインが用意した部品と、それを "
                    code { +"#part(名前)" }
                    +" で使っているページです。"
                    if (unused > 0) {
                        strong("part-unused") { +"どのページでも使われていない部品が $unused 個あります。" }
                        +"使うなら、ページを編集して右クリック →「＋ 入れる」→「🧩 部品…」から入れてください。"
                    }
                }
                val titles = pages.associate { it.path to it.title }
                table("parts-table") {
                    thead { tr { th { +"プラグイン" }; th { +"部品" }; th { +"概要" }; th { +"使っているページ" } } }
                    tbody {
                        parts.forEach { p ->
                            tr(if (p.usedIn.isEmpty()) "unused" else null) {
                                td { +p.group }
                                td { a(href = PagePaths.urlPath(p.path)) { +p.name } }
                                td { +(p.summary ?: "（概要なし）") }
                                td {
                                    if (p.usedIn.isEmpty()) {
                                        span("part-unused") { +"⚠ どのページでも使われていません" }
                                        +" "
                                        code { +"#part(${p.ref})" }
                                    } else {
                                        p.usedIn.forEachIndexed { i, u ->
                                            if (i > 0) +"、"
                                            a(href = PagePaths.urlPath(u)) { +(titles[u] ?: u) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 使える絵文字の一覧（Minecraft と、リソースパックのアイテム）。クリックすると `:名前:` をコピーする */
internal suspend fun ApplicationCall.respondEmojiList(wiki: PlugWikiCore) {
    val textures = wiki.textures()
    val names = textures?.names().orEmpty()
    val packs = wiki.packEmoji()
    val packNames = packs?.names().orEmpty()
    val crumbs = listOf(Crumb(wiki.config.title, "/"), Crumb("絵文字一覧", null))
    respondWiki(wiki, "絵文字一覧", crumbs) {
        pageInfo(wiki.config.title, "絵文字一覧", null)
        div("wiki-body") {
            id = "wikibody"
            if (names.isNotEmpty() || packNames.isNotEmpty()) {
                input(type = InputType.search, classes = "emoji-search") {
                    id = "emoji-search"
                    placeholder = "名前で絞り込む（例: sword）"
                }
            }
            when {
                textures == null -> p { +"Minecraft の絵文字は無効になっています（config.yml の mc-emoji）。" }
                names.isEmpty() -> p { +"Minecraft の画像を準備しています。しばらくしてから開き直してください。" }
                else -> {
                    p {
                        +"Minecraft ${textures.resolvedVersion} の画像を、本文に "
                        code { +":diamond:" }
                        +" のように書くと絵文字で表示されます。名前は Material の ID（"
                        code { +"Material.DIAMOND_SWORD" }
                        +" → "
                        code { +":diamond_sword:" }
                        +"）です。クリックするとコピーできます。全 ${names.size} 個。"
                    }
                    emojiList(names)
                }
            }
            if (packs != null) {
                h2 { +"リソースパックのアイテム" }
                when {
                    !packs.isReady -> p { +"リソースパックを読んでいます。しばらくしてから開き直してください。" }
                    packNames.isEmpty() -> p { +"プラグインが配っている zip（putDownload）に、アイテム（assets/<名前空間>/items）のあるリソースパックがありません。" }
                    else -> {
                        p {
                            +"リソースパック ${packs.packCount} 個のアイテムです。"
                            code { +":名前空間.ID:" }
                            +"（例: "
                            code { +":${packNames.first()}:" }
                            +"）と書きます。全 ${packNames.size} 個。表で並べたページ: "
                            a(href = PagePaths.urlPath(PagePaths.PACK_EMOJI)) { +PagePaths.PACK_EMOJI }
                        }
                        packNames.groupBy { it.substringBefore('.') }.forEach { (ns, list) ->
                            h3 { +ns }
                            emojiList(list)
                        }
                    }
                }
            }
            if (names.isNotEmpty() || packNames.isNotEmpty()) {
                script {
                    unsafe {
                        +"""
                        (function(){
                          var q=document.getElementById('emoji-search'), items=document.querySelectorAll('.emoji-list li');
                          q.addEventListener('input',function(){var v=q.value.trim().toLowerCase();
                            items.forEach(function(li){li.style.display=li.dataset.name.indexOf(v)>=0?'':'none';});});
                          items.forEach(function(li){li.addEventListener('click',function(){
                            var t=':'+li.dataset.name+':'; if(navigator.clipboard) navigator.clipboard.writeText(t);
                            li.classList.add('copied'); setTimeout(function(){li.classList.remove('copied');},800);});});
                        })();
                        """.trimIndent()
                    }
                }
            }
        }
    }
}

private fun FlowContent.emojiList(names: List<String>) {
    ul("emoji-list") {
        names.forEach { n ->
            li {
                attributes["data-name"] = n
                title = ":$n:"
                img(src = emojiUrl(n), alt = ":$n:", classes = "mc-emoji") { attributes["loading"] = "lazy" }
                span { +n }
            }
        }
    }
}

// ---- 編集 ----

private fun editCrumbs(wiki: PlugWikiCore, path: String, label: String) =
    listOf(Crumb(wiki.config.title, "/"), Crumb(path, if (wiki.pageExists(path)) PagePaths.urlPath(path) else null), Crumb(label, null))

/** 編集画面。ゲーム内の `/plugwiki login` のリンクで許可を受けたブラウザーだけが保存でき、保存するとすぐ反映される */
internal suspend fun ApplicationCall.respondEditor(
    wiki: PlugWikiCore, path: String, text: String? = null, error: String? = null, notice: String? = null,
    loginOnly: Boolean = false,
) {
    val reason = wiki.notEditableReason(path)
    val current = wiki.getPage(path)
    val status = if (reason != null || loginOnly) HttpStatusCode.Forbidden else HttpStatusCode.OK
    respondWiki(wiki, "$path の編集", editCrumbs(wiki, path, "編集"), status) {
        pageInfo(wiki.config.title, "$path の編集", null)
        div("wiki-body") {
            id = "wikibody"
            if (reason != null) {
                p { +reason }
                return@div
            }
            val session = editSession(wiki)
            if (error != null) p("error") { +error }
            if (notice != null) p("note") { strong { +notice } }
            if (session == null) {
                div("login-needed") {
                    strong { +(if (loginOnly) "編集するには、マイクラでの確認が要ります。" else "保存するには、マイクラでの確認が要ります。") }
                    +" マイクラで "
                    code { +"/wiki login" }
                    +"（プロキシでは "
                    code { +"/vwiki login" }
                    +"）を実行して、チャットに出たリンクをクリックしてください。そのブラウザーで ${wiki.editAccess.sessionLabel}、保存するとすぐ反映されるようになります（荒らし対策。編集した人としてマイクラの名前が残ります）。"
                }
                if (loginOnly) {
                    p { a(href = PagePaths.urlPath(path)) { +"ページに戻る" } }
                    return@div
                }
            }
            wiki.meta(path)?.let { m ->
                if (m.kind == Source.RESOURCE) p("note") {
                    +"このページはプラグインの説明ページです。編集すると、人の編集が優先され、プラグインが送ってくる内容では上書きされなくなります。"
                }
            }
            form(action = editUrl(path), method = FormMethod.post, classes = "editor") {
                hiddenInput(name = "base") { value = current?.let(PageMetaStore::hash) ?: "new" }
                div("editor-toolbar") {
                    button(type = ButtonType.button, classes = "toggle-preview") {
                        title = "保存する前に、出来上がりのページを見ます（もう一度押すと、編集に戻ります）"
                        attributes["aria-pressed"] = "false"
                        attributes["hidden"] = "hidden"
                        +"👁 出来上がりを見る"
                    }
                    if (session != null) {
                        span("note paste-on") {
                            +"${session.player} として編集中（${session.expiresAt.format(DATE_TIME)} まで）。画像はドラッグ、貼り付け（Ctrl+V）、右クリック →「🖼 画像を貼る」でファイルから入れられます。"
                        }
                    }
                }
                div("editor-wrap") {
                    textArea(rows = "24", classes = "editor-text") {
                        name = "text"
                        attributes["data-paste"] = if (session != null) "1" else "0"
                        attributes["data-max-bytes"] = (wiki.config.maxFileMb.toLong() * 1024 * 1024).toString()
                        +(text ?: current ?: "# $path\n\n")
                    }
                    div("editor-preview wiki-body") { id = "editor-preview"; attributes["data-path"] = path }
                }
                p {
                    button(classes = "editor-save") {
                        if (session == null) attributes["disabled"] = "disabled"
                        +"保存"
                    }
                }
            }
            script(src = "/static/codemirror.js") { defer = true }
            script(src = "/static/editor.js") { defer = true }
            p("note") {
                +"書き方は "
                a(href = PagePaths.urlPath("記法ガイド")) { +"記法ガイド" }
                +" を見てください。"
                if (session != null) {
                    +" 編集の許可は "
                    a(href = "/session") { +"こちら" }
                    +" でやめられます（共用の PC など）。"
                }
            }
        }
    }
}

/** Web で編集する許可（ブラウザーのクッキー）。無ければ null */
internal fun ApplicationCall.editSession(wiki: PlugWikiCore): EditAccess.Session? =
    wiki.editAccess.session(request.cookies[EditAccess.COOKIE])

/** 編集の許可の画面（/token/ のリンクを開いた後） */
internal suspend fun ApplicationCall.respondEditAccess(wiki: PlugWikiCore, session: EditAccess.Session?, error: String?) {
    val crumbs = listOf(Crumb(wiki.config.title, "/"), Crumb("編集の許可", null))
    respondWiki(wiki, "編集の許可", crumbs, if (error != null) HttpStatusCode.Forbidden else HttpStatusCode.OK) {
        pageInfo(wiki.config.title, "編集の許可", null)
        div("wiki-body") {
            id = "wikibody"
            if (error != null) p("error") { +error }
            if (session != null) {
                p {
                    strong { +session.player }
                    +" として、このブラウザーで Wiki を編集できます（${session.expiresAt.format(DATE_TIME)} まで）。"
                }
                if (wiki.isAdmin(session)) p { strong { +"管理者" }; +" として扱われます。" }
                p {
                    +"ページの下の「編集」から書いて保存すると、すぐ反映されます。編集記録には ${session.player} の名前が残ります。"
                    +"編集画面の本文には、画像をコピー＆ペースト（Ctrl+V）するか、画像ファイルをドラッグして貼れます（大きい画像は自動で縮小します）。"
                }
                form(action = "/session/logout", method = FormMethod.post) {
                    button(classes = "small-button") { +"このブラウザーの許可をやめる" }
                }
            } else if (error == null) {
                p {
                    +"このブラウザーには、編集の許可がありません。マイクラで "
                    code { +"/wiki login" }
                    +" を実行して、チャットに出たリンクを開いてください。"
                }
            }
            p { a(href = "/") { +"トップページへ" } }
        }
    }
}

/** 編集記録 */
internal suspend fun ApplicationCall.respondHistory(wiki: PlugWikiCore, path: String) {
    val meta = wiki.meta(path)
    respondWiki(wiki, "$path の編集記録", editCrumbs(wiki, path, "編集記録")) {
        pageInfo(wiki.config.title, "$path の編集記録", null)
        div("wiki-body") {
            id = "wikibody"
            if (meta == null) {
                p { +"記録はまだありません。" }
                return@div
            }
            meta.humanEdit?.let { h ->
                p {
                    strong { +"${h.by} さんの編集を優先しています" }
                    +"（${h.at.format(DATE_TIME)}）。プラグインがこの編集を取り込んだ版を送ってくるまで、プラグインの内容では上書きしません。"
                }
                if (meta.pluginPending != null) p("note") { +"プラグインから届いた新しい版は、反映せずに取ってあります。" }
            }
            table {
                thead { tr { th { +"日時" }; th { +"だれ" }; th { +"内容" }; th { +"版" } } }
                tbody {
                    val currentHash = wiki.getPage(path)?.let(PageMetaStore::hash)
                    meta.history.asReversed().forEach { e ->
                        tr {
                            td { +e.at.format(DATE_TIME) }
                            td { +(e.by ?: e.source.label) }
                            td { +e.note }
                            td {
                                val rev = e.rev
                                when {
                                    rev == null -> {}
                                    RevisionStore.hashOf(rev) == currentHash -> { a(href = revisionUrl(path, rev)) { +"見る" }; +"（今の版）" }
                                    else -> a(href = revisionUrl(path, rev)) { +"見る・戻す" }
                                }
                            }
                        }
                    }
                }
            }
            p("note") { +"前の版は、最近の ${PageMetaStore.MAX_HISTORY} 件の記録の分だけ残ります。プラグインが自動で更新するページの版は残りません。" }
        }
    }
}

/** 保存した前の版。今の版との違いと、その版で編集画面を開くボタン */
internal suspend fun ApplicationCall.respondRevision(wiki: PlugWikiCore, path: String, revId: String) {
    val text = wiki.revision(path, revId)
    if (text == null) {
        respondWiki(wiki, "$path の前の版", editCrumbs(wiki, path, "前の版"), HttpStatusCode.NotFound) {
            pageInfo(wiki.config.title, "$path の前の版", null)
            div("wiki-body") { p { +"その版は見つかりません（古くなって消えたか、番号の間違い）。" } }
        }
        return
    }
    val label = revisionLabel(wiki, path, revId)
    val current = wiki.getPage(path)
    val isCurrent = current != null && PageMetaStore.hash(current) == RevisionStore.hashOf(revId)
    val reason = wiki.notEditableReason(path)
    val preview = wiki.rendering { wiki.renderText(text, path) }
    respondWiki(wiki, "$path の前の版", editCrumbs(wiki, path, "前の版")) {
        pageInfo(wiki.config.title, "$path の前の版", null)
        div("wiki-body") {
            id = "wikibody"
            p { +"$label の版です。" }
            when {
                isCurrent -> p("note") { +"今の版と同じです。" }
                reason != null -> p("note") { +reason }
                else -> {
                    p { a(href = editUrl(path) + "?rev=" + revId, classes = "download-button restore") { +"この版に戻す" } }
                    p("note") { +"押すと、この版の本文で編集画面が開きます。保存すると戻ります。" }
                }
            }
            p { a(href = historyUrl(path)) { +"編集記録に戻る" } }
            if (!isCurrent) {
                h2 { +"今の版との違い" }
                val diff = LineDiff.diff(text, current.orEmpty())
                if (diff == null) {
                    p("note") { +"長すぎて比べられません。" }
                } else {
                    p("note") { +"赤はこの版にあって今の版に無い行、緑は今の版で増えた行です。" }
                    pre("diff") {
                        diff.forEach { line ->
                            when (line.kind) {
                                LineDiff.Kind.SAME -> span { +"  ${line.text}\n" }
                                LineDiff.Kind.REMOVED -> span("del") { +"- ${line.text}\n" }
                                LineDiff.Kind.ADDED -> span("ins") { +"+ ${line.text}\n" }
                            }
                        }
                    }
                }
            }
            h2 { +"この版の表示" }
            div("draft-preview") {
                preview.title?.let { h1("page-name") { +it } }
                unsafe { +preview.html }
            }
        }
    }
}

/** 版の説明（日時・だれ・内容） */
internal fun revisionLabel(wiki: PlugWikiCore, path: String, revId: String): String =
    wiki.meta(path)?.history?.lastOrNull { it.rev == revId }
        ?.let { "${it.at.format(DATE_TIME)}（${it.by ?: it.source.label}：${it.note}）" } ?: revId

// ---- AI への指示書 ----

/** AI に貼る案内文（コピーボタン付き）と、全文付きファイルのダウンロード */
internal suspend fun ApplicationCall.respondAiPage(wiki: PlugWikiCore) {
    val crumbs = listOf(Crumb(wiki.config.title, "/"), Crumb("AI に頼む", null))
    respondWiki(wiki, "AI にプラグインを対応させる", crumbs) {
        pageInfo(wiki.config.title, "AI にプラグインを対応させる", null)
        div("wiki-body") {
            id = "wikibody"
            p { +"プラグインを作っている AI（Claude Code など）に、次の文を貼って送ってください。AI が最新の指示書を読んで、Wiki に載せる内容を質問しながら組み込みます。" }
            h2 { +"AI に貼る文" }
            pre("ai-bootstrap") {
                id = "ai-bootstrap"
                +wiki.aiBootstrap()
            }
            p {
                button(type = ButtonType.button, classes = "editor-save") {
                    id = "ai-copy"
                    // http（https でない）のサイトでは navigator.clipboard が使えないので、選択してコピーする方法に切り替える
                    attributes["onclick"] = COPY_SCRIPT
                    +"コピー"
                }
            }
            h2 { +"URL を読めない AI のとき" }
            p {
                +"ブラウザ版の ChatGPT など、この Wiki の URL を読めない・コマンドを使えない AI には、ファイルを添付して「この指示書に従って」と送ってください。ファイルには今の版の指示書が全文入っています（URL から取れる AI は、そちらの最新版を使います）。"
            }
            p { a(href = PagePaths.AI_GUIDE_DOWNLOAD, classes = "download-button") { attributes["download"] = ""; +"指示書をダウンロード" } }
            h2 { +"指示書の中身" }
            p {
                a(href = PagePaths.AI_GUIDE_RAW) { +"指示書の全文を見る" }
                +"（版 ${wiki.aiGuideVersion()}）。API キーは入っていないので、そのまま渡して大丈夫です。"
            }
        }
    }
}

/** 編集・編集記録の URL（トップページ index も「/edit/index」になるよう、ページ名から作る） */
internal fun editUrl(path: String) = "/edit/" + PagePaths.encodePath(path)
internal fun historyUrl(path: String) = "/history/" + PagePaths.encodePath(path)
internal fun revisionUrl(path: String, rev: String) = historyUrl(path) + "?rev=" + rev

private const val COPY_SCRIPT = "var t=document.getElementById('ai-bootstrap').innerText,b=document.getElementById('ai-copy');" +
    "function ok(){b.textContent='コピーしました'}" +
    "function old(){var a=document.createElement('textarea');a.value=t;document.body.appendChild(a);a.select();" +
    "try{document.execCommand('copy');ok()}catch(e){b.textContent='選択してコピーしてください'}document.body.removeChild(a)}" +
    "if(navigator.clipboard&&window.isSecureContext){navigator.clipboard.writeText(t).then(ok,old)}else{old()}"
