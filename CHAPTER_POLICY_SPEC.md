# Chapter Policy Engine — Full Design Specification

**Version:** 1.0 (2026-11-22)
**Scope:** `lib/selexpr`, `lib/chapterpolicy`, `src/en/toonkotsu`, `src/all/mangadotnet`
**Purpose:** A complete, self-contained description of the rule-based chapter
selection/scoring system used by the Toonkotsu and MangaDot manga extensions, so
it can be reimplemented, ported, or extended without access to the source repo.

---

## 1. What this system does

Manga sites expose multiple uploads ("chapters") for the same chapter number:
different scanlation groups, partial/split uploads, ripped re-uploads, spam,
alts. This system lets each extension decide, per chapter, **which uploads to
keep, hide, rank, and how to decorate titles**, driven by a small rule language
(`SelExpr`) that users can edit in the extension settings.

The pipeline per series update:

```
raw uploads ──► candidate gate ──► bucket facts ──► hide rules ──► score/tier/veto
                                                                    │
likes (optional) ◄──────────────────────────────────────────────────┘
                                                                    │
                                     picks ◄── selection strategies ◘
                                                                    │
                                     display ◄── title label injection
```

Three layers, strictly separated:

| Layer | Module | Responsibility |
|---|---|---|
| Expression engine | `lib/selexpr` (pure Kotlin) | Parse, compile, evaluate, specialize, bound the rule language. Knows nothing about manga. |
| Policy framework | `lib/chapterpolicy` (depends on `selexpr`) | Generic per-item evaluation: adapters, bucket facts, likes-fetch-once, hiding/scoring/labeling, selection strategies. Knows nothing about any specific site. |
| Extensions | `src/en/toonkotsu`, `src/all/mangadotnet` | Site DTOs, adapters, preferences, default rules, chapter title rendering. |

---

## 2. SelExpr — the rule language

The full language reference now lives in **[SEL_SYNTAX_GUIDE.md](SEL_SYNTAX_GUIDE.md)**:
line kinds (`score:`, `hide:`, `candidate:`, `tier(N):`, `veto(N):`,
`label '<Text>':`, `let`, named/annotated variants, `when` gates, `allow`
overrides), lexical rules, operator precedence, variables and typing,
built-in functions, and the error contract (`SelExprException`). The
remaining sections of this spec assume that syntax as given; section
numbering continues unchanged below.

---

## 3. Engine internals (`lib/selexpr`)

### 3.1 Public API

```kotlin
object SelExpr {
    fun compile(source: String, knownVariables: Set<String>): Rules
    fun compile(source: String, knownVariables: Map<String, VariableType>): Rules
}

class Rules {
    val variables: Set<String>            // host vars referenced by score/hide/keep/dedup/dedupKey/candidate/label lines
    val candidateVariables: Set<String>   // subset referenced by candidate lines
    val labels: List<String>              // declared label texts, in order
    val hasDedupRules: Boolean
    val hasDedupKeyRules: Boolean
    val hasDedupPolicy: Boolean
    fun newFrame(): EvaluationFrame
    fun score(bindings: Map<String, Any?>): Double     // convenience: frame + partial bind + score
    fun score(frame: EvaluationFrame): Double
    fun hides(bindings: Map<String, Any?>): Boolean
    fun hides(frame: EvaluationFrame): Boolean          // ANY hide rule true and NO keep rule true
    fun keeps(frame: EvaluationFrame): Boolean          // ANY keep rule true (also extension fun for Map)
    fun dedups(frame: EvaluationFrame): Boolean         // dedup rules (or non-null dedupKey) hold
    fun dedupKey(frame: EvaluationFrame): Any?          // last active dedupKey rule (normalized)
    fun candidates(bindings: Map<String, Any?>): Boolean
    fun candidates(frame: EvaluationFrame): Boolean     // ALL candidate rules true
    fun matchedLabels(bindings: Map<String, Any?>): List<String>
    fun matchedLabels(frame: EvaluationFrame): List<String>
    fun scoreDependsOn(variable: String): Boolean
    fun hideDependsOn(variable: String): Boolean
    fun labelDependsOn(variable: String): Boolean
    fun policyDependsOn(variable: String): Boolean
    fun explain(bindings: Map<String, Any?>): Explanation  // debugging breakdown
    fun explain(frame: EvaluationFrame): Explanation
    fun specialize(constants: Map<String, Any?>): Rules // fold known constant values into the program
}

class EvaluationFrame {
    fun set(name: String, value: Any?)   // null → "present but null"
    fun clear()                          // forget all values + invalidate memos
}
```

**Frame discipline (IMPORTANT):** `score/hides/candidates/matchedLabels` on a
frame **throw** if a referenced variable was never `set` (absent ≠ null).
`set(name, null)` marks the variable *present with null value*. Callers must
bind every variable in `rules.variables` (guarding each set with
`name in rules.variables` is the established pattern) before evaluating.
Convenience overloads taking a `Map` only bind the keys present.

