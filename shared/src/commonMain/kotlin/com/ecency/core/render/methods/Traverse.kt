package com.ecency.core.render.methods

import com.ecency.core.render.js.Js
import com.ecency.core.render.dom.Document
import com.ecency.core.render.dom.Element
import com.ecency.core.render.dom.Node
import com.ecency.core.render.dom.Text
import com.ecency.core.render.dom.XmlDomParser

/** render-helper `methods/text.method.ts`. */
internal object TextMethod {
    private val SKIP = setOf("a", "code", "pre")
    private val CHIP_CLASSES = setOf("er-author-link", "er-tag-link")

    /** Whether [node]'s own class list holds a chip class (exact tokens). */
    fun isChip(node: Node): Boolean {
        val cls = (node as? Element)?.getAttribute("class")
        return !cls.isNullOrEmpty() && splitWs(cls).any { it in CHIP_CLASSES }
    }

    /** Whether [node] is one of the ancestors that stop linkification (a, code, pre). */
    fun isSkipAncestor(node: Node): Boolean = Js.toLowerCase(node.nodeName) in SKIP

    private fun splitWs(s: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        val sb = StringBuilder()
        while (i < s.length) {
            if (Js.isSpace(s[i])) {
                out.add(sb.toString())
                sb.setLength(0)
                while (i < s.length && Js.isSpace(s[i])) i++
            } else {
                sb.append(s[i++])
            }
        }
        out.add(sb.toString())
        return out
    }

    /**
     * [inSkip] and [inChip] are hasAncestor(node, ['a','code','pre']) and hasChipAncestor(node),
     * tracked by [Traverse] while descending instead of walking every ancestor per text node
     * (which was quadratic in the nesting depth).
     */
    fun text(node: Text, ctx: RenderContext, inSkip: Boolean, inChip: Boolean) {
        val parent = node.parentNode ?: return
        if (inSkip) return
        if (ctx.options.inertAuthorAndTagChips && inChip) return

        val nodeValue = node.data
        // 2.5.45 (#1919): the decoded text is parsed as HTML below, so its angle brackets are escaped first or the
        // author's text would become real markup with forged link markers. 2.6.7: `&` as well, or a `&lt;` readers are
        // meant to see would become a `<`; linkify reads the address of an image without it.
        val escaped = Helper.escapeText(nodeValue)
        val linkified = Linkify.linkify(escaped, ctx)
        if (linkified != escaped) {
            val doc = XmlDomParser.parseFromString("<span class=\"wr\">$linkified</span>")
            val replaceNode = doc.firstChild
            if (replaceNode != null) parent.replaceChild(replaceNode, node)
            return
        }

        // Image URLs were handled by linkify above (imageUrlEnd, 2.5.46): no whole-node image here.

        if (youtubePlayers(node, parent, ctx)) return

        if (nodeValue.isNotEmpty()) {
            val postMatch = Consts.POST_REGEX.find(Js.trim(nodeValue)) ?: return
            if (!postMatchWhitelisted(postMatch.g(1)!!)) return
            val tag = postMatch.g(2)!!
            val post = Helper.addressedPost(Js.replaceFirst(postMatch.g(3)!!, "@", ""), postMatch.g(4)!!)
            val author = post.author
            val permlink = post.permlink
            if (tag.isEmpty() || !tag.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }) return
            if (!Helper.isValidUsername(author)) return
            if (!Helper.isValidPermlink(permlink)) return
            val attrs = if (ctx.forApp) {
                "data-tag=\"$tag\" data-author=\"$author\" data-permlink=\"$permlink\" class=\"markdown-post-link\""
            } else {
                "class=\"markdown-post-link\" href=\"/@$author/$permlink\""
            }
            val replaceNode = XmlDomParser.parseFromString("<a $attrs>/@$author/$permlink</a>").firstChild
            if (replaceNode != null) parent.replaceChild(replaceNode, node)
        }
    }

    /**
     * Each YouTube address in the text of [node] becomes its player, and the words around it stay where they were, also
     * those written directly against it (2.6.6). Read address by address: the pattern reads across what stands between two
     * videos. False when the text has none.
     */
    private fun youtubePlayers(node: Text, parent: Node, ctx: RenderContext): Boolean {
        val text = node.data
        val doc = node.ownerDocument!!
        var done = 0
        var at = Js.indexOfCi(text, "youtu", 0)
        while (at >= 0) {
            // `(?:https?:\/\/)?(?:(?!https?:\/\/)\S)+`: a word, which ends where another address starts
            var from = at
            while (from > 0 && !Js.isSpace(text[from - 1]) && Scanners.schemeEnd(text, from) < 0) from--
            var to = at
            while (to < text.length && !Js.isSpace(text[to]) && Scanners.schemeEnd(text, to) < 0) to++
            val word = text.substring(from, to)
            val video = Scanners.youtubeFind(word)
            if (video != null) {
                val start = addressStart(word, video.start)
                val address = word.substring(start, addressEnd(word, video.end))
                if (from + start > done) parent.insertBefore(doc.createTextNode(text.substring(done, from + start)), node)
                parent.insertBefore(youtubePlayer(video, Helper.extractYtStartTime(address), done > 0, doc, ctx), node)
                done = from + start + address.length
            }
            at = Js.indexOfCi(text, "youtu", to)
        }
        if (done == 0) return false
        if (done < text.length) parent.insertBefore(doc.createTextNode(text.substring(done)), node)
        parent.removeChild(node)
        return true
    }

    private fun isWordChar(c: Char) = Js.isAsciiAlpha(c) || Js.isDigit(c) || c == '_'

    /** `/(?:https?:\/\/)?[\w.-]{0,60}$/i`: where the address of the video that [word] names at [host] starts. */
    private fun addressStart(word: String, host: Int): Int {
        var start = host
        while (start > 0 && host - start < 60 && (isWordChar(word[start - 1]) || word[start - 1] in ".-")) start--
        return listOf(8, 7).firstOrNull { start >= it && Scanners.schemeEnd(word, start - it) == start }?.let { start - it } ?: start
    }

    /** `/^(?:[?&#/][\w\-.~:/?#@$&*+=%]*)?/`, without `/[.:?*~]{1,9}$/`: where the address whose video id ends at [id] ends. */
    private fun addressEnd(word: String, id: Int): Int {
        if (id >= word.length || word[id] !in "?&#/") return id
        var end = id + 1
        while (end < word.length && (isWordChar(word[end]) || word[end] in "-.~:/?#@$&*+=%")) end++
        val rest = end
        while (end > id && rest - end < 9 && word[end - 1] in ".:?*~") end--
        return end
    }

    /** The player of [video]; the picture of a [further] one of the same text waits until it is scrolled to. */
    private fun youtubePlayer(video: Scanners.YtMatch, startTime: String, further: Boolean, doc: Document, ctx: RenderContext): Element {
        val vid = video.id
        val thumbnail = ctx.proxy.proxify("https://img.youtube.com/vi/${vid.substringBefore('?')}/hqdefault.jpg")
        val container = doc.createElement("p")
        val anchor = doc.createElement("a")
        anchor.setAttribute("class", Helper.youtubeVideoLinkClass(video.matched))
        anchor.setAttribute("data-embed-src", Helper.youtubeEmbedSrc(vid, startTime, autoplay = true))
        anchor.setAttribute("data-youtube", vid)
        if (startTime.isNotEmpty()) anchor.setAttribute("data-start-time", startTime)
        val thumbImg = doc.createElement("img")
        thumbImg.setAttribute("class", "no-replace video-thumbnail")
        if (further) thumbImg.setAttribute("loading", "lazy")
        thumbImg.setAttribute("src", thumbnail)
        anchor.appendChild(thumbImg)
        val play = doc.createElement("span")
        play.setAttribute("class", "markdown-video-play")
        anchor.appendChild(play)
        container.appendChild(anchor)
        return container
    }

    private fun postMatchWhitelisted(host: String) = (if (host.startsWith("www.")) host.substring(4) else host) in Consts.WHITE_LIST
}

