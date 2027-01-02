package app.renkan.backup

/** The opt-in stages of the scheduled copy integration trial. Each runs in its own instrumentation process. */
internal enum class IntegrationStage { Fill, Resume, Abandon }

internal data class IntegrationRequest(val stage: IntegrationStage, val folder: String)

private val integrationArgument = Regex("(fill|resume|abandon):(RenkanIntegration-[A-Za-z0-9]{1,32})")

/** Null skips the trial. Anything else must name a stage and a folder in the trial's own namespace. */
internal fun scheduledIntegrationRequest(argument: String?): IntegrationRequest? {
    if (argument == null) return null
    val (stage, folder) = requireNotNull(integrationArgument.matchEntire(argument)).destructured
    return IntegrationRequest(IntegrationStage.entries.single { it.name.equals(stage, ignoreCase = true) }, folder)
}

/**
 * The documents one trial created, oldest first. The trial reads and writes only these, and between its stages the
 * person may remove only the oldest one.
 */
internal class IntegrationFolder(created: List<String> = emptyList()) {
    private val ids = linkedSetOf<String>()

    var removed: String? = null
        private set

    init {
        created.forEach(::created)
    }

    val documents: List<String> get() = ids.toList()

    private val present get() = ids - setOfNotNull(removed)

    fun created(id: String) {
        require(id.isNotBlank() && '\n' !in id)
        check(ids.add(id))
    }

    fun checkContents(contents: Set<String>) {
        check(contents == present) { "Use an empty, exclusive test folder and remove only the oldest copy." }
    }

    /** Whether the person removed the oldest copy. Fails when anything else changed. */
    fun oldestRemoved(contents: Set<String>): Boolean {
        if (removed == null && contents == ids) return false
        val oldest = ids.firstOrNull()
        check(removed == null && oldest != null && contents == ids - oldest) { "Remove only the oldest copy from the test folder." }
        removed = oldest
        return true
    }

    fun requireCreated(id: String) = id.also { check(it in present) }

    fun save() = documents.joinToString("\n")

    companion object {
        fun load(text: String) = IntegrationFolder(text.split('\n'))
    }
}
