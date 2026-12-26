package com.eastcompany.eastsub.plugWiki.core

import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Block
import org.commonmark.node.Document
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.HardLineBreak
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.CustomBlock
import org.commonmark.node.Heading
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.OrderedList
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.parser.PostProcessor
import org.commonmark.renderer.NodeRenderer
import org.commonmark.renderer.html.AttributeProvider
import org.commonmark.renderer.html.HtmlNodeRendererContext
import org.commonmark.renderer.html.HtmlRenderer
import java.util.IdentityHashMap

/**
 * Markdown → HTML。
 * 追加の記法（atwiki と同じ形）:
 * - `[[ページ名]]` / `[[表示名>ページ名]]` / `[[表示名>https://...]]`
 * - `#contents` だけの行 → 見出しの目次
 * - `#region` / `#region(タイトル)` 〜 `#endregion` → 折りたたみ（クリックで開く）
 * 存在しないページへのリンクには class="missing" を付ける。
 */
class MarkdownRenderer(
    allowHtml: Boolean,
    private val pageExists: (String) -> Boolean,
    /** `:名前:` の絵文字があるか（Minecraft の画像） */
    private val emojiExists: (String) -> Boolean = { false },
    /** `#ls` に出すページ名の一覧（特別なページを除く） */
    private val pagePaths: () -> List<String> = { emptyList() },
) {

    private val extensions = listOf(
        TablesExtension.create(),
        StrikethroughExtension.create(),
        AutolinkExtension.create(),
    )

    // WikiLink はオートリンクより先に処理する（[[名前>https://..]] の URL を先に拾われないように）
    private val parser = Parser.builder()
        // 編集画面のプレビューで、カーソルのある行のかたまりを探すため（data-line）
        .includeSourceSpans(org.commonmark.parser.IncludeSourceSpans.BLOCKS)
        .postProcessor(WikiLinkPostProcessor)
        .postProcessor(EmojiPostProcessor(emojiExists))
        .extensions(extensions)
        .build()

    private val html = HtmlRenderer.builder()
        .extensions(extensions)
        .escapeHtml(!allowHtml)
        .sanitizeUrls(true)
        .attributeProviderFactory { WikiAttributes() }
        .nodeRendererFactory { RegionRenderer(it) }
        .nodeRendererFactory { PartRenderer(it) }
        .nodeRendererFactory { AppRenderer(it) }
        .nodeRendererFactory { InventoryDescRenderer(it) }
        .nodeRendererFactory { ColorSpanRenderer(it) }
        .nodeRendererFactory { InventoryRenderer(it, emojiExists) }
        .build()

    /** @property titleLine タイトルにした `# 見出し` が元の本文の何行目か（行の印を付けたときだけ） */
    /** @property fullApp `#app(名前, full)` があれば、その画面（ページにはこの画面だけを出す） */
    data class Rendered(val title: String?, val html: String, val titleLine: Int? = null, val fullApp: AppBlock? = null)

    /** 描画中だけ使う情報（見出しの id と目次） */
    private class RenderState {
        val headingIds = IdentityHashMap<Heading, String>()
        val tocLists = IdentityHashMap<Node, Unit>()
        val pageLists = IdentityHashMap<Node, Unit>()
        var cellStyles = IdentityHashMap<Node, Colors.Style>()

        /** 本文に書かれた画像の通し番号（編集画面で、プレビューの画像と本文の `![..](..)` を結び付ける） */
        var imageIndex = 0

        /** かたまり → 元の本文の行（編集画面のプレビューだけ。data-line） */
        val lines = IdentityHashMap<Node, Int>()
    }

    private val state = ThreadLocal<RenderState>()

    /**
     * @param takeTitle 先頭の `# 見出し` をタイトルとして取り出し、本文からは除く
     * @param lineOrigin 渡すと、かたまりに元の本文の行の印（data-line）を付ける。[markdown] の各行が、元の本文の何行目か
     */
    fun render(markdown: String, takeTitle: Boolean = true, lineOrigin: IntArray? = null): Rendered {
        val (prepared, preparedOrigin) = prepareLinesWithOrigin(markdown)
        val doc = parser.parse(prepared)
        // 整えたあとの行 → 元の本文の行
        fun originLine(n: Node): Int? {
            val i = n.sourceSpans.firstOrNull()?.lineIndex ?: return null
            val mid = preparedOrigin.getOrNull(i) ?: return null
            return if (lineOrigin == null) mid else lineOrigin.getOrNull(mid)
        }
        wrapParts(doc)
        wrapRegions(doc)
        InventoryGui.transform(doc)
        val cellStyles = Colors.apply(doc)
        McFormat.apply(doc)
        var title: String? = null
        var titleLine: Int? = null
        val first = doc.firstChild
        if (takeTitle && first is Heading && first.level == 1) {
            title = plainText(first).trim().ifEmpty { null }
            if (lineOrigin != null) titleLine = originLine(first)
            first.unlink()
        }

        val st = RenderState()
        if (lineOrigin != null) {
            doc.accept(object : AbstractVisitor() {
                override fun visitChildren(parent: Node) {
                    if ((parent is Block && parent !is Document) || parent is org.commonmark.ext.gfm.tables.TableRow) originLine(parent)?.let { st.lines[parent] = it }
                    if (parent is InventoryBlock) parent.sourceLine = st.lines[parent]
                    super.visitChildren(parent)
                }
            })
        }
        st.cellStyles = cellStyles
        val headings = mutableListOf<Heading>()
        val tocMarkers = mutableListOf<Paragraph>()
        val lsMarkers = mutableListOf<Pair<Paragraph, String>>()
        val appMarkers = mutableListOf<Pair<Paragraph, AppBlock>>()
        val inventories = mutableListOf<InventoryBlock>()
        doc.accept(object : AbstractVisitor() {
            override fun visit(heading: Heading) {
                st.headingIds[heading] = "h${headings.size + 1}"
                headings += heading
            }

            override fun visit(customBlock: CustomBlock) {
                if (customBlock is InventoryBlock) inventories += customBlock
                visitChildren(customBlock)
            }

            override fun visit(paragraph: Paragraph) {
                val text = paragraph.firstChild
                val marker = (text as? Text)?.takeIf { it.next == null }?.literal?.trim()
                val ls = marker?.let { LS_MARKER.matchEntire(it) }
                val app = marker?.let { AppBlock.parse(it) }
                when {
                    marker != null && TOC_MARKER.matches(marker) -> tocMarkers += paragraph
                    ls != null -> lsMarkers += paragraph to ls.groupValues[1].trim()
                    app != null -> appMarkers += paragraph to app
                    else -> visitChildren(paragraph)
                }
            }
        })
        // GUI のマスの `-> #見出し` のリンク先（同じ文字の見出しが複数あれば、先のもの）
        if (inventories.isNotEmpty()) {
            val ids = LinkedHashMap<String, String>()
            for (h in headings) ids.putIfAbsent(headingText(h), st.headingIds.getValue(h))
            for (inv in inventories) inv.headings = ids
        }
        for (marker in tocMarkers) {
            val toc = buildToc(headings, st)
            marker.insertBefore(toc)
            marker.unlink()
        }

        for ((marker, app) in appMarkers) {
            marker.insertBefore(app)
            marker.unlink()
        }
        if (lsMarkers.isNotEmpty()) {
            val paths = pagePaths()
            for ((marker, prefix) in lsMarkers) {
                marker.insertBefore(buildPageList(paths, prefix, st))
                marker.unlink()
            }
        }

        state.set(st)
        try {
            return Rendered(title, html.render(doc), titleLine, appMarkers.firstOrNull { it.second.full }?.second)
        } finally {
            state.remove()
        }
    }

    /**
     * 行ごとの下ごしらえ。コードブロック内はそのまま。
     * - 行の先頭が `//` の行は、編集画面でだけ見えるコメントなので消す（atwiki と同じ。字下げした行は消さない）
     * - `#region` の行を前後の空行で区切り、独立した段落にする（空行が無いと直前のリストや段落にくっついてしまうため）
     */
    private fun prepareLinesWithOrigin(markdown: String): Pair<String, IntArray> {
        var inFence = false
        val out = ArrayList<String>()
        val origin = ArrayList<Int>()
        markdown.lines().forEachIndexed { i, line ->
            val t = line.trim()
            if (t.startsWith("```") || t.startsWith("~~~")) inFence = !inFence
            val add = when {
                inFence -> listOf(line)
                isComment(line) -> emptyList()
                REGION_START.matches(t) || REGION_END.matches(t) -> listOf("", t, "")
                else -> listOf(line)
            }
            for (l in add) {
                out += l
                origin += i
            }
        }
        return out.joinToString("\n") to origin.toIntArray()
    }

    /** [Parts.expand] が差し込んだ部品（`#partbegin` 〜 `#partend` の段落）を [PartBlock] にまとめる */
    private fun wrapParts(parent: Node) {
        var node = parent.firstChild
        while (node != null) {
            val begin = markerText(node)?.let { Parts.BEGIN.matchEntire(it) }
            if (begin == null) {
                node = node.next
                continue
            }
            val raw = Parts.decode(begin.groupValues[1])
            val missing = raw.startsWith(Parts.MISSING_PREFIX)
            val part = PartBlock(raw.removePrefix(Parts.MISSING_PREFIX), missing)
            part.sourceSpans = node.sourceSpans
            node.insertBefore(part)
            var cur = node.next
            node.unlink()
            while (cur != null) {
                val next = cur.next
                if (markerText(cur) == Parts.END) {
                    cur.unlink()
                    cur = next
                    break
                }
                part.appendChild(cur)
                cur = next
            }
            node = cur
        }
    }

    /** `#region` 段落から `#endregion` 段落までを [Region] にまとめる（入れ子可） */
    private fun wrapRegions(parent: Node) {
        var node = parent.firstChild
        while (node != null) {
            val title = regionStart(node)
            if (title == null) {
                if (node.firstChild != null) wrapRegions(node)
                node = node.next
                continue
            }
            val region = Region(title.trim().ifEmpty { "..." })
            region.sourceSpans = node.sourceSpans
            node.insertBefore(region)
            var cur = node.next
            node.unlink()
            var depth = 0
            while (cur != null) {
                val next = cur.next
                if (isRegionEnd(cur)) {
                    if (depth == 0) {
                        cur.unlink()
                        cur = next
                        break
                    }
                    depth--
                } else if (regionStart(cur) != null) {
                    depth++
                }
                region.appendChild(cur)
                cur = next
            }
            wrapRegions(region)
            node = cur
        }
    }

    private fun markerText(node: Node): String? {
        if (node !is Paragraph) return null
        val text = node.firstChild
        return if (text is Text && text.next == null) text.literal.trim() else null
    }

    private fun regionStart(node: Node): String? =
        markerText(node)?.let { REGION_START.matchEntire(it) }?.let { it.groupValues[1] }

    private fun isRegionEnd(node: Node): Boolean = markerText(node)?.let { REGION_END.matches(it) } ?: false

    /**
     * `#ls` / `#ls(階層)`：ページ名の階層どおりの入れ子のリスト。
     * 階層だけでページが無いもの（`サッカー/操作方法` はあるが `サッカー` は無い など）は文字で出す。
     */
    private fun buildPageList(paths: List<String>, prefix: String, st: RenderState): Node {
        val base = PagePaths.normalize(prefix)?.takeIf { prefix.isNotEmpty() }
        val existing = paths.toSet()
        val targets = paths.filter { it != PagePaths.INDEX && (base == null || it.startsWith("$base/")) }.sorted()
        if (targets.isEmpty()) return Paragraph().apply { appendChild(Text("（ページはまだありません）")) }

        class TreeNode(val path: String) { val children = sortedMapOf<String, TreeNode>() }
        val root = TreeNode(base.orEmpty())
        for (p in targets) {
            val rel = if (base == null) p else p.removePrefix("$base/")
            var node = root
            var acc = base
            for (seg in rel.split('/')) {
                acc = if (acc == null) seg else "$acc/$seg"
                node = node.children.getOrPut(seg) { TreeNode(acc) }
            }
        }

        fun list(node: TreeNode): BulletList = BulletList().apply {
            isTight = true
            for ((seg, child) in node.children) {
                val label: Node = if (child.path in existing) {
                    Link(PagePaths.urlPath(child.path), null).apply { appendChild(Text(seg)) }
                } else Text(seg)
                appendChild(ListItem().apply {
                    appendChild(Paragraph().apply { appendChild(label) })
                    if (child.children.isNotEmpty()) appendChild(list(child))
                })
            }
        }
        return list(root).also { st.pageLists[it] = Unit }
    }

    /** 見出しの階層どおりに入れ子のリストを作る */
    private fun buildToc(headings: List<Heading>, st: RenderState): BulletList {
        val root = BulletList().apply { isTight = true }
        st.tocLists[root] = Unit
        if (headings.isEmpty()) return root
        val stack = ArrayDeque<Pair<Int, BulletList>>()
        stack.addLast(headings.minOf { it.level } to root)
        var lastItem: ListItem? = null
        for (h in headings) {
            while (stack.size > 1 && h.level < stack.last().first) stack.removeLast()
            if (h.level > stack.last().first && lastItem != null) {
                val sub = BulletList().apply { isTight = true }
                lastItem.appendChild(sub)
                stack.addLast(h.level to sub)
            }
            val link = Link("#" + st.headingIds.getValue(h), null).apply { tocLabel(h).forEach(::appendChild) }
            val item = ListItem().apply { appendChild(Paragraph().apply { appendChild(link) }) }
            stack.last().second.appendChild(item)
            lastItem = item
        }
        return root
    }

    /** 見出しの文字から絵文字を除いたもの（`### :diamond: ダイヤ` → `ダイヤ`）。GUI のマスの `-> #見出し` と比べる */
    private fun headingText(heading: Heading): String =
        tocLabel(heading).filterIsInstance<Text>().joinToString("") { it.literal }.replace(Regex("\\s+"), " ").trim()

    /**
     * 目次の 1 行の中身。見出しの文字に、見出しの絵文字（`:diamond:` などの画像）だけを残す。
     * 太字・色・リンクなどは外して文字にする（目次の行はリンクなので、リンクを入れ子にしない）
     */
    private fun tocLabel(heading: Heading): List<Node> {
        val parts = mutableListOf<Node>()
        val text = StringBuilder()
        fun flush() {
            if (text.isNotEmpty()) parts += Text(text.toString())
            text.clear()
        }
        fun walk(n: Node) {
            when {
                n is Image && n.destination.startsWith(EMOJI_PREFIX) -> {
                    flush()
                    parts += Image(n.destination, n.title).apply { appendChild(Text(plainText(n))) }
                }
                n is Text -> text.append(n.literal)
                n is Code -> text.append(n.literal)
                n is SoftLineBreak || n is HardLineBreak -> text.append(' ')
                else -> {
                    var c = n.firstChild
                    while (c != null) { walk(c); c = c.next }
                }
            }
        }
        var c = heading.firstChild
        while (c != null) { walk(c); c = c.next }
        flush()
        // 前後の空白を落とす（plainText(h).trim() と同じ見た目にする）
        (parts.firstOrNull() as? Text)?.let { it.literal = it.literal.trimStart(); if (it.literal.isEmpty()) parts.removeAt(0) }
        (parts.lastOrNull() as? Text)?.let { it.literal = it.literal.trimEnd(); if (it.literal.isEmpty()) parts.removeAt(parts.size - 1) }
        return parts
    }

    private inner class WikiAttributes : AttributeProvider {
        override fun setAttributes(node: Node, tagName: String, attributes: MutableMap<String, String>) {
            val st = state.get()
            st?.lines?.get(node)?.let { attributes["data-line"] = it.toString() }
            when (node) {
                is Heading -> st?.headingIds?.get(node)?.let { attributes["id"] = it }
                is Image -> if (node.destination.startsWith(EMOJI_PREFIX)) {
                    attributes["class"] = "mc-emoji"
                } else {
                    imageAttributes(attributes)
                    st?.let { attributes["data-img"] = (it.imageIndex++).toString() }
                }
                is BulletList -> when {
                    st?.tocLists?.containsKey(node) == true -> attributes["class"] = "toc"
                    st?.pageLists?.containsKey(node) == true -> attributes["class"] = "pagelist"
                }
                is Link -> linkAttributes(node, attributes)
                is TableCell -> st?.cellStyles?.get(node)?.let { attributes["style"] = it.css }
                // インベントリのすぐ下の番号付きリスト = マスの番号の説明
                is OrderedList -> if (node.parent is InventoryBlock || node.parent is InventoryDesc) attributes["class"] = "inv-desc"
                is ListItem -> {
                    val list = node.parent as? OrderedList
                    val block = list?.parent.let { it as? InventoryBlock ?: (it as? InventoryDesc)?.block }
                    if (list != null && block != null) {
                        var i = 0
                        var c = list.firstChild
                        while (c != null && c !== node) { i++; c = c.next }
                        val n = (list.markerStartNumber ?: 1) + i
                        attributes["id"] = "${block.id}-$n"
                        attributes["data-n"] = n.toString()
                        attributes["data-inv"] = block.id
                    }
                }
                else -> {}
            }
        }

        /** `![説明|200](..)` の大きさ指定を取り出して style にする（説明からは除く） */
        private fun imageAttributes(attributes: MutableMap<String, String>) {
            val size = ImageSize.parse(attributes["alt"].orEmpty()) ?: return
            attributes["alt"] = size.alt
            attributes["style"] = size.style
            attributes["class"] = "sized"
        }

        private fun linkAttributes(node: Link, attributes: MutableMap<String, String>) {
            // 指示書のダウンロードは、案内文とコピーボタンのページへ（前に作ったページのリンクもそのまま使える）
            if (node.destination == PagePaths.AI_GUIDE_DOWNLOAD || node.destination == PagePaths.AI_PAGE) {
                attributes.remove("rel")
                attributes["href"] = PagePaths.AI_PAGE
                attributes["class"] = "download-button ai-button"
                return
            }
            // /download/ へのリンクはダウンロードボタンにする
            if (node.destination.startsWith("/download/")) {
                attributes.remove("rel")
                attributes["class"] = "download-button"
                attributes["download"] = ""
                return
            }
            if (node.destination.startsWith("#")) {
                attributes.remove("rel")
                return
            }
            val page = PagePaths.fromUrlPath(node.destination) ?: return
            attributes.remove("rel") // 内部リンクに nofollow は不要
            if (!pageExists(page)) {
                attributes["class"] = listOfNotNull(attributes["class"], "missing").joinToString(" ")
                attributes["title"] = "$page（未作成）"
            }
        }
    }

    companion object {
        private val REGION_START = Regex("""#region(?:\((.*)\))?""")
        private val REGION_END = Regex("""#endregion(?:\(\))?""")
        private val TOC_MARKER = Regex("""#contents(\(\))?""")
        private val LS_MARKER = Regex("""#ls(?:\((.*)\))?""")
        private val TITLE_LINE = Regex("""^#\s+(.+?)\s*#*\s*$""")

        /** 行の先頭が `//` の、ページに出ないコメントの行か */
        fun isComment(line: String): Boolean = line.removePrefix("﻿").startsWith("//")

        /** 先頭行の `# 見出し` をタイトルとして返す（全体をパースしない軽量版。コメントの行は飛ばす） */
        fun extractTitle(markdown: String): String? {
            val firstLine = markdown.removePrefix("﻿").lineSequence().firstOrNull { it.isNotBlank() && !isComment(it) } ?: return null
            return TITLE_LINE.matchEntire(firstLine.trim())?.groupValues?.get(1)?.let(McFormat::strip)
        }

        /** 見出しなどの文字だけを取り出す（色の付いた部分 [ColorSpan] の中も読む） */
        private fun plainText(node: Node): String = buildString {
            fun walk(n: Node) {
                when (n) {
                    is Text -> append(n.literal)
                    is Code -> append(n.literal)
                    is SoftLineBreak, is HardLineBreak -> append(' ')
                    else -> {
                        var c = n.firstChild
                        while (c != null) { walk(c); c = c.next }
                    }
                }
            }
            walk(node)
        }
    }
}