**`explain()` breakdown (debugging):** returns an
`Explanation(score, hidden, candidate, labels, winningTier, rules)`. `rules`
holds one `RuleTrace` per compiled rule **in declaration order** with
`id`, `description`, `kind` (`SCORE`/`FIXED`/`TIER`/`VETO`/`HIDE`/`CANDIDATE`/
`LABEL`), `label` (label lines only), `weight` (FIXED/TIER/VETO; veto weights
are negative), `contribution` (amount the rule added to the score; null for
non-scoring kinds), `fired`, and `suppressed` — true when the rule's own
condition held but a `when` gate or an `allow` override kept it from applying
(suppression is detected by also evaluating the pre-gating expression kept on
each rule). `winningTier` is the tier that contributed its weight
(`TierTrace(id, description, weight)`; null when no tier fired). Trace totals
always agree with `score()`/`hides()`/`candidates()`/`matchedLabels()` on the
same frame; the hot-path calls remain allocation-free — `explain()` is the
only allocating entry point.

### 3.2 Compilation pipeline

1. `stripComments` (string-safe, newline-preserving).
2. `splitStatements`: re-split into statements, continuing across newlines
   while `()`/`[]`/`when` braces stay open (strings skipped). Each statement
   carries its absolute start line for error reporting.
3. Lex + parse each statement by kind; `when` blocks are found by raw-text
   brace scanning (lexed header condition + recursively-parsed body whose
   statements inherit the gate). Expressions build a node tree through a
   **hash-consing NodeFactory**: structurally identical sub-expressions are
   interned to a single node (identity-keyed), so let-chains form DAGs, and
   `and`/`or` operands are reordered by evaluation cost (text calls cheapest).
4. Gate composition: named-rule `allow` conditions and inherited `when` gates
   are folded into each final rule at compile time (`gate and rule`, or
   `anyAllow ? 0.0 : rule` for exact scores).
5. Literal folding: `==`/`!=`/`and`/`or`/ternary with literal operands fold.
6. **Matcher planning:** every `includes`/`hasWord`/`hasGroup` call whose
   needles are all resolvable literals (string literals, array literals, or
   let-bound lists) is routed through a per-field **Aho-Corasick matcher plan**
   (keyed by function+field). Needle sets beyond 64 spill to additional
   64-bit-mask segments. Runtime-only needles (e.g. a LIST-typed variable) fall
   back to the runtime implementation. `matches` regexes are compiled once at
   parse time and stored on the node.
7. `allow`-target validation (every target must be a declared rule or label).
8. `Program` is immutable: rules, label rules, variable slots (alphabetical),
   matcher count.

### 3.3 Evaluation

- `EvaluationFrame` stores variable values in typed arrays (numeric doubles,
  booleans, objects, presence bytes) and **memoizes every node's result per
  generation**; any `set`/`clear` bumps the generation, invalidating all memos.
- Text calls (`includes`/`hasWord`) consult a per-matcher **LRU of 64** masks
  keyed by the lowercased haystack — repeated probes of the same field with the
  same text cost one cache hit.
- `matches` uses the node's precompiled regex; `coalesce`/ternary/`and`/`or`
  are lazy.

### 3.4 Specialization

`specialize(constants)` returns a new `Rules` where every reference to a
constant variable is replaced by its literal value (constant folding through
the same factory, so the DAG stays compact). Used to bake **series-scoped**
data (title, slug, genres, preferred lists) into per-series rule instances while
keeping one compiled program per rule source. Specialization preserves labels,
hide/candidate rules, and all memo semantics. Compile cost is linear (all
recursive walks — `hostVariables`, `evaluationCost` — are identity-keyed
memoized; this was a real exponential-blowup bug once, do not regress it).

### 3.5 Caching

`CompiledRulesCache(variables)` — synchronized LRU (default 8) keyed by raw
rule-source string; `getOrCompile(source)`/`clear()`. Extensions hold one cache
per preference.

> **History:** the engine once shipped an interval-bounds analysis
> (`scoreBounds`/`hideBounds`) intended to reason about un-fetched likes. It was
> removed: the extensions fetch likes eagerly whenever any rule depends on
> `likes` (exact results beat interval approximations), and the bounds engine
> was a recurring source of subtle unsoundness bugs.

---

## 4. BucketIndex and bucket facts

`BucketIndex<T>(items, number, volume, group, pages, partial)` builds an O(N)
index grouping uploads by **bucket** = (volume scope, integer chapter number,
group) and precomputes per-item facts:

| Fact | Type | Meaning |
|---|---|---|
| `isDecimal` | Boolean | item's chapter number is not an integer (e.g. 7.5) |
| `parts` | Int | number of distinct decimal values in the item's (volume, integer part, group) bucket |
| `bucketParts` | Int | number of distinct decimal values in the item's (volume, integer part) bucket across **all** groups |
| `fullExists` | Boolean | a full (non-decimal) upload of the same integer chapter exists in the same volume (any group) |
| `fullSameGroup` | Boolean | a full (non-decimal) upload of the same integer chapter exists in the same (volume, group) bucket |
| `fullExistsAnyVolume` | Boolean | a full upload of the same integer chapter exists in any volume |
| `fullPages` | Int? | max page count among full uploads in the same (volume, integer part) bucket (any group) |
| `fullSameGroupPages` | Int? | max page count among non-partial full uploads in the same (volume, integer part, group) bucket |
| `sameGroupIntegerPages` | Int? | max page count among ALL full uploads (including `partial`) in the same (volume, integer part, group) bucket |
| `decimalPagesSum` | Int | sum of pages of distinct decimal uploads in the item's (volume, integer part, group) bucket |
| `bucketDecimalPagesSum` | Int | sum of max pages per distinct decimal value across **all** groups in the local (volume, integer part) bucket |
| `isCleanBody` | Boolean | `parts > 0 && fullPages != null && 0.75*fullPages <= decimalPagesSum <= 1.25*fullPages` |
| `isBucketCleanBody` | Boolean | `bucketParts > 0 && fullPages != null && 0.75*fullPages <= bucketDecimalPagesSum <= 1.25*fullPages` |
| `hasVolumeCollision` | Boolean | `true` when any integer chapter number appears in `>= 2` distinct non-null volumes |
| `sameNumberCount` | Int | number of uploads sharing the item's exact chapter number |
| `sameNumberGroups` | Int | number of distinct groups among uploads sharing the item's exact chapter number |
| `hasPrevChapter` | Boolean | an upload with integer chapter `floor(number) - 1` exists in the series |
| `hasNextChapter` | Boolean | an upload with integer chapter `floor(number) + 1` exists in the series |

These power "split-upload" logic: a 7.5 upload that is a fragment of chapter 7
can be hidden when the real 7 exists (`hide: isDecimal and fullExists and …`).
Volume scoping is **collision-based**: `volume` isolates local buckets only
when the same integer chapter number appears in two or more distinct non-null
volumes (continuous series with optional volume tags merge cleanly into one
local bucket while `fullExistsAnyVolume` always checks across all volumes).
The framework binds all 18 bucket facts automatically **only when the rules reference them**.

---

## 5. Policy framework (`lib/chapterpolicy`)

Package `keiyoushi.lib.chapterpolicy`. Pure Kotlin, `api(project(":lib:selexpr"))`.

```kotlin
public fun chapterAgeDays(nowMillis: Long, uploadedAtMillis: Long?): Double?
// = uploadedAtMillis?.let { ((nowMillis - it).coerceAtLeast(0L) / 86_400_000.0) }

public val BUCKET_FACT_VARIABLES: Set<String>          // the 18 bucket fact names in §4
public val SERIES_BASELINE_VARIABLES: Set<String>      // seriesChapterCount, seriesMedianPages, seriesMedianWidth, seriesMedianMbPerPage, groupChapters
public val STANDARD_CHAPTER_RULE_VARIABLES: Map<String, VariableType> // shared 50-variable schema (includes isVolume & groupChapters)

public class ChapterAdapter<T>(
    public val id: (T) -> String,
    public val number: (T) -> Double?,
    public val volume: (T) -> String?,
    public val group: (T) -> String?,
    public val pages: (T) -> Int?,
    public val isPartial: (T) -> Boolean,
    public val uploadedAtMillis: (T) -> Long?,
    public val bindFields: (item: T, bind: (String, Any?) -> Unit) -> Unit,
    public val sizeMb: (T) -> Double? = { null },
    public val widthPx: (T) -> Int? = { null },
)

public class PolicyResult<T>(
    public val items: List<T>,          // ALL candidate-eligible items (hidden included)
    public val hidden: Set<T>,
    public val scores: Map<T, Double>,  // only for non-hidden items
    public val labels: Map<T, List<String>>,
    public val likes: Map<String, Int>?,
    public val dedupKeys: Map<T, Any?>? = null, // non-null when dedup:/dedupKey: is present
    public val dedupUnits: Map<T, Any?>? = null, // non-null when dedupUnit: is present
    public val dedupStickyMargins: Map<T, Double>? = null, // non-null when dedupSticky: is present
    public val dedupStickyDwell: Map<T, Int>? = null, // non-null when dedupSticky(dwell=N): specifies dwell
    public val hasVolumeCollision: Boolean = false,
    public val unitScoreEvaluator: ((List<T>, List<T>) -> Double)? = null,
) { public val visible: List<T> get() = items.filterNot { it in hidden } }

public class ChapterPolicy<T>(
    public val variables: Map<String, VariableType> = emptyMap(),
    private val adapter: ChapterAdapter<T>,
) {
    public fun usesLikes(rules: Rules?): Boolean = rules != null && rules.policyDependsOn("likes")

    public fun evaluate(
        items: List<T>,
        rules: Rules?,
        nowMillis: Long,
        fetchLikes: (() -> Map<String, Int>?)? = null,
        forceLikes: Boolean = false,
    ): PolicyResult<T>

    public suspend fun evaluateAsync(
        items: List<T>,
        rules: Rules?,
        nowMillis: Long,
        fetchLikes: (suspend () -> Map<String, Int>?)? = null,
        forceLikes: Boolean = false,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): PolicyResult<T>
}
```

