package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.lib.chapterpolicy.ChapterSelection

internal fun chapterRuleWinnerComparator(
    score: (ChapterUpload) -> Double,
    preferredGroups: List<String>,
    likes: Map<String, Int>,
): Comparator<ChapterUpload> = Comparator { left, right ->
    ChapterSelection.compareScoresDescending(score(left), score(right)).takeIf { it != 0 }
        ?: left.partial.compareTo(right.partial).takeIf { it != 0 }
        ?: ChapterSelection.compareNullableRanks(
            ChapterSelection.preferredRank(preferredGroups) { left.isFromGroup(it) },
            ChapterSelection.preferredRank(preferredGroups) { right.isFromGroup(it) },
        ).takeIf { it != 0 }
        ?: right.likeCount(likes).compareTo(left.likeCount(likes))
}

private fun ChapterUpload.likeCount(likes: Map<String, Int>): Int = likes[id] ?: 0