private object WikiLinkPostProcessor : PostProcessor {
    private val WIKI_LINK = Regex("""\[\[([^\[\]]+)]]""")

    override fun process(node: Node): Node {
        node.accept(object : AbstractVisitor() {
            override fun visit(text: Text) = expand(text)
        })
        return node
    }

    private fun expand(text: Text) {
        val literal = text.literal
        val matches = WIKI_LINK.findAll(literal).toList()
        if (matches.isEmpty()) return

        var last = 0
        for (m in matches) {
            if (m.range.first > last) text.insertBefore(Text(literal.substring(last, m.range.first)))
            text.insertBefore(toLink(m.groupValues[1]) ?: Text(m.value))
            last = m.range.last + 1
        }
        if (last < literal.length) text.insertBefore(Text(literal.substring(last)))
        text.unlink()
    }

    private fun toLink(inner: String): Link? {
        val sep = inner.lastIndexOf('>')
        val label = (if (sep >= 0) inner.substring(0, sep) else inner).trim()
        val target = (if (sep >= 0) inner.substring(sep + 1) else inner).trim()
        val destination = when {
            target.startsWith("http://") || target.startsWith("https://") -> target
            else -> PagePaths.normalize(target)?.let(PagePaths::urlPath) ?: return null
        }
        return Link(destination, null).apply { appendChild(Text(label.ifEmpty { target })) }
    }
}

