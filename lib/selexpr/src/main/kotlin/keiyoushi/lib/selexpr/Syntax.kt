package keiyoushi.lib.selexpr

import kotlin.math.floor

internal object Syntax {
    private const val MAX_EXPRESSION_DEPTH = 256
    private const val BLANK_NAME_MESSAGE = "Rule name must not be blank"
    private const val KW_DEDUP_KEY = "dedupKey"
    private const val KW_WHEN = "when"
    private const val KW_ELSE = "else"
    private const val AGG_COUNT = "count"

    internal enum class TokenType {
        NUMBER,
        STRING,
        IDENTIFIER,
        OPERATOR,
    }

    internal class Token(
        val type: TokenType,
        val text: String,
        val number: Double = 0.0,
    )

    internal class Compiler(private val knownVariables: Map<String, VariableType>) {
        private val effectiveKnownVariableTypes: Map<String, VariableType?> =
            knownVariables + BUCKET_DERIVED_VARIABLES.associateWith { null }
        private val effectiveKnownVariables = effectiveKnownVariableTypes.keys
        private val factory = NodeFactory()
        private val bindings = mutableListOf<BindingNode>()
        private val bindingNodes = mutableMapOf<String, BindingNode>()
        private val bindingTypes = mutableMapOf<String, ValueType>()
        private val pendingScores = mutableListOf<PendingScore>()
        private val pendingHides = mutableListOf<PendingHide>()
        private val pendingKeeps = mutableListOf<PendingHide>()
        private val pendingDedups = mutableListOf<PendingHide>()
        private val pendingDedupKeys = mutableListOf<PendingHide>()
        private val pendingDedupUnits = mutableListOf<PendingHide>()
        private val pendingDedupStickies = mutableListOf<PendingHide>()
        private val pendingUnitScores = mutableListOf<PendingHide>()
        private val pendingCandidates = mutableListOf<PendingCandidate>()
        private val pendingLabels = mutableListOf<PendingLabel>()
        private val allowEntries = mutableListOf<PendingAllow>()

        fun compile(source: String): Program {
            processStatements(splitStatements(stripComments(source), 1), emptyList())
            if (allowEntries.isNotEmpty()) {
                val knownNames = buildSet {
                    pendingScores.forEach { it.name?.let(::add) }
                    pendingHides.forEach { it.name?.let(::add) }
                    pendingKeeps.forEach { it.name?.let(::add) }
                    pendingDedups.forEach { it.name?.let(::add) }
                    pendingDedupKeys.forEach { it.name?.let(::add) }
                    pendingDedupUnits.forEach { it.name?.let(::add) }
                    pendingDedupStickies.forEach { it.name?.let(::add) }
                    pendingUnitScores.forEach { it.name?.let(::add) }
                    pendingCandidates.forEach { it.name?.let(::add) }
                    pendingLabels.forEach { add(it.label) }
                }
                allowEntries.firstOrNull { it.target !in knownNames }?.let { entry ->
                    throw SelExprException(at(entry.lineNumber, "allow references unknown rule '${entry.target}'"))
                }
            }
            val scoreRules = pendingScores.map { pending ->
                val expression = if (pending.kind == ScoreRuleKind.EXACT) {
                    gatedScore(pending.name, pending.gates, pending.expression)
                } else {
                    gatedBoolean(pending.name, pending.gates, pending.expression)
                }
                ScoreRule(expression, pending.weight, pending.kind, pending.name, pending.description, pending.expression)
            }
            val hideRules = pendingHides.map {
                HideRule(gatedBoolean(it.name, it.gates, it.expression), it.name, it.description, it.expression)
            }
            val keepRules = pendingKeeps.map {
                KeepRule(gatedBoolean(it.name, it.gates, it.expression), it.name, it.description, it.expression)
            }
            val dedupRules = pendingDedups.map {
                DedupRule(gatedBoolean(it.name, it.gates, it.expression), it.name, it.description, it.expression)
            }
            val dedupKeyRules = pendingDedupKeys.map(::toGatedRule)
            val dedupUnitRules = pendingDedupUnits.map(::toGatedRule)
            val dedupStickyRules = pendingDedupStickies.map(::toGatedRule)
            val unitScoreRules = pendingUnitScores.map(::toGatedRule)
            val candidateRules = pendingCandidates.map {
                CandidateRule(gatedBoolean(it.name, it.gates, it.expression), it.name, it.description, it.expression)
            }
            val labelRules = pendingLabels.map {
                LabelRule(it.label, gatedBoolean(it.label, it.gates, it.expression), it.expression)
            }
            val hasAnyRule = listOf(
                scoreRules,
                hideRules,
                keepRules,
                dedupRules,
                dedupKeyRules,
                dedupUnitRules,
                dedupStickyRules,
                unitScoreRules,
                candidateRules,
                bindings,
            ).any { it.isNotEmpty() }
            if (!hasAnyRule) {
                throw SelExprException("No rules found")
            }
            val variables = buildSet {
                scoreRules.forEach { addAll(it.expression.hostVariables) }
                hideRules.forEach { addAll(it.expression.hostVariables) }
                keepRules.forEach { addAll(it.expression.hostVariables) }
                dedupRules.forEach { addAll(it.expression.hostVariables) }
                (dedupKeyRules + dedupUnitRules + dedupStickyRules + unitScoreRules).forEach {
                    it.gate?.let { gate -> addAll(gate.hostVariables) }
                    addAll(it.expression.hostVariables)
                }
                candidateRules.forEach { addAll(it.expression.hostVariables) }
                labelRules.forEach { addAll(it.expression.hostVariables) }
            }
            factory.finishMatchers()
            return Program(
                factory = factory,
                bindings = bindings,
                scoreRules = scoreRules,
                hideRules = hideRules,
                candidateRules = candidateRules,
                labelRules = labelRules,
                variables = variables,
                directives = PolicyDirectives(
                    keepRules = keepRules,
                    dedupRules = dedupRules,
                    dedupKeyRules = dedupKeyRules,
                    dedupUnitRules = dedupUnitRules,
                    dedupStickyRules = dedupStickyRules,
                    unitScoreRules = unitScoreRules,
                ),
            )
        }

        private fun toGatedRule(pending: PendingHide): DedupKeyRule {
            val allow = anyAllow(pending.name)
            val gateParts = if (allow == null) pending.gates else pending.gates + factory.unary("!", allow)
            val gate = if (gateParts.isEmpty()) null else gateParts.reduce { l, r -> factory.binary("and", l, r) }
            return DedupKeyRule(gate, pending.expression, pending.name, pending.description, pending.expression, pending.dwell)
        }

        /** allow '<id>' conditions that suppress a named rule, when-gated at registration. */
        private fun anyAllow(name: String?): ExprNode? {
            if (name == null) return null
            val conditions = allowEntries.filter { it.target == name }.map { it.condition }
            if (conditions.isEmpty()) return null
            return conditions.reduce { left, right -> factory.binary("or", left, right) }
        }

