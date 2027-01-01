package rip.failed.daisy.core

/**
 * Finds a feed's icon by asking the site itself, not a third party.
 *
 * The previous implementation pointed every feed at Google's /s2/favicons
 * endpoint. That worked, but it sent every subscribed host to Google and gave
 * back a generic globe -- indistinguishable from a real icon -- for any domain
 * Google did not know. Here the site is the only party asked, which is the same
 * trust already granted to the feed URL.
 *
 * Two steps, cheapest first. `/favicon.ico` at the origin covers the great
 * majority of sites. When it is absent the homepage's `<link rel="icon">` is
 * read, which is how sites serve an icon from a CDN path or a hashed filename.
 * Returning null is a normal outcome: the UI falls back to its own mark.
 */
object Favicon {

    /**
     * Resolve an icon URL for [feedUrl], or null.
     *
     * Takes the same [Fetcher] the rest of the app uses, so a test double
     * covers this too.
     */
    suspend fun resolve(feedUrl: String, fetcher: Fetcher): String? {
        val origin = UrlCandidates.origin(feedUrl) ?: return null

        val ico = "$origin/favicon.ico"
        val type = fetcher.contentTypeOf(ico)
        if (type != null && looksLikeImage(type)) return ico

        // Not at the root. Ask the page what it declares.
        val result = fetcher.get(origin)
        return if (result is FetchResult.Ok) fromHtml(result.body, result.finalUrl) else null
    }

    /** An image content type, permissively -- some sites serve ico as octet-stream. */
    fun looksLikeImage(contentType: String): Boolean {
        val t = contentType.lowercase()
        return t.startsWith("image/") || t.contains("icon")
    }

    /**
     * `<link rel="icon" href="...">` from HTML, resolved against [baseUrl].
     *
     * Rel is matched per token because it lists several values in practice
     * (`rel="shortcut icon"`), and the first match in document order wins --
     * icon hints are usually ordered best-first. `apple-touch-icon` is not
     * matched: "apple-touch-icon" is one token, not the token "icon".
     */
    fun fromHtml(html: String, baseUrl: String): String? {
        val head = if (html.length > SCAN_LIMIT) html.substring(0, SCAN_LIMIT) else html
        for (m in LinkDiscovery.LINK_TAG.findAll(head)) {
            val attrs = LinkDiscovery.parseAttrs(m.groupValues[1])
            val rel = attrs["rel"]?.lowercase() ?: continue
            if (!rel.split(' ', '\t').contains("icon")) continue
            val href = attrs["href"]?.trim().orEmpty()
            if (href.isEmpty()) continue
            return UrlResolve.resolve(baseUrl, href)
        }
        return null
    }

    private const val SCAN_LIMIT = 128 * 1024
}