/**
 * `:diamond:` を Minecraft の画像（`/mc/diamond.png`）に置き換える。
 * 画像が無い名前（`12:30:00` の `30` など）はそのまま文字で残す。コードの中は置き換えない。
 */
private class EmojiPostProcessor(private val exists: (String) -> Boolean) : PostProcessor {
    override fun process(node: Node): Node {
        node.accept(object : AbstractVisitor() {
            override fun visit(text: Text) = expand(text)
        })
        return node
    }

    private fun expand(text: Text) {
        val literal = text.literal
        if (':' !in literal) return
        val matches = EMOJI.findAll(literal).filter { exists(it.groupValues[1].lowercase()) }.toList()
        if (matches.isEmpty()) return

        var last = 0
        for (m in matches) {
            if (m.range.first < last) continue // `:a:b:` の重なり
            val name = m.groupValues[1].lowercase()
            if (m.range.first > last) text.insertBefore(Text(literal.substring(last, m.range.first)))
            text.insertBefore(Image(emojiUrl(name), name).apply { appendChild(Text(":$name:")) })
            last = m.range.last + 1
        }
        if (last < literal.length) text.insertBefore(Text(literal.substring(last)))
        text.unlink()
    }

    companion object {
        /** `:diamond:`、リソースパックのアイテムは `:casino.chips.red:` */
        private val EMOJI = Regex(""":([A-Za-z0-9_\-]+(?:\.[A-Za-z0-9_\-]+)*):""")
    }
}