**`evaluate` pipeline:**
1. `rules == null` → no evaluation; only fetch likes when `forceLikes && fetchLikes != null`; return empty hidden/scores/labels.
2. **Candidate gate:** for each item, a fresh frame bound with
   `adapter.bindFields` + `ageDays` guarded by `rules.candidateVariables`;
   keep items where `rules.candidates(frame)` is true.
3. Build `BucketIndex` over eligible items via the adapter accessors.
4. `likesNeeded = usesLikes(rules) || forceLikes`; fetch likes **at most once**
   via `fetchLikes`.
5. Per item: `frame.clear()`; bind `adapter.bindFields` + `ageDays` guarded by
   `rules.variables`; if likes needed bind `likes = likes?.get(id) ?: 0`;
   if rules reference bucket facts, compute and bind all 8 (guarded).
6. `rules.hides(frame)` → add to `hidden`; else record
   `scores[item] = rules.score(frame)` and, when the program has labels,
   `labels[item] = rules.matchedLabels(frame)`.

All `bind` calls skip names outside the allowed set (exact semantics; binding
an undeclared variable throws).

### 5.1 Selection strategies (`ChapterSelection.kt`)

```kotlin
object ChapterSelection {
    fun compareScoresDescending(l: Double, r: Double): Int   // NaN-safe: NaN sorts last
    fun compareNullableRanks(l: Int?, r: Int?): Int          // null sorts last
    fun preferredRank(preferences: List<String>, matches: (String) -> Boolean): Int?
}

fun <T> scoredUploadComparator(score, sourceRank, partial, isAlt): Comparator<T>
// score desc → partial ASC (complete first) → sourceRank → isAlt ASC
fun <T> builtInUploadComparator(sourceRank, partial, isAlt): Comparator<T>

fun <T> selectPicks(uploads, scores: Map<T, Double>?, partial, isAlt, rowKey, sourceRank): Set<T>
// sort with scored (scores!=null) or built-in comparator, then distinct by rowKey

fun <T> filterOnePerGroup(visible, picks, rowKeyNoGroup, partial): List<T>
// keeps picks; a partial pick is dropped only when its row (ignoring group)
// already contains a complete pick

fun <T> filterOnePerChapter(visible, picks, rowKeyNoGroup, winner: Comparator<T>): List<T>
// per row (ignoring group) among picks: minWithOrNull(winner)

fun <T> filterCopies(visible, picks, rowKeyNoGroup, size: (T) -> Double?, isCopyOf: (T, T) -> Boolean): List<T>
// per row: sort by (inPicks desc, size desc); keep picks and anything not a
// "copy" of something kept; drop the rest
```

A **row key** decides what "same chapter" means: `(volume, chapterNumber)` for
one-per-chapter, `(volume, chapterNumber, group)` for one-per-group.

### 5.2 Title labels

```kotlin
public fun formatChapterLabels(template: String, labels: List<String>): String
// empty labels or blank template → ""; else template.replace("{labels}", labels.joinToString(" "))
```

Extension renders `"$baseName $suffix"` when the suffix is non-empty.

---

## 6. Toonkotsu integration

Site: `toonkotsu.com` (reworked site, extension version **1.6.25**). Catalogue
and details use Next.js RSC; chapter lists use `/api/chapters/<manga-id>` and
likes use `/api/chapter-likes/<manga-id>`. Source extends
`KeiSource` + `ConfigurableSource`. Module deps: `lib:chapterpolicy` then
`lib:selexpr`, plus `lib:imagedecoder` for sliced reader images.

### 6.1 Data model (DTOs)

- `ChaptersDto` contains `chapters: List<ChapterDto>` and `numbersReset`.
  Chapter IDs and numbers are strings; dates are ISO timestamps. Volume and
  title can be null; `groups` and alternate IDs (`also`) can be absent.
- `ChapterDto.policyUploads()` converts API entries to `ChapterUpload`
  policy inputs. Alternate uploads get `parentId` → `isAlt`.
  Row keys preserve non-numeric chapter numbers and separate volumes when
  numbering resets.
