package keiyoushi.lib.selexpr

import java.math.BigDecimal
import java.text.Normalizer
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.regex.PatternSyntaxException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt
import kotlin.math.tanh

internal object Values {
    fun isTruthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Number -> value.toDouble().let { it != 0.0 && !it.isNaN() }
        is String -> value.isNotEmpty()
        is List<*> -> value.isNotEmpty()
        else -> true
    }

    fun asNumber(value: Any?): Double = when (value) {
        null -> 0.0
        is Double -> value
        is Int -> value.toDouble()
        is Long -> value.toDouble()
        is Float -> value.toString().toDouble()
        is Boolean -> if (value) 1.0 else 0.0
        is String -> value.toDoubleOrNull() ?: throw SelExprException("'$value' is not a number")
        else -> throw SelExprException("'$value' is not a number")
    }

    fun valuesEqual(left: Any?, right: Any?): Boolean = when {
        left is Number && right is Number -> asNumber(left) == asNumber(right)
        left is Boolean && right is Boolean -> left == right
        else -> left == right
    }

    /**
     * Orders two values for `<`/`<=`/`>`/`>=`. Returns null when either side is
     * null or NaN: an unknown operand must not coerce to 0.0 and claim an order.
     */
    fun compareOrdered(left: Any?, right: Any?): Int? {
        if (left == null || right == null) return null
        val leftNumber = asNumber(left)
        val rightNumber = asNumber(right)
        if (leftNumber.isNaN() || rightNumber.isNaN()) return null
        return leftNumber.compareTo(rightNumber)
    }

    fun contains(container: Any?, item: Any?): Boolean {
        if (item == null) return false
        return when (container) {
            null -> false
            is List<*> -> container.any { candidate ->
                // String candidates compare case-insensitively; any other pair
                // falls back to equality (which is false across types).
                when {
                    candidate is String && item is String -> candidate.equals(item, ignoreCase = true)
                    else -> valuesEqual(candidate, item)
                }
            }
            is String -> item is String && container.contains(item, ignoreCase = true)
            else -> false
        }
    }

    // Normalization is pure and the same group/source/title strings repeat across every upload of a series
    private val normalizeCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > 256
    }

    fun normalize(value: String?): String? {
        if (value == null) return null
        return synchronized(normalizeCache) { normalizeCache.getOrPut(value) { normalizeUncached(value) } }
    }

    private fun normalizeUncached(value: String): String {
        val decomposed = Normalizer.normalize(value, Normalizer.Form.NFKD)
        val withoutLatinMarks = buildString(decomposed.length) {
            var latinBase = false
            decomposed.forEach { character ->
                if (isCombiningMark(character)) {
                    if (!latinBase) append(character)
                } else {
                    append(character)
                    latinBase = Character.UnicodeScript.of(character.code) == Character.UnicodeScript.LATIN
                }
            }
        }
        val folded = foldCharacters(withoutLatinMarks.lowercase(Locale.ROOT))
        val separated = folded.replaceSeparators()
        // Recompose to NFC so scripts whose letters split under NFKD (Hangul
        // jamo, Japanese voiced marks) end up in their canonical composed form;
        // Latin diacritics were already stripped above.
        return Normalizer.normalize(separated, Normalizer.Form.NFC).trim()
    }

    private val FOLDED_CHARACTERS = mapOf(
        'ß' to "ss",
        'æ' to "ae",
        'œ' to "oe",
        'ø' to "o",
        'ł' to "l",
        'ı' to "i",
        '\u2018' to "'",
        '\u2019' to "'",
        '\u201A' to "'",
        '\u201B' to "'",
        '\u201C' to "'",
        '\u201D' to "'",
        '\u201E' to "'",
        '\u201F' to "'",
    )

    private fun foldCharacters(value: String): String {
        if (value.none { it in FOLDED_CHARACTERS }) return value
        return buildString(value.length) {
            value.forEach { character -> append(FOLDED_CHARACTERS[character] ?: character) }
        }
    }

    fun hasWord(haystack: String?, needle: String?): Boolean {
        if (haystack == null || needle == null) return false
        val haystackTokens = wordTokens(haystack)
        val needleTokens = wordTokens(needle)
        if (needleTokens.isEmpty() || needleTokens.size > haystackTokens.size) return false
        return Collections.indexOfSubList(haystackTokens, needleTokens) >= 0
    }

    /**
     * Normalized text rendered as a space-separated token sequence: every
     * character that cannot appear inside a word token becomes a plain space.
     * Compiled word matchers index this form so punctuation such as `[Asura]`
     * or `Asura/Flame` produces the same token boundaries as runtime `hasWord`.
     */
    fun wordCorpus(value: String?): String? {
        val normalized = normalize(value) ?: return null
        return buildString(normalized.length) {
            var pendingSpace = false
            normalized.forEach { character ->
                if (character.isLetterOrDigit() || isCombiningMark(character)) {
                    if (pendingSpace && isNotEmpty()) append(' ')
                    pendingSpace = false
                    append(character)
                } else {
                    pendingSpace = true
                }
            }
        }
    }

    fun call(name: String, arguments: List<Any?>): Any? = when (name) {
        "includes" -> includes(arguments)
        "matches" -> {
            val value = arguments.getOrNull(0) as? String ?: return false
            val pattern = arguments.getOrNull(1) as? String ?: return false
            compileRegex(pattern).containsMatchIn(value)
        }
        "extract" -> {
            val value = arguments.getOrNull(0) as? String ?: return null
            val pattern = arguments.getOrNull(1) as? String ?: return null
            val match = compileRegex(pattern).find(value) ?: return null
            match.groups.drop(1).firstOrNull { it != null }?.value ?: match.value
        }
        "extractNum" -> {
            val value = arguments.getOrNull(0) as? String ?: return null
            val pattern = arguments.getOrNull(1) as? String ?: return null
            val match = compileRegex(pattern).find(value) ?: return null
            val captured = match.groups.drop(1).firstOrNull { it != null }?.value ?: match.value
            captured.trim().toDoubleOrNull()?.let(::finite)
        }
        "len" -> when (val value = arguments.getOrNull(0)) {
            is String -> value.length.toDouble()
            is List<*> -> value.size.toDouble()
            else -> 0.0
        }
        "empty" -> when (val value = arguments.getOrNull(0)) {
            null -> true
            is String -> value.isBlank()
            is List<*> -> value.isEmpty()
            else -> false
        }
        "coalesce" -> arguments.firstOrNull { it != null && !(it is Number && it.toDouble().isNaN()) }
        "norm" -> normalize(arguments.getOrNull(0) as? String)
        "hasWord" -> {
            val needles = needleValues(arguments)
            when (val haystack = arguments.getOrNull(0)) {
                is String -> needles.any { hasWord(haystack, it) }
                is List<*> -> haystack.any { item -> item is String && needles.any { hasWord(item, it) } }
                else -> false
            }
        }
        "hasGroup" -> {
            val needleSet = needleValues(arguments).flatMapTo(HashSet()) { canonicalGroupVariants(it) }
            if (needleSet.isEmpty()) {
                false
            } else {
                when (val haystack = arguments.getOrNull(0)) {
                    is String -> hasGroupMatches(haystack, needleSet)
                    is List<*> -> haystack.any { item -> item is String && hasGroupMatches(item, needleSet) }
                    else -> false
                }
            }
        }
        "hasCompact" -> {
            val needles = needleValues(arguments).mapNotNull { compactText(it)?.takeIf(String::isNotEmpty) }
            if (needles.isEmpty()) {
                false
            } else {
                when (val haystack = arguments.getOrNull(0)) {
                    is String -> compactText(haystack)?.let { compact -> needles.any { it in compact } } == true
                    is List<*> -> haystack.any { item ->
                        item is String && compactText(item)?.let { compact -> needles.any { it in compact } } == true
                    }
                    else -> false
                }
            }
        }
        else -> numericCall(name, arguments)
    }

    private fun numericCall(name: String, arguments: List<Any?>): Any? = when (name) {
        "min" -> numericCollection(arguments, ::minOf)
        "max" -> numericCollection(arguments, ::maxOf)
        "abs" -> arguments.getOrNull(0)?.let { abs(asNumber(it)) }
        "floor" -> arguments.getOrNull(0)?.let { finite(floor(asNumber(it))) }
        "ceil" -> arguments.getOrNull(0)?.let { finite(ceil(asNumber(it))) }
        "round" -> arguments.getOrNull(0)?.let { finite(round(asNumber(it))) }
        "frac" -> arguments.getOrNull(0)?.let {
            val number = asNumber(it)
            if (number.isNaN() || number.isInfinite()) {
                null
            } else {
                val decimal = BigDecimal.valueOf(number)
                decimal.subtract(decimal.divideToIntegralValue(BigDecimal.ONE)).abs().toDouble()
            }
        }
        "clamp" -> {
            val value = arguments.getOrNull(0)
            val lower = arguments.getOrNull(1)
            val upper = arguments.getOrNull(2)
            if (value == null || lower == null || upper == null) {
                null
            } else {
                asNumber(value).coerceIn(asNumber(lower), asNumber(upper))
            }
        }
        "between" -> {
            val value = arguments.getOrNull(0)
            val low = arguments.getOrNull(1)
            val high = arguments.getOrNull(2)
            if (value == null || low == null || high == null) {
                false
            } else {
                val number = asNumber(value)
                val lower = asNumber(low)
                val upper = asNumber(high)
                !number.isNaN() && !lower.isNaN() && !upper.isNaN() && lower <= number && number <= upper
            }
        }
        "exp" -> arguments.getOrNull(0)?.let { finite(exp(asNumber(it))) }
        "ln" -> arguments.getOrNull(0)?.let {
            val number = asNumber(it)
            if (number.isNaN() || number <= 0.0) null else finite(ln(number))
        }
        "sigmoid" -> {
            val value = arguments.getOrNull(0)
            val midpoint = arguments.getOrNull(1)
            val steepness = arguments.getOrNull(2)
            if (value == null || midpoint == null || steepness == null) {
                null
            } else {
                finite(sigmoid(asNumber(value), asNumber(midpoint), asNumber(steepness)))
            }
        }
        "sqrt" -> arguments.getOrNull(0)?.let {
            val number = asNumber(it)
            if (number.isNaN() || number < 0.0) null else finite(sqrt(number))
        }
        "pow" -> {
            val base = arguments.getOrNull(0)
            val exponent = arguments.getOrNull(1)
            if (base == null || exponent == null) null else finite(asNumber(base).pow(asNumber(exponent)))
        }
        "tanh" -> arguments.getOrNull(0)?.let { finite(tanh(asNumber(it))) }
        "log1p" -> arguments.getOrNull(0)?.let {
            val number = asNumber(it)
            if (number.isNaN() || number <= -1.0) null else finite(ln1p(number))
        }
        "log10" -> arguments.getOrNull(0)?.let {
            val number = asNumber(it)
            if (number.isNaN() || number <= 0.0) null else finite(log10(number))
        }
        "softplus" -> arguments.getOrNull(0)?.let {
            val number = asNumber(it)
            if (number.isNaN()) null else finite(maxOf(number, 0.0) + ln1p(exp(-abs(number))))
        }
        "toNum" -> when (val value = arguments.getOrNull(0)) {
            is Number -> finite(asNumber(value))
            is String -> value.trim().toDoubleOrNull()?.let(::finite)
            else -> null
        }
        else -> throw SelExprException("Unknown function '$name'")
    }

    private fun compactText(value: String?): String? {
        val normalized = normalize(value) ?: return null
        return buildString(normalized.length) {
            normalized.forEach { character ->
                if (character.isLetterOrDigit() || isCombiningMark(character)) append(character)
            }
        }
    }

    fun sigmoid(value: Double, midpoint: Double, steepness: Double): Double {
        if (steepness == 0.0) return 0.5
        val z = (value - midpoint) / steepness
        return if (z >= 0.0) {
            1.0 / (1.0 + exp(-z))
        } else {
            val exponential = exp(z)
            exponential / (1.0 + exponential)
        }
    }

    /** Math builtins must yield finite numbers (or null) so `??`/coalesce can recover. */
    private fun finite(value: Double): Double? = value.takeUnless { it.isNaN() || it.isInfinite() }

    /** Collaboration separators that split a group field into co-uploading groups. */
    private val COLLABORATION_SEPARATORS = charArrayOf('&', '/', ',', '+', '×', '|', ';')

    /** Generic scanlator suffixes that carry no identity once the name has more than one token. */
    private val SCAN_SUFFIXES = listOf(
        "scan",
        "scans",
        "scanlation",
        "scanlations",
        "comic",
        "comics",
        "toon",
        "toons",
        "fable",
        "fables",
        "fansub",
        "fansubs",
    )

    private val SCAN_SUFFIX_SET = SCAN_SUFFIXES.toSet()

    /** Longest first, so `flamescans` strips `scans` and never a shorter overlap. */
    private val SCAN_SUFFIXES_BY_LENGTH = SCAN_SUFFIXES.sortedByDescending { it.length }

    /**
     * Deterministic canonical form of one group name for `hasGroup`: normalize,
     * drop apostrophes, tokenize on punctuation, strip trailing generic scan
     * suffixes while more than one token remains, join the tokens without
     * spaces, and finally strip an attached generic suffix when a non-empty
     * prefix remains (`flamescans` -> `flame`, `s2scans` -> `s2`, while
     * `s2manga` stays `s2manga`). No fuzzy matching: two names are equal only
     * when their canonical forms are.
     */
    fun canonicalGroup(value: String?): String? {
        if (value == null) return null
        val withoutApostrophes = normalize(value).orEmpty().replace("'", "")
        val kept = wordTokens(withoutApostrophes).toMutableList()
        while (kept.size > 1 && kept.last() in SCAN_SUFFIX_SET) {
            kept.removeAt(kept.lastIndex)
        }
        var canonical = kept.joinToString("")
        while (true) {
            val suffix = SCAN_SUFFIXES_BY_LENGTH.firstOrNull { canonical.endsWith(it) } ?: break
            if (canonical.length <= suffix.length) break
            canonical = canonical.removeSuffix(suffix)
        }
        return canonical
    }

    /**
     * Canonical forms of one needle: its whole canonical name plus, when it
     * names a collaboration, each listed group's canonical name.
     */
    fun canonicalGroupVariants(value: String): Set<String> = buildSet {
        canonicalGroup(value)?.takeIf { it.isNotEmpty() }?.let(::add)
        value.split(*COLLABORATION_SEPARATORS).forEach { part ->
            canonicalGroup(part)?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    /** True when any collaboration part of the haystack canonicalizes into the needle set. */
    fun hasGroupMatches(haystack: String, canonicalNeedles: Set<String>): Boolean {
        if (canonicalNeedles.isEmpty()) return false
        return haystack.split(*COLLABORATION_SEPARATORS).any { part ->
            val canonical = canonicalGroup(part).orEmpty()
            canonical.isNotEmpty() && canonical in canonicalNeedles
        }
    }

    /** String needles from the matcher arguments, flattening list values. */
    private fun needleValues(arguments: List<Any?>): List<String> = arguments.drop(1).flatMap { needle ->
        when (needle) {
            is String -> listOf(needle)
            is List<*> -> needle.filterIsInstance<String>()
            else -> emptyList()
        }
    }

    private fun includes(arguments: List<Any?>): Boolean {
        val haystack = arguments.getOrNull(0) ?: return false
        val needles = needleValues(arguments)
        if (needles.isEmpty()) return false
        return when (haystack) {
            is String -> needles.any { haystack.contains(it, ignoreCase = true) }
            is List<*> -> haystack.any { item ->
                item is String && needles.any { needle -> item.contains(needle, ignoreCase = true) }
            }
            else -> false
        }
    }

    private fun numericCollection(arguments: List<Any?>, operation: (Double, Double) -> Double): Double? {
        if (arguments.isEmpty() || arguments.any { it == null }) return null
        val numbers = arguments.map(::asNumber)
        return numbers.reduce(operation)
    }

    private fun wordTokens(value: String): List<String> {
        val normalized = normalize(value).orEmpty()
        val tokens = mutableListOf<String>()
        var start = -1
        normalized.forEachIndexed { index, character ->
            if (character.isLetterOrDigit() || isCombiningMark(character)) {
                if (start < 0) start = index
            } else if (start >= 0) {
                tokens += normalized.substring(start, index)
                start = -1
            }
        }
        if (start >= 0) tokens += normalized.substring(start)
        return tokens
    }

    private fun String.replaceSeparators(): String = buildString(length) {
        var pendingSeparator = false
        this@replaceSeparators.forEach { character ->
            if (isSeparator(character)) {
                pendingSeparator = isNotEmpty()
            } else {
                if (pendingSeparator) append(' ')
                pendingSeparator = false
                append(character)
            }
        }
        if (pendingSeparator) append(' ')
    }

    private fun isCombiningMark(character: Char): Boolean {
        val type = Character.getType(character)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt()
    }

    private fun isSeparator(character: Char): Boolean {
        // '_' (connector) and '.' (other punctuation) divide group names.
        if (character == '_' || character == '.') return true
        val type = Character.getType(character)
        return type == Character.SPACE_SEPARATOR.toInt() ||
            type == Character.LINE_SEPARATOR.toInt() ||
            type == Character.PARAGRAPH_SEPARATOR.toInt() ||
            // Invisible format characters: zero-width spaces, joiners, BOM...
            type == Character.FORMAT.toInt() ||
            // Every Unicode dash: hyphen, en/em dash, non-breaking hyphen...
            type == Character.DASH_PUNCTUATION.toInt()
    }
}

internal fun compileRegex(value: String): Regex {
    val trimmed = value.trim()
    val lastSlash = trimmed.lastIndexOf('/')
    val (pattern, flags) = if (trimmed.startsWith('/') && lastSlash > 0) {
        trimmed.substring(1, lastSlash) to trimmed.substring(lastSlash + 1)
    } else {
        trimmed to ""
    }
    if (flags.any { it !in "ismx" }) throw SelExprException("Invalid regex flags '$flags'")
    val options = buildSet {
        if ('i' in flags) add(RegexOption.IGNORE_CASE)
        if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
        if ('m' in flags) add(RegexOption.MULTILINE)
        if ('x' in flags) add(RegexOption.COMMENTS)
    }
    return try {
        Regex(pattern, options)
    } catch (error: PatternSyntaxException) {
        throw SelExprException("Invalid regex '$trimmed'", error)
    }
}
