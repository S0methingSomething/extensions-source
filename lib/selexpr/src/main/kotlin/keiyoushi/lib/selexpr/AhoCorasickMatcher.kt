package keiyoushi.lib.selexpr

import java.util.Locale

/**
 * Case-insensitive literal matcher.
 *
 * The returned mask uses the pattern's index as its bit. The mask is kept
 * Long-compatible for the public API, so it exposes the first 64 patterns.
 * The matcher itself accepts any number of patterns; internal rule plans use
 * segments when a field has more than 64 literal needles.
 */
public class AhoCorasickMatcher(patterns: List<String>) {
    private val nodes: Array<Node>

    init {
        val builder = ArrayList<Node>()
        builder += Node()
        patterns.forEachIndexed { index, pattern ->
            var current = 0
            pattern.lowercase(Locale.ROOT).forEach { character ->
                val child = builder[current].children[character]
                if (child == null) {
                    val next = builder.size
                    builder += Node()
                    builder[current].children[character] = next
                    current = next
                } else {
                    current = child
                }
            }
            if (index < Long.SIZE_BITS) {
                builder[current].output = builder[current].output or (1L shl index)
            }
            builder[current].anyOutput = true
        }

        val queue = ArrayDeque<Int>()
        builder[0].children.values.forEach { child ->
            builder[child].failure = 0
            queue.addLast(child)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val failure = builder[current].failure
            builder[current].output = builder[current].output or builder[failure].output
            builder[current].anyOutput = builder[current].anyOutput || builder[failure].anyOutput
            builder[current].children.forEach { (character, child) ->
                var fallback = failure
                while (fallback != 0 && builder[fallback].children[character] == null) {
                    fallback = builder[fallback].failure
                }
                builder[child].failure = builder[fallback].children[character] ?: 0
                queue.addLast(child)
            }
        }
        nodes = builder.toTypedArray()
    }

    /** Returns the bit mask of the first 64 patterns contained in [text]. */
    public fun match(text: String): Long = matchLowercase(text.lowercase(Locale.ROOT))

    internal fun matchLowercase(text: String): Long {
        var state = 0
        var result = 0L
        text.forEach { character ->
            while (state != 0 && nodes[state].children[character] == null) {
                state = nodes[state].failure
            }
            state = nodes[state].children[character] ?: 0
            result = result or nodes[state].output
        }
        return result
    }

    /** True when any literal pattern is contained in [text]. */
    public fun matches(text: String): Boolean = matchesLowercase(text.lowercase(Locale.ROOT))

    internal fun matchesLowercase(text: String): Boolean {
        var state = 0
        text.forEach { character ->
            while (state != 0 && nodes[state].children[character] == null) {
                state = nodes[state].failure
            }
            state = nodes[state].children[character] ?: 0
            if (nodes[state].anyOutput) return true
        }
        return false
    }

    private class Node {
        val children = HashMap<Char, Int>()
        var failure = 0
        var output = 0L
        var anyOutput = false
    }
}
