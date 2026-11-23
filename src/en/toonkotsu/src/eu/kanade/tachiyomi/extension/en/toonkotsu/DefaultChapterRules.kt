package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.lib.selexpr.VariableType

internal val CHAPTER_RULE_VARIABLES: Map<String, VariableType> = mapOf(
    "group" to VariableType.STRING,
    "slug" to VariableType.STRING,
    "source" to VariableType.STRING,
    "partial" to VariableType.BOOLEAN,
    "isAlt" to VariableType.BOOLEAN,
    "size" to VariableType.NUMBER,
    "pages" to VariableType.NUMBER,
    "width" to VariableType.NUMBER,
    "number" to VariableType.NUMBER,
    "volume" to VariableType.NUMBER,
    "ageDays" to VariableType.NUMBER,
    "likes" to VariableType.NUMBER,
    "sourceRank" to VariableType.NUMBER,
    "groupRank" to VariableType.NUMBER,
    "preferredSources" to VariableType.LIST,
    "preferredGroups" to VariableType.LIST,
    "genres" to VariableType.LIST,
    "title" to VariableType.STRING,
    "seriesSlug" to VariableType.STRING,
    "chapter" to VariableType.STRING,
    "year" to VariableType.NUMBER,
    "type" to VariableType.STRING,
    "originalLanguage" to VariableType.STRING,
    "status" to VariableType.STRING,
    "isDecimal" to VariableType.BOOLEAN,
    "parts" to VariableType.NUMBER,
    "fullExists" to VariableType.BOOLEAN,
    "fullSameGroup" to VariableType.BOOLEAN,
    "fullExistsAnyVolume" to VariableType.BOOLEAN,
    "fullPages" to VariableType.NUMBER,
    "decimalPagesSum" to VariableType.NUMBER,
    "isCleanBody" to VariableType.BOOLEAN,
)

internal const val POLICY_TIER_GAP = 100.0
internal const val MAX_NON_TIER_BONUS = 60.0
internal const val MIN_NON_TIER_PENALTY = -18.0