        /** Boolean rules apply only when every enclosing when-gate holds and no allow suppresses them. */
        private fun gatedBoolean(name: String?, gates: List<ExprNode>, expression: ExprNode): ExprNode {
            var final = expression
            anyAllow(name)?.let { allow -> final = factory.binary("and", final, factory.unary("!", allow)) }
            gates.forEach { gate -> final = factory.binary("and", gate, final) }
            return final
        }

        /** Exact score rules contribute nothing while a when-gate fails or an allow suppresses them. */
        private fun gatedScore(name: String?, gates: List<ExprNode>, expression: ExprNode): ExprNode {
            var final = expression
            anyAllow(name)?.let { allow -> final = factory.ternary(allow, factory.literal(0.0), final) }
            gates.forEach { gate -> final = factory.ternary(gate, final, factory.literal(0.0)) }
            return final
        }

        private fun processStatements(statements: List<Pair<Int, String>>, whenGates: List<ExprNode>) {
            var priorMiss: ExprNode? = null
            for ((lineNumber, statement) in statements) {
                val trimmed = statement.trimStart()
                priorMiss = when {
                    startsWithKeyword(trimmed, KW_WHEN) -> {
                        val (handled, nextMiss) = parseWhenChain(lineNumber, statement, whenGates, null)
                        if (!handled) {
                            parseRule(lineNumber, statement, whenGates)
                            null
                        } else {
                            nextMiss
                        }
                    }
                    startsWithKeyword(trimmed, KW_ELSE) -> {
                        if (priorMiss == null) {
                            throw SelExprException(at(lineNumber, "'else' without a preceding 'when' block"))
                        }
                        parseWhenChain(lineNumber, statement, whenGates, priorMiss).second
                    }
                    else -> {
                        parseRule(lineNumber, statement, whenGates)
                        null
                    }
                }
            }
        }

        private fun startsWithKeyword(trimmed: String, word: String): Boolean {
            if (!trimmed.startsWith(word)) return false
            val next = trimmed.getOrNull(word.length) ?: return false
            return !next.isLetterOrDigit() && next != '_'
        }