internal const val EMOJI_PREFIX = "/mc/"

internal fun emojiUrl(name: String) = "$EMOJI_PREFIX$name.png"

/** プラグインの部品（`#part`）。[path] は部品のページ名、[missing] なら見つからなかった名前 */
class PartBlock(val path: String, val missing: Boolean) : CustomBlock()

private class PartRenderer(private val context: HtmlNodeRendererContext) : NodeRenderer {
    private val html = context.writer

    override fun getNodeTypes(): Set<Class<out Node>> = setOf(PartBlock::class.java)

    override fun render(node: Node) {
        val part = node as PartBlock
        html.line()
        html.tag("div", context.extendAttributes(part, "div", mapOf("class" to if (part.missing) "wiki-part missing" else "wiki-part", "data-part" to part.path)))
        html.tag("div", mapOf("class" to "wiki-part-label", "title" to "この部分はプラグインが自動で更新します。Web では編集できません"))
        html.text("プラグインが自動で更新")
        html.tag("/div")
        var child = part.firstChild
        while (child != null) {
            val next = child.next
            context.render(child)
            child = next
        }
        html.tag("/div")
        html.line()
    }
}

/**
 * プラグインの画面（`#app(名前)`、`#app(名前/下のパス)`、`#app(名前, 高さ)`、`#app(名前, 高さ, wide)`、`#app(名前, full)`）。
 * /app/<名前>/ を、Wiki から切り離した枠（sandbox の iframe）で埋め込む。
 * [wide] なら、そのページでは左の記事メニューなどを出さず、画面を横いっぱいに使う。
 * [full] なら、そのページには Wiki のものを何も出さず、画面だけをブラウザーいっぱいに出す（[respondPage]）
 */
