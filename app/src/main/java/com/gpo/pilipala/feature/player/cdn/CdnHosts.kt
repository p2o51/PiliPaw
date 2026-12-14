package com.gpo.pilipala.feature.player.cdn

import java.net.URLEncoder

/**
 * Bilibili media host knowledge for overseas acceleration.
 *
 * Ported (logic, not code) from realzza/bilibili-accelerator (MIT):
 * - UPOS mirrors accept each other's signed path, so a UPOS URL can be moved to
 *   any pool mirror by swapping the host. Akamai URLs can't be host-swapped onto
 *   Akamai (a swap onto Akamai is refused with 403), but an Akamai-issued URL
 *   swapped onto a UPOS mirror is accepted (same path and signature).
 * - MCDN (`*.mcdn.bilivideo.*`) is reachable through the official proxy
 *   `proxy-tf-all-ws.bilivideo.com/?url=`.
 * - PCDN / P2P endpoints (bare IPs, odd ports, `os=mcdn`, szbdyd/mountaintoys/
 *   yirujs…) are the usual source of stalls overseas.
 *
 * Pure Kotlin string parsing (no android.net.Uri) so it runs in JVM unit tests.
 * Mirror reachability measured from Tokyo, 2026-12-14: docs/notes/cdn-2026-12.md.
 */
object CdnHosts {
    data class Host(val host: String, val overseas: Boolean, val vendor: String) {
        val region: String get() = if (overseas) "海外" else "大陆"
    }

    /** Race / fixed-selection pool, the accelerator's set minus Akamai. */
    val POOL: List<Host> = listOf(
        Host("upos-sz-mirrorcosov.bilivideo.com", true, "腾讯云"),
        // Region-dependent: answers 403 "denied by region block" from Japan (2026-12). Kept for
        // other regions; a failing host is skipped by [CdnHealth] instead of failing playback.
        Host("upos-sz-mirroraliov.bilivideo.com", true, "阿里云"),
        Host("upos-sz-mirrorali.bilivideo.com", false, "阿里云"),
        // Answers with a 302 to a PCDN host (*.yirujs.com) since 2026-12; still serves the bytes.
        Host("upos-sz-mirrorhw.bilivideo.com", false, "华为云"),
        Host("upos-sz-mirrorcos.bilivideo.com", false, "腾讯云"),
        Host("upos-tf-all-hw.bilivideo.com", false, "华为云 TF"),
        Host("upos-tf-all-tx.bilivideo.com", false, "腾讯云 TF"),
    )

    /**
     * Hosts that were in the pool and no longer serve anything. Never routed to, even when
     * a saved 固定线路 still names one.
     * - mirrorhwov: CNAME to `*.cdnhwcgqa21.com` with no A/AAAA record (system resolver,
     *   8.8.8.8, 1.1.1.1, 223.5.5.5 — 2026-12-14).
     */
    val RETIRED: Set<String> = setOf("upos-sz-mirrorhwov.bilivideo.com")

    const val PROXY_HOST = "proxy-tf-all-ws.bilivideo.com"
    /** Where PCDN URLs go when nothing better was issued. */
    const val DEFAULT_TARGET = "upos-sz-mirrorcosov.bilivideo.com"

    enum class Kind { Upos, Akamai, Mcdn, Pcdn, Other }

    private val ipRe = Regex("""^\d{1,3}(\.\d{1,3}){3}$|^\[[0-9a-f:]+]$""", RegexOption.IGNORE_CASE)
    private val xyMcdnRe = Regex("""^xy(?:\d+x){3}\d+xy\.mcdn\.bilivideo\.(?:cn|com|net)$""", RegexOption.IGNORE_CASE)
    private val mcdnRe = Regex("""\.mcdn\.bilivideo\.(?:cn|com|net)$""", RegexOption.IGNORE_CASE)
    private val p2pSuffixes = listOf(
        ".szbdyd.com", ".mountaintoys.cn", ".nexusedgeio.com", ".edge.mountaintoys.cn",
        // Huawei mainland mirrors (mirrorhw, estghw) 302 here: zz10/zz12.yirujs.com (2026-12).
        ".yirujs.com",
    )
    private val p2pHosts = setOf("upos-sz-mirror14b.bilivideo.com")