        /**
         * Parses `when <booleanExpr> { <rules> }` with optional `else when` and
         * `else` branches. Returns `(handled, remainingMissGate)`.
         */
        private fun parseWhenChain(
            lineNumber: Int,
            text: String,
            whenGates: List<ExprNode>,
            initialMiss: ExprNode?,
        ): Pair<Boolean, ExprNode?> {
            var offset = 0
            var line = lineNumber
            var missGate = initialMiss
            var hasElse = false
            while (offset < text.length) {
                val slice = text.substring(offset)
                val ws = slice.length - slice.trimStart().length
                line += slice.substring(0, ws).count { it == '\n' }
                offset += ws
                if (offset >= text.length) break
                if (hasElse) throw SelExprException(at(line, "Unexpected tokens after the 'else' block"))
                var chunk = text.substring(offset)
                val branchIsElse = missGate != null
                if (branchIsElse) {
                    if (!startsWithKeyword(chunk, KW_ELSE)) {
                        throw SelExprException(at(line, "Unexpected tokens after the 'when' block"))
                    }
                    offset += KW_ELSE.length
                    val afterElse = text.substring(offset)
                    val elseWs = afterElse.length - afterElse.trimStart().length
                    line += afterElse.substring(0, elseWs).count { it == '\n' }
                    offset += elseWs
                    chunk = text.substring(offset)
                }
                val bodyBounds = findWhenBody(chunk) ?: if (!branchIsElse && offset == ws) {
                    return false to null
                } else {
                    throw SelExprException(at(line, "Expected '{' for block"))
                }
                val (open, close) = bodyBounds
                val header = chunk.substring(0, open)
                val branchGate: ExprNode
                if (!branchIsElse || startsWithKeyword(header, KW_WHEN)) {
                    val tokens = Lexer(header, line).lex()
                    val first = tokens.firstOrNull()
                    if (first?.type != TokenType.IDENTIFIER || first.text != KW_WHEN) {
                        throw SelExprException(at(line, "Expected 'when <condition>'"))
                    }
                    val parser = Parser(factory, tokens, 1, line, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
                    val condition = parser.parseExpression()
                    parser.expectEnd()
                    requireBoolean(condition, line)
                    rejectUnavailableBucketVariables(condition, line)
                    rejectClusterViews(condition, line)
                    branchGate = if (missGate == null) condition else factory.binary("and", missGate, condition)
                    val negated = factory.unary("!", condition)
                    missGate = if (missGate == null) negated else factory.binary("and", missGate, negated)
                } else {
                    if (header.isNotBlank()) throw SelExprException(at(line, "Expected '{' after 'else'"))
                    branchGate = requireNotNull(missGate)
                    missGate = null
                    hasElse = true
                }
                val bodyLine = line + chunk.substring(0, open + 1).count { it == '\n' }
                processStatements(splitStatements(chunk.substring(open + 1, close), bodyLine), whenGates + branchGate)
                line += chunk.substring(0, close + 1).count { it == '\n' }
                offset += close + 1
            }
            return true to if (hasElse) null else missGate
        }

        private fun parseRule(lineNumber: Int, text: String, whenGates: List<ExprNode>) {
            val tokens = Lexer(text, lineNumber).lex()
            if (tokens.isEmpty()) return

            val first = tokens.first()
            if (first.type == TokenType.IDENTIFIER && first.text in KEYWORD_RULES) {
                parseKeywordRule(first.text, tokens, lineNumber, whenGates)
                return
            }
            parseBareOrWeightedRule(lineNumber, tokens, whenGates)
        }

        private fun parseKeywordRule(keyword: String, tokens: List<Token>, lineNumber: Int, whenGates: List<ExprNode>) {
            when (keyword) {
                "let" -> parseLet(tokens, lineNumber)
                "allow" -> parseAllow(tokens, lineNumber, whenGates)
                "hide", "keep", "dedup" -> {
                    val rule = parseColonRule(tokens, lineNumber)
                    requireBoolean(rule.expression, lineNumber)
                    rejectUnavailableBucketVariables(rule.expression, lineNumber)
                    rejectClusterViews(rule.expression, lineNumber)
                    val target = when (keyword) {
                        "hide" -> pendingHides
                        "keep" -> pendingKeeps
                        else -> pendingDedups
                    }
                    target += PendingHide(rule.expression, rule.id, rule.description, whenGates)
                }
                KW_DEDUP_KEY, "dedupUnit" -> {
                    val rule = parseColonRule(tokens, lineNumber)
                    if (rule.expression.type == ValueType.BOOLEAN) {
                        throw SelExprException(
                            at(lineNumber, "Expected a key expression, but found a Boolean expression; use 'dedup:' for Boolean selection"),
                        )
                    }
                    rejectUnavailableBucketVariables(rule.expression, lineNumber)
                    rejectClusterViews(rule.expression, lineNumber)
                    val target = if (keyword == KW_DEDUP_KEY) pendingDedupKeys else pendingDedupUnits
                    target += PendingHide(rule.expression, rule.id, rule.description, whenGates)
                }
                "dedupSticky" -> {
                    val rule = parseColonRule(tokens, lineNumber, allowDwell = true)
                    requireNumeric(rule.expression, lineNumber)
                    rejectUnavailableBucketVariables(rule.expression, lineNumber)
                    rejectClusterViews(rule.expression, lineNumber)
                    pendingDedupStickies += PendingHide(rule.expression, rule.id, rule.description, whenGates, rule.dwell)
                }
                "unitScore" -> {
                    val rule = parseColonRule(tokens, lineNumber)
                    requireNumeric(rule.expression, lineNumber)
                    rejectUnavailableBucketVariables(rule.expression, lineNumber)
                    pendingUnitScores += PendingHide(rule.expression, rule.id, rule.description, whenGates)
                }
                "candidate" -> {
                    val rule = parseColonRule(tokens, lineNumber)
                    requireBoolean(rule.expression, lineNumber)
                    val bucketDependency = rule.expression.hostVariables
                        .intersect(BUCKET_DERIVED_VARIABLES)
                        .sorted()
                        .firstOrNull()
                    if (bucketDependency != null) {
                        throw SelExprException(
                            at(lineNumber, "candidate rules cannot depend on bucket-derived variable '$bucketDependency'"),
                        )
                    }
                    if (rule.expression.nodeMeta().usesViews) {
                        throw SelExprException(at(lineNumber, "candidate rules cannot depend on views or aggregates"))
                    }
                    pendingCandidates += PendingCandidate(rule.expression, rule.id, rule.description, whenGates)
                }
                "score" -> {
                    val rule = parseColonRule(tokens, lineNumber)
                    requireNumeric(rule.expression, lineNumber)
                    rejectUnavailableBucketVariables(rule.expression, lineNumber)
                    rejectClusterViews(rule.expression, lineNumber)
                    pendingScores += PendingScore(rule.expression, null, ScoreRuleKind.EXACT, rule.id, rule.description, whenGates)
                }
                "tier", "veto" -> parseTierOrVeto(keyword, tokens, lineNumber, whenGates)
                "label" -> parseLabelRule(tokens, lineNumber, whenGates)
            }
        }

        private fun parseBareOrWeightedRule(lineNumber: Int, tokens: List<Token>, whenGates: List<ExprNode>) {
            val weighted = parseWeightedPrefix(tokens, lineNumber)
            if (weighted != null) {
                val parser = Parser(factory, tokens, weighted.nextIndex, lineNumber, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
                val expression = parser.parseExpression()
                parser.expectEnd()
                requireBoolean(expression, lineNumber)
                rejectUnavailableBucketVariables(expression, lineNumber)
                rejectClusterViews(expression, lineNumber)
                pendingScores += PendingScore(expression, weighted.weight, ScoreRuleKind.FIXED, weighted.name, null, whenGates)
                return
            }

            val parser = Parser(factory, tokens, 0, lineNumber, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
            val expression = parser.parseExpression()
            parser.expectEnd()
            if (expression.type == ValueType.NUMBER) {
                throw SelExprException(at(lineNumber, "Numeric expressions require the 'score:' directive"))
            }
            requireBoolean(expression, lineNumber)
            rejectUnavailableBucketVariables(expression, lineNumber)
            rejectClusterViews(expression, lineNumber)
            pendingScores += PendingScore(expression, 1.0, ScoreRuleKind.FIXED, null, null, whenGates)
        }

        private class ColonRule(val id: String?, val description: String?, val expression: ExprNode, val dwell: Int? = null)

        private fun parseColonRule(tokens: List<Token>, lineNumber: Int, allowDwell: Boolean = false): ColonRule {
            var index = 1
            var id: String? = null
            var description: String? = null
            var dwell: Int? = null
            var colonConsumed = false
            val open = tokens.getOrNull(index)
            if (open?.type == TokenType.OPERATOR && open.text == "(") {
                index++
                while (true) {
                    val arg = tokens.getOrNull(index) ?: throw SelExprException(at(lineNumber, "Expected ')'"))
                    when {
                        arg.type == TokenType.STRING -> {
                            if (id != null) throw SelExprException(at(lineNumber, "Duplicate rule id in rule header"))
                            if (arg.text.isBlank()) throw SelExprException(at(lineNumber, BLANK_NAME_MESSAGE))
                            id = arg.text
                            index++
                        }
                        arg.type == TokenType.IDENTIFIER && arg.text == "dwell" -> {
                            if (!allowDwell) throw SelExprException(at(lineNumber, "'dwell' is only supported on 'dedupSticky'"))
                            if (dwell != null) throw SelExprException(at(lineNumber, "Duplicate 'dwell' parameter"))
                            val eq = tokens.getOrNull(index + 1)
                            if (eq?.type != TokenType.OPERATOR || eq.text != "=") {
                                throw SelExprException(at(lineNumber, "Expected '=' after 'dwell'"))
                            }
                            val numToken = tokens.getOrNull(index + 2)
                            val intVal = if (numToken?.type == TokenType.NUMBER) numToken.number else Double.NaN
                            if (!intVal.isFinite() || intVal < 1.0 || intVal != floor(intVal) || intVal > Int.MAX_VALUE) {
                                throw SelExprException(at(lineNumber, "'dwell' must be a positive integer >= 1"))
                            }
                            dwell = intVal.toInt()
                            index += 3
                        }
                        else -> {
                            val msg = if (allowDwell) {
                                "Expected a quoted rule id or 'dwell = N' inside '('"
                            } else {
                                "Expected a quoted rule id after '('"
                            }
                            throw SelExprException(at(lineNumber, msg))
                        }
                    }
                    val sep = tokens.getOrNull(index)
                    if (sep?.type == TokenType.OPERATOR && sep.text == ")") {
                        index++
                        break
                    }
                    if (!allowDwell) {
                        val ruleId = id.orEmpty()
                        throw SelExprException(at(lineNumber, "Expected ')' after the rule id '$ruleId'"))
                    }
                    if (sep?.type != TokenType.OPERATOR || sep.text != ",") {
                        throw SelExprException(at(lineNumber, "Expected ')' or ',' in rule header"))
                    }
                    index++
                }
                val descToken = tokens.getOrNull(index)
                if (descToken?.type == TokenType.STRING) {
                    description = descToken.text
                    index++
                }
            } else {
                val nameToken = tokens.getOrNull(index)
                val colon = tokens.getOrNull(index + 1)
                if (nameToken?.type == TokenType.STRING && colon?.type == TokenType.OPERATOR && colon.text == ":") {
                    if (nameToken.text.isBlank()) throw SelExprException(at(lineNumber, BLANK_NAME_MESSAGE))
                    id = nameToken.text
                    index += 2
                    colonConsumed = true
                }
            }
            val parser = Parser(factory, tokens, index, lineNumber, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
            if (!colonConsumed) parser.expectOperator(":")
            val expression = parser.parseExpression()
            parser.expectEnd()
            return ColonRule(id, description, expression, dwell)
        }

        private fun parseAllow(tokens: List<Token>, lineNumber: Int, whenGates: List<ExprNode>) {
            val nameToken = tokens.getOrNull(1)
            if (nameToken?.type != TokenType.STRING) {
                throw SelExprException(at(lineNumber, "Expected a quoted rule name after 'allow'"))
            }
            if (nameToken.text.isBlank()) {
                throw SelExprException(at(lineNumber, BLANK_NAME_MESSAGE))
            }
            val colon = tokens.getOrNull(2)
            if (colon?.type != TokenType.OPERATOR || colon.text != ":") {
                throw SelExprException(at(lineNumber, "Expected ':' after the rule name '${nameToken.text}'"))
            }
            val parser = Parser(factory, tokens, 3, lineNumber, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
            val expression = parser.parseExpression()
            parser.expectEnd()
            requireBoolean(expression, lineNumber)
            rejectUnavailableBucketVariables(expression, lineNumber)
            rejectClusterViews(expression, lineNumber)
            allowEntries += PendingAllow(nameToken.text, foldGates(expression, whenGates), lineNumber)
        }

        private fun parseLet(tokens: List<Token>, lineNumber: Int) {
            if (tokens.size < 4) throw SelExprException(at(lineNumber, "Expected 'let <name> = <expression>'"))
            val nameToken = tokens[1]
            if (nameToken.type != TokenType.IDENTIFIER) {
                throw SelExprException(at(lineNumber, "Expected a name after 'let'"))
            }
            val name = nameToken.text
            if (name in BUILT_INS) {
                throw SelExprException(at(lineNumber, "Cannot shadow the built-in '$name'"))
            }
            if (name in bindingNodes || name in effectiveKnownVariables) {
                throw SelExprException(at(lineNumber, "Binding '$name' is already defined"))
            }
            val equals = tokens[2]
            if (equals.type != TokenType.OPERATOR || equals.text != "=") {
                throw SelExprException(at(lineNumber, "Expected '=' after 'let $name'"))
            }
            val parser = Parser(factory, tokens, 3, lineNumber, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
            val expression = parser.parseExpression()
            parser.expectEnd()
            val binding = factory.binding(expression)
            bindings += binding
            bindingNodes[name] = binding
            bindingTypes[name] = expression.type
        }

        private fun foldGates(expression: ExprNode, whenGates: List<ExprNode>): ExprNode = whenGates.fold(expression) { current, gate -> factory.binary("and", gate, current) }

        private fun parseLabelRule(tokens: List<Token>, lineNumber: Int, whenGates: List<ExprNode>) {
            val nameToken = tokens.getOrNull(1)
            if (nameToken?.type != TokenType.STRING) {
                throw SelExprException(at(lineNumber, "Expected a quoted label after 'label'"))
            }
            val name = nameToken.text
            if (name.isBlank()) {
                throw SelExprException(at(lineNumber, "Label must not be blank"))
            }
            if (tokens.getOrNull(2)?.type != TokenType.OPERATOR || tokens[2].text != ":") {
                throw SelExprException(at(lineNumber, "Expected ':' after the label '$name'"))
            }
            val parser = Parser(factory, tokens, 3, lineNumber, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
            val expression = parser.parseExpression()
            parser.expectEnd()
            requireBoolean(expression, lineNumber)
            rejectUnavailableBucketVariables(expression, lineNumber)
            rejectClusterViews(expression, lineNumber)
            pendingLabels += PendingLabel(name, expression, whenGates)
        }

        private fun parseTierOrVeto(name: String, tokens: List<Token>, lineNumber: Int, whenGates: List<ExprNode>) {
            if (tokens.size < 5) throw SelExprException(at(lineNumber, "Expected '$name(<number>): <expression>'"))
            val open = tokens[1]
            if (open.type != TokenType.OPERATOR || open.text != "(") {
                throw SelExprException(at(lineNumber, "Expected '(' after '$name'"))
            }

            var index = 2
            var ruleId: String? = null
            var description: String? = null
            val amount: Double
            val first = tokens.getOrNull(index)
            if (first?.type == TokenType.STRING) {
                // tier('id', 2500): — id first, weight required.
                if (first.text.isBlank()) throw SelExprException(at(lineNumber, BLANK_NAME_MESSAGE))
                ruleId = first.text
                index++
                val comma = tokens.getOrNull(index)
                if (comma?.type != TokenType.OPERATOR || comma.text != ",") {
                    throw SelExprException(at(lineNumber, "'$name' needs a numeric weight after the rule id '${first.text}'"))
                }
                index++
                val (value, next) = parseWeightNumber(name, tokens, index, lineNumber)
                amount = value
                index = next
            } else {
                val (value, next) = parseWeightNumber(name, tokens, index, lineNumber)
                amount = value
                index = next
                // tier(2500, 'id'): — weight first, id second.
                val comma = tokens.getOrNull(index)
                if (comma?.type == TokenType.OPERATOR && comma.text == ",") {
                    index++
                    val idToken = tokens.getOrNull(index)
                    if (idToken?.type != TokenType.STRING) {
                        throw SelExprException(at(lineNumber, "Expected a quoted rule id after ','"))
                    }
                    if (idToken.text.isBlank()) throw SelExprException(at(lineNumber, BLANK_NAME_MESSAGE))
                    ruleId = idToken.text
                    index++
                }
            }
            if (name == "tier" && amount < 0.0) {
                throw SelExprException(at(lineNumber, "'tier' needs a non-negative number"))
            }

            val close = tokens.getOrNull(index)
            if (close?.type != TokenType.OPERATOR || close.text != ")") {
                throw SelExprException(at(lineNumber, "Expected ')' after '$name' amount"))
            }
            index++
            // Strings between ')' and ':' fill the optional rule id, then an
            // optional description. `veto(300) 'id':` stays the legacy id form;
            // when the id came from inside the parens the first string is the
            // description (`veto('id', 300) "reason": ...`).
            if (ruleId == null) {
                val nameToken = tokens.getOrNull(index)
                if (nameToken?.type == TokenType.STRING) {
                    if (nameToken.text.isBlank()) {
                        throw SelExprException(at(lineNumber, BLANK_NAME_MESSAGE))
                    }
                    ruleId = nameToken.text
                    index++
                }
            }
            val descToken = tokens.getOrNull(index)
            if (descToken?.type == TokenType.STRING) {
                description = descToken.text
                index++
            }
            val colon = tokens.getOrNull(index)
            if (colon?.type != TokenType.OPERATOR || colon.text != ":") {
                throw SelExprException(at(lineNumber, "Expected ':' after '$name' amount"))
            }
            index++

            val parser = Parser(factory, tokens, index, lineNumber, bindingNodes, bindingTypes, effectiveKnownVariables, effectiveKnownVariableTypes)
            val expression = parser.parseExpression()
            parser.expectEnd()
            requireBoolean(expression, lineNumber)
            rejectUnavailableBucketVariables(expression, lineNumber)
            rejectClusterViews(expression, lineNumber)
            val weight = if (name == "veto" && amount > 0.0) -amount else amount
            val kind = if (name == "veto") ScoreRuleKind.VETO else ScoreRuleKind.TIER
            pendingScores += PendingScore(expression, weight, kind, ruleId, description, whenGates)
        }

        private fun rejectUnavailableBucketVariables(expression: ExprNode, lineNumber: Int) {
            val dependency = expression.hostVariables
                .filter { it in BUCKET_DERIVED_VARIABLES && it !in knownVariables }
                .sorted()
                .firstOrNull()
            if (dependency != null) {
                throw SelExprException(at(lineNumber, "Unknown variable '$dependency'"))
            }
        }

        private fun rejectClusterViews(expression: ExprNode, lineNumber: Int) {
            if (expression.nodeMeta().usesClusterViews) {
                throw SelExprException(at(lineNumber, "'unit', 'slot', and 'u.score' are only available inside 'unitScore:' rules"))
            }
        }
    }

    internal fun at(lineNumber: Int, message: String): String = "line $lineNumber: $message"

    /** Parses an optional `-` sign followed by a finite number; returns the value and the next token index. */
    internal fun parseWeightNumber(name: String, tokens: List<Token>, index: Int, lineNumber: Int): Pair<Double, Int> {
        var cursor = index
        var sign = 1.0
        if (tokens.getOrNull(cursor)?.let { it.type == TokenType.OPERATOR && it.text == "-" } == true) {
            sign = -1.0
            cursor++
        }
        val number = tokens.getOrNull(cursor)
        if (number?.type != TokenType.NUMBER || !number.number.isFinite()) {
            throw SelExprException(at(lineNumber, "'$name' needs a finite number"))
        }
        return sign * number.number to cursor + 1
    }

    internal fun parseWeightedPrefix(tokens: List<Token>, lineNumber: Int): WeightedPrefix? {
        val first = tokens[0]
        return when {
            first.type == TokenType.NUMBER -> weightedPrefix(first.number, tokens, 1, lineNumber)
            first.type == TokenType.OPERATOR && first.text == "-" -> {
                val number = tokens.getOrNull(1)?.takeIf { it.type == TokenType.NUMBER }
                if (number == null) {
                    null
                } else {
                    weightedPrefix(-number.number, tokens, 2, lineNumber)
                }
            }
            else -> null
        }
    }

    // `12: expr` / `12 'Name': expr` with the weight already consumed.
    internal fun weightedPrefix(weight: Double, tokens: List<Token>, cursor: Int, lineNumber: Int): WeightedPrefix? {
        val next = tokens.getOrNull(cursor)
        val named = next?.type == TokenType.STRING && tokens.getOrNull(cursor + 1)?.text == ":"
        if (!named && next?.text != ":") return null
        val name = if (named) {
            val nameToken = requireNotNull(next)
            if (nameToken.text.isBlank()) throw SelExprException(at(lineNumber, BLANK_NAME_MESSAGE))
            nameToken.text
        } else {
            null
        }
        return WeightedPrefix(weight, cursor + if (named) 2 else 1, name)
    }

    internal fun requireBoolean(expression: ExprNode, lineNumber: Int) {
        when (expression.type) {
            ValueType.NUMBER -> throw SelExprException(at(lineNumber, "Expected a Boolean expression, but found a numeric expression; use 'score:' for numeric values"))
            ValueType.STRING, ValueType.LIST, ValueType.NULL -> {
                throw SelExprException(at(lineNumber, "Expected a Boolean expression"))
            }
            ValueType.BOOLEAN, ValueType.UNKNOWN -> Unit
        }
    }

    internal fun requireNumeric(expression: ExprNode, lineNumber: Int) {
        when (expression.type) {
            ValueType.BOOLEAN -> throw SelExprException(at(lineNumber, "Expected a numeric expression, but found a Boolean expression"))
            ValueType.STRING, ValueType.LIST, ValueType.NULL -> {
                throw SelExprException(at(lineNumber, "Expected a numeric expression"))
            }
            ValueType.NUMBER, ValueType.UNKNOWN -> Unit
        }
    }

    private class ColonRule(
        val id: String?,
        val description: String?,
        val expression: ExprNode,
        val dwell: Int? = null,
    )

    internal data class WeightedPrefix(val weight: Double, val nextIndex: Int, val name: String? = null)

    private class PendingScore(
        val expression: ExprNode,
        val weight: Double?,
        val kind: ScoreRuleKind,
        val name: String?,
        val description: String?,
        val gates: List<ExprNode>,
    )

    private class PendingHide(
        val expression: ExprNode,
        val name: String?,
        val description: String?,
        val gates: List<ExprNode>,
        val dwell: Int? = null,
    )

    private class PendingCandidate(
        val expression: ExprNode,
        val name: String?,
        val description: String?,
        val gates: List<ExprNode>,
    )

    private class PendingLabel(
        val label: String,
        val expression: ExprNode,
        val gates: List<ExprNode>,
    )

    private class PendingAllow(
        val target: String,
        val condition: ExprNode,
        val lineNumber: Int,
    )

    /**
     * Splits comment-stripped source into statements. A statement ends at a
     * newline only when every `(`/`[`/`{` opened inside it is closed again, so
     * expressions and `[...]` list literals can wrap lines while every existing
     * single-line rule keeps its exact meaning. Quoted strings never affect the
     * balance. Returns statements paired with their starting source line.
     */
    internal fun splitStatements(source: String, baseLine: Int): List<Pair<Int, String>> {
        val statements = mutableListOf<Pair<Int, String>>()
        var statementStart = baseLine
        var line = baseLine
        var depth = 0
        var index = 0

        buildString {
            fun endStatement() {
                if (isNotBlank()) statements += statementStart to toString()
                setLength(0)
                statementStart = line
            }

            while (index < source.length) {
                val character = source[index]
                when {
                    character == '\'' || character == '"' -> {
                        val quote = character
                        append(character)
                        index++
                        while (index < source.length) {
                            val stringCharacter = source[index]
                            append(stringCharacter)
                            index++
                            if (stringCharacter == '\\' && index < source.length) {
                                append(source[index])
                                index++
                            } else if (stringCharacter == quote) {
                                break
                            }
                        }
                    }
                    character == '\n' -> {
                        line++
                        append(character)
                        index++
                        if (depth == 0) endStatement()
                    }
                    character == '(' || character == '[' || character == '{' -> {
                        depth++
                        append(character)
                        index++
                    }
                    character == ')' || character == ']' || character == '}' -> {
                        depth--
                        append(character)
                        index++
                    }
                    else -> {
                        append(character)
                        index++
                    }
                }
            }
            if (isNotBlank()) statements += statementStart to toString()
        }
        return statements
    }

    /** Returns the index just past a quoted string starting at [start]. */
    internal fun skipString(text: String, start: Int): Int {
        val quote = text[start]
        var index = start + 1
        while (index < text.length) {
            val character = text[index]
            if (character == '\\' && index + 1 < text.length) {
                index += 2
            } else {
                index++
                if (character == quote) break
            }
        }
        return index
    }

    /**
     * Locates the top-level `{...}` of a `when` statement, ignoring quoted
     * strings and keeping parentheses/brackets from confusing the nesting.
     */
    internal fun findWhenBody(text: String): Pair<Int, Int>? {
        var index = 0
        var depth = 0
        var open = -1
        while (index < text.length) {
            val character = text[index]
            when {
                character == '\'' || character == '"' -> {
                    index = skipString(text, index)
                    continue
                }
                character == '{' && depth == 0 -> {
                    open = index
                    break
                }
                character == '(' || character == '[' -> depth++
                character == ')' || character == ']' -> depth--
            }
            index++
        }
        if (open < 0) return null

        var bodyDepth = 1
        var close = -1
        index = open + 1
        while (index < text.length) {
            val character = text[index]
            when {
                character == '\'' || character == '"' -> {
                    index = skipString(text, index)
                    continue
                }
                character == '(' || character == '[' || character == '{' -> bodyDepth++
                character == ')' || character == ']' || character == '}' -> {
                    bodyDepth--
                    if (bodyDepth == 0) {
                        close = index
                        break
                    }
                }
            }
            index++
        }
        if (close < 0) return null
        return open to close
    }

    private class Parser(
        private val factory: NodeFactory,
        private val tokens: List<Token>,
        private var index: Int,
        private val lineNumber: Int,
        private val bindings: Map<String, BindingNode>,
        private val bindingTypes: Map<String, ValueType>,
        private val knownVariables: Set<String>,
        private val knownVariableTypes: Map<String, VariableType?>,
    ) {
        private var expressionDepth = 0
        private val lambdaParams = mutableListOf<String>()

        fun parseExpression(): ExprNode = nested { parseTernary() }

        fun expectEnd() {
            if (index < tokens.size) throw SelExprException("line $lineNumber: Unexpected trailing tokens")
        }

        fun expectOperator(symbol: String) {
            val token = tokens.getOrNull(index)
            if (token?.type != TokenType.OPERATOR || token.text != symbol) {
                throw SelExprException("line $lineNumber: Expected '$symbol'")
            }
            index++
        }

        private fun parseTernary(): ExprNode {
            val condition = parseCoalesce()
            if (!matchOperator("?")) return condition
            val thenBranch = nested { parseTernary() }
            expectOperator(":")
            val elseBranch = nested { parseTernary() }
            return factory.ternary(condition, thenBranch, elseBranch)
        }

        private fun parseCoalesce(): ExprNode {
            var left = parseOr()
            if (matchOperator("??")) {
                left = factory.binary("??", left, nested { parseCoalesce() })
            }
            return left
        }

        private fun parseOr(): ExprNode {
            var left = parseAnd()
            while (true) {
                left = when {
                    matchKeyword("or") -> factory.binary("or", left, parseAnd())
                    matchOperator("||") -> factory.binary("or", left, parseAnd())
                    else -> return left
                }
            }
        }

        private fun parseAnd(): ExprNode {
            var left = parseNot()
            while (true) {
                left = when {
                    matchKeyword("and") -> factory.binary("and", left, parseNot())
                    matchOperator("&&") -> factory.binary("and", left, parseNot())
                    else -> return left
                }
            }
        }

        private fun parseNot(): ExprNode {
            if (matchKeyword("not") || matchOperator("!")) {
                return factory.unary("!", nested { parseNot() })
            }
            return parseComparison()
        }

        private fun parseComparison(): ExprNode {
            val left = parseAdditive()
            if (matchKeyword("in")) return factory.binary("in", left, parseAdditive())
            val operator = when {
                matchOperator("==") -> "=="
                matchOperator("!=") -> "!="
                matchOperator("<=") -> "<="
                matchOperator(">=") -> ">="
                matchOperator("<") -> "<"
                matchOperator(">") -> ">"
                else -> return left
            }
            return factory.binary(operator, left, parseAdditive())
        }

        private fun parseAdditive(): ExprNode {
            var left = parseMultiplicative()
            while (true) {
                left = when {
                    matchOperator("+") -> factory.binary("+", left, parseMultiplicative())
                    matchOperator("-") -> factory.binary("-", left, parseMultiplicative())
                    else -> return left
                }
            }
        }

        private fun parseMultiplicative(): ExprNode {
            var left = parseUnary()
            while (true) {
                left = when {
                    matchOperator("*") -> factory.binary("*", left, parseUnary())
                    matchOperator("/") -> factory.binary("/", left, parseUnary())
                    else -> return left
                }
            }
        }

        private fun parseUnary(): ExprNode {
            if (matchOperator("-")) return factory.unary("-", nested { parseUnary() })
            return parsePrimary()
        }

        private fun parsePrimary(): ExprNode {
            val token = peek() ?: throw SelExprException("line $lineNumber: Unexpected end of expression")
            return when (token.type) {
                TokenType.NUMBER -> {
                    next()
                    factory.literal(token.number)
                }
                TokenType.STRING -> {
                    next()
                    factory.literal(token.text)
                }
                TokenType.IDENTIFIER -> parseIdentifier()
                TokenType.OPERATOR -> when (token.text) {
                    "(" -> {
                        next()
                        val expression = nested { parseExpression() }
                        expectOperator(")")
                        expression
                    }
                    "[" -> parseArray()
                    else -> throw SelExprException("line $lineNumber: Unexpected token '${token.text}'")
                }
            }
        }

        private fun parseIdentifier(): ExprNode {
            val token = next()!!
            val lambdaDepth = lambdaParams.lastIndexOf(token.text)
            return when {
                token.text == "true" -> factory.literal(true)
                token.text == "false" -> factory.literal(false)
                token.text == "null" -> factory.literal(null)
                lambdaDepth >= 0 -> {
                    expectOperator(".")
                    val field = next()
                    if (field?.type != TokenType.IDENTIFIER) {
                        throw SelExprException("line $lineNumber: Expected field name after '${token.text}.'")
                    }
                    val fieldName = field.text
                    val fieldType = when {
                        fieldName == SCORE_PSEUDO_VAR -> ValueType.NUMBER
                        fieldName in knownVariables -> knownVariableTypes[fieldName].toValueType()
                        fieldName in BUCKET_DERIVED_VARIABLES -> {
                            throw SelExprException("line $lineNumber: Unknown variable '$fieldName'")
                        }
                        else -> throw SelExprException("line $lineNumber: Unknown field '$fieldName' on '${token.text}'")
                    }
                    factory.lambdaField(token.text, lambdaDepth, fieldName, fieldType)
                }
                token.text == "bucketAt" -> {
                    expectOperator("(")
                    val arg = nested { parseExpression() }
                    expectOperator(")")
                    if (arg.type != ValueType.NUMBER && arg.type != ValueType.UNKNOWN) {
                        throw SelExprException("line $lineNumber: bucketAt() requires a numeric chapter number")
                    }
                    factory.view(ViewKind.BUCKET_AT, arg)
                }
                token.text == "window" -> {
                    expectOperator("(")
                    val arg = nested { parseExpression() }
                    expectOperator(")")
                    val meta = arg.nodeMeta()
                    if (meta.usesViews) {
                        throw SelExprException("line $lineNumber: window() key expression cannot use views")
                    }
                    if (meta.lambdaMask != 0) {
                        throw SelExprException("line $lineNumber: window() key expression cannot reference lambda parameters")
                    }
                    factory.view(ViewKind.WINDOW, arg)
                }
                token.text in ZERO_ARG_VIEWS -> {
                    if (matchOperator("(")) {
                        throw SelExprException("line $lineNumber: View '${token.text}' does not take arguments")
                    }
                    val kind = when (token.text) {
                        "series" -> ViewKind.SERIES
                        "bucket" -> ViewKind.BUCKET
                        "sameNumber" -> ViewKind.SAME_NUMBER
                        "sameGroup" -> ViewKind.SAME_GROUP
                        "sameBucketGroup" -> ViewKind.SAME_BUCKET_GROUP
                        "unit" -> ViewKind.UNIT
                        else -> ViewKind.SLOT
                    }
                    factory.view(kind, null)
                }
                matchOperator("(") -> {
                    if (token.text in AGGREGATE_NAMES) parseAggregate(token.text) else parseCall(token.text)
                }
                else -> reference(token)
            }
        }

        private fun reference(token: Token): ExprNode {
            val binding = bindings[token.text]
            if (binding != null) return binding
            if (token.text in knownVariables) {
                return factory.variable(token.text, knownVariableTypes[token.text].toValueType())
            }
            if (token.text in BUILT_INS) {
                throw SelExprException("line $lineNumber: Built-in '${token.text}' must be called")
            }
            throw SelExprException("line $lineNumber: Unknown variable '${token.text}' or forward let binding")
        }

        private fun parseCall(name: String): ExprNode {
            val arguments = mutableListOf<ExprNode>()
            if (!matchOperator(")")) {
                while (true) {
                    arguments += nested { parseExpression() }
                    if (matchOperator(")")) break
                    expectOperator(",")
                    if (matchOperator(")")) break
                }
            }
            validateCall(name, arguments.size)
            if (name == MATCHES || name == EXTRACT || name == EXTRACT_NUM) {
                val pattern = arguments.getOrNull(1)
                if (pattern !is LiteralNode || pattern.value !is String) {
                    throw SelExprException("line $lineNumber: $name() needs a quoted literal pattern")
                }
                try {
                    compileRegex(pattern.value)
                } catch (error: SelExprException) {
                    throw SelExprException("line $lineNumber: ${error.message ?: error.toString()}", error)
                }
            }
            return factory.call(name, arguments)
        }

        private fun parseAggregate(name: String): ExprNode {
            val view = nested { parseExpression() }
            if (view !is ViewNode) {
                throw SelExprException(
                    "line $lineNumber: $name() first argument must be a view (series, bucket, sameNumber, sameGroup, sameBucketGroup, bucketAt, window, unit, slot)",
                )
            }
            if (name == AGG_COUNT && matchOperator(")")) {
                return factory.aggregate(name, view, null, 0, null, ValueType.NUMBER)
            }
            expectOperator(",")
            val paramToken = next()
            if (paramToken?.type != TokenType.IDENTIFIER) {
                throw SelExprException("line $lineNumber: $name() needs a lambda parameter like 'u -> ...'")
            }
            val paramName = paramToken.text
            if (paramName in BUILT_INS || paramName in knownVariables || paramName in bindings) {
                throw SelExprException("line $lineNumber: Lambda parameter '$paramName' cannot shadow '$paramName'")
            }
            if (paramName in lambdaParams) {
                throw SelExprException("line $lineNumber: Lambda parameter '$paramName' is already in scope")
            }
            expectOperator("->")
            if (lambdaParams.size >= EvaluationFrame.MAX_LAMBDA_DEPTH) {
                throw SelExprException("line $lineNumber: Lambda nesting depth exceeds ${EvaluationFrame.MAX_LAMBDA_DEPTH}")
            }
            val depth = lambdaParams.size
            lambdaParams.add(paramName)
            val body = try {
                nested { parseExpression() }
            } finally {
                lambdaParams.removeAt(lambdaParams.lastIndex)
            }
            expectOperator(")")
            val returnType = when (name) {
                AGG_COUNT, "any", "all" -> {
                    if (body.type != ValueType.BOOLEAN && body.type != ValueType.UNKNOWN) {
                        throw SelExprException("line $lineNumber: $name() predicate must be Boolean")
                    }
                    if (name == AGG_COUNT) ValueType.NUMBER else ValueType.BOOLEAN
                }
                "distinctCount" -> ValueType.NUMBER
                else -> {
                    if (body.type != ValueType.NUMBER && body.type != ValueType.UNKNOWN) {
                        throw SelExprException("line $lineNumber: $name() value expression must be numeric")
                    }
                    ValueType.NUMBER
                }
            }
            return factory.aggregate(name, view, paramName, depth, body, returnType)
        }

        private fun parseArray(): ExprNode {
            expectOperator("[")
            val items = mutableListOf<ExprNode>()
            if (!matchOperator("]")) {
                while (true) {
                    items += nested { parseExpression() }
                    if (matchOperator("]")) break
                    expectOperator(",")
                    if (matchOperator("]")) break
                }
            }
            return factory.array(items)
        }

        private fun validateCall(name: String, count: Int) {
            val error = when (name) {
                INCLUDES -> if (count < 2) "$INCLUDES() needs a haystack and at least one needle" else null
                MATCHES -> if (count != 2) "$MATCHES() needs a value and a '/pattern/flags' string" else null
                "min", "max" -> if (count == 0) "$name() needs at least one argument" else null
                "coalesce" -> if (count == 0) "coalesce() needs at least one argument" else null
                HAS_WORD -> if (count < 2) "${HAS_WORD}() needs a haystack and at least one needle" else null
                HAS_GROUP -> if (count < 2) "${HAS_GROUP}() needs a haystack and at least one needle" else null
                HAS_COMPACT -> if (count < 2) "${HAS_COMPACT}() needs a haystack and at least one needle" else null
                in CALL_ARITIES -> {
                    val expected = CALL_ARITIES.getValue(name)
                    if (count != expected) "$name() needs exactly $expected argument${if (expected == 1) "" else "s"}" else null
                }
                else -> "Unknown function '$name'"
            }
            if (error != null) throw SelExprException("line $lineNumber: $error")
        }

        private fun <T> nested(block: () -> T): T {
            if (expressionDepth >= MAX_EXPRESSION_DEPTH) {
                throw IllegalArgumentException(
                    "line $lineNumber: expression nesting depth exceeds $MAX_EXPRESSION_DEPTH",
                )
            }
            expressionDepth++
            try {
                return block()
            } finally {
                expressionDepth--
            }
        }

        private fun peek(): Token? = tokens.getOrNull(index)

        private fun next(): Token? = tokens.getOrNull(index)?.also { index++ }

        private fun matchOperator(symbol: String): Boolean {
            val token = tokens.getOrNull(index)
            if (token?.type == TokenType.OPERATOR && token.text == symbol) {
                index++
                return true
            }
            return false
        }

        private fun matchKeyword(word: String): Boolean {
            val token = tokens.getOrNull(index)
            if (token?.type == TokenType.IDENTIFIER && token.text == word) {
                index++
                return true
            }
            return false
        }
    }

    private class Lexer(private val text: String, private val lineNumber: Int) {
        private var index = 0
        fun lex(): List<Token> {
            val tokens = mutableListOf<Token>()
            while (index < text.length) {
                val character = text[index]
                when {
                    character.isWhitespace() -> index++
                    character.isDigit() -> {
                        val start = index
                        while (index < text.length && (text[index].isDigit() || text[index] == '_')) index++
                        if (index < text.length && text[index] == '.') {
                            index++
                            while (index < text.length && (text[index].isDigit() || text[index] == '_')) index++
                        }
                        if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                            index++
                            if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                            while (index < text.length && text[index].isDigit()) index++
                        }
                        val number = text.substring(start, index).replace("_", "")
                        val value = number.toDoubleOrNull()
                            ?: throw SelExprException("line $lineNumber: Invalid number '$number'")
                        tokens += Token(TokenType.NUMBER, number, value)
                    }
                    character == '\'' || character == '"' -> {
                        tokens += Token(TokenType.STRING, lexString(character))
                    }
                    character.isLetter() || character == '_' -> {
                        val start = index
                        while (index < text.length && (text[index].isLetterOrDigit() || text[index] == '_')) index++
                        tokens += Token(TokenType.IDENTIFIER, text.substring(start, index))
                    }
                    else -> {
                        val two = if (index + 1 < text.length) text.substring(index, index + 2) else ""
                        val operator = when (two) {
                            "==", "!=", "<=", ">=", "&&", "||", "??", "->" -> two
                            else -> character.toString()
                        }
                        if (operator.length == 1 && operator[0] !in "()<>+-*/![],?:=.") {
                            throw SelExprException("line $lineNumber: Unexpected character '$operator'")
                        }
                        tokens += Token(TokenType.OPERATOR, operator)
                        index += operator.length
                    }
                }
            }
            return tokens
        }

        private fun lexString(quote: Char): String = buildString {
            index++
            var closed = false
            while (index < text.length) {
                val current = text[index]
                if (current == quote) {
                    closed = true
                    index++
                    break
                }
                if (current == '\\' && index + 1 < text.length) {
                    append(
                        when (text[index + 1]) {
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            else -> text[index + 1]
                        },
                    )
                    index += 2
                } else {
                    append(current)
                    index++
                }
            }
            if (!closed) throw SelExprException("line $lineNumber: Unclosed string literal")
        }
    }

    internal fun stripComments(source: String): String = buildString {
        var index = 0
        while (index < source.length) {
            val character = source[index]
            when {
                character == '\'' || character == '"' -> {
                    val quote = character
                    append(character)
                    index++
                    while (index < source.length) {
                        val current = source[index]
                        append(current)
                        index++
                        if (current == '\\' && index < source.length) {
                            append(source[index])
                            index++
                        } else if (current == quote) {
                            break
                        }
                    }
                }
                source.startsWith("//", index) -> {
                    index += 2
                    while (index < source.length && source[index] != '\n') index++
                }
                source.startsWith("/*", index) -> {
                    val end = source.indexOf("*/", index + 2)
                    if (end < 0) throw SelExprException("Unclosed /* comment")
                    for (position in index until end + 2) {
                        if (source[position] == '\n') append('\n')
                    }
                    index = end + 2
                }
                else -> {
                    append(character)
                    index++
                }
            }
        }
    }

    internal fun VariableType?.toValueType(): ValueType = when (this) {
        VariableType.BOOLEAN -> ValueType.BOOLEAN
        VariableType.NUMBER -> ValueType.NUMBER
        VariableType.STRING -> ValueType.STRING
        VariableType.LIST -> ValueType.LIST
        VariableType.UNKNOWN, null -> ValueType.UNKNOWN
    }

    private val BUCKET_DERIVED_VARIABLES = setOf(
        "isDecimal",
        "parts",
        "fullExists",
        "fullSameGroup",
        "fullExistsAnyVolume",
        "fullPages",
        "decimalPagesSum",
        "isCleanBody",
        "bucketParts",
        "bucketDecimalPagesSum",
        "fullSameGroupPages",
        "sameGroupIntegerPages",
        "isBucketCleanBody",
        "hasVolumeCollision",
        "sameNumberCount",
        "sameNumberGroups",
        "hasPrevChapter",
        "hasNextChapter",
        "seriesChapterCount",
        "seriesMedianPages",
        "seriesMedianWidth",
        "seriesMedianMbPerPage",
        "groupChapters",
    )

    // Parser validators throw one SelExprException per malformed construct;
    // grouping them would hide which token broke the rule.
    private val CALL_ARITIES = mapOf(
        "abs" to 1,
        "exp" to 1,
        "ln" to 1,
        "norm" to 1,
        "sqrt" to 1,
        "tanh" to 1,
        "log1p" to 1,
        "log10" to 1,
        "softplus" to 1,
        "len" to 1,
        "empty" to 1,
        "floor" to 1,
        "ceil" to 1,
        "round" to 1,
        "frac" to 1,
        TO_NUM to 1,
        "pow" to 2,
        EXTRACT to 2,
        EXTRACT_NUM to 2,
        "clamp" to 3,
        "sigmoid" to 3,
        "between" to 3,
    )

    private val ZERO_ARG_VIEWS = setOf(
        "series",
        "bucket",
        "sameNumber",
        "sameGroup",
        "sameBucketGroup",
        "unit",
        "slot",
    )

    private val AGGREGATE_NAMES = setOf(
        AGG_COUNT,
        "any",
        "all",
        "sum",
        "avg",
        "median",
        "minOf",
        "maxOf",
        "distinctCount",
    )

    private val KEYWORD_RULES = setOf(
        "let",
        "allow",
        "hide",
        "keep",
        "dedup",
        KW_DEDUP_KEY,
        "dedupUnit",
        "dedupSticky",
        "unitScore",
        "candidate",
        "score",
        "tier",
        "veto",
        "label",
    )

    private val BUILT_INS = setOf(
        "includes",
        "matches",
        "min",
        "max",
        "abs",
        "clamp",
        "exp",
        "ln",
        "sigmoid",
        "coalesce",
        "norm",
        "hasWord",
        "hasGroup",
        "hasCompact",
        "between",
        "sqrt",
        "pow",
        "tanh",
        "log1p",
        "log10",
        "softplus",
        "len",
        "empty",
        "floor",
        "ceil",
        "round",
        "frac",
        TO_NUM,
        EXTRACT,
        EXTRACT_NUM,
        "bucketAt",
        "window",
    ) + ZERO_ARG_VIEWS + AGGREGATE_NAMES
}
