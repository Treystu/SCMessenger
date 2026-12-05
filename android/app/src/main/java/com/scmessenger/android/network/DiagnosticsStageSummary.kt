package com.scmessenger.android.network

/**
 * Renders one diagnostics stage for the summary log (#797).
 *
 * A stage that probed nothing must never render as `ok`. The previous summary used
 * `filterValues { !it }.keys.ifEmpty { setOf("ok") }`, so an empty stage - the relay stage was
 * always empty, because its host map was an empty literal - printed `relay=ok` and turned "not
 * measured" into "passed" for the operator reading the report.
 */
object DiagnosticsStageSummary {
    /** The stage did not run, so it has no verdict. Distinct from a failure and from a pass. */
    const val NOT_PROBED = "not_probed"

    /** Every probed target answered. */
    const val OK = "ok"

    /**
     * Summarize [outcomes] for the log.
     *
     * [probed] is the caller's statement that the stage actually ran against at least one
     * target. Without it an empty [outcomes] is indistinguishable from a stage that never ran,
     * which is the defect: an empty result set is not evidence of health.
     */
    fun describe(outcomes: Map<String, Boolean>, probed: Boolean): String {
        if (!probed) return NOT_PROBED
        val failures = outcomes.filterValues { !it }.keys.sorted()
        return if (failures.isEmpty()) OK else "failed:" + failures.joinToString(",")
    }

    /** A stage whose target set is its own [outcomes] ran exactly when it is non-empty. */
    fun describe(outcomes: Map<String, Boolean>): String =
        describe(outcomes, outcomes.isNotEmpty())
}
