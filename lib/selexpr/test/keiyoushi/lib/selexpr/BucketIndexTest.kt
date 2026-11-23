package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureNanoTime

class BucketIndexTest {

    private class Chapter(
        val number: Double?,
        val volume: String?,
        val group: String?,
        val pages: Int?,
        val partial: Boolean = false,
    )

    private fun index(chapters: List<Chapter>) = BucketIndex(
        items = chapters,
        number = { it.number },
        volume = { it.volume },
        group = { it.group },
        pages = { it.pages },
        partial = { it.partial },
    )

    @Test
    fun `facts distinguish local fulls from cross volume fulls`() {
        val full = Chapter(10.0, "1", "Official", 100)
        val partOne = Chapter(10.1, "1", "Official", 60)
        val partTwo = Chapter(10.2, "1", "official", 40)
        val otherGroup = Chapter(10.0, "1", "Other", 90)
        val otherGroupPart = Chapter(10.1, "1", "Other", 60)
        val otherVolume = Chapter(10.0, "2", "Official", 110)
        val unmatched = Chapter(10.1, "1", "Unmatched", 25)
        val chapters = listOf(full, partOne, partTwo, otherGroup, otherGroupPart, otherVolume, unmatched)
        val bucketIndex = index(chapters)

        val fullFacts = bucketIndex.facts(full)
        assertFalse(fullFacts.isDecimal)
        assertEquals(2, fullFacts.parts)
        assertTrue(fullFacts.fullExists)
        assertTrue(fullFacts.fullSameGroup)
        assertTrue(fullFacts.fullExistsAnyVolume)
        assertEquals(100, fullFacts.fullPages)
        assertEquals(100, fullFacts.decimalPagesSum)
        assertTrue(fullFacts.isCleanBody)

        val decimalFacts = bucketIndex.facts(partOne)
        assertTrue(decimalFacts.isDecimal)
        assertTrue(decimalFacts.fullExists)
        assertTrue(decimalFacts.fullSameGroup)
        assertEquals(100, decimalFacts.fullPages)
        assertEquals(100, decimalFacts.decimalPagesSum)
        assertTrue(decimalFacts.isCleanBody)

        val otherGroupPartFacts = bucketIndex.facts(otherGroupPart)
        assertEquals(1, otherGroupPartFacts.parts)
        assertEquals(60, otherGroupPartFacts.decimalPagesSum)
        assertFalse(otherGroupPartFacts.isCleanBody)

        val unmatchedFacts = bucketIndex.facts(unmatched)
        assertFalse(unmatchedFacts.fullSameGroup)
        assertEquals(100, unmatchedFacts.fullPages)
        assertEquals(25, unmatchedFacts.decimalPagesSum)
        assertEquals(1, unmatchedFacts.parts)
        assertFalse(unmatchedFacts.isCleanBody)

        val localOnly = Chapter(10.1, "3", "Official", 20)
        val localIndex = index(chapters + localOnly)
        val localFacts = localIndex.facts(localOnly)
        assertFalse(localFacts.fullExists)
        assertTrue(localFacts.fullExistsAnyVolume)
    }

    @Test
    fun `volume local full pages are available to every group`() {
        val full = Chapter(10.0, "1", "Official", 100)
        val splitOne = Chapter(10.1, "1", "Alternative", 60)
        val splitTwo = Chapter(10.2, "1", "Alternative", 40)
        val bucketIndex = index(listOf(full, splitOne, splitTwo))

        val fullFacts = bucketIndex.facts(full)
        assertEquals(0, fullFacts.parts)
        assertFalse("a group without decimals has no clean body", fullFacts.isCleanBody)

        val splitFacts = bucketIndex.facts(splitOne)
        assertTrue(splitFacts.fullExists)
        assertFalse(splitFacts.fullSameGroup)
        assertEquals(100, splitFacts.fullPages)
        assertEquals(100, splitFacts.decimalPagesSum)
        assertEquals(2, splitFacts.parts)
        assertTrue(splitFacts.isCleanBody)
    }

    @Test
    fun `group decimal facts remain available without a full`() {
        val decimal = Chapter(10.1, "1", "Alternative", 25)
        val bucketIndex = index(listOf(decimal))

        val facts = bucketIndex.facts(decimal)
        assertFalse(facts.fullExists)
        assertFalse(facts.fullSameGroup)
        assertEquals(null, facts.fullPages)
        assertEquals(25, facts.decimalPagesSum)
        assertEquals(1, facts.parts)
        assertFalse(facts.isCleanBody)
    }

    @Test
    fun `partial fulls do not provide pages to decimal groups`() {
        val partialFull = Chapter(10.0, "1", "Official", 100, partial = true)
        val decimal = Chapter(10.1, "1", "Alternative", 100)
        val bucketIndex = index(listOf(partialFull, decimal))

        val facts = bucketIndex.facts(decimal)
        assertFalse(facts.fullExists)
        assertFalse(facts.fullSameGroup)
        assertEquals(null, facts.fullPages)
        assertEquals(100, facts.decimalPagesSum)
        assertEquals(1, facts.parts)
        assertFalse(facts.isCleanBody)
    }

    @Test
    fun `building and reading facts for 3500 chapters stays well under half a second`() {
        val chapters = List(3500) { index ->
            Chapter(
                number = index + 0.1,
                volume = (index / 100).toString(),
                group = "Group ${index % 25}",
                pages = 20,
            )
        }
        repeat(20) {
            val bucketIndex = index(chapters)
            chapters.forEach(bucketIndex::facts)
        }

        val elapsedNanos = LongArray(11) {
            measureNanoTime {
                val bucketIndex = index(chapters)
                chapters.forEach(bucketIndex::facts)
            }
        }.sorted()[5]
        // The linear pipeline runs in tens of milliseconds; an O(N²) regression
        // takes seconds, so this generous ceiling still catches the blowup
        // without flaking on busy CI machines.
        assertTrue("bucket facts took ${elapsedNanos / 1_000_000}ms", elapsedNanos < 500_000_000L)
    }
}