- Primary uploads provide group names, page count, date, chapter number,
  volume and label. Group names are joined with `" · "`; preferred-group
  matching uses case-insensitive substrings.
- `MangaDto.scoringContext()` supplies `title`, `seriesSlug` (now the new,
  opaque manga ID), `genres`, `year`, and `status`; `type` and
  `originalLanguage` are null. These constants are baked into rules with
  `specialize`.

#### Metadata removed by the site rework

| Input | Current behavior |
|---|---|
| `source`, `sourceRank` | null; `preferredSources` is an empty list |
| `slug` | null (group names still work) |
| `size`, `width` | null; size/BPP/width comparisons cannot use measured image facts |
| `partial` | defaults to false; this is **not** proof that an upload is complete |
| `type`, `originalLanguage` | null |
| Alternate-upload `group`, `scanlator`, `ageDays`, `pages` | unknown during policy selection; only the alternate ID is supplied |

Alternate uploads remain readable: the reader page supplies their page count
when opened, but that does not populate their chapter-selection inputs.
Their displayed scanlator is the placeholder `"Another upload"`, not a known
group. Size-based duplicate-copy filtering is no longer available.

Existing saved rules are not rewritten automatically. Null-guard unavailable
inputs, replace source/slug checks with group-name checks where appropriate,
and update comparisons against old `seriesSlug` values to the new manga IDs
(or use title checks). This also affects the shipped default rules'
old-slug-specific Jujutsu Kaisen exceptions. Scores, labels, policy
deduplication and group preferences still work with the available metadata.

### 6.2 Per-update flow (`getMangaUpdate` → `chapterList`)

1. Resolve the new manga ID; legacy `/title/<old-id>` entries use the site's
   redirect and cache the resolved ID in manga memo without changing the saved URL.
2. Read prefs; compile rules via `CompiledRulesCache(CHAPTER_RULE_VARIABLES)`,
   then `specialize(scoringContext + preferredSources + preferredGroups + preferredScanlators)`.
   Fetch the manga RSC once for details and/or rule context.
3. Fetch chapters, remove blocked groups, reverse the site's ascending list,
   and convert with `policyUploads()`. Only `"all"` mode includes alternate
   IDs; other modes use primary uploads. `byVolume = data.numbersReset`.
4. `policy = ChapterPolicy(CHAPTER_RULE_VARIABLES, chapterAdapter(sourceRank, groupRank))`.
5. Likes: `forceLikes = rules == null && mode == ONE_PER_CHAPTER`;
   rules needing likes or `forceLikes` trigger
   `GET $baseUrl/api/chapter-likes/<manga-id>` → `{"likes": {chapterId: count}}`.
   An unsuccessful response supplies an empty map.
6. `report = policy.evaluateAsync(eligibleUploads, rules, nowMs, fetchLikes, forceLikes)`.
7. `picks = selectPicks(report.visible, scores, partial, isAlt, rowKey = row(byVolume), sourceRank)`.
8. If `report.dedupKeys != null` (policy declares `dedup:` or `dedupKey:`):
   deduplicate participating visible uploads via `deduplicateClusters` with
   `unitOf`, `unitScoreOf = report.unitScoreEvaluator`, and
   `ClusterStickyConfig` (sorting slots by `(volume, number)` when
   `report.hasVolumeCollision`, filtering generic group names, and honoring
   `dedupSticky(dwell = N):`, default `dwell = 2`).
9. Otherwise, apply `PREF_CHAPTER_LIST` (`"group"` / `"chapter"` / `"all"`, default `"group"`):
   - `"group"` → `filterOnePerGroup(visible, picks, row(byVolume, byGroup=false), partial)`
   - `"chapter"` → `filterOnePerChapter(visible, picks, row, winnerComparator)`
     where winner = score desc → partial asc → preferred-group rank → likes desc
   - `"all"` → all policy-visible uploads (no size-based copy filtering)
10. Map selected uploads to `SChapter` and append `labelSuffix` from
    `formatChapterLabels`. URLs store chapter IDs; reader URLs are
    `/read/<chapter-id>`. Primary chapters carry page counts in memo; alternate
    page counts are fetched from reader RSC. Old chapter URLs require a list refresh.

### 6.3 Adapter binding (per item)

`bindFields` binds (guarded by `rules.variables`): `group, scanlator, slug,
source, partial, isAlt, isVolume, size, pages, width, number, volume, chapter,
sourceRank, groupRank`. The engine adds `ageDays`, `likes`, the 18 bucket
facts, and the 5 series baselines (`seriesChapterCount`, `seriesMedianPages`,
`seriesMedianWidth`, `seriesMedianMbPerPage`, `groupChapters`).
Full variable map `CHAPTER_RULE_VARIABLES` (`STANDARD_CHAPTER_RULE_VARIABLES`,
50 typed entries) is shared across Toonkotsu and MangaDot.

