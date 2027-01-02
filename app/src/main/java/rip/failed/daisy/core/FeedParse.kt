package rip.failed.daisy.core

/**
 * Turns a feed body into items.
 *
 * XML is handled by a hand-rolled scanner rather than a DOM parser. Three
 * reasons, in order of weight:
 *
 *  - A DOM costs a document-sized allocation for a body we read once and drop.
 *    Feed bodies run to megabytes when a site embeds full content.
 *  - Android's XML parsers (XmlPullParser) are the Android stack; this file
 *    stays runnable in build.sh with nothing but kotlinc.
 *  - Feeds in the wild are frequently not well-formed. A DOM parser rejects the
 *    whole document over one stray ampersand; this one skips the broken element
 *    and keeps going, which is what a reader should do.
 *
 * What it does NOT do: namespaces are compared by local name only (`atom:link`
 * matches `link`), CDATA sections are read as text, and entities are decoded for
 * the five predefined ones plus numeric references. Custom DTD entities are not
 * expanded and it does not fetch external DTDs -- that is an XXE hole waiting to
 * happen, and no sane feed needs it.
 */
object FeedParser {

    sealed interface Result {
        data class Ok(val items: List<IncomingItem>, val title: String?) : Result

        /** Body was recognisably a feed but nothing usable came out of it. */
        data class Error(val reason: String) : Result
    }

    /**
     * Shortest declared side, in pixels, that still counts as a lead image.
     *
     * 100 is below any real article thumbnail and above every spacer (1px),
     * site icon (16-64px), avatar (32-96px) and inline tracking pixel. Feeds
     * declare dimensions only sometimes, so this rejects the obvious ones
     * rather than gating on the tag.
     */
    private const val MIN_IMAGE_PX = 100

    /** Element-local name, namespace prefix stripped. */
    private fun local(name: String): String = name.substringAfterLast(':')

    fun parse(body: String, baseUrl: String): Result {
        val roots = scan(body)
        if (roots.isEmpty()) return Result.Error("no elements")

        val root = roots.first()
        return when (local(root.name).lowercase()) {
            "rss" -> parseRss(root, baseUrl)
            "feed" -> parseAtom(root, baseUrl)
            // RDF is RSS 1.0: items are siblings of <channel>, not children.
            "rdf" -> parseRss(root, baseUrl)
            else -> Result.Error("not a feed: <${root.name}>")
        }
    }

    // --- RSS 2.0 and RSS 1.0 -------------------------------------------------

    private fun parseRss(root: El, baseUrl: String): Result {
        val channel = root.children.firstOrNull { local(it.name).equals("channel", true) }
        val title = channel?.children?.firstOrNull { local(it.name).equals("title", true) }
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }

        // RSS 1.0 puts <item> at the root; RSS 2.0 nests them in <channel>.
        val holders: List<El> = listOf(root) + listOfNotNull(channel)
        val itemEls = holders.flatMap { h ->
            h.children.filter { local(it.name).equals("item", true) }
        }
        if (itemEls.isEmpty()) return Result.Ok(emptyList(), title)