internal val DEFAULT_CHAPTER_RULES = """
candidate: pages == null or size == null or pages > 2 or size >= 0.35 or hasWord(chapter, 'extra', 'omake', 'twitter', 'illustration')
let isUncut = hasWord(group, 'uncut') or hasWord(slug, 'uncut')
let isOneR0n = hasWord(group, '1r0n') or hasWord(slug, '1r0n')
let isOneR0nSource = isOneR0n or source == 'src1r0n'
let isMangaPlus = hasWord(group, 'mangaplus') or hasWord(group, 'manga plus') or hasWord(slug, 'mangaplus') or source == 's9ee9f26bfb'
let isComikey = hasWord(group, 'comikey') or hasWord(slug, 'comikey') or source == 'scdf39fe37d'
let isTcb = hasWord(group, 'tcb') or hasWord(slug, 'tcb') or source == 'sa7d978d2fb'
let isEverydayHeroes = includes(group, 'everydayheroes') or includes(group, 'ehscans') or includes(slug, 'everyday') or includes(slug, 'ehscans')
let isViz = hasWord(group, 'viz') or hasWord(slug, 'viz') or source == 'sa20bb4ff20'
let isWeebCentral = hasWord(group, 'weebcentral') or hasWord(slug, 'weebcentral') or source == 's9c35e1d534'
let isKagane = hasWord(group, 'kagane') or hasWord(slug, 'kagane') or source == 'kagane'
let isOfficial = hasWord(group, 'official') or hasWord(slug, 'official')
let isKodansha = hasWord(group, 'kodansha') or hasWord(slug, 'kodansha')
let isAsura = hasWord(group, 'asura') or hasWord(slug, 'asura')
let isTemple = includes(group, 'temple') or includes(slug, 'temple')
let isKirei = includes(group, 'kirei') or includes(slug, 'kirei')
let isEvilGenius = includes(group, 'evil genius') or includes(group, 'evilgenius') or includes(slug, 'evil genius') or includes(slug, 'evilgenius')
let isDarkHorse = includes(group, 'dark horse') or includes(group, 'darkhorse') or includes(slug, 'dark horse') or includes(slug, 'darkhorse')
let isSnowMTL = includes(group, 'snowmtl') or includes(slug, 'snowmtl') or includes(source, 'snowmtl')
let isAllAges = hasWord(group, 'all ages') or hasWord(slug, 'all ages')
let isRemastered = hasWord(group, 'remastered') or hasWord(slug, 'remastered')
let isAdultRomance = includes(genres, 'romance') and includes(genres, 'erotica')
let isJjk235 = seriesSlug == 'jujutsu-kaisen' and number == 235
let isJjk236 = seriesSlug == 'jujutsu-kaisen' and number == 236
let isJjkModulo200 = seriesSlug == 'jujutsu-kaisen-modulo' and number == 200
let isTcbJjkRange = isTcb and seriesSlug == 'jujutsu-kaisen' and number >= 138 and number <= 271
let missingWidthPrior = isOneR0n ? 9 : (isMangaPlus ? 8 : (isComikey ? 7 : (isTcb ? 5 : (isWeebCentral ? 4 : (isViz ? 2 : ((isKagane or isOfficial) ? 10 : -12))))))
let effectiveWidth = width == null or width <= 0 ? 0 : min(width, 4801)
let widthScore = width == null ? missingWidthPrior : (effectiveWidth == 0 ? -12 : 4 * effectiveWidth / (effectiveWidth + 1200))
let hasBppFacts = size != null and size > 0 and pages != null and pages > 0 and effectiveWidth > 0
let bppDensity = hasBppFacts ? ((8 * size * 1000000 + 1000000) / (pages * 1.42 * effectiveWidth * effectiveWidth + 1000000)) : 0
let bppScore = 2 * clamp(bppDensity, 0, 4)
let sourceQuality = isOneR0nSource or isMangaPlus or isComikey or isTcb or isWeebCentral or isKagane ? 1 : 0
let groupQuality = isOfficial or isKagane ? 1.5 : (isKirei ? 0.75 : 0)
let volumeQuality = volume != null ? 1 : 0
let conservationOk = fullPages != null and decimalPagesSum >= 0.75 * fullPages and decimalPagesSum <= 1.25 * fullPages and isCleanBody
let cleanQuality = conservationOk ? 1 : 0
let choquet = 4 * sourceQuality + 2 * volumeQuality - min(sourceQuality, volumeQuality)
let groupQualityScore = 2 * groupQuality
let sourceGroupRedundancy = -min(sourceQuality, groupQuality)
let cleanBonus = cleanQuality * 5
let remasterScore = isRemastered ? 8 : 0
let ageMaturity = ageDays == null ? 0 : clamp(ageDays / 365, 0, 5)
let groupDecay = 8 * (8 / (8 + (groupRank == null ? 1000 : groupRank)))
let likesScore = (8 * likes) / (likes + 15)
tier(${POLICY_TIER_GAP * 8}): isJjk235 and isTcb
tier(${POLICY_TIER_GAP * 8}): isJjk236 and (isKagane or isViz)
tier(${POLICY_TIER_GAP * 8}): isJjkModulo200 and (isKagane or isViz)
tier(${POLICY_TIER_GAP * 8}): norm(title) == 'berserk' and isEvilGenius
tier(${POLICY_TIER_GAP * 8}): norm(title) == 'berserk of gluttony' and isDarkHorse
tier(${POLICY_TIER_GAP * 8}): isAdultRomance and isTemple
tier(${POLICY_TIER_GAP * 6}): isUncut
tier(${POLICY_TIER_GAP * 6}): isOfficial
tier(${POLICY_TIER_GAP * 6}): isKagane
tier(${POLICY_TIER_GAP * 6}): isKodansha
tier(${POLICY_TIER_GAP * 5}): isOneR0n and volume != null
tier(${POLICY_TIER_GAP * 4}): isTcbJjkRange
tier(${POLICY_TIER_GAP * 4}): isEverydayHeroes
tier(${POLICY_TIER_GAP * 3}): isMangaPlus
tier(${POLICY_TIER_GAP * 3}): isAllAges
tier(${POLICY_TIER_GAP * 2}): isComikey
tier(${POLICY_TIER_GAP * 2}): isAsura
tier(${POLICY_TIER_GAP}): isViz
hide: pages != null and pages <= 0
hide: isSnowMTL
hide: isDecimal and parts > 1 and fullPages != null and (not fullSameGroup or not conservationOk)
score: widthScore + bppScore + choquet + groupQualityScore + sourceGroupRedundancy + cleanBonus + remasterScore + ageMaturity + groupDecay + likesScore - (partial ? 1000000 : 0)
"""