### 6.4 Default rules

`DefaultChapterRules.kt` ships width/BPP quality priors,
provenance tiers (official platforms → verified rippers → scanlation elites →
MTL slop), a saturating likes score
(`(8*likes)/(likes+15)` shaped), tier ladder with `POLICY_TIER_GAP = 100`, and
split-upload hiding via bucket facts. Final score subtracts `1_000_000` when
`partial`. Width/size facts are now null and partial flags are unavailable,
so those branches use their fallback behavior rather than measured facts.

### 6.5 Preferences (keys)

| Key | Meaning |
|---|---|
| `pref_chapter_list` | mode: `group` / `chapter` / `all` (default `group`) |
| `pref_chapter_rules` | rule source (validated on change; Toast on compile error) |
| `pref_chapter_policy_mode` | `local` (default, existing pasted rules) or `linked`; only the selected source is evaluated |
| `pref_chapter_policy_urls` | linked-mode draft URLs, one HTTPS file URL per line |
| `pref_chapter_policy_cache` | last validated combined linked program, resolved URLs, and validation timestamp |
| `pref_chapter_title_labels` | label template, default `[{labels}]` |
| `pref_preferred_groups` | comma list feeding `groupRank`, `preferredGroups`, and `preferredScanlators` (default `"Official"`) |
| `pref_hidden_groups` | blocked group-name substrings; removes primary rows and associated alternates |
| `show_hentai`, `pref_spoiler_tags`, `pref_excluded_tags`, `pref_english_covers` | browsing prefs |

Settings screen order: **Chapter policy** first, then **Browsing**.
Preferred sources, chapter-name formats, and original-language preferences
were removed by the rewrite; English covers default to enabled.

#### Linked policy workflow

Select **Policy links**, save one GitHub file link (`/blob/...`) or raw HTTPS
URL per line, then press **Validate & refresh**. GitHub file links are converted
to raw URLs; use a raw URL when the branch name makes the path ambiguous.
Only public files are supported; credential-bearing URLs are rejected.

Files are downloaded in listed order and joined with newlines into **one**
program. They are not independent policies or last-link-wins overrides.
For example, an earlier file can define `let` values used by later files;
duplicate declarations and other combined-program errors must be resolved.
Limits are ten links and 256 KiB combined UTF-8 text. Only use trusted files.

All downloads and compilation must succeed before the saved linked policy is
replaced. An error, empty file, size violation, or failed download leaves the
previous saved copy intact. Linked mode without a saved validated copy reports
an error instead of silently using the local policy. Changing draft links alone
does not change the active saved copy.

Updates are **manual**; chapter refreshes use the saved text without fetching
links. The status shows the active URLs, validation time, and SHA-256. Local
rules are preserved when switching modes. Validation checks the language, not
whether a policy makes sensible selections or can avoid every runtime error.
The existing Chapter list, Blocked groups, preferred-group tie breaking, and
label-template behavior still apply; this feature does not move them into syntax.

Unit coverage includes ordered cross-file definitions, URL validation, invalid
programs, failed downloads, cancellation, UTF-8/size limits, preservation of
local rules, and selecting the saved linked copy independently of draft URLs.

### 6.6 Rewrite validation and limits

Local checks passed: 61 Toonkotsu unit tests, release lint, Detekt and release
assembly. Live checks on 2026-12-08 confirmed catalogue/details, a 372-chapter
Blue Lock response, the likes map, and reader RSC with a 12-page chapter.
The first image endpoint returned AVIF. The user subsequently tested the
release-signed 1.6.25 APK and confirmed that images load and chapter policy
works. Some direct requests hit Cloudflare; these checks do not guarantee
every client passes it. SVG stitching specifically and redirects from a known
legacy opaque ID remain unverified.

---

## 7. MangaDot integration

Site: `mangadot.net`. Uses an explicit `MangaDotUpload` intermediate model built
from `Chapter.toUpload()` and `Volume.toUpload()` before constructing
`SChapter`s (no `SChapter.memo` page-count side channel).

- `getMangaUpdate` runs `detailsDataDeferred` and `chaptersDeferred`
  concurrently; when details succeed, `Manga.scoringContext(showTags)` supplies
  typed series constants (`title`, `seriesSlug`, `genres` as `List<String>`,
  `type`, `year`, `originalLanguage`, `status`), falling back to
  `seriesScoringContext(manga)` on chapters-only refreshes.