        return Result.Ok(itemEls.mapNotNull { toItem(it, baseUrl, atom = false) }, title)
    }

    // --- Atom ----------------------------------------------------------------

    private fun parseAtom(root: El, baseUrl: String): Result {
        val title = root.children.firstOrNull { local(it.name).equals("title", true) }
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }

        val entries = root.children.filter { local(it.name).equals("entry", true) }
        if (entries.isEmpty()) return Result.Ok(emptyList(), title)

        return Result.Ok(entries.mapNotNull { toItem(it, baseUrl, atom = true) }, title)
    }

    // --- one item ------------------------------------------------------------

    private fun toItem(el: El, baseUrl: String, atom: Boolean): IncomingItem? {
        val child = { n: String -> el.children.firstOrNull { local(it.name).equals(n, true) } }

        // A MISSING title is not a missing item.
        //
        // This used to `?: return null`, which silently dropped every entry
        // whose feed omitted <title>. Mastodon never emits one -- a post is
        // <guid>, <link>, <pubDate>, <description> and nothing else -- so every
        // post was discarded and the feed parsed to zero items while the feed
        // itself was perfectly valid. The same shape appears in other
        // microblog and status feeds.
        //
        // Identity does not depend on it (see Identity.resolve, which hashes
        // title+date only as a last resort), and the UI shows the summary, so
        // an empty title is carried through rather than being grounds to throw
        // the item away. Dropping content is the one thing a reader must not do.
        val title = child("title")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: ""
        val published = dateFor(el, atom)

        val link = if (atom) {
            // Atom links carry rel; <link rel="alternate"> is the article, and
            // bare <link> is alternate. rel="self" points at the feed itself.
            val links = el.children.filter { local(it.name).equals("link", true) }
            val alt = links.firstOrNull {
                val rel = it.attrs["rel"]?.lowercase()
                rel == null || rel == "alternate"
            } ?: links.firstOrNull()
            alt?.attrs?.get("href")?.let { UrlResolve.resolve(baseUrl, it) }
        } else {
            child("link")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { UrlResolve.resolve(baseUrl, it) }
        }

        // Atom: <id> is the identity. RSS: <guid>, falling back to the link.
        val guid = when {
            atom -> child("id")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            else -> child("guid")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        }
        // Never null: with no guid and no link it hashes title+date, because
        // dropping the item is worse than a synthesised key. The parser decides
        // identity once, here, so the store and the merge layer agree.
        val identity = Identity.resolve(guid, link, title, published)

        val summary = if (atom) {
            // <summary> is the short one; <content> is the full body. Prefer
            // content when only it exists, since the reader shows a few lines.
            child("summary")?.text() ?: child("content")?.text()
        } else {
            child("description")?.text() ?: child("encoded")?.text()
        }

        // Summary is computed before the image because the image falls back
        // into it: most feeds carry their lead picture as an <img> inside the
        // description, not as a media: element, so the body IS the only place
        // the picture exists.
        return IncomingItem(
            guid = identity,
            title = title,
            link = link,
            summary = summary?.takeIf { it.isNotBlank() },
            // Android 9+ blocks cleartext HTTP, so an http image URL is
            // fetched and refused: the row reserves the thumbnail box and
            // stays blank. Upgrade the scheme; the request then goes out.
            imageUrl = (imageFor(el, atom) ?: imageInHtml(summary, baseUrl))
                ?.let { if (it.startsWith("http://")) "https://" + it.removePrefix("http://") else it },
            published = published,
        )
    }

    /**
     * The item's lead image, or null.
     *
     * One pass, in document order, so the first usable image wins and the
     * preference is whatever the feed itself put first. A typed element is only
     * accepted when the type says image -- enclosures are usually audio or
     * video, and showing a podcast's mp3 as a picture is worse than no picture.
     * An UNTYPED url-bearing element is accepted: media:thumbnail and
     * media:content routinely omit the type, and omitting it is the only signal
     * many video feeds give.
     */
    private fun imageFor(el: El, atom: Boolean): String? {
        // Wrapper elements whose image-bearing children count as the item's.
        // YouTube nests media:thumbnail and media:description inside
        // <media:group>, so scanning direct children only found nothing and
        // every video row came back with no picture. ONE level of unwrapping:
        // a group inside a group is not a thing any real feed does, and
        // recursing would let a malformed feed walk arbitrarily deep.
        for (c in el.children) {
            val n = local(c.name).lowercase()
            if (n == "group") {
                imageIn(c, atom)?.let { return it }
                continue
            }
            firstImageOf(c, atom)?.let { return it }
        }
        return null
    }

    /** Direct-children image scan, unwrapping one level of media:group. */
    private fun imageIn(el: El, atom: Boolean): String? {
        for (c in el.children) {
            firstImageOf(c, atom)?.let { return it }
        }
        return null
    }

    // NOTE on ordering: media:group puts <media:content type="application/
    // x-shockwave-flash"> BEFORE <media:thumbnail>, so the first url-bearing
    // child is the video, not the picture. firstImageOf's type check is what
    // rejects it -- removing that check would silently start showing a flash
    // player url as every YouTube row's image.

    /** A single element's url, if it is an image-bearing element at all. */
    private fun firstImageOf(c: El, atom: Boolean): String? {
        val n = local(c.name).lowercase()
        if (atom && n == "link") return null
        if (n != "thumbnail" && n != "enclosure" && n != "content" && n != "image") return null

        val url = c.attrs["url"] ?: c.attrs["href"] ?: return null
        if (url.isBlank()) return null

        val type = c.attrs["type"]?.lowercase()
        if (type != null && type.isNotEmpty() && !type.startsWith("image/")) return null
        return url
    }

    /**
     * The lead image inside the item's own HTML body, or null.
     *
     * This is where most feeds actually put their picture. media:thumbnail is a
     * YouTube/WordPress habit; a normal blog writes <img> into <description> and
     * an Atom entry does the same in <content>. Those tags are literal text
     * after entity decoding, so [imageFor] -- which only walks the XML tree --
     * could never see them, and rows for every such feed came back blank.
     *
     * "Good image" is judged from the markup alone, because this runs at parse
     * time with no network: a declared width or height under [MIN_IMAGE_PX] is
     * a spacer, a site icon or an avatar, never a lead picture. Attributes are
     * checked across src, data-src and srcset, since lazy-loading themes leave
     * src holding a placeholder and put the real URL somewhere else.
     *
     * Unverifiable size is NOT a rejection. Most <img> tags declare nothing, and
     * dropping every undeclared image would take away more pictures than it
     * saves -- the row already degrades to text if the URL 404s.
     */
    private fun imageInHtml(html: String?, baseUrl: String): String? {
        if (html.isNullOrBlank()) return null
        // Fail fast: the overwhelming majority of descriptions hold no markup.
        if (html.indexOf("<img", ignoreCase = true) < 0) return null

        for (node in Html.parse(html)) {
            findImg(node, baseUrl)?.let { return it }
        }
        return null
    }

    /** Depth-first walk for the first <img> worth using. */
    private fun findImg(n: Html.Node, baseUrl: String): String? {
        if (n.name.equals("img", ignoreCase = true)) {
            imgUrl(n.attrs, baseUrl)?.let { return it }
        }
        for (c in n.children) {
            findImg(c, baseUrl)?.let { return it }
        }
        return null
    }

    /** One <img>, or null if it is too small or its source is unusable. */
    private fun imgUrl(attrs: Map<String, String>, baseUrl: String): String? {
        if (isTooSmall(attrs)) return null

        // Try each source in turn: a lazy-loading theme leaves src holding a
        // placeholder and puts the real URL in data-src, so the first usable
        // candidate wins rather than the first present one.
        val candidates = sequence {
            yield(attrs["src"])
            yield(attrs["data-src"])
            yield(attrs["data-original"])
            yield(firstFromSrcset(attrs["srcset"] ?: attrs["data-srcset"]))
        }
        for (raw in candidates) {
            if (raw.isNullOrBlank()) continue
            // data: URIs are inline pixels and base64 blobs -- never a lead
            // image, and some are megabytes of payload we would then hand to
            // the image loader.
            if (raw.startsWith("data:", ignoreCase = true)) continue
            // A relative path resolves against the FEED's url, not the
            // article's. Wrong in principle but the only base available here.
            val resolved = UrlResolve.resolve(baseUrl, raw)
            if (resolved.isNotBlank() && !isPlaceholder(resolved)) return resolved
        }
        return null
    }

    /**
     * Well-known spacer and tracking-pixel filenames, which carry no declared
     * dimensions and so slip past [isTooSmall]. Kept short on purpose: an
     * unmatched name costs a broken row, a false positive costs a real picture.
     */
    private fun isPlaceholder(url: String): Boolean {
        val name = url.substringAfterLast('/').substringBefore('?').lowercase()
        return name in setOf("blank.gif", "spacer.gif", "pixel.gif", "1x1.gif", "transparent.gif")
    }

    /** The first URL in a srcset list, which is comma-separated and descriptor-suffixed. */
    private fun firstFromSrcset(srcset: String?): String? {
        if (srcset.isNullOrBlank()) return null
        return srcset.substringBefore(',').trim().substringBefore(' ').trim()
            .takeIf { it.isNotEmpty() }
    }

    /**
     * True when the markup declares a dimension small enough to disqualify it.
     *
     * Either axis is enough: a 1x1 tracking pixel and a 728x90 banner are both
     * disqualified by the short side. Unparseable values are ignored rather
     * than rejected -- "width=100%" and "width=auto" are common and say nothing
     * about pixels.
     */
    private fun isTooSmall(attrs: Map<String, String>): Boolean {
        for (key in arrayOf("width", "height")) {
            val v = attrs[key]?.trim() ?: continue
            val px = v.removeSuffix("px").trim().toIntOrNull() ?: continue
            if (px < MIN_IMAGE_PX) return true
        }
        return false
    }

    private fun dateFor(el: El, atom: Boolean): Long? {
        val raw = if (atom) {
            el.children.firstOrNull { local(it.name).equals("published", true) }?.text()
                ?: el.children.firstOrNull { local(it.name).equals("updated", true) }?.text()
        } else {
            el.children.firstOrNull { local(it.name).equals("pubDate", true) }?.text()
        }
        return raw?.let { Dates.parse(it) }
    }

    // --- scanner -------------------------------------------------------------

    /** One element, its attributes, and its children. Text lives in [text]. */
    class El(val name: String, val attrs: Map<String, String>) {
        val children = ArrayList<El>()
        var text: StringBuilder? = null

        /**
         * Direct text, with markup inside child elements dropped.
         *
         * RSS descriptions are HTML-escaped; after entity decoding that HTML is
         * literal text, which is what the reader wants -- it renders the markup.
         * But nested <item> elements would otherwise concatenate into the
         * parent, so only own-text is collected here.
         */
        fun text(): String = text?.toString().orEmpty()
    }

    /**
     * Parses into a forest and returns the top-level elements.
     *
     * Tolerant by construction: an unclosed tag is closed at end of input, an
     * unexpected close is ignored, and a `&` that starts no entity stays a `&`.
     * Nothing here can throw on bad input, which is the point.
     */
    fun scan(src: String): List<El> {
        val roots = ArrayList<El>()
        val stack = ArrayList<El>()
        val text = StringBuilder()
        var i = 0
        val n = src.length

        fun flush() {
            if (text.isEmpty()) return
            val t = text.toString()
            text.setLength(0)
            if (stack.isNotEmpty()) {
                val cur = stack.last()
                (cur.text ?: StringBuilder().also { cur.text = it }).append(t)
            }
        }

        fun addEl(e: El) {
            if (stack.isEmpty()) roots.add(e) else stack.last().children.add(e)
        }

        // Element names that never nest inside themselves. <entry> is Atom's
        // spelling of <item>; matching on local name covers namespaced feeds.
        fun isEntryTag(n: String): Boolean =
            local(n).lowercase().let { it == "item" || it == "entry" }

        while (i < n) {
            val lt = src.indexOf('<', i)
            if (lt < 0) {
                text.append(decode(src.substring(i)))
                break
            }
            if (lt > i) text.append(decode(src.substring(i, lt)))

            // CDATA is literal text, not markup.
            if (src.startsWith("<![CDATA[", lt)) {
                val end = src.indexOf("]]>", lt)
                if (end < 0) { text.append(decode(src.substring(lt))); break }
                text.append(src.substring(lt + 9, end))
                i = end + 3
                continue
            }
            // Comments, doctype, processing instructions: skipped.
            if (src.startsWith("<!--", lt)) {
                val end = src.indexOf("-->", lt)
                if (end < 0) break
                i = end + 3
                continue
            }
            if (src.startsWith("<?", lt)) {
                val end = src.indexOf("?>", lt)
                if (end < 0) break
                i = end + 2
                continue
            }
            if (src.startsWith("<!", lt)) {
                // <!DOCTYPE ...> possibly with an internal subset.
                var j = lt + 2
                var depth = 0
                while (j < n) {
                    val ch = src[j]
                    if (ch == '[') depth++
                    else if (ch == ']') depth--
                    else if (ch == '>' && depth <= 0) { j++; break }
                    j++
                }
                i = j
                continue
            }

            val gt = src.indexOf('>', lt)
            if (gt < 0) { text.append(decode(src.substring(lt))); break }
            val tag = src.substring(lt + 1, gt)
            i = gt + 1

            if (tag.startsWith("/")) {
                flush()
                val name = tag.substring(1).trim()
                // Unwind to the matching open tag; ignore a stray close.
                for (k in stack.indices.reversed()) {
                    if (stack[k].name == name) {
                        while (stack.size > k) stack.removeAt(stack.size - 1)
                        break
                    }
                }
                continue
            }

            val selfClosing = tag.endsWith("/")
            val body = if (selfClosing) tag.dropLast(1) else tag
            val nameEnd = body.indexOfFirst { it.isWhitespace() }
            val name = if (nameEnd < 0) body.trim() else body.substring(0, nameEnd).trim()
            if (name.isEmpty()) continue
            val attrs = if (nameEnd < 0) emptyMap() else parseAttrs(body.substring(nameEnd))

            flush()
            val el = El(name, attrs)
            if (!selfClosing && isEntryTag(name)) {
                // A repeated <item> opener means the previous one lost its close
                // tag. Left alone the scanner nests them and the outer entry
                // swallows the inner one's title and guid. Retire the open one
                // so both survive, and insert at the depth it reported to.
                for (k in stack.indices.reversed()) {
                    if (stack[k].name == name) {
                        while (stack.size > k) stack.removeAt(stack.size - 1)
                        break
                    }
                }
            }
            addEl(el)
            if (!selfClosing) stack.add(el)
        }
        flush()
        return roots
    }

    private val ATTR = Regex("""([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")

    private fun parseAttrs(s: String): Map<String, String> {
        val out = HashMap<String, String>(4)
        for (m in ATTR.findAll(s)) {
            val v = m.groupValues[2].ifEmpty { m.groupValues[3] }
            out[m.groupValues[1]] = decode(v)
        }
        return out
    }

    /**
     * Decodes the five predefined entities plus numeric references.
     *
     * An unknown entity is left as written rather than dropped: `&mdash;` in a
     * feed that forgot to declare it should look wrong, not silently vanish.
     */
    fun decode(s: String): String {
        if (s.indexOf('&') < 0) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '&') { out.append(c); i++; continue }
            val semi = s.indexOf(';', i)
            if (semi < 0 || semi - i > 12) { out.append(c); i++; continue }
            val ent = s.substring(i + 1, semi)
            val rep: String? = when (ent) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> when {
                    ent.startsWith("#x") || ent.startsWith("#X") ->
                        ent.drop(2).toIntOrNull(16)?.let { cp -> chars(cp) }
                    ent.startsWith("#") ->
                        ent.drop(1).toIntOrNull()?.let { cp -> chars(cp) }
                    else -> null
                }
            }
            if (rep == null) { out.append(c); i++; continue }
            out.append(rep)
            i = semi + 1
        }
        return out.toString()
    }

    private fun chars(cp: Int): String? =
        if (cp in 1..0x10FFFF) String(Character.toChars(cp)) else null
}