class AppBlock(val name: String, val path: String, val height: Int, val wide: Boolean = false, val full: Boolean = false) : CustomBlock() {
    val src: String get() = AppProtocol.PREFIX + name + "/" + path.split('/').filter { it.isNotEmpty() }
        .joinToString("/") { java.net.URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") }

    companion object {
        private val MARKER = Regex("""#app\(\s*([A-Za-z0-9_-]{1,32})(/[^,()]*)?\s*(?:,\s*(\d{2,4})\s*)?(?:,\s*(wide|full)\s*)?\)""")

        fun parse(text: String): AppBlock? = MARKER.matchEntire(text)?.let { m ->
            AppBlock(
                m.groupValues[1], m.groupValues[2].trim().trim('/'), (m.groupValues[3].toIntOrNull() ?: 480).coerceIn(60, 3000),
                wide = m.groupValues[4] == "wide", full = m.groupValues[4] == "full",
            )
        }
    }
}

private class AppRenderer(private val context: HtmlNodeRendererContext) : NodeRenderer {
    private val html = context.writer

    override fun getNodeTypes(): Set<Class<out Node>> = setOf(AppBlock::class.java)

    override fun render(node: Node) {
        val app = node as AppBlock
        html.line()
        html.tag("div", context.extendAttributes(app, "div", mapOf("class" to if (app.wide) "wiki-app wide" else "wiki-app", "data-app" to app.name)))
        html.tag("iframe", mapOf(
            "src" to app.src,
            "title" to app.name,
            "sandbox" to AppProtocol.SANDBOX,
            "loading" to "lazy",
            "style" to "height:${app.height}px",
        ))
        html.tag("/iframe")
        html.tag("/div")
        html.line()
    }
}

/** 折りたたみブロック（`#region`） */
class Region(val title: String) : CustomBlock()

private class RegionRenderer(private val context: HtmlNodeRendererContext) : NodeRenderer {
    private val html = context.writer