    // ── URL parts (string level: keeps the signed path/query byte-for-byte) ──────

    private class Parts(val scheme: String, val authority: String, val rest: String)

    private fun split(url: String): Parts? {
        val sep = url.indexOf("://")
        if (sep <= 0) return null
        val scheme = url.substring(0, sep).lowercase()
        if (scheme != "http" && scheme != "https") return null
        val start = sep + 3
        var end = url.length
        for (c in charArrayOf('/', '?', '#')) {
            val i = url.indexOf(c, start)
            if (i in start until end) end = i
        }
        val authority = url.substring(start, end).substringAfterLast('@')
        if (authority.isEmpty()) return null
        return Parts(scheme, authority, url.substring(end))
    }

    private fun hostPort(authority: String): Pair<String, Int> {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return authority.lowercase() to -1
            val port = authority.substring(close + 1).removePrefix(":").toIntOrNull() ?: -1
            return authority.substring(0, close + 1).lowercase() to port
        }
        val colon = authority.lastIndexOf(':')
        if (colon < 0) return authority.lowercase() to -1
        return authority.substring(0, colon).lowercase() to (authority.substring(colon + 1).toIntOrNull() ?: -1)
    }

    fun hostOf(url: String): String = split(url)?.let { hostPort(it.authority).first }.orEmpty()

    private fun portOf(url: String): Int = split(url)?.let { hostPort(it.authority).second } ?: -1

    /** Raw path (no query), or null for something that isn't an http(s) URL. */
    fun pathOf(url: String): String? {
        val rest = split(url)?.rest ?: return null
        return rest.substringBefore('#').substringBefore('?').ifEmpty { "/" }
    }

    private fun queryParam(url: String, name: String): String? {
        val query = split(url)?.rest?.substringBefore('#')?.substringAfter('?', "") ?: return null
        return query.split('&').firstOrNull { it.substringBefore('=') == name }?.substringAfter('=', "")
    }

    // ── Classification and rewriting ───────────────────────────────────────────

    fun classify(url: String): Kind {
        if (split(url) == null) return Kind.Other
        val host = hostOf(url)
        if (host.isEmpty()) return Kind.Other
        val port = portOf(url)
        val oddPort = port != -1 && port != 80 && port != 443
        val queryMcdn = queryParam(url, "os") == "mcdn"
        return when {
            mcdnRe.containsMatchIn(host) && !xyMcdnRe.matches(host) -> Kind.Mcdn
            ipRe.matches(host) || xyMcdnRe.matches(host) || oddPort || queryMcdn ||
                p2pSuffixes.any { host.endsWith(it) } || host in p2pHosts -> Kind.Pcdn
            host.endsWith(".akamaized.net") -> Kind.Akamai
            host.startsWith("upos-") || host.endsWith(".bilivideo.com") -> Kind.Upos
            else -> Kind.Other
        }
    }

    /** Same bytes on another UPOS mirror; null when the URL can't be moved. */
    fun swap(url: String, targetHost: String): String? {
        val kind = classify(url)
        if (kind == Kind.Akamai || kind == Kind.Mcdn || kind == Kind.Other) return null
        return rehost(url, targetHost)
    }

    /** [url]'s path and query on https://[targetHost]; no kind checks. */
    private fun rehost(url: String, targetHost: String): String? {
        val p = split(url) ?: return null
        return "https://$targetHost${p.rest}"
    }

    fun proxyMcdn(url: String): String =
        "https://$PROXY_HOST/?url=" + URLEncoder.encode(url, "UTF-8")

    fun find(host: String): Host? = POOL.firstOrNull { it.host == host }

    /** A host the router may send requests to on its own (pool member, not retired). */
    fun usable(host: String): Boolean = host.isNotEmpty() && host !in RETIRED

    /**
     * Where to send [url] when the host it would go to is failing: the first candidate whose
     * host is not [isDown] and not retired, in this order —
     * 1. [url] itself (a proper CDN URL, not P2P);
     * 2. the same file (same path) on another issued URL: UPOS first, then Akamai;
     * 3. a UPOS rewrite of that file onto each [pool] host. The source is an issued UPOS URL
     *    of the same path when there is one, else [url] itself (an Akamai-issued URL is
     *    accepted by UPOS mirrors: 206 from Tokyo, 2026-12-14).
     * Null when every line is down: the caller tries its first choice anyway.
     */
    fun alternative(
        url: String,
        issued: Collection<String>,
        pool: List<String>,
        isDown: (String) -> Boolean,
    ): String? {
        fun ok(u: String): Boolean {
            val h = hostOf(u)
            return usable(h) && !isDown(h)
        }
        val kind = classify(url)
        if ((kind == Kind.Upos || kind == Kind.Akamai || kind == Kind.Other) && ok(url)) return url
        val path = pathOf(url) ?: return null
        val siblings = issued.filter { it != url && pathOf(it) == path }
        siblings.filter { classify(it) == Kind.Upos }.firstOrNull(::ok)?.let { return it }
        siblings.filter { classify(it) == Kind.Akamai }.firstOrNull(::ok)?.let { return it }
        val source = siblings.firstOrNull { classify(it) == Kind.Upos }
            ?: url.takeIf { kind == Kind.Upos || kind == Kind.Pcdn || kind == Kind.Akamai }
            ?: siblings.firstOrNull { classify(it) == Kind.Akamai || classify(it) == Kind.Pcdn }
            ?: return null
        for (h in pool) {
            if (!usable(h) || isDown(h)) continue
            val moved = rehost(source, h) ?: continue
            if (moved != url) return moved
        }
        return null
    }

    /** Two-part label for UI: region + vendor (rendered as separate texts, never joined with "·"). */
    fun describe(host: String): Pair<String, String> {
        find(host)?.let { return it.region to it.vendor }
        val h = host.lowercase()
        return when {
            h.endsWith(".akamaized.net") -> "海外" to "Akamai"
            h.contains(".mcdn.") -> "P2P" to "MCDN"
            h.endsWith(".yirujs.com") -> "P2P" to "PCDN"
            h == PROXY_HOST -> "代理" to "MCDN 代理"
            h.isEmpty() -> "" to ""
            else -> {
                val m = Regex("""^upos-[a-z]+-mirror([a-z0-9]+?)(ov)?\.bilivideo\.com$""").find(h)
                if (m != null) {
                    val vendor = when (m.groupValues[1]) {
                        "cos", "tx" -> "腾讯云"
                        "ali" -> "阿里云"
                        "hw" -> "华为云"
                        else -> m.groupValues[1]
                    }
                    (if (m.groupValues[2].isNotEmpty()) "海外" else "大陆") to vendor
                } else {
                    "其他" to h
                }
            }
        }
    }
}