- `selectFinalChapters` / `selectFinalChaptersAsync(uploads, rules, title, preferredScanlators, labelTemplate, now, seriesConstants)`:
  - Specializes `rules` with `DEFAULT_SERIES_CONSTANTS + seriesConstants + {title, preferredScanlators, preferredGroups: preferredScanlators, preferredSources: emptyList()}` (guaranteeing every series variable is bound so browse-derived `SManga` objects never fail evaluation).
  - Evaluates `ChapterPolicy(CHAPTER_RULE_VARIABLES, chapterAdapter(groupRank))` (using `evaluateAsync` in `MangaDot.kt`), so `candidate:`, `hide:`, `keep:`, `dedup:`, `dedupKey:`, `dedupUnit:`, `dedupSticky:`, `unitScore:`, views/aggregates, and `label` rules always apply.
  - When `report.dedupKeys != null` (policy declares `dedup:` or `dedupKey:`), deduplicates participating visible uploads via `deduplicateClusters`, defaulting to non-volume `number >= 0f` (including Chapter `0` / `0.x`) when no `dedupKey:` is set, optionally keeping atomic split units via `dedupUnit:`, scoring clusters with `unitScore:` (default `min(score)`), and applying ascending `(volume, number)` slot sticky-group hysteresis via `dedupSticky(dwell = N):` (default `dwell = 2`), picking the winner via `ChapterSelection.compareScoresDescending` followed by `ChapterSelection.compareNullableRanks(groupRank(l), groupRank(r))`, breaking ties only among top-scoring uploads using exact case-insensitive `preferredRank` matching (`MangaDotUpload.matchesGroup`).
  - Renders `SChapter` via `upload.toSChapter(labelSuffix)` using `formatChapterLabels(labelTemplate, labels)` and `groupNames.joinToString(" • ")`.
  - Always pads `null` scanlators with `'\u200B'` when any kept chapter has a non-null scanlator (app treats `null` scanlator as "unknown" otherwise).
- Adapter & variables (`CHAPTER_RULE_VARIABLES = STANDARD_CHAPTER_RULE_VARIABLES`, 50 typed entries):
  - `group` and `scanlator` both bind `groupExpressionValue` (`" & "`-joined group names so `hasGroup()` splits co-uploaders cleanly).
  - `chapter` (`displayName`), `source` (API `source` string), `number` (`Double?` via exact decimal string conversion, `null` on volumes), `volume` (`Double?`, also drives `volumeKey` per-volume bucketing), `isVolume` (`Boolean`), `pages` (API `pageCount`, `null` on volumes), `partial` (`false`), `groupRank` (0-based `preferredRank`), `ageDays`, the 18 bucket facts, and the 5 series baselines (`seriesChapterCount`, `seriesMedianPages`, `seriesMedianWidth`, `seriesMedianMbPerPage`, `groupChapters`).
  - Toonkotsu compatibility stubs (`slug`, `size`, `width`, `likes`, `sourceRank`, `isAlt`) bind typed `null` or `false` (`preferredSources` binds `emptyList()`) so ported rules with null guards work unchanged.
- Prefs: `pref_chapter_mode` (chapters/volumes/both),
  `pref_preferred_scanlators` (defaults to `DEFAULT_PREFERRED_SCANLATORS` official publishers),
  `pref_chapter_rules` (validated local policy; `dedup:`/`dedupKey:` replaces the old deduplicate switch),
  `pref_chapter_title_labels` (default `[{labels}]`). Rules have **no default**
  here (empty → engine short-circuits).

