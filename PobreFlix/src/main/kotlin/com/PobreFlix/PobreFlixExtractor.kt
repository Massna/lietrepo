package com.PobreFlix.extractor

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Player do PobreFlix = FSHD (fshd.link). Contrato validado ao vivo (dez/2026):
 *
 *   filme:  pagina tem CONTENT_INFO='<id>', CONTENT_TYPE='1' e
 *           <div class="server-selector" data-id="<vid>" data-lang="1|2">
 *           POST /api/players (FORM — JSON da 422!) content_info/content_type/video_id
 *           -> {"video_url":"https://fshd.link/video/<token>"}
 *
 *   serie:  /serie/<id>/<t>/<e> tem
 *           <div class="episodeOption active" data-contentid="<cid>">
 *           POST /api/options (FORM) content_id/content_type=2
 *           -> {"options":[{"ID":112507,"type":1}]}  (type=audio: 1=Dublado 2=Legendado)
 *           POST /api/players (FORM) content_info=<cid>/content_type=2/video_id=<ID>
 *
 *   GET video_url -> wrapper 346B com window.location.href = "<embed>?sub=<srt>&lang=..."
 *   (pares subN/langN repetidos separados por & OU ? — regex sub\d*=...&?lang\d*=...)
 *
 * Embeds (2 familias):
 *   - 112234152.xyz/player/index.php?data=<vhash>...  -> HLS PURO
 *       https://112234152.xyz/hls/<vhash>/master.txt  (m3u8 camuflado de .txt)
 *       variant /m3/<tok>; SEGMENTOS em venom.00000410.xyz dÃO 403 SEM
 *       Referer: https://112234152.xyz/  (e o ExoPlayer não repassa headers
 *       pros subrequests de segmento = ERROR_CODE_IO_BAD_HTTP_STATUS 2004!)
 *       -> sempre tocar via PfProxy (que injeta os headers em cada request).
 *
 *   - abyssplayer.com/<slug>... -> player-v5 (iamcdn.net/player-v5/)
 *       O embed responde HTML DIFERENTE por UA: com UA mobile traz
 *       `const datas = "<b64>"` inline (com UA desktop redireciona pra
 *       abyss.to com iframe player.abyssplayer.com/<token>). SEMPRE mobile UA.
 *       datas = 1x b64 de {slug, md5_id, user_id, media:"<cifrado>", config}
 *       media = AES-CTR: chave = md5hex("user_id:slug:md5_id") em ASCII (32B),
 *               counter = 16 primeiros bytes; texto = charCodeAt & 0xff
 *               (semantica atob/latin1!) -> JSON {mp4:{sources,domains,fristDatas}}
 *
 *       sources: {label, res_id, size, codec, status, sub[, file, url, path, partSize]}
 *       - codec "av1" e descartado pelo player real (aqui tambem)
 *       - arquivo tocavel = /sora/ DERIVADO (v5):
 *           input = "/mp4/<md5_id>/<res_id>/<size>?v=<slug>"
 *           chave = md5hex dos bytes dos VALORES DOS DIGITOS do size
 *                   (o bundle faz Uint8Array.from(String(size), c=>Number(c)|0)
 *                    — digito '6' vira byte 0x06, NÃO ASCII 0x36!)
 *           nome  = btoa(btoa(AES-CTR(chave, input)).replace(/=/g,'')).replace(/=/g,'')
 *           url   = https://<dominio de domains[] que contem sub>/sora/<size>/<nome>
 *       - /sora/ exige `Referer: https://abyssplayer.com/` (403 sem) e responde
 *         302 -> tunel cloudflare com o MP4 CRU (ftypmp42, sem encrypt) com
 *         Range/206 total -> link direto via PfProxy (raw + redirect).
 *       - fontes com `file` direto sao emitidas como estao.
 *       - (legado) fontes com url+path = arquivo AES-CTR com chave
 *         md5hex(basename) — o /sora/ serve o MESMO arquivo cru, entao o
 *         caminho preferido e sempre o /sora/.
 */
object PobreFlixExtractor {

    private const val TAG = "PobreFlix"
    private const val FSHD = "https://fshd.link"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0 Mobile Safari/537.36"