/**
 * Hosts that just failed to open a media request (HTTP 4xx/5xx, DNS, refused, TLS): the
 * router steers around them for [TtlMs] and a successful open clears them. Process-wide,
 * never saved. A line that is down must cost one failed request, not the whole video.
 */
object CdnHealth {
    const val TtlMs = 5 * 60_000L

    private val downAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Injectable for tests. */
    @Volatile var clock: () -> Long = System::currentTimeMillis

    fun markDown(host: String) {
        if (host.isNotEmpty()) downAt[host] = clock()
    }

    fun markUp(host: String) {
        if (host.isNotEmpty()) downAt.remove(host)
    }

    fun isDown(host: String): Boolean {
        val at = downAt[host] ?: return false
        if (clock() - at < TtlMs) return true
        downAt.remove(host, at)
        return false
    }

    fun clear() = downAt.clear()

    /**
     * Does this open failure say the host itself is unusable (as opposed to the device being
     * offline mid-read, or a bad Range)? HTTP status ≥ 400 except 416, unknown host, refused
     * connection, TLS failure, connect timeout.
     */
    fun isHostFailure(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth++ < 8) {
            when (t) {
                is CdnSwitchException -> return false
                is HttpStatusException -> return t.code >= 400 && t.code != 416
                is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException ->
                    return t.responseCode >= 400 && t.responseCode != 416
                is java.net.UnknownHostException,
                is java.net.ConnectException,
                is java.net.NoRouteToHostException,
                is javax.net.ssl.SSLException,
                -> return true
                is java.net.SocketTimeoutException -> if (t.message?.contains("connect", ignoreCase = true) == true) return true
            }
            t = t.cause
        }
        return false
    }
}

/** A media request answered with an unusable HTTP status. */
class HttpStatusException(val code: Int) : java.io.IOException("HTTP $code")