/**
 * render-helper `methods/traverse.method.ts` (and `p.method.ts`), iterative so deep posts cannot overflow the stack.
 *
 * 2.5.45 (#1920): an explicit nesting cap. Past [MAX_DEPTH] a subtree is reduced to its plain text instead of being
 * walked further, so the rest of the body is still transformed and nothing below the cap ships untransformed.
 */
internal object Traverse {
    const val MAX_DEPTH = 2000

    private class Frame(val node: Node, var child: Node?, val inSkip: Boolean, val inChip: Boolean, val depth: Int)

    private fun frameFor(node: Node, parent: Frame?): Frame = Frame(
        node,
        node.firstChild,
        (parent?.inSkip ?: false) || TextMethod.isSkipAncestor(node),
        (parent?.inChip ?: false) || TextMethod.isChip(node),
        (parent?.depth ?: -1) + 1,
    )

    /** `flattenToText`: an element's children replaced by its text (text and comment nodes are already inert). */
    private fun flattenToText(node: Node) {
        if (node !is Element) return
        val text = node.textContent.orEmpty()
        while (true) node.removeChild(node.firstChild ?: break)
        if (text.isNotEmpty()) node.appendChild(node.ownerDocument!!.createTextNode(text))
    }

    fun traverse(root: Node, ctx: RenderContext, state: ImageState) {
        val stack = ArrayList<Frame>()
        stack.add(frameFor(root, null))
        while (stack.isNotEmpty()) {
            val frame = stack[stack.size - 1]
            val child = frame.child
            if (child == null) {
                stack.removeAt(stack.size - 1)
                continue
            }
            val node = frame.node
            val next = child.nextSibling
            val prev = child.previousSibling
            // script/style and malformed names never reach the output, so nothing to transform inside them
            if (child is Element && RenderBoundary.isHiddenElement(child)) {
                frame.child = next
                continue
            }
            val name = Js.toLowerCase(child.nodeName)
            if (child is Element) {
                when (name) {
                    "a" -> AMethod.a(child, ctx)
                    "iframe" -> IframeMethod.iframe(child, ctx)
                    "img" -> ImgMethod.img(child, state, ctx)
                    "p" -> if (child.getAttribute("dir").isNullOrEmpty()) child.setAttribute("dir", "auto")
                    "audio" -> VideoMethod.mediaSource(child)
                    "video" -> {
                        VideoMethod.mediaSource(child)
                        VideoMethod.video(child, ctx)
                    }
                }
            } else if (child is Text) {
                TextMethod.text(child, ctx, frame.inSkip, frame.inChip)
            } else if (name == "a" || name == "iframe" || name == "img" || name == "p" || name == "video" || name == "audio") {
                // e.g. a processing instruction `<?a ?>`: the JS handlers call getAttribute on it,
                // which throws a TypeError, and markdownToHTML falls back.
                throw TransformError("${child.nodeName} is not an element")
            }
            frame.child = next
            val descend = if (child.parentNode != null) {
                child
            } else {
                val possible = if (next != null) next.previousSibling else node.lastChild
                // a refused iframe's placeholder is text the render wrote, left as written (#2095)
                val refusedPlaceholder = possible is Element && name == "iframe" && possible.getAttribute("class") == "unsupported-iframe"
                if (possible != null && !refusedPlaceholder && possible !== prev && possible.parentNode === node) possible else null
            }
            if (descend != null) {
                if (frame.depth + 1 > MAX_DEPTH) {
                    flattenToText(descend)
                } else {
                    stack.add(frameFor(descend, frame))
                }
            }
        }
    }
}

