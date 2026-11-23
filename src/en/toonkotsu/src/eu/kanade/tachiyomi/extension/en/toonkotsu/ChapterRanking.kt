package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.lib.chapterpolicy.ChapterSelection

internal fun chapterRuleWinnerComparator(
    score: (ChapterDto) -> Double,
    preferredGroups: List<String>,
    likes: Map<String, Int>,
): Comparator<ChapterDto> = Comparator { left, right ->
    ChapterSelection.compareScoresDescending(score(left), score(right)).takeIf { it != 0 }
        ?: left.partial.compareTo(right.partial).takeIf { it != 0 }
        ?: ChapterSelection.compareNullableRanks(
            ChapterSelection.preferredRank(preferredGroups) { left.isFromGroup(it) },
            ChapterSelection.preferredRank(preferredGroups) { right.isFromGroup(it) },
        ).takeIf { it != 0 }
        ?: right.likeCount(likes).compareTo(left.likeCount(likes))
}

private fun ChapterDto.likeCount(likes: Map<String, Int>): Int = likes[id.toString()] ?: 0
