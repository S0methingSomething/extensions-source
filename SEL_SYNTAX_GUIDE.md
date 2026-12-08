# SelExpr Syntax Guide

**Companion to:** [CHAPTER_POLICY_SPEC.md](CHAPTER_POLICY_SPEC.md) — the full
design specification (engine internals, policy framework, extension
integrations, testing strategy, repo conventions). This file is the
self-contained language reference for rule programs evaluated by
`lib/selexpr` (`SelExpr.compile(source, variables)`).

Edited in lockstep with the engine; run the suites
(`./gradlew :lib:selexpr:test`) after any behavioral change.

---

## 1. The rule program

One **rule program** is a multi-line string. Statements are split on newlines,
but a statement may span several lines as long as its `()` and `[]` stay
balanced (quoted strings are skipped while balancing; trailing commas in array
literals and call arguments are allowed). Blank lines and comment-only lines
are ignored; `//` line comments and `/* ... */` block comments are stripped
first, strings protected, newlines preserved so line numbers in errors stay
correct (errors point at the **statement's first line**).

Toonkotsu and MangaDot can load this program from **Custom policy** text or **Policy links**
(one GitHub file/raw HTTPS URL per line). Linked files are concatenated in order
and compiled together before replacing the saved copy; refreshes are manual.
See [linked policy setup](CHAPTER_POLICY_SPEC.md#65-preferences-keys) for limits,
failure behavior, and the chapter-list settings that still apply outside syntax.
MangaDot keeps its blank default; Toonkotsu keeps its bundled default. The same
linked program can be used in both, but source-specific input availability and
selection settings still differ.

### 1. Line kinds

```
let <name> = <expr>                 bind a value for later lines (lazy, memoized)
candidate: <boolean expr>           ALL candidate lines must pass for an item to be evaluated at all
hide: <boolean expr>                ANY true hide line hides the item (unless a keep line matches)
keep: <boolean expr>                ANY true keep line overrides every hide line for the item
dedup: <boolean expr>               enables policy deduplication; items where true participate
dedupKey: <expr>                    grouping/slot key for deduplication (null/NaN leaves item unmerged)
dedupUnit: <expr>                   atomic cluster unit key within a dedup slot (null = single-item unit)
dedupSticky: <numeric expr>         sticky-group score margin across ascending slots (null/<=0 disables; optional dwell = N)
score: <numeric expr>               contributes to the item's score (multiple score lines add up)
unitScore: <numeric expr>           Pass-2 cluster score over unit/slot views (defaults to min item score)
tier(<points>): <boolean expr>      tier system: if true, item's tier score is <points>
veto(<points>): <boolean expr>      if true, subtracts <points> from the item's score
<points>: <boolean expr>            legacy weighted line == veto(<points>)
label '<Text>': <boolean expr>      if true, '<Text>' is collected as a matched label for the item
```

**Named rules:** every colon kind except `let` accepts an optional rule id
plus an optional quoted description before the `:`
(the text of a `label` line doubles as its rule name):

```
score('base') "starting points": 5      // parenthesized id + description
tier('elite', 2500) "elite tier": official
veto('slop', 300) "reason": partial     // id and weight inside the parens
hide('junk'): group == 'Junk'
candidate('has-pages'): pages != null
score 'Legacy': 5                       // bare quoted name (no description)
10 'Bonus': pages > 10                  // weighted lines take a bare name too
```

- The parenthesized form carries the id inside the parens — `kind('<id>')`
  for score/hide/candidate, and `tier('<id>', <points>)` or
  `tier(<points>, '<id>')` for tier/veto (the weight is required).
- A quoted string after the closing paren is the **description** — unless the
  id came from the legacy bare form, in which case the first string is the id
  and a second one is the description (`veto(300) 'id' "why": …`).
- Ids give rules an identity that `allow` (below) can target; ids,
  descriptions and weights surface in the `explain()` breakdown (see the main spec, Public API).
  Neither ids nor descriptions change matching semantics.

**`when` / `else when` / `else` blocks** gate groups of rules behind mutually
exclusive boolean conditions:

```
when <boolean expr> {
    score('fmt'): 5
    hide: partial

    when number == 235 {       // blocks nest
        veto(50): true
    }
} else when <boolean expr 2> {
    score('fmt'): 2
} else {
    score('fmt'): 0
}
```

- The body may contain any rule kind (`score`/`unitScore`/`tier`/`veto`/`hide`/
  `keep`/`dedup`/`dedupKey`/`dedupUnit`/`dedupSticky`/`candidate`/`label`,
  weighted and bare rules, `let`, nested `when`, `allow`).
- An `else when cond { ... }` branch gates with `(!prev1 and !prev2 and cond)`,
  and `else { ... }` gates with `!(prev1 or prev2 ...)`.
- `let` bindings declared inside a block remain visible after it.
- The header expression must be boolean and may span lines (wrap in parens).
- A `{` inside a string literal never opens a block; a variable named `when`
  still parses as a normal rule (`when == 5` works).

**`allow` exceptions** locally suppress a named rule:

```
hide 'Stale': ageDays > 90
label 'Official': official

when hasGroup(group, 'Fool’s Cover') {
    allow 'Stale': true       // this series is exempt from the 'Stale' hide
}
```

- `allow '<ruleId>': <boolean expr>` — when the condition is true, the named
  rule contributes nothing for the item (hidden→false, label not collected,
  score/tier/veto → 0). Global unnamed rules are never affected.
- Targets may be declared later in the file (forward references are fine).
- Every target must exist: `line N: allow references unknown rule 'X'`.
- `allow` conditions compose with the `when` gates they sit inside.

Semantics of the numeric kinds:

- **score** lines are summed. A per-line `NaN` contribution counts as `0.0`
  and a final `NaN` total (from e.g. `+Inf + -Inf`) collapses to `0.0`; ±
  Infinity itself is preserved.
- **tier** lines: an item gets the highest tier among the tier lines whose
  condition is true. Tier scores replace (do not add to) each other — in the
  current policy semantics, tiers dominate the continuous score by design
  (gaps between tiers are larger than any continuous swing). Implementation:
  an item's effective score = its continuous score, and tier logic lives in
  how consumers compare.
- **veto/weighted** lines subtract their weight when their condition is true
  (weighted lines with negative points add).
- **candidate** lines gate evaluation: an item failing any candidate line is
  never scored/hidden/labeled (it is still returned in results, just outside
  the hidden/scored/labels maps).
- **keep** lines override `hide:`: when any `keep:` line evaluates to true, the
  item is never hidden (supports `when` gates, rule ids, and `allow`).
- **dedup** / **dedupKey** / **dedupUnit** / **dedupSticky** lines control policy-driven deduplication:
  - Any `dedup:` or `dedupKey:` line turns on policy deduplication.
  - Items where `dedup:` is true (or where `dedupKey:` is non-null when no
    `dedup:` rule exists) are grouped into slots by `dedupKey:` (falling back to
    the extension's default chapter key when no `dedupKey:` rule is declared).
  - **`dedupUnit:`** optionally groups items inside the same slot into atomic
    multi-part units (for example `frac(number) > 0 ? group : null`). When a
    unit wins its slot (ranked by weakest-link/min item score, then extension
    tie-breakers), **all** parts in that unit survive and all competing units in
    the slot are dropped.
  - **`dedupSticky:`** (`dedupSticky:` or `dedupSticky(dwell = N):`, default
    `dwell = 2`) specifies a non-negative score margin; walking slots in
    ascending `(volume, chapter)` order, if the active group offers an un-hidden
    unit within `min(topMargin, activeMargin)` points of the slot's
    highest-scoring unit, it stays active. Switching away from an existing
    non-generic active group (excluding `"Unknown"`, `"Anonymous"`, `"No Group"`,
    `"None"`, `"N/A"`) requires `dwell` consecutive gap/defeat slots, so 1-slot
    gaps or spikes cannot hijack the active group.
  - **`unitScore:`** evaluates in Pass 2 per `(slot, dedupUnit)` cluster with
    both `unit` and `slot` views visible (`u.score` accesses Pass-1 scores). When
    absent, a unit's score defaults to `min(score)` across its parts.
  - Multiple `dedupKey:`, `dedupUnit:`, `dedupSticky:`, or `unitScore:` rules
    evaluate in declaration order: the **last** active rule (whose `when` gates
    hold and no
    declaration order: the **last** active rule (whose `when` gates hold and no
    `allow` suppresses it) wins, so `when` blocks can override defaults or
    return `null` to disable merging/clustering/stickiness for specific items.
- **label** lines: all matching labels are collected **in declaration order**.

A program with no `score`/`hide`/`keep`/`dedup`/`dedupKey`/`dedupUnit`/`dedupSticky`/`candidate`/`let` lines throws
`"No rules found"`. There is no "else"; absence of rules means default behavior.

### 2. Lexical rules

- **Numbers:** decimal literals, optional `_` digit separators (`1_000_000`),
  optional exponent suffix (`1.5e3`).
- **Strings:** single `'…'` or double `"…"` quoted; backslash escapes.
- **Regex literals:** passed as strings to `matches()`, written
  `'/pattern/flags'` — the *last* `/` separates flags; flags may contain any of
  `i` (ignore case), `s` (dot-matches-all), `m` (multiline), `x` (comments).
  Invalid flags → error `"Invalid regex flags"`; bad pattern → `"Invalid regex"`.
- **Comments:** `// …` to end of line, `/* … */` spanning lines. Both are
  inert (they are NOT the legacy mechanism; the compiler *rejects* the old
  `/* hide */` prefix form with a clear error).
- **Identifiers:** `[a-zA-Z_][a-zA-Z0-9_]*`. Built-in function names
  (§5) cannot be shadowed by `let`.
- **Line wrapping:** a statement continues across newlines while its `()`/`[]`
  (and `when`-block braces) are unbalanced; strings are ignored while scanning.
  Array literals and call arguments accept trailing commas.

### 3. Operators (by precedence, tightest first)

```
( )  [ ]                       grouping / array literal [a, b, c]
!  unary -                     not, negation
*  /                           arithmetic ('/' by zero → 0.0)
+  -                           arithmetic
<  <=  >  >=                   comparisons (null/NaN-aware)
== !=                          equality (valuesEqual: null==null true; NaN==NaN false)
in                             membership: x in list-or-string (case-insensitive contains)
and  &&                        logical and (short-circuit)
or  ||                         logical or (short-circuit)
?:                             ternary  condition ? then : else
??                             null/NaN coalescing (lazy right side)
=                              only inside let lines
```

**Truthiness (`isTruthy`):** `true`; non-null non-empty values per `valuesEqual`
semantics; **`NaN` and `null` are falsy**; numbers: non-zero truthy.

**Null & NaN rules:**
- `??` returns the left side unless it is `null` or `NaN`.
- Comparisons with `null`: `x != null` works; ordering comparisons (`<`, `<=`,
  `>`, `>=`) with **`null` or `NaN` on either side are `false`** rather than
  throwing or coercing. `==`/`!=` are unchanged (`null == null` is true).
- `a / b` with `b == 0` yields `0.0` (no exception, no Infinity).
- Arithmetic with `null` yields `null` (propagates through `??`).

**Arrays:** `[a, b, c]` literals; used with `in` and passed to functions.

### 4. Variables and typing

- Variables are declared to the compiler as `Map<String, VariableType>` where
  `enum class VariableType { UNKNOWN, BOOLEAN, NUMBER, STRING, LIST }` (a
  `LIST` variable binds a `List<String>` usable by matcher functions and `in`),
  or as a plain `Set<String>` (untyped).
- Referencing an unknown variable → compile error
  `"line N: Unknown variable 'name'"`.
- Type checking: `hide:`/`candidate:`/`tier:`/`veto:`/`label:`/`?:`-condition
  must be **Boolean**; `score:` must be **Numeric**. Error shapes:
  - `"Expected a Boolean expression, but found a numeric expression; use 'score:' for numeric values"`
  - `"Expected a Boolean expression"`
  - `"Expected a numeric expression, but found a Boolean expression"`
  Untyped (Set-declared) variables are checked loosely (runtime truthiness).
- **Bucket-derived variables** (bucket facts — see the main spec, “BucketIndex” section) may only be referenced if they appear in
  the known-variables argument passed to `compile` (opt-in). `candidate:` lines
  may **never** reference them (facts are computed after the candidate gate).

### 5. Built-in functions

| Function | Args | Result | Notes |
|---|---|---|---|
| `includes(haystack, needle, …)` | String or List<String>, 1+ strings-or-lists | Boolean | Case-insensitive contains. Needles may be string literals, array literals, or let-bound lists — list needles are flattened into the compile-time matcher. List haystack: true if any item contains any needle. Null haystack → false. |
| `hasWord(haystack, word, …)` | String or List<String>, 1+ strings-or-lists | Boolean | Word-level match: both sides normalized, haystack padded with spaces, needles normalized and padded; matches if padded needle appears. List needles flatten into the compile-time matcher; list haystack matches if any element matches. |
| `hasGroup(haystack, group, …)` | String or List<String>, 1+ strings-or-lists | Boolean | Deterministic group-name identity (no fuzzy matching): haystack split on collaboration separators (`&`, `/`, `,`, `+`, `×`, `\|`, `;`); each part and needle canonicalized (normalize → drop apostrophes → tokenize → strip trailing generic scan suffixes while >1 token → join → strip attached suffix if a non-empty prefix remains, e.g. `flamescans`→`flame`, `s2scans`→`s2`, `s2manga` stays). Literal needles precompute a canonical set at compile time (O(1) membership); list needles flatten too; list haystack matches if any element matches. |
| `hasCompact(haystack, needle, …)` | String or List<String>, 1+ strings-or-lists | Boolean | Punctuation/whitespace-collapsed substring match (e.g. `Yen-Press!` matches `'yenpress'`, `Long-Strip` matches `'longstrip'`). List needles flatten; list haystack matches if any element matches. |
| `matches(value, '/re/flags')` | String, String | Boolean | Regex `containsMatchIn`. Pattern precompiled at parse time. |
| `extract(value, '/re/flags')` | String, String | String? | Returns capture group 1 (or group 0 if no capturing group) of the first match, or `null` if unmatched/null. Pattern precompiled at parse time. |
| `extractNum(value, '/re/flags')` | String, String | Number? | Runs `extract` and parses finite number via `toNum` (e.g. `extractNum('Part 03', '/part\\s*(\\d+)/i')` → `3`). |
| `toNum(x)` | Any? | Number? | Parses trimmed string to finite `Double`, passes finite numbers through, returns `null` for `null`/`NaN`/`±Inf`/unparseable strings. |
| `norm(x)` | String? | String | Normalization (below). |
| `len(x)` | String, List, or Number? | Number | String character count, list size, or 0 for `null`/missing. |
| `empty(x)` | Any? | Boolean | `true` for `null`, blank strings (`trim().isEmpty()`), empty lists, or `NaN`. |
| `floor(x)` / `ceil(x)` / `round(x)` | Number | Number | Finite integer rounding (`null` if input is `null` or non-finite). |
| `frac(x)` | Number | Number | Exact unsigned decimal fractional part via `BigDecimal` (`frac(12.10)` → `0.1`, `frac(-12.25)` → `0.25`, `frac(12.0)` → `0.0`). Avoids binary float stringification drift. |
| `min(a, b, …)` / `max(a, b, …)` | 1+ numerics (or a list) | Number | NaN-skipping in interval analysis. |
| `abs(x)` | Number | Number | |
| `clamp(x, lo, hi)` | 3 numbers | Number | |
| `exp(x)` / `ln(x)` | Number | Number | `ln` of ≤0 → error-guarded (interval UNBOUNDED; eval yields natural log of positive input). |
| `sigmoid(x)` | Number | Number | `1 / (1 + exp(-x))`. |
| `sqrt(x)` | Number | Number | Null if x < 0 / null / NaN. |
| `pow(base, exp)` | 2 numbers | Number | Null if undefined (`0^-1`, negative base fractional exp) or result overflows to ±Inf. |
| `tanh(x)` | Number | Number | Saturates to ±1, never overflows. |
| `log1p(x)` | Number | Number | Null if x ≤ -1. |
| `log10(x)` | Number | Number | Null if x ≤ 0. |
| `softplus(x)` | Number | Number | Overflow-safe `max(x,0) + ln(1+e^-abs(x))`. |
| `between(x, lo, hi)` | 3 numbers | Boolean | Inclusive range check; false if any arg is null/NaN or `lo > hi`. |
| `coalesce(a, b, …)` | 1+ any | first non-null non-NaN | Lazy: later args not evaluated if earlier is non-null. |

### 5.1 Views and lambda aggregates

Rules can inspect collections of uploads using `view` expressions and lambda
aggregates (`u -> <expr>`):

- **Pass-1 views** (`hide:`, `keep:`, `score:`, `tier`, `veto`, `dedup:`, `dedupKey:`, `dedupUnit:`, `dedupSticky:`, `label`, `let`, `when`, `allow`; forbidden in `candidate:`):
  - `series` — all candidate-eligible uploads in the series
  - `bucket` — uploads in the current item's `(volumeScope, floor(number))` bucket
  - `sameNumber` — uploads sharing the current item's exact chapter number
  - `sameGroup` — uploads from the current item's normalized group across the series
  - `sameBucketGroup` — uploads from the current item's `(volumeScope, floor(number), group)` bucket
  - `bucketAt(n)` — uploads in the current volume scope at integer chapter `floor(n)` (e.g. `bucketAt(floor(number) - 1)`)
  - `window(keyExpr)` — dynamic partition of `series` keyed by `keyExpr` evaluated on each upload (O(N) partitioned once per rule)
- **Pass-2 views** (only allowed inside `unitScore:`):
  - `unit` — all uploads belonging to the candidate `(slot, dedupUnit)` cluster
  - `slot` — all un-hidden uploads competing in the current `dedupKey:` slot
  - Inside `unitScore:`, lambda items also expose `u.score` (their Pass-1 score).
- **Aggregates:**
  - `count(view)` / `count(view, u -> bool)`
  - `any(view, u -> bool)` / `all(view, u -> bool)`
  - `sum(view, u -> num)` / `avg(view, u -> num)` / `median(view, u -> num)` / `minOf(view, u -> num)` / `maxOf(view, u -> num)`
  - `distinctCount(view, u -> val)`
- Lambda parameters (`u -> u.pages`) are lexically scoped, statically type-checked against host variables, and may nest (`any(series, a -> ...)`). Parameterless aggregates over `series`/`bucket`/`sameNumber`/`sameGroup`/`sameBucketGroup` are automatically memoized per series/bucket/group.

**Finite-result guarantee:** all math builtins (`exp`, `ln`, `sigmoid`,
`sqrt`, `pow`, `tanh`, `log1p`, `log10`, `softplus`) return `null` instead of
`NaN`/`±Infinity` on any input outside their domain or any non-finite result,
so `??`/`coalesce` can always recover. `exp(1000)` → `null`, `ln(-1)` → `null`,
`sigmoid(+Inf)` → `1`.

**`normalize(x)` (used by `norm`, `hasWord`, `hasGroup`):** NFKD decompose →
strip Latin combining marks (non-Latin marks kept, so Japanese dakuten/handakuten
survive) → fold non-decomposing Latin letters (`ß`→`ss`, `æ`→`ae`, `œ`→`oe`,
`ø`→`o`, `ł`→`l`, `ı`→`i`) and curly quotes/apostrophes to ASCII `'` → lowercase
with `Locale.ROOT` → collapse separators to single spaces (whitespace, `_`, `.`,
and all Unicode **format** (`\p{Cf}`) and **dash punctuation** (`\p{Pd}`)
characters) → recompose to **NFC** (Hangul jamo and Japanese voiced marks end up
canonical again) → trim. Result is **LRU-cached** (max 256 entries, pure
function). `wordCorpus(x)` renders the normalized text as a space-separated
token sequence (every non-token character becomes a space); compiled `hasWord`
matchers index this form so punctuation like `[Asura]` or `Asura/Flame` yields
the same token boundaries as runtime matching.

### 6. Errors

All compile errors are `SelExprException` (public, declared in `SelExpr.kt`,
carries the optional `cause`) with a `line N: ` prefix where relevant
(unknown variable, syntax, arity, type). `N` is the **first line of the
statement** (multi-line statements report their start line; line numbers inside
`when` bodies stay absolute). Expression nesting beyond **256** levels
→ `"Rule expression nesting depth is too deep"` (a `StackOverflowError` is
caught and rethrown as this). Arity errors are per-function and descriptive,
e.g. `"includes() needs a haystack and at least one needle"`. An `allow`
targeting an undeclared rule → `"line N: allow references unknown rule 'X'"`.
Extension preference listeners that validate user rules catch
`SelExprException` specifically and surface `message` in a toast.

## 7. Per-extension variables (porting rules)

The engine is shared; each extension declares which variables exist. A rule
written for one extension references the other's variables only if they are
declared below — otherwise compile fails with
`Unknown variable 'name' or forward let binding`.

| Variable | Toonkotsu | MangaDot (mangadotnet) |
| --- | --- | --- |
| `group` / `scanlator` | `" · "`-joined primary-upload group names; null for alternates | `group` and `scanlator` both bind the `" & "`-joined co-uploader string (`hasGroup` splits on `&`; UI display uses `" • "`) |
| `chapter` | chapter label text | formatted chapter/volume name (`displayName`) |
| `slug` | **always null** | **always null** |
| `number`, `ageDays`, `title` | yes | yes (`number` is `null` on volumes) |
| `source` | **always null** | per-upload `source` string from the API |
| `volume` | upload volume number | upload volume number (also drives per-volume bucketing) |
| `pages` | primary-upload page count; null for alternates during selection | API `pageCount` on chapters (`null` on volumes) |
| `partial` | **always false** (site no longer supplies the flag) | **always false** |
| `isAlt` | alt-upload flag | **always false** (no alt system) |
| `isVolume` | **always false** | `true` for API volume entries, `false` for chapters |
| `size`, `width` | **always null** | **always null** (API does not provide them) |
| `likes` | like count (fetched when referenced) | **always null** (no likes API) |
| `groupRank` | rank of the group in *Preferred groups* | 0-based rank in *Preferred scanlators* (exact case-insensitive match against each group or full display string) |
| `sourceRank`, `preferredSources` | **always null** / **empty list** | **always null** / **empty list** |
| `preferredGroups` | *Preferred groups* list | **same list as `preferredScanlators`** |
| `preferredScanlators` | same list as `preferredGroups` | *Preferred scanlators* list (defaults to official publishers) |
| `genres`, `status` | series scoring constants | typed `List<String>` (`genres` + sorted tags) and `"ongoing"`/`"completed"`/`"hiatus"`/`"cancelled"` (or `null`) |
| `type`, `year`, `originalLanguage`, `seriesSlug` | `type`/`originalLanguage` null; year when available; `seriesSlug` is the new opaque manga ID | from series metadata (`"Manga"`/`"Manhwa"`/`"Manhua"`/`"OEL"`/`"One Shot"`, `year`, `"ja"`/`"ko"`/`"zh"`/`"en"`, slug; `null` when absent) |
| Bucket facts (`isDecimal`, `parts`, `bucketParts`, `fullExists`, `fullSameGroup`, `fullExistsAnyVolume`, `fullPages`, `fullSameGroupPages`, `sameGroupIntegerPages`, `decimalPagesSum`, `bucketDecimalPagesSum`, `isCleanBody`, `isBucketCleanBody`, `hasVolumeCollision`, `sameNumberCount`, `sameNumberGroups`, `hasPrevChapter`, `hasNextChapter`) | yes | yes (collision-aware volume scoping + per-group bucketing) |
| Series baselines (`seriesChapterCount`, `seriesMedianPages`, `seriesMedianWidth`, `seriesMedianMbPerPage`, `groupChapters`) | available facts only; `seriesMedianWidth`/`seriesMedianMbPerPage` null | `seriesChapterCount`, `seriesMedianPages`, `groupChapters` populated (`seriesMedianWidth`, `seriesMedianMbPerPage` `null`) |

**Porting notes:**

- **Toonkotsu 1.6.25 site rewrite:** saved rules are not automatically migrated.
  Null-guard `source`, `slug`, `size`, `width`, `type`, `originalLanguage`,
  and `sourceRank`. Prefer group-name checks where possible; `partial == false`
  no longer proves an upload is complete. Replace old `seriesSlug` comparisons
  with the new manga IDs or title checks (including old-slug-specific default
  exceptions). Alternate IDs are included only in All versions mode; their
  group, date/`ageDays`, and page count are unknown during selection, even
  though they can still be opened. Size-based copy filtering was removed.
  See [Toonkotsu integration](CHAPTER_POLICY_SPEC.md#6-toonkotsu-integration)
  for the updated flow and validation limits.
- Every MangaDot-side stub (`slug`, `size`, `width`, `likes`, `sourceRank`,
  `partial`, `isAlt`, …) binds a typed `null`, `false`, or `emptyList()`.
  Rules must **null-guard** them (`size != null and size > 0`, `likes ?? 0`) —
  a well-guarded toonkotsu rule degrades gracefully: the BPP/size quality
  pipeline falls back to trait priors and the likes score contributes 0.
- `group` and `scanlator` both bind `" & "`-joined co-uploader group names
  (matching `hasGroup()` collaboration separators; `SChapter.scanlator` displays
  `" • "`).
- `preferredGroups` on MangaDot is fed from the *Preferred scanlators*
  preference, so `groupRank`-, `preferredGroups`-, `genres` (`List<String>`)-,
  `type`-, `year`-, `originalLanguage`-, `status`-, and `seriesSlug`-driven
  rules port unchanged; `preferredSources` is `emptyList()` and `sourceRank` is
  `null`.
- MangaDot evaluates `ChapterPolicy` (`hide:`, `keep:`, `dedup:`, `dedupKey:`,
  `candidate:`, `label`) directly from the rule box — there is no separate
  deduplication toggle. When `dedup:` / `dedupKey:` is present, matching
  chapters (including Chapter `0` / `0.x`) pick a winner by rule score
  descending then `groupRank` ascending (breaking ties only among top-scoring
  uploads); volumes stay unmerged unless assigned an explicit `dedupKey:`.
  Toonkotsu keeps its three chapter-list modes when neither `dedup:` nor
  `dedupKey:` is declared, and hands deduplication to the policy when either is
  present.

