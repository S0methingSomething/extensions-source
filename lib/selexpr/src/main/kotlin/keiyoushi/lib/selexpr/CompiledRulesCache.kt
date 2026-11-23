package keiyoushi.lib.selexpr

/**
 * Thread-safe, bounded cache of compiled rules keyed by the raw rule source.
 */
public class CompiledRulesCache(
    private val knownVariables: Map<String, VariableType>,
    private val maxSize: Int = 8,
) {
    public constructor(knownVariables: Set<String>, maxSize: Int = 8) : this(
        knownVariables.associateWith { VariableType.UNKNOWN },
        maxSize,
    )

    private val entries = object : LinkedHashMap<String, Rules>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Rules>?): Boolean = size > maxSize
    }

    init {
        require(maxSize > 0) { "maxSize must be positive" }
    }

    @Synchronized
    public fun getOrCompile(source: String): Rules {
        entries[source]?.let { return it }
        val compiled = SelExpr.compile(source, knownVariables)
        entries[source] = compiled
        return compiled
    }

    @Synchronized
    public fun clear() {
        entries.clear()
    }
}