/** render-helper `methods/video.method.ts`. */
internal object VideoMethod {
    /** What every browser can play, by the type of a source and by the end of its address. */
    private val COMMON_TYPE by lazy { JsRegex.compile("""^\s*(?:video|audio)\/(?:mp4|mpeg|mp3)(?!\w)""", ignoreCase = true) }
    private val COMMON_FILE = listOf(".mp4", ".m4v", ".m4a", ".mp3")

    /** `COMMON_FILE = /^[^?#]*\.(?:mp4|m4v|m4a|mp3)\s*(?:[?#]|$)/i` */
    private fun isCommonFile(src: String): Boolean {
        val end = src.indexOfAny(charArrayOf('?', '#')).let { if (it < 0) src.length else it }
        var last = end
        while (last > 0 && Js.isSpace(src[last - 1])) last--
        return COMMON_FILE.any { last >= it.length && Js.regionMatchesLower(src, last - it.length, it) }
    }

    /** `/^\s*https?:\/\//i` */
    private fun isHttpUrl(value: String?): Boolean {
        if (value == null) return false
        var from = 0
        while (from < value.length && Js.isSpace(value[from])) from++
        return Scanners.schemeEnd(value, from) >= 0
    }

    /**
     * 2.6.7: a player's address in a `<source>`, the form most sites give for copying, moves to the player: the first one
     * that every browser plays, else the first one.
     */
    fun mediaSource(el: Element) {
        if (isHttpUrl(el.getAttribute("src"))) return
        var first: String? = null
        for (child in el.childNodes) {
            if (child !is Element || Js.toLowerCase(child.nodeName) != "source") continue
            val src = child.getAttribute("src")
            if (src == null || !isHttpUrl(src)) continue
            if (COMMON_TYPE.containsMatchIn(child.getAttribute("type").orEmpty()) || isCommonFile(src)) {
                el.setAttribute("src", src)
                return
            }
            if (first == null) first = src
        }
        first?.let { el.setAttribute("src", it) }
    }

    /** 2.5.45: an author's `<video poster>` loads through the image proxy (#1919). */
    fun video(el: Element, ctx: RenderContext) {
        val poster = el.getAttribute("poster") ?: return
        // the parser already decoded the entities once; only percent-encoding is left, decoded as the image path
        // does (2.5.55, #2174)
        val decoded = Helper.decodeDomImageSrc(poster)
        if (decoded.startsWith(Helper.trimTrailingSlash(ctx.proxy.base) + "/")) return
        val proxied = if (Js.regionMatchesLower(decoded, 0, "http://") || Js.regionMatchesLower(decoded, 0, "https://")) {
            ctx.proxy.proxify(decoded, forceProxy = true)
        } else {
            ""
        }
        if (proxied.isNotEmpty()) el.setAttribute("poster", proxied) else el.removeAttribute("poster")
    }
}
