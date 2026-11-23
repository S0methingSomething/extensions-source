package keiyoushi.lib.selexpr

import java.util.IdentityHashMap
import java.util.Locale

/**
 * Facts about the whole-number chapter bucket that contains an upload.
 *
 * `fullExists` is volume-local. [fullExistsAnyVolume] also reports a matching
 * full chapter from another volume. Page totals are group-local and count each
 * decimal chapter number once.
 */
public class BucketFacts internal constructor(
    public val isDecimal: Boolean,
    public val parts: Int,
    public val fullExists: Boolean,
    public val fullSameGroup: Boolean,
    public val fullExistsAnyVolume: Boolean,
    public val fullPages: Int?,
    public val decimalPagesSum: Int,
) {
    /** Whether the group's decimal body conserves to the full chapter's page count. */
    public val isCleanBody: Boolean
        get() = parts > 0 &&
            fullPages != null &&
            decimalPagesSum >= 0.75 * fullPages &&
            decimalPagesSum <= 1.25 * fullPages
}

/**
 * O(N) index for facts shared by every upload in a chapter list.
 */
public class BucketIndex<T>(
    items: List<T>,
    private val number: (T) -> Double?,
    private val volume: (T) -> String?,
    private val group: (T) -> String?,
    private val pages: (T) -> Int?,
    private val partial: (T) -> Boolean,
) {
    private class LocalBucket(val id: Int) {
        var fullExists: Boolean = false
        var fullPages: Int? = null
    }

    private class GroupBucket {
        var fullExists: Boolean = false
        var decimalPagesSum: Int = 0
        var parts: Int = 0
        var firstDecimal: Double? = null
        var firstDecimalPages: Int = 0
        var additionalDecimals: HashMap<Double, Int>? = null

        fun addDecimal(value: Double, pageCount: Int) {
            val first = firstDecimal
            if (first == null) {
                firstDecimal = value
                firstDecimalPages = pageCount
                decimalPagesSum += pageCount
                parts++
                return
            }
            if (first == value) {
                if (pageCount > firstDecimalPages) {
                    decimalPagesSum += pageCount - firstDecimalPages
                    firstDecimalPages = pageCount
                }
                return
            }
            val decimals = additionalDecimals ?: HashMap<Double, Int>().also { additionalDecimals = it }
            val previousPages = decimals[value]
            if (previousPages == null || pageCount > previousPages) {
                if (previousPages == null) parts++
                decimals[value] = pageCount
                decimalPagesSum += pageCount - (previousPages ?: 0)
            }
        }
    }

    private class ItemMeta(
        val local: LocalBucket,
        val group: GroupBucket,
        val integerPart: Int,
        val isDecimal: Boolean,
        var fullExistsAnyVolume: Boolean,
    )

    private val localBuckets = HashMap<Long, LocalBucket>(capacity(items.size))
    private val groupBuckets = HashMap<Long, GroupBucket>(capacity(items.size))
    private val fullsByChapter = HashSet<Int>(capacity(items.size))
    private val itemMeta = IdentityHashMap<T, ItemMeta>(items.size)

    init {
        val normalizedVolumes = HashMap<String, String>()
        val normalizedGroups = HashMap<String, String>()
        val volumeIds = HashMap<String, Int>()
        val groupIds = HashMap<String, Int>()
        var nextVolumeId = 1
        var nextGroupId = 1

        fun addUpload(item: T) {
            val chapterNumber = number(item) ?: return
            val integerPart = chapterNumber.toInt()
            if (integerPart <= 0) return

            val volumeId = volume(item)?.let { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) {
                    null
                } else {
                    val normalized = normalizedVolumes.getOrPut(trimmed) { trimmed.lowercase(Locale.ROOT) }
                    volumeIds.getOrPut(normalized) { nextVolumeId++ }
                }
            }
            val groupId = group(item)?.let { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) {
                    null
                } else {
                    val normalized = normalizedGroups.getOrPut(trimmed) { trimmed.lowercase(Locale.ROOT) }
                    groupIds.getOrPut(normalized) { nextGroupId++ }
                }
            }

            val scopeKey = (volumeId?.toLong() ?: 0L) shl 32 or
                (integerPart.toLong() and 0xffff_ffffL)
            val local = localBuckets.getOrPut(scopeKey) { LocalBucket(localBuckets.size) }
            val groupKey = local.id.toLong() shl 32 or (groupId?.toLong() ?: 0L)
            val groupBucket = groupBuckets.getOrPut(groupKey) { GroupBucket() }
            val isFull = chapterNumber == integerPart.toDouble() && !partial(item)
            val isDecimal = chapterNumber != integerPart.toDouble()

            if (isFull) {
                local.fullExists = true
                groupBucket.fullExists = true
                val pageCount = pages(item)
                val currentFullPages = local.fullPages
                if (pageCount != null && (currentFullPages == null || pageCount > currentFullPages)) {
                    local.fullPages = pageCount
                }
                fullsByChapter.add(integerPart)
            }
            if (isDecimal) {
                groupBucket.addDecimal(chapterNumber, pages(item) ?: 0)
            }
            itemMeta[item] = ItemMeta(
                local = local,
                group = groupBucket,
                integerPart = integerPart,
                isDecimal = isDecimal,
                fullExistsAnyVolume = false,
            )
        }

        items.forEach { addUpload(it) }
        itemMeta.values.forEach { meta ->
            meta.fullExistsAnyVolume = meta.integerPart in fullsByChapter
        }
    }

    public fun facts(item: T): BucketFacts {
        val meta = itemMeta[item] ?: return emptyFacts()
        return BucketFacts(
            isDecimal = meta.isDecimal,
            parts = meta.group.parts,
            fullExists = meta.local.fullExists,
            fullSameGroup = meta.group.fullExists,
            fullExistsAnyVolume = meta.fullExistsAnyVolume,
            fullPages = meta.local.fullPages,
            decimalPagesSum = meta.group.decimalPagesSum,
        )
    }

    private fun emptyFacts() = BucketFacts(
        isDecimal = false,
        parts = 0,
        fullExists = false,
        fullSameGroup = false,
        fullExistsAnyVolume = false,
        fullPages = null,
        decimalPagesSum = 0,
    )

    private companion object {
        fun capacity(expectedSize: Int): Int = (expectedSize * 1.5).toInt().coerceAtLeast(16)
    }
}
