package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `bucketParts fullSameGroupPages sameNumber and neighbor flags track bucket topology`() {
        val ch9 = Chapter(9.0, "1", "Group A", 20)
        val ch10A = Chapter(10.0, "1", "Group A", 22)
        val ch10B = Chapter(10.0, "1", "Group B", 30)
        val ch10p1A = Chapter(10.1, "1", "Group A", 10)
        val ch10p2B = Chapter(10.2, "1", "Group B", 12)
        val ch11 = Chapter(11.0, "1", "Group A", 18)
        val bucketIndex = index(listOf(ch9, ch10A, ch10B, ch10p1A, ch10p2B, ch11))

        val facts10A = bucketIndex.facts(ch10A)
        assertEquals(2, facts10A.bucketParts)
        assertEquals(22, facts10A.fullSameGroupPages)
        assertEquals(30, facts10A.fullPages)
        assertEquals(2, facts10A.sameNumberCount)
        assertEquals(2, facts10A.sameNumberGroups)
        assertTrue(facts10A.hasPrevChapter)
        assertTrue(facts10A.hasNextChapter)

        val facts10p1A = bucketIndex.facts(ch10p1A)
        assertEquals(2, facts10p1A.bucketParts)
        assertEquals(1, facts10p1A.parts)
        assertEquals(22, facts10p1A.fullSameGroupPages)
        assertEquals(1, facts10p1A.sameNumberCount)
        assertEquals(1, facts10p1A.sameNumberGroups)

        val facts9 = bucketIndex.facts(ch9)
        assertFalse(facts9.hasPrevChapter)
        assertTrue(facts9.hasNextChapter)
    }

    @Test
    fun `volume isolation and group deduplication track edge cases accurately`() {
        val v1Full = Chapter(10.0, "1", "Group A", 20)
        val v1Dec = Chapter(10.1, "1", "Group B", 10)
        val v2Full1 = Chapter(10.0, "2", "Group A", 18)
        val v2Full2 = Chapter(10.0, "2", "Group A", 25)
        val v2Partial = Chapter(10.0, "2", "Group C", 40, partial = true)
        val v2Dec1 = Chapter(10.1, "2", "group a", 8)
        val v2Dec2 = Chapter(10.2, "2", "  Group A  ", 9)
        val v2Collab = Chapter(10.3, "2", "Group A & Group D", 7)
        val v2SameA = Chapter(10.5, "2", "Group A", 11)
        val v2SameB = Chapter(10.5, "2", "  group a ", 12)
        val v2SameBlank = Chapter(10.5, "2", "   ", 13)
        val gapCh13 = Chapter(13.0, "2", "Group A", 15)

        val bucketIndex = index(
            listOf(v1Full, v1Dec, v2Full1, v2Full2, v2Partial, v2Dec1, v2Dec2, v2Collab, v2SameA, v2SameB, v2SameBlank, gapCh13),
        )

        // Volume 1 has only 10.1 -> bucketParts=1, while Volume 2 has 10.1/10.2/10.3/10.5 -> bucketParts=4.
        val v1Facts = bucketIndex.facts(v1Full)
        assertEquals(1, v1Facts.bucketParts)
        assertEquals(20, v1Facts.fullSameGroupPages)
        assertFalse(v1Facts.hasPrevChapter)
        assertFalse(v1Facts.hasNextChapter)

        // Same-group full picks max non-partial pages (25), ignoring partial full from Group C.
        val v2Dec1Facts = bucketIndex.facts(v2Dec1)
        assertEquals(4, v2Dec1Facts.bucketParts)
        assertEquals(25, v2Dec1Facts.fullSameGroupPages)
        assertTrue(v2Dec1Facts.fullSameGroup)

        // BucketIndex matches groups strictly as normalized whole strings (collaborations stay separate).
        val v2CollabFacts = bucketIndex.facts(v2Collab)
        assertEquals(4, v2CollabFacts.bucketParts)
        assertEquals(null, v2CollabFacts.fullSameGroupPages)
        assertFalse(v2CollabFacts.fullSameGroup)

        val v2PartialFacts = bucketIndex.facts(v2Partial)
        assertEquals(null, v2PartialFacts.fullSameGroupPages)
        assertFalse(v2PartialFacts.fullSameGroup)

        // Exact number 10.5 has 3 uploads (v2SameA, v2SameB, v2SameBlank) and 1 normalized non-blank group.
        val same10p5 = bucketIndex.facts(v2SameA)
        assertEquals(3, same10p5.sameNumberCount)
        assertEquals(1, same10p5.sameNumberGroups)

        // Chapter 13 with neighbors 10 and nothing at 12 or 14 reports both neighbor flags false.
        val gapFacts = bucketIndex.facts(gapCh13)
        assertFalse(gapFacts.hasPrevChapter)
        assertFalse(gapFacts.hasNextChapter)
    }

    @Test
    fun `chapter zero and zero-point-five are indexed with chapter 1 neighbor`() {
        val ch0 = Chapter(0.0, "1", "Group A", 12, false)
        val ch0Alt = Chapter(0.0, "1", "Group B", 12, false)
        val ch0p5 = Chapter(0.5, "1", "Group A", 6, false)
        val ch1 = Chapter(1.0, "1", "Group A", 20, false)
        val neg = Chapter(-1.0, "1", "Group A", 5, false)

        val index = index(listOf(ch0, ch0Alt, ch0p5, ch1, neg))

        val f0 = index.facts(ch0)
        assertFalse(f0.isDecimal)
        assertTrue(f0.fullExists)
        assertTrue(f0.fullSameGroup)
        assertEquals(2, f0.sameNumberCount)
        assertEquals(2, f0.sameNumberGroups)
        assertFalse(f0.hasPrevChapter)
        assertTrue(f0.hasNextChapter)

        val f0p5 = index.facts(ch0p5)
        assertTrue(f0p5.isDecimal)
        assertEquals(1, f0p5.parts)
        assertTrue(f0p5.fullExists)
        assertTrue(f0p5.fullSameGroup)
        assertEquals(12, f0p5.fullPages)
        assertEquals(6, f0p5.decimalPagesSum)
        assertTrue(f0p5.hasNextChapter)

        val f1 = index.facts(ch1)
        assertTrue(f1.hasPrevChapter)

        // Negative chapters remain excluded.
        assertFalse(index.facts(neg).fullExists)
    }

    @Test
    fun `collision-based volume scoping merges uncollided volumes and isolates colliding ones`() {
        // Continuous series: Vol 3 Ch 20 + Vol null Ch 20 + Vol null decimals -> no multi-volume collision!
        val v3Ch20 = Chapter(20.0, "3", "Official", 20)
        val nullCh20 = Chapter(20.0, null, "ScanA", 18)
        val nullCh20p1 = Chapter(20.1, null, "ScanB", 9)
        val nullCh20p2 = Chapter(20.2, null, "ScanC", 10)

        val continuous = index(listOf(v3Ch20, nullCh20, nullCh20p1, nullCh20p2))
        val f20p1 = continuous.facts(nullCh20p1)
        assertTrue(f20p1.fullExists)
        assertEquals(20, f20p1.fullPages)
        assertEquals(2, f20p1.bucketParts)
        assertEquals(19, f20p1.bucketDecimalPagesSum)

        // Add colliding Ch 1 in Vol 1 and Vol 2 -> volume scoping activates.
        val v1Ch1 = Chapter(1.0, "1", "Official", 20)
        val v2Ch1 = Chapter(1.0, "2", "Official", 20)
        val colliding = index(listOf(v1Ch1, v2Ch1, v3Ch20, nullCh20, nullCh20p1, nullCh20p2))
        val colliding20p1 = colliding.facts(nullCh20p1)
        assertTrue(colliding20p1.fullExists) // nullCh20 is in the same null volume
        assertEquals(18, colliding20p1.fullPages) // v3Ch20 (20p) is isolated to Vol 3
        assertTrue(colliding20p1.fullExistsAnyVolume)
    }

    @Test
    fun `bucketDecimalPagesSum takes max pages per distinct decimal across all groups`() {
        val a1Low = Chapter(10.1, null, "Group A", 8)
        val a1High = Chapter(10.1, null, "Group A", 12)
        val a2 = Chapter(10.2, null, "Group A", 7)
        val b1 = Chapter(10.1, null, "Group B", 10)
        val b3 = Chapter(10.3, null, "Group B", 9)

        val idx = index(listOf(a1Low, a1High, a2, b1, b3))

        val fa = idx.facts(a1High)
        assertEquals(2, fa.parts)
        assertEquals(19, fa.decimalPagesSum)
        assertEquals(3, fa.bucketParts)
        assertEquals(28, fa.bucketDecimalPagesSum) // max(12,10)=12 + 7 + 9 = 28

        val fb = idx.facts(b3)
        assertEquals(2, fb.parts)
        assertEquals(19, fb.decimalPagesSum)
        assertEquals(3, fb.bucketParts)
        assertEquals(28, fb.bucketDecimalPagesSum)
    }

    @Test
    fun `collision-based volume scoping merges uncollided volumes and isolates collided ones`() {
        val uncollided = listOf(
            Chapter(1.0, "1", "A", 20),
            Chapter(2.0, null, "B", 20),
            Chapter(20.0, "3", "A", 20),
            Chapter(20.0, null, "B", 20),
        )
        val uncollidedIdx = index(uncollided)
        assertFalse(uncollidedIdx.hasVolumeCollision)
        assertFalse(uncollidedIdx.facts(uncollided[2]).hasVolumeCollision)
        // Vol 3 Ch 20 and Vol null Ch 20 share the same local bucket when there is no collision.
        assertEquals(2, uncollidedIdx.facts(uncollided[2]).sameNumberCount)
        assertEquals(2, uncollidedIdx.facts(uncollided[3]).sameNumberCount)

        val collided = listOf(
            Chapter(1.0, "1", "A", 20),
            Chapter(1.0, "2", "B", 20),
            Chapter(20.0, "3", "A", 20),
            Chapter(20.0, null, "B", 20),
        )
        val collidedIdx = index(collided)
        assertTrue(collidedIdx.hasVolumeCollision)
        assertTrue(collidedIdx.facts(collided[2]).hasVolumeCollision)
        assertEquals(1, collidedIdx.facts(collided[2]).sameNumberCount)
        assertEquals(1, collidedIdx.facts(collided[3]).sameNumberCount)
    }

    @Test
    fun `sameGroupIntegerPages ignores partial and isBucketCleanBody checks cross-group decimals`() {
        val partialFull = Chapter(10.0, null, "GroupA", 20, partial = true)
        val nonPartial = Chapter(10.0, null, "GroupB", 22, partial = false)
        val decA = Chapter(10.1, null, "GroupA", 10)
        val decB = Chapter(10.2, null, "GroupB", 12)
        val idx = index(listOf(partialFull, nonPartial, decA, decB))

        // fullSameGroupPages excludes partial=true, whereas sameGroupIntegerPages includes it.
        assertNull(idx.facts(decA).fullSameGroupPages)
        assertEquals(20, idx.facts(decA).sameGroupIntegerPages)
        assertEquals(22, idx.facts(decB).sameGroupIntegerPages)
        // bucketDecimalPagesSum = 10 + 12 = 22 == fullPages (22) -> isBucketCleanBody = true, even though GroupA isCleanBody = false!
        assertFalse(idx.facts(decA).isCleanBody)
        assertTrue(idx.facts(decA).isBucketCleanBody)
        assertTrue(idx.facts(decB).isBucketCleanBody)
    }
}