    private val HEADERS = mapOf(
        "User-Agent" to UA,
        "Referer" to "$FSHD/",
        // O host do HLS so responde o m3u8 com Accept: */* literal
        // (XHR/fetch do player do embed); qualquer outro Accept leva
        // "security error" — inclusive navegador. Vale pros requests do plugin
        // e pros do ExoPlayer (via headers do ExtractorLink).
        "Accept" to "*/*"
    )

    // FORM posts (x-www-form-urlencoded) — JSON da 422 em tudo
    private val FORM_HEADERS = HEADERS + mapOf(
        "X-Requested-With" to "XMLHttpRequest",
        "Origin" to FSHD
    )

    private val MEDIA_REGEX = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|mkv)[^\s"'<>\\]*""")

    suspend fun getStreams(
        id: String,
        type: String,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val found = mutableListOf<ExtractorLink>()
        try {
            val isMovie = type.equals("filme", true)
            val cleanId = id.trim().substringAfterLast('/')
            val pageUrl = if (isMovie) "$FSHD/filme/$cleanId" else "$FSHD/serie/$cleanId/$season/$episode"
            Log.d(TAG, "getStreams type=$type id=$cleanId s=$season e=$episode -> $pageUrl")
            val pageResp = app.get(pageUrl, headers = HEADERS)
            val html = pageResp.text
            Log.d(TAG, "page code=${pageResp.code} len=${html.length}")

            if (isMovie) {
                val info = Regex("CONTENT_INFO\\s*=\\s*'([^']+)'").find(html)?.groupValues?.get(1)
                val ctype = Regex("CONTENT_TYPE\\s*=\\s*'([^']+)'").find(html)?.groupValues?.get(1) ?: "1"
                Log.d(TAG, "movie CONTENT_INFO=$info CONTENT_TYPE=$ctype")
                if (info.isNullOrBlank()) Log.d(TAG, "regex CONTENT_INFO nao casou; head=${html.take(300)}")
                if (!info.isNullOrBlank()) {
                    val langLabel = HashMap<String, String>()
                    Regex("class=\"audio-selector[^\"]*\"[^>]*data-lang=\"(\\d+)\"[^>]*>[\\s\\S]{0,220}?class=\"audio-text\">([^<]+)<")
                        .findAll(html).forEach {
                            langLabel[it.groupValues[1]] = it.groupValues[2].trim()
                        }
                    val servers = mutableListOf<Pair<String, String>>()
                    Regex("class=\"server-selector\"[^>]*data-id=\"(\\d+)\"[^>]*data-lang=\"(\\d+)\"")
                        .findAll(html).forEach {
                            val vid = it.groupValues[1]
                            val lang = it.groupValues[2]
                            servers.add(vid to (langLabel[lang] ?: if (lang == "1") "Dublado" else "Legendado"))
                        }
                    for ((vid, label) in servers) {
                        val vu = apiPost(
                            "$FSHD/api/players",
                            mapOf("content_info" to info, "content_type" to ctype, "video_id" to vid),
                            pageUrl
                        )?.let { r -> videoUrlOf(r) }
                        if (vu.isNullOrBlank()) continue
                        resolveEmbed(vu, label, found, subtitleCallback)
                    }
                }
            } else {
                val cid = Regex("class=\"episodeOption[^\"]*active[^\"]*\"[^>]*data-contentid=\"(\\d+)\"")
                    .find(html)?.groupValues?.get(1)
                    ?: Regex("data-contentid=\"(\\d+)\"").find(html)?.groupValues?.get(1)
                Log.d(TAG, "serie cid=$cid")
                if (cid.isNullOrBlank()) Log.d(TAG, "regex contentid nao casou; head=${html.take(300)}")
                if (!cid.isNullOrBlank()) {
                    val options = mutableListOf<Pair<String, String>>()
                    val optRaw = apiPost("$FSHD/api/options", mapOf("content_id" to cid, "content_type" to "2"), pageUrl)
                    Log.d(TAG, "options=$optRaw")
                    if (!optRaw.isNullOrBlank()) {
                        try {
                            val arr = JSONObject(optRaw).optJSONArray("options") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                val oid = o.opt("ID")?.toString() ?: continue
                                val t = o.optInt("type", 1)
                                options.add(oid to (if (t == 1) "Dublado" else "Legendado"))
                            }
                        } catch (_: Exception) {
                        }
                    }
                    for ((oid, label) in options) {
                        val vu = apiPost(
                            "$FSHD/api/players",
                            mapOf("content_info" to cid, "content_type" to "2", "video_id" to oid),
                            pageUrl
                        )?.let { r -> videoUrlOf(r) }
                        if (vu.isNullOrBlank()) continue
                        resolveEmbed(vu, label, found, subtitleCallback)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "getStreams falhou", e)
        }
        Log.d(TAG, "getStreams fim: ${found.size} links")
        return found.distinctBy { it.url }
    }

    // ---------------------------------------------------------------- helpers

    private fun videoUrlOf(json: String): String? =
        Regex("\"video_url\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)?.replace("\\/", "/")

    /** POST form-urlencoded — a API do FSHD recusa JSON com 422. */
    private suspend fun apiPost(url: String, form: Map<String, String>, referer: String): String? {
        return try {
            val r = app.post(url, headers = FORM_HEADERS + mapOf("Referer" to referer), data = form)
            Log.d(TAG, "POST $url -> ${r.code}: ${r.text.take(300)}")
            r.text
        } catch (e: Exception) {
            Log.e(TAG, "POST $url falhou", e)
            null
        }
    }

    /** GET video_url -> wrapper -> embed (+ ?sub= legendas) -> despacha por familia. */
    private suspend fun resolveEmbed(
        videoUrl: String,
        label: String,
        found: MutableList<ExtractorLink>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        try {
            val wrapResp = app.get(videoUrl, headers = HEADERS)
            val wrap = wrapResp.text
            Log.d(TAG, "wrapper code=${wrapResp.code} body=${wrap.take(300)}")
            val embed = Regex("window\\.location\\.href\\s*=\\s*[\"']([^\"']+)").find(wrap)?.groupValues?.get(1)
                ?: Regex("https?://[^\\s\"'<>]+").find(wrap)?.groupValues?.get(0)
                ?: return
            val embedUrl = embed.replace("\\/", "/")
            val q = try {
                URLDecoder.decode(embedUrl.substringAfter("?", ""), "UTF-8")
            } catch (_: Exception) {
                embedUrl.substringAfter("?", "")
            }
            // wrapper malformado: ...?sub=A&lang=X?sub=B&lang=Y?sub=C&lang=Z
            // (pares subN/langN separados por & OU ?; langs com espaco/parenteses)
            var gotSub = false
            Regex("sub\\d*=([^&?]+)[&?]lang\\d*=([^&?]+)").findAll(q).forEach {
                val sub = it.groupValues[1].trim()
                val lang = it.groupValues[2].trim().ifBlank { "Português" }
                if (sub.startsWith("http")) {
                    subtitleCallback.invoke(SubtitleFile(sub, lang))
                    gotSub = true
                }
            }
            if (!gotSub) {
                val sub = Regex("(?:^|&)sub\\d*=([^&]+)").find(q)?.groupValues?.get(1)
                val subLang = Regex("(?:^|&)lang\\d*=([^&]+)").find(q)?.groupValues?.get(1) ?: "Português"
                if (!sub.isNullOrBlank() && sub.startsWith("http")) {
                    subtitleCallback.invoke(SubtitleFile(sub, subLang))
                }
            }

            val host = embedUrl.substringAfter("://", "").substringBefore("/").lowercase()
            Log.d(TAG, "embed=$embedUrl host=$host")
            when {
                host.endsWith("112234152.xyz") -> venomHls(embedUrl, label, found)
                host.contains("abyssplayer") || host.contains("abyss.to") -> abyss(embedUrl, label, found)
                else -> {
                    try {
                        loadExtractor(embedUrl, "$FSHD/", subtitleCallback, { found.add(it) })
                    } catch (_: Exception) {
                    }
                    genericPage(embedUrl, label, found)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "resolveEmbed falhou para $videoUrl", e)
        }
    }

    /** 112234152.xyz: data=<vhash> -> https://<host>/hls/<vhash>/master.txt (m3u8). */
    private suspend fun venomHls(embedUrl: String, label: String, found: MutableList<ExtractorLink>) {
        try {
            val vhash = Regex("[?&]data=([0-9a-fA-F]+)").find(embedUrl)?.groupValues?.get(1) ?: return
            val hosts = listOf(
                "https://112234152.xyz",
                "https://venom.00000410.xyz",
                "https://carnage.00000410.xyz"
            )
            for (h in hosts) {
                val master = "$h/hls/$vhash/master.txt"
                try {
                    val ref = "https://112234152.xyz/"
                    var txt = PobreFlixWeb.webGet(master, ref) ?: ""
                    if (txt.startsWith("#EXTM3U")) {
                        Log.d(TAG, "venom(webview) $master -> ok: ${txt.take(120)}")
                    } else {
                        val mResp = app.get(master, headers = HEADERS + mapOf("Referer" to ref))
                        txt = mResp.text
                        Log.d(TAG, "venom(okhttp) $master -> ${mResp.code}: ${txt.take(120)}")
                    }
                    if (!txt.startsWith("#EXTM3U")) continue
                    val q = Regex("RESOLUTION=\\d+x(\\d+)").findAll(txt).map { it.groupValues[1].toInt() }.maxOrNull() ?: 1080
                    // SEMPRE via proxy local: os segmentos (venom.00000410.xyz)
                    // respondem 403 sem Referer e o ExoPlayer nao propaga os
                    // headers do ExtractorLink pros subrequests do HLS — era
                    // isso que gerava o 2004 (BAD_HTTP_STATUS) no player.
                    val link = PfProxy.linkFor(master, ref)
                    found.add(
                        newExtractorLink("PobreFlix", "$label HD", link, ExtractorLinkType.M3U8) {
                            this.quality = q
                            this.referer = ref
                            this.headers = mapOf(
                                "User-Agent" to UA,
                                "Referer" to ref,
                                "Accept" to "*/*"
                            )
                        }
                    )
                    return
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * abyssplayer (player-v5): `const datas` -> AES-CTR -> sources mp4.
     * Tocavel via /sora/ derivado (MP4 cru + Range) no dominio do `sub`,
     * SEMPRE pelo PfProxy (o /sora/ da 403 sem Referer abyssplayer.com).
     */
    private suspend fun abyss(embedUrl: String, label: String, found: MutableList<ExtractorLink>) {
        try {
            val html = app.get(embedUrl, headers = HEADERS).text
            val b64 = Regex("const datas = \"([^\"]+)\"").find(html)?.groupValues?.get(1)
            Log.d(TAG, "abyss datas=${if (b64 == null) "AUSENTE" else "ok len=${b64.length}"}")
            if (b64 == null) return
            val json = JSONObject(String(Base64.decode(b64, Base64.DEFAULT), Charsets.ISO_8859_1))
            val md5Id = json.opt("md5_id")?.toString() ?: return
            val slug = json.optString("slug")
            val keyStr = json.opt("user_id").toString() + ":" + slug + ":" + md5Id
            val mediaStr = json.optString("media")
            if (mediaStr.isBlank()) return
            val plain = AesCtr.forKeyStr(keyStr).decryptString(mediaStr)
            val media = JSONObject(plain)
            val mp4 = media.optJSONObject("mp4") ?: return
            val domains = mutableListOf<String>()
            mp4.optJSONArray("domains")?.let { arr ->
                for (i in 0 until arr.length()) domains.add(arr.optString(i))
            }
            val sources = mp4.optJSONArray("sources") ?: return
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                if (s.optString("codec").equals("av1", true)) continue
                val sLabel = s.optString("label").ifBlank { label }
                val quality = Regex("(\\d{3,4})").find(sLabel)?.groupValues?.get(1)?.toIntOrNull() ?: 0

                val direct = s.optString("file")
                if (direct.isNotBlank() && direct.startsWith("http")) {
                    found.add(
                        newExtractorLink("PobreFlix", "$label $sLabel", direct, ExtractorLinkType.VIDEO) {
                            this.quality = quality
                        }
                    )
                    continue
                }

                val size = s.optLong("size", 0L)
                val resId = s.optInt("res_id", 0)
                val sub = s.optString("sub")
                if (size <= 0 || resId <= 0 || sub.isBlank()) continue
                val domain = domains.firstOrNull { it.contains(sub) } ?: continue
                val remote = soraUrl(domain, md5Id, slug, resId, size)
                val link = PfProxy.linkFor(remote, "https://abyssplayer.com/")
                Log.d(TAG, "abyss sora $sLabel -> $remote")
                found.add(
                    newExtractorLink("PobreFlix", "$label $sLabel", link, ExtractorLinkType.VIDEO) {
                        this.quality = quality
                    }
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "abyss falhou", e)
        }
    }

    /**
     * URL /sora/ do player-v5. O bundle faz:
     *   input = "/mp4/" + md5_id + "/" + res_id + "/" + size + "?v=" + slug
     *   nome  = btoa(btoa(AES-CTR(chave, input)).replace(/=/g,'')).replace(/=/g,'')
     *   chave = md5hex em ASCII(32B) do md5 dos bytes dos VALORES dos digitos
     *           do size (number -> Uint8Array.from(String(x), c=>Number(c)|0))
     * contra-exemplo que custou uma sessao: md5("605417197") em ASCII NAO bate.
     */
    private fun soraUrl(domain: String, md5Id: String, slug: String, resId: Int, size: Long): String {
        val input = "/mp4/$md5Id/$resId/$size?v=$slug"
        val digitBytes = ByteArray(size.toString().length) { idx -> (size.toString()[idx] - '0').toByte() }
        val key = AesCtr.md5Hex(digitBytes).toByteArray(Charsets.US_ASCII)
        val ct = AesCtr(key).crypt(input.toByteArray(Charsets.UTF_8))
        val name = b64NoPad(btoaLatin1(b64NoPad(ct)))
        return "https://$domain/sora/$size/$name"
    }

    private fun b64NoPad(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.NO_PADDING)

    /** btoa() do browser: cada char vira 1 byte (latin1). */
    private fun btoaLatin1(s: String): ByteArray =
        ByteArray(s.length) { idx -> (s[idx].code and 0xff).toByte() }

    private fun b64NoPad(s: String): String = b64NoPad(btoaLatin1(s))

    /** Fallback generico: raspa a pagina do embed por midia direta. */
    private suspend fun genericPage(embedUrl: String, label: String, found: MutableList<ExtractorLink>) {
        try {
            val html = app.get(embedUrl, headers = HEADERS).text
            MEDIA_REGEX.findAll(html).map { it.value.trimEnd('\\') }.distinct().forEach { u ->
                val t = if (u.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                found.add(newExtractorLink("PobreFlix", label, u, t) {})
            }
        } catch (_: Exception) {
        }
    }
}

/**
 * Fetch via WebView escondida (stack Chromium). O host do HLS filtra o TLS de
 * app ("security error") e so serve browsers — a WebView passa como browser.
 * Serve pra respostas de TEXTO (master.txt = m3u8 camuflado de .txt).
 */
object PobreFlixWeb {
    private const val TAG = "PobreFlix"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0 Mobile Safari/537.36"

    @Volatile
    var appContext: Context? = null

    suspend fun webGet(url: String, referer: String): String? {
        val ctx = appContext ?: return null
        return suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            fun finish(s: String?) {
                if (done.compareAndSet(false, true)) cont.resume(s)
            }
            handler.post {
                try {
                    val wv = WebView(ctx)
                    handler.postDelayed({
                        try {
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                        finish(null)
                    }, 25000)
                    wv.settings.javaScriptEnabled = false
                    wv.settings.userAgentString = UA
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, u: String?) {
                            view?.evaluateJavascript(
                                "document.body ? document.body.innerText : ''"
                            ) { raw ->
                                val txt = jsUnescape(raw)
                                try {
                                    view.destroy()
                                } catch (_: Exception) {
                                }
                                finish(txt)
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onReceivedError(
                            view: WebView?,
                            errorCode: Int,
                            description: String?,
                            failingUrl: String?
                        ) {
                            try {
                                view?.destroy()
                            } catch (_: Exception) {
                            }
                            finish(null)
                        }
                    }
                    wv.loadUrl(url, mapOf("Referer" to referer))
                } catch (e: Exception) {
                    Log.e(TAG, "webGet falhou para $url", e)
                    finish(null)
                }
            }
        }
    }

    /** evaluateJavascript devolve um literal JSON ("a\nb" / null). */
    private fun jsUnescape(raw: String?): String {
        if (raw == null || raw == "null") return ""
        val s =
            if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) raw.substring(1, raw.length - 1)
            else raw
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'u' -> if (i + 5 < s.length) {
                        sb.append(s.substring(i + 2, i + 6).toInt(16).toChar())
                        i += 4
                    } else {
                        sb.append(n)
                    }
                    else -> sb.append(n)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}

/** AES-256-CTR: chave = ASCII(md5hex(...)), counter = 16 primeiros bytes. */
class AesCtr(private val keyBytes: ByteArray) {
    private val ctr0 = keyBytes.copyOfRange(0, 16)

    private fun cipherAt(offset: Long): Cipher {
        val blockOffset = offset / 16
        val skip = (offset % 16).toInt()
        val ctrInt = BigInteger(1, ctr0).add(BigInteger.valueOf(blockOffset))
        var cb = ctrInt.toByteArray()
        if (cb.size > 16) cb = cb.copyOfRange(cb.size - 16, cb.size)
        val iv = ByteArray(16)
        System.arraycopy(cb, 0, iv, 16 - cb.size, cb.size)
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        if (skip > 0) c.update(ByteArray(skip))
        return c
    }

    /** texto (chars 0-255, semantica atob) -> plaintext utf-8 */
    fun decryptString(s: String): String {
        val ct = ByteArray(s.length) { i -> (s[i].code and 0xff).toByte() }
        return String(crypt(ct), Charsets.UTF_8)
    }

    /** CTR = XOR do keystream: crypt == encrypt == decrypt. */
    fun crypt(data: ByteArray): ByteArray = cipherAt(0).doFinal(data)

    fun decryptRange(input: InputStream, offset: Long, out: OutputStream) {
        val c = cipherAt(offset)
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            val p = c.update(buf, 0, n)
            if (p != null && p.isNotEmpty()) out.write(p)
        }
        val f = c.doFinal()
        if (f != null && f.isNotEmpty()) out.write(f)
        out.flush()
    }

    companion object {
        fun md5Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("MD5").digest(bytes)
                .joinToString("") { "%02x".format(it) }

        /** chave = ASCII(md5hex(utf8(keyStr))) — contrato do blob `media`. */
        fun forKeyStr(keyStr: String): AesCtr =
            AesCtr(md5Hex(keyStr.toByteArray(Charsets.UTF_8)).toByteArray(Charsets.US_ASCII))
    }
}

/**
 * Proxy local em http://127.0.0.1 que faz o fetch remoto com os headers
 * certos (Referer) e reescreve playlists m3u8 pra apontar pro proxy.
 *
 * Por que existe: os CDNs do abyss (/sora/) e do venom (segmentos .ts)
 * respondem 403 SEM o Referer certo, e o ExoPlayer NAO repassa os headers do
 * ExtractorLink pros subrequests do HLS — o que virava
 * ERROR_CODE_IO_BAD_HTTP_STATUS (2004) no primeiro segmento. Aqui cada request
 * sai com UA + Accept universal + Referer corretos, com Range/redirect
 * repassados. (Cuidado: nao escreva o header Accept literal em comentarios
 * KDoc — o asterisco-barra-asterisco do meio fecha o comentario.)
 */
object PfProxy {
    private const val TAG = "PobreFlix"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0 Mobile Safari/537.36"

    private var server: ServerSocket? = null
    private var port = 0
    private val lock = Any()

    fun linkFor(url: String, referer: String): String {
        ensure()
        val o = JSONObject()
        o.put("u", url)
        o.put("r", referer)
        val token = Base64.encodeToString(
            o.toString().toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        return "http://127.0.0.1:$port/x/$token"
    }

    private fun ensure() = synchronized(lock) {
        if (server == null) {
            val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            server = s
            port = s.localPort
            thread(isDaemon = true, name = "pf-proxy") {
                while (true) {
                    try {
                        val c = s.accept()
                        thread(isDaemon = true) { handle(c) }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 60000
            val inp = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val reqLine = inp.readLine() ?: return
            var range: String? = null
            while (true) {
                val l = inp.readLine() ?: break
                if (l.isBlank()) break
                if (l.startsWith("Range:", true)) range = l.substringAfter(":").trim()
            }
            val out = sock.getOutputStream()
            val path = reqLine.split(" ").getOrNull(1) ?: return
            val token = path.substringAfter("/x/", "")
            if (token.isBlank()) {
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val o = JSONObject(
                String(Base64.decode(token, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
            )
            val target = o.optString("u")
            val referer = o.optString("r")
            if (target.isBlank()) {
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }

            val conn = URL(target).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (referer.isNotBlank()) conn.setRequestProperty("Referer", referer)
            if (range != null) conn.setRequestProperty("Range", range)
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            val code = conn.responseCode
            if (code !in 200..206) {
                out.write("HTTP/1.1 $code Upstream Error\r\nConnection: close\r\n\r\n".toByteArray())
                conn.disconnect()
                return
            }

            // peek: playlist m3u8 (reescrita) ou binario (stream cru)
            val ins = conn.inputStream
            val head = ByteArray(8)
            var headLen = 0
            while (headLen < head.size) {
                val n = ins.read(head, headLen, head.size - headLen)
                if (n < 0) break
                headLen += n
            }
            val isPlaylist = headLen >= 7 && String(head, 0, 7, Charsets.ISO_8859_1) == "#EXTM3U"

            if (isPlaylist) {
                val body = ByteArrayOutputStream()
                body.write(head, 0, headLen)
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    body.write(buf, 0, n)
                }
                ins.close()
                conn.disconnect()
                val text = String(body.toByteArray(), Charsets.UTF_8)
                val rewritten = rewritePlaylist(text, target, referer)
                val rb = rewritten.toByteArray(Charsets.UTF_8)
                val headOut = StringBuilder()
                headOut.append("HTTP/1.1 200 OK\r\n")
                headOut.append("Content-Type: application/vnd.apple.mpegurl\r\n")
                headOut.append("Content-Length: ${rb.size}\r\n")
                headOut.append("Connection: close\r\n\r\n")
                out.write(headOut.toString().toByteArray())
                out.write(rb)
                out.flush()
                return
            }

            // binario: repassa status + headers de range e streama
            val total = conn.getHeaderField("Content-Range")
            val clen = conn.getHeaderField("Content-Length")
            val ctype = conn.contentType ?: "application/octet-stream"
            val headOut = StringBuilder()
            headOut.append("HTTP/1.1 $code ${conn.responseMessage ?: "OK"}\r\n")
            headOut.append("Content-Type: $ctype\r\n")
            if (total != null) headOut.append("Content-Range: $total\r\n")
            if (clen != null) headOut.append("Content-Length: $clen\r\n")
            headOut.append("Accept-Ranges: bytes\r\n")
            headOut.append("Connection: close\r\n\r\n")
            out.write(headOut.toString().toByteArray())
            if (headLen > 0) out.write(head, 0, headLen)
            val buf = ByteArray(128 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
            ins.close()
            conn.disconnect()
        } catch (_: Exception) {
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    /** Troca cada URL do m3u8 (linhas soltas e URI="..." de tags) por /x/<tok>. */
    private fun rewritePlaylist(text: String, base: String, referer: String): String {
        val out = StringBuilder(text.length + 256)
        for (line in text.split("\n")) {
            val t = line.trimEnd('\r')
            when {
                t.isBlank() -> out.append(line).append('\n')
                t.startsWith("#") -> {
                    val replaced = Regex("URI=\"([^\"]+)\"").replace(t) { m ->
                        val abs = try {
                            URL(URL(base), m.groupValues[1]).toString()
                        } catch (_: Exception) {
                            m.groupValues[1]
                        }
                        "URI=\"${linkFor(abs, referer)}\""
                    }
                    out.append(replaced).append('\n')
                }
                else -> {
                    val abs = try {
                        URL(URL(base), t).toString()
                    } catch (_: Exception) {
                        t
                    }
                    out.append(linkFor(abs, referer)).append('\n')
                }
            }
        }
        return out.toString()
    }
}