MangaDot uses the same **Custom policy / Policy links** controls and
[manual validated-cache workflow](#linked-policy-workflow) as Toonkotsu.
`PolicyLinks` and `PolicySettings` live in `lib/chapterpolicy`; each source
supplies its own defaults and variable help. Existing pasted rules retain the
same preference key and remain selected by default. MangaDot's default is still
blank, not Toonkotsu's bundled policy. Preferences and saved linked copies remain
scoped to each source (including each MangaDot language source), not shared
between extensions or languages.

The Chapter List Mode dropdown remains a fetching control: Chapters Only,
Volumes Only (with the existing chapter fallback), or Chapters + Volumes.
Policy syntax cannot recover entries excluded by that fetching mode or source
language. Without explicit policy deduplication, all visible uploads remain;
scores alone do not collapse chapter duplicates. Scanlator Priority remains an
input and deduplication tie-breaker, and the chapter-title label template remains
presentation-only. The linked-policy feature changes none of these semantics.

---

## 8. Performance invariants (learned the hard way)

1. **Likes are fetched eagerly when `usesLikes`** (any of
   `scoreDependsOn`/`hideDependsOn`/`labelDependsOn`("likes")) — exact results
   beat interval approximations in the hot path. (The removed bounds engine was
   ~10–50× evaluation cost per call; never reintroduce per-item analysis.)
2. Every recursive compile/eval walk must be **memoized per node identity**
   (`hostVariables`, `evaluationCost`, evaluator node values). Fan-out let
   chains are exponential without this (a 26-deep fan-out graph once took 10s
   to compile).
3. Regexes compile **once** at parse; matchers are Aho-Corasick with LRU
   masks; `normalize` is LRU-cached. Keep it that way.
4. Specialize is per-fetch and cheap (linear, hash-consed); compile is cached
   by raw source (LRU 8).
5. Measured reference (312 realistic uploads, desktop JVM, the user's 291-line
   heavy rule): ~0.5 ms/upload evaluate; default rules ~0.2 ms/upload. On
   device expect 5–8× slower. Chapter list load went from 20s+ to ~1–3s.

---

## 9. Testing strategy

- **Unit tests:** `lib/selexpr` (language, errors, matchers, cache, heavy
  linear/fan-out programs with `@Test(timeout=…)` regression against
  exponential walks, `RuleStructureTest` for the layout features — multi-line
  statements, list needles, `when` gates, `allow` overrides, line numbers,
  `RuleExplainTest` for rule ids/descriptions and the `explain()` breakdown
  (suppression traces, tier winner, score-agreement grid)),
  `lib/chapterpolicy` (engine pipeline, likes-once, selection strategies), both
  extensions (winner comparators, default-rule invariants like tier-gap score
  dominance, label decoration).
- **Property tests (kotest-property 6.2.7, plain JUnit4 `checkAll` inside
  `runTest`):**
  - random rule programs compile and evaluate cleanly;
  - Aho-Corasick ≡ substring scan over hostile texts;
  - `normalize` idempotence over hostile unicode (note: only *Latin* combining
    marks are stripped by design);
  - likes fetched ≤ 1× on random batches; `selectPicks` never drops rows,
    ≤1 per row, NaN-safe; comparator laws; `filterCopies` never removes picks.
- **Golden values** (must never change): for the user's heavy rule
  specialized with `{title: "Genius Archer's Livestreaming",
  seriesSlug: "genius-archers-livestreaming", preferredSources: [],
  preferredGroups: []}` and frame `group='Flame Scans', likes=10.0, …`:
  `candidates=true, hides=false, score=2547.614616684339`.
- **Quality gates (all three modules fail the build on violation):**
  Kotlin compiles with `allWarningsAsErrors`, progressive mode, `-Wextra`,
  `-Xjsr305=strict` (plus `explicitApi()` on `lib/selexpr`); detekt **2.0.0-alpha.6**
  (`dev.detekt`) runs with full type resolution on both source sets and is
  wired into `check` alongside `lintDebug` (strict: `abortOnError`,
  `warningsAsErrors`, `checkAllWarnings`, `checkTestSources`);
  `koverVerify` enforces an 85% branch-coverage floor on `lib/selexpr`;
  a `verifyNoSuppressions` anti-cheat task fails on any unapproved
  `@Suppress`/`@SuppressLint` (allowlist is empty — fix the finding, never
  suppress it). `lib/selexpr/detekt.yml` thresholds are deliberately
  calibrated to the interpreter's dense dispatch functions and documented in
  the file; extension copies are calibrated for monolithic-class /
  wire-format-DTO idioms. Never add a `@Suppress` to pass these gates.

---

## 10. Repo conventions to respect (CONTRIBUTING.md)

- `@Serializable` DTOs are **regular classes** (not `data class`), fields
  `private` where possible, `@SerialName` only when keys differ.
- No local `Json` instances — use `keiyoushi.utils` helpers (`parseAs<T>()`,
  `JsonElement.get(…)`/`.int` accessors instead of manual
  `.jsonObject[...]?.jsonPrimitive?.int` chains).
- This fork's `settings.gradle.kts` loads only the maintained modules
  (`toonkotsu`, `mangadotnet`); `loadAllIndividualExtensions()` is commented
  out — flip it back on to build the full upstream catalog.
- Sources extend `KeiSource`; metadata (name/lang/id/baseUrl) is injected by
  KSP from `build.gradle.kts` `source {}` blocks — never declared manually.
- Always `Locale.ROOT` for lowercasing/uppercasing.
- Don't touch `core/`, `compiler/`, `common/`, build logic for source tasks.
- Run `./gradlew :<module>:lintRelease` for every touched Android module and
  `:lib:<module>:test` for shared libs.

## 11. Adding a new source to the framework (recipe)

1. Add `implementation(project(":lib:chapterpolicy"))` to the module.
2. Define the variable map (site fields + any series constants + the 8 bucket
   facts if wanted) and a default rule source (or none).
3. Implement `ChapterAdapter<YourItem>` (13-ish bindFields; engine does
   ageDays/likes/facts).
4. In chapter parsing: compile via `CompiledRulesCache(variables)`,
   `specialize(seriesConstants)`, then `policy.evaluate(...)`.
5. Pick selection strategies (§5.1) and render titles; wire a rules
   `EditTextPreference` (validate on change, Toast compile errors) and a label
   template pref. Group them first in the screen under "Chapter policy".
