package com.ecency.core.render.methods

import com.ecency.core.render.blocks.firstStrongRtlText
import com.ecency.core.render.dom.Element
import com.ecency.core.render.dom.Node
import com.ecency.core.render.dom.Text
import com.ecency.core.render.js.Js

/**
 * render-helper 2.6.7 `methods/text-direction.ts`: `dir` on the headings, lists, tables, quotes and code of a text, only
 * where the direction changes. The apps lay their blocks out by the same rule on the block model (`PlainText.kt`), which
 * leaves mentions and tags out of it.
 */
internal object TextDirection {
    private val DIRECTED_BLOCKS = setOf("ul", "ol", "li", "table", "td", "th", "blockquote", "pre")

    /** True for right to left: [first] of its text, [rtl] what its content is laid out in. */
    private class Block(val el: Element, val name: String, val parent: Block?) {
        val isHeading = isHeading(name)
        var first: Boolean? = null
        var rtl = false
    }

    private fun isHeading(name: String) = name.length == 2 && name[0] == 'h' && name[1] in '1'..'6'

    /** `directedBlocks`: those of a document in its order, each with the direction its text starts in. */
    private fun directedBlocks(root: Node): List<Block> {
        val blocks = ArrayList<Block>()
        var parent: Block? = null
        // Every open block that no letter was found in yet: the next one is the first of all of them.
        val waiting = ArrayList<Block>()
        var node: Node = root
        while (true) {
            if (node is Element) {
                val name = Js.toLowerCase(node.nodeName)
                if (isHeading(name) || name in DIRECTED_BLOCKS) {
                    parent = Block(node, name, parent)
                    blocks += parent
                    waiting += parent
                }
            } else if (node is Text && waiting.isNotEmpty()) {
                val first = firstStrongRtlText(node.data)
                if (first != null) {
                    for (block in waiting) block.first = first
                    waiting.clear()
                }
            }
            var next = if (node is Element && RenderBoundary.isHiddenElement(node)) null else node.firstChild
            while (next == null) {
                if (parent != null && parent.el === node) {
                    if (waiting.lastOrNull() === parent) waiting.removeAt(waiting.size - 1)
                    parent = parent.parent
                }
                if (node === root) return blocks
                next = node.nextSibling
                if (next == null) node = node.parentNode ?: return blocks
            }
            node = next
        }
    }

    fun directText(root: Node) {
        for (block in directedBlocks(root)) {
            val inherited = block.parent?.rtl ?: false
            if (block.isHeading) {
                val written = Js.toLowerCase(block.el.getAttribute("dir").orEmpty())
                if (written.isNotEmpty()) {
                    block.rtl = if (written == "rtl" || written == "ltr") written == "rtl" else block.first ?: inherited
                    continue
                }
            } else {
                // only a heading and a paragraph have one of the author
                block.el.removeAttribute("dir")
            }
            block.rtl = when {
                block.name == "pre" -> false
                // the text of such an item is in its paragraphs, which have a direction of their own
                block.name == "li" && startsWithParagraph(block.el) -> inherited
                else -> block.first ?: inherited
            }
            if (block.rtl != inherited) block.el.setAttribute("dir", if (block.rtl) "rtl" else "ltr")
        }
    }

    private fun startsWithParagraph(item: Element): Boolean {
        var child = item.firstChild
        while (child != null && child !is Element) child = child.nextSibling
        return child != null && Js.toLowerCase(child.nodeName) == "p"
    }
}
