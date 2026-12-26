package com.eastcompany.eastsub.plugWiki.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Web で編集してよい人（ゲームにログインできる人だけ）。
 *
 * 1. ゲーム内で `/plugwiki login` を実行すると、[issue] がトークンを作り、チャットに `<公開URL>/token/<トークン>` のリンクを出す
 * 2. リンクを開くと [redeem] がトークンを使い切り、そのブラウザーに許可（クッキー）を渡す
 * 3. 許可があるあいだ（[sessionTtl]）、編集画面で保存すると、そのプレイヤーの名前でそのままページに反映される。画像も貼れる
 *
 * リンクを出すサーバーが、その人が管理者（`plugwiki.admin`）かどうかも一緒に渡す。単体で動く Wiki はゲームの権限を
 * 知らないので、これで管理者を見分ける。権限を外された人は、次にリンクを出したときから管理者ではなくなる。
 *
 * トークンは推測できない長さで、1 回だけ・[tokenTtl] で切れ、メモリにだけ置く。
 * 許可は [file] に保存して、再起動しても続く。ファイルには許可の値のハッシュだけを書く（ファイルを見られても、なりすましには使えない）。
 */
class EditAccess(
    val sessionTtl: Duration = Duration.ofDays(7),
    private val file: Path? = null,
    private val tokenTtl: Duration = Duration.ofMinutes(10),
    /** 1 人が 1 時間に貼れる枚数（極端な貼りすぎだけ止める） */
    private val maxPastesPerHour: Int = 60,
) {
    /**
     * @param admin リンクを出したときに、その人が管理者（plugwiki.admin）だったか
     * @param uuid その人のマイクラの UUID（古い中継のサーバーが出したリンクでは null）
     */
    data class Session(val player: String, val expiresAt: Instant, val admin: Boolean = false, val uuid: java.util.UUID? = null)

    private data class Token(val player: String, val admin: Boolean, val uuid: java.util.UUID?, val expiresAt: Instant)

    private val random = SecureRandom()
    private val tokens = HashMap<String, Token>()
    /** 許可の値のハッシュ → 許可 */
    private val sessions = HashMap<String, Session>()
    private val pastes = HashMap<String, ArrayDeque<Instant>>()

    init {
        load()
    }

    @Synchronized
    fun issue(player: String, admin: Boolean = false, uuid: java.util.UUID? = null, now: Instant = Instant.now()): String {
        expire(now)
        // 同じ人が何度も実行したら、前のリンクは使えなくする
        tokens.values.removeIf { it.player == player }
        check(tokens.size < 1000) { "リンクを作りすぎです。しばらくしてからもう一度試してください" }
        return newId().also { tokens[it] = Token(player, admin, uuid, now.plus(tokenTtl)) }
    }

    /** トークンを使い切り、許可の値（クッキーに入れる）と許可を返す（無効・期限切れなら null） */
    @Synchronized
    fun redeem(token: String, now: Instant = Instant.now()): Pair<String, Session>? {
        expire(now)
        val t = tokens.remove(token) ?: return null
        val s = Session(t.player, now.plus(sessionTtl), t.admin, t.uuid)
        val id = newId()
        sessions[hash(id)] = s
        save()
        return id to s
    }

    @Synchronized
    fun session(id: String?, now: Instant = Instant.now()): Session? {
        if (id.isNullOrEmpty() || id.length > 100) return null
        expire(now)
        return sessions[hash(id)]
    }

    /** 許可の値のハッシュ（[hash]）から、その許可がまだ生きているか */
    @Synchronized
    fun isLive(sessionHash: String, now: Instant = Instant.now()): Boolean = sessions[sessionHash]?.let { it.expiresAt > now } == true

    /** このブラウザーの許可をやめる */
    @Synchronized
    fun revoke(id: String?) {
        if (id.isNullOrEmpty()) return
        if (sessions.remove(hash(id)) != null) save()
    }

    /** そのプレイヤーの許可を全部やめる（管理者の `/plugwiki logout`）。やめた数を返す */
    @Synchronized
    fun revokePlayer(player: String): Int {
        val before = sessions.size
        sessions.values.removeIf { it.player.equals(player.trim(), ignoreCase = true) }
        tokens.values.removeIf { it.player.equals(player.trim(), ignoreCase = true) }
        return (before - sessions.size).also { if (it > 0) save() }
    }

    /** 貼ってよいか数える。多すぎれば IllegalArgumentException（利用者向けのメッセージ） */
    @Synchronized
    fun countPaste(player: String, now: Instant = Instant.now()) {
        val q = pastes.getOrPut(player) { ArrayDeque() }
        while (q.isNotEmpty() && q.first() <= now.minus(Duration.ofHours(1))) q.removeFirst()
        require(q.size < maxPastesPerHour) { "画像を貼りすぎです（1 時間に $maxPastesPerHour 枚まで）。しばらくしてからもう一度試してください" }
        q.addLast(now)
    }

    val tokenMinutes: Long get() = tokenTtl.toMinutes()

    /** 許可の長さ（「7 日」「12 時間」） */
    val sessionLabel: String
        get() = if (sessionTtl.toHours() >= 24 && sessionTtl.toHours() % 24 == 0L) "${sessionTtl.toDays()} 日" else "${sessionTtl.toHours()} 時間"

    private fun expire(now: Instant) {
        tokens.values.removeIf { it.expiresAt <= now }
        if (sessions.values.removeIf { it.expiresAt <= now }) save()
    }

    private fun newId(): String {
        val b = ByteArray(32)
        random.nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    internal fun hash(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        runCatching {
            val now = Instant.now()
            Json.parseToJsonElement(f.readText()).jsonObject["sessions"]!!.jsonArray.forEach { e ->
                val o = e.jsonObject
                val s = Session(
                    o["player"]!!.jsonPrimitive.content,
                    Instant.parse(o["expiresAt"]!!.jsonPrimitive.content),
                    o["admin"]?.jsonPrimitive?.content == "true",
                    o["uuid"]?.jsonPrimitive?.content?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() },
                )
                if (s.expiresAt > now) sessions[o["hash"]!!.jsonPrimitive.content] = s
            }
        }
    }

    private fun save() {
        val f = file ?: return
        val json = kotlinx.serialization.json.buildJsonObject {
            put("sessions", buildJsonArray {
                sessions.forEach { (h, s) ->
                    addJsonObject {
                        put("hash", h)
                        put("player", s.player)
                        put("expiresAt", s.expiresAt.toString())
                        if (s.admin) put("admin", true)
                        s.uuid?.let { put("uuid", it.toString()) }
                    }
                }
            })
        }
        runCatching {
            f.parent.createDirectories()
            val tmp = Files.createTempFile(f.parent, ".sessions-", ".tmp")
            try {
                tmp.writeText(json.toString())
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
    }

    companion object {
        const val COOKIE = "plugwiki_session"
        const val TOKEN_PREFIX = "/token/"
    }
}
