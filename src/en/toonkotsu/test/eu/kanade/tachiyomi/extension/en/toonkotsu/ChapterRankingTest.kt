package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.lib.chapterpolicy.ChapterSelection
import keiyoushi.lib.chapterpolicy.chapterAgeDays
import keiyoushi.lib.chapterpolicy.filterOnePerGroup
import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.chapterpolicy.scoredUploadComparator
import keiyoushi.lib.chapterpolicy.selectPicks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterRankingTest {

    private fun chapter(
        id: Long,
        group: String? = "Official",
        partial: Boolean = false,
        source: String? = null,
        number: Double? = 1.0,
    ) = ChapterUpload(
        id = id.toString(),
        number = number,
        label = "Chapter 1",
        group = group?.let(::GroupDto),
        partial = partial,
        src = source,
    )

    @Test
    fun `equal scores prefer a complete upload`() {
        val complete = chapter(1)
        val partial = chapter(2, partial = true)
        val comparator = chapterRuleWinnerComparator(
            score = { 10.0 },
            preferredGroups = listOf("Official"),
            likes = emptyMap(),
        )

        assertSame(complete, listOf(partial, complete).minWith(comparator))
    }

    @Test
    fun `equal scores prefer the lower preferred group rank`() {
        val backup = chapter(1, group = "Backup")
        val official = chapter(2, group = "Official")
        val comparator = chapterRuleWinnerComparator(
            score = { 10.0 },
            preferredGroups = listOf("Official", "Backup"),
            likes = emptyMap(),
        )

        assertSame(official, listOf(backup, official).minWith(comparator))
    }

    @Test
    fun `equal scores prefer more likes`() {
        val fewer = chapter(1)
        val more = chapter(2)
        val comparator = chapterRuleWinnerComparator(
            score = { 10.0 },
            preferredGroups = listOf("Official"),
            likes = mapOf("1" to 5, "2" to 10),
        )

        assertSame(more, listOf(fewer, more).minWith(comparator))
    }

    @Test
    fun `a matched preferred group beats an unmatched group`() {
        val unmatched = chapter(1, group = "Other")
        val matched = chapter(2, group = "Official")
        val comparator = chapterRuleWinnerComparator(
            score = { 10.0 },
            preferredGroups = listOf("Official"),
            likes = emptyMap(),
        )

        assertSame(matched, listOf(unmatched, matched).minWith(comparator))
    }

    @Test
    fun `a higher score can make a partial upload win`() {
        val complete = chapter(1)
        val partial = chapter(2, partial = true)
        val comparator = chapterRuleWinnerComparator(
            score = { if (it.partial) 20.0 else 10.0 },
            preferredGroups = listOf("Official"),
            likes = emptyMap(),
        )

        assertSame(partial, listOf(complete, partial).minWith(comparator))
    }

    @Test
    fun `nan scores rank below finite scores`() {
        val nan = chapter(1)
        val finite = chapter(2)
        val comparator = chapterRuleWinnerComparator(
            score = { if (it.id == nan.id) Double.NaN else 10.0 },
            preferredGroups = listOf("Official"),
            likes = emptyMap(),
        )

        assertSame(finite, listOf(nan, finite).minWith(comparator))
    }

    @Test
    fun `scored upload ordering puts score before partial status`() {
        val complete = chapter(1)
        val partial = chapter(2, partial = true)
        val comparator = scoredUploadComparator<ChapterUpload>(
            score = { if (it.partial) 20.0 else 10.0 },
            sourceRank = { null },
            partial = { it.partial },
            isAlt = { it.parentId != null },
        )

        assertSame(partial, listOf(complete, partial).sortedWith(comparator).first())
    }

    @Test
    fun `scored upload ordering prefers a matched source and puts nan last`() {
        val unmatched = chapter(1)
        val matched = chapter(2)
        val nan = chapter(3)
        val comparator = scoredUploadComparator<ChapterUpload>(
            score = { if (it.id == nan.id) Double.NaN else 10.0 },
            sourceRank = { if (it.id == matched.id) 0 else null },
            partial = { it.partial },
            isAlt = { it.parentId != null },
        )

        assertSame(matched, listOf(unmatched, nan, matched).sortedWith(comparator).first())
        assertSame(nan, listOf(unmatched, nan, matched).sortedWith(comparator).last())
    }

    @Test
    fun `missing preferred ranks are null and the first rank is zero`() {
        assertEquals(0, ChapterSelection.preferredRank(listOf("Official")) { it == "Official" })
        assertNull(ChapterSelection.preferredRank(listOf("Official")) { it == "Other" })
    }

    @Test
    fun `a decimal omake survives one per group selection`() {
        val full = chapter(1, number = 1.0)
        val omake = chapter(2, number = 1.1)
        val uploads = listOf(full, omake)
        val picks = selectPicks(
            uploads = uploads,
            scores = null,
            partial = { it.partial },
            isAlt = { it.parentId != null },
            rowKey = { it.row(byVolume = false) },
            sourceRank = { null },
        )

        assertTrue("the omake should be a selected upload", picks.contains(omake))
        assertTrue(
            "the omake should survive final one-per-group filtering",
            filterOnePerGroup(uploads, picks, { it.row(byVolume = false, byGroup = false) }, { it.partial }).contains(omake),
        )
    }

    @Test
    fun `age is continuous and never negative`() {
        val now = 1_700_000_000_000L
        assertEquals(0.5, chapterAgeDays(now, now - 12L * 60L * 60L * 1_000L)!!, 1e-9)
        assertEquals(0.0, chapterAgeDays(now, now + 60_000L)!!, 1e-9)
        assertNull(chapterAgeDays(now, null))
    }

    @Test
    fun `format chapter labels applies the template with all matched labels`() {
        assertEquals(
            "[Official Partial]",
            formatChapterLabels("[{labels}]", listOf("Official", "Partial")),
        )
        assertEquals("", formatChapterLabels("[{labels}]", emptyList()))
        assertEquals("", formatChapterLabels("   ", listOf("Official")))
    }
}
