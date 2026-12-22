package dev.gander.app

/**
 * How a new config.dae reaches the running engine. Pure Kotlin (unit-tested on the JVM).
 *
 * honk's embedded engine keeps its config in a database under data_dir and imports config.dae only while that
 * database is empty; every later start runs the stored revision. So writing config.dae and restarting is not
 * enough. A change is applied by:
 *  1. `POST /api/v1/x-honk/config/import {"replace":true}`: the engine re-reads config.dae, validates it, hot-reloads
 *     it and records it as a new revision (no restart, node selections kept);
 *  2. when the engine refuses that because a changed setting only takes effect on restart (`restart-required`,
 *     listener settings, …) or it is not running: a restart. gander.sh sees config.dae differ from applied.sha and
 *     starts gander-tund with `--reseed`, which clears the stored revisions so the start imports config.dae
 *     (rolling back to the old config, with reseed.err, if the new one fails).
 * applied.sha holds the sha256 of the config.dae the engine runs.
 */
object ConfigApply {
    enum class Next {
        /** The engine took the new config. */
        Done,

        /** Only a restart (re-import) can apply it. */
        Restart,

        /** The config itself is wrong: nothing to restart for. */
        Invalid,
    }

    /** One diagnostic of an API error: `level` (error / warning / info) and `code`. */
    data class Diag(val level: String, val code: String)

    /** Diagnostic codes that say "valid, but only a restart applies it". */
    val RESTART_CODES = setOf("restart-required")

    /**
     * What to do after the import call. [ok]: the operation succeeded. Otherwise [diags] are the diagnostics the
     * refusal or the failed operation carried: an error among them other than a restart-only one means the config
     * is invalid; anything else (403 listener settings changed, 422 restart-required, 503, timeouts, an older
     * engine without the route) is left to the restart, which re-imports config.dae.
     */
    fun afterImport(ok: Boolean, diags: List<Diag>): Next = when {
        ok -> Next.Done
        diags.any { it.level == "error" && it.code !in RESTART_CODES } -> Next.Invalid
        else -> Next.Restart
    }

    private fun norm(sha: String?): String? = sha?.trim()?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }

    /** config.dae ([configSha]) is not what the engine last took ([appliedSha]). Unknown config: not pending. */
    fun pending(configSha: String?, appliedSha: String?): Boolean {
        val c = norm(configSha) ?: return false
        return c != norm(appliedSha)
    }
}