    override fun getNodeTypes(): Set<Class<out Node>> = setOf(Region::class.java)

    override fun render(node: Node) {
        val region = node as Region
        html.line()
        html.tag("details", context.extendAttributes(region, "details", mapOf("class" to "region")))
        html.tag("summary")
        html.text(region.title)
        html.tag("/summary")
        html.line()
        var child = region.firstChild
        while (child != null) {
            val next = child.next
            context.render(child)
            child = next
        }
        html.tag("/details")
        html.line()
    }
}

/**
 * 画像の大きさ指定。説明の後ろに `|` と大きさを書く。
 * - `![ボール|200](..)` 横幅 200px（縦は比率どおり）
 * - `![ボール|50%](..)` 本文の幅の半分
 * - `![ボール|200x100](..)` 横 200px・縦 100px
 */
internal data class ImageSize(val alt: String, val width: Int, val percent: Boolean, val height: Int?) {
    val style: String
        get() = if (percent) "width:$width%" else "width:${width}px" + (height?.let { ";height:${it}px" } ?: "")

    companion object {
        private val PATTERN = Regex("""^(.*?)\s*\|\s*(\d{1,4})\s*(%|px)?(?:\s*[xX×]\s*(\d{1,4})\s*(?:px)?)?\s*$""")

        fun parse(alt: String): ImageSize? {
            val m = PATTERN.matchEntire(alt) ?: return null
            val percent = m.groupValues[3] == "%"
            val w = m.groupValues[2].toInt()
            if (w <= 0 || (percent && w > 100) || (!percent && w > 4000)) return null
            val h = m.groupValues[4].takeIf { it.isNotEmpty() && !percent }?.toInt()?.takeIf { it in 1..4000 }
            return ImageSize(m.groupValues[1], w, percent, h)
        }
    }
}
