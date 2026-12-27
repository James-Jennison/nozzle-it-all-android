package net.jamesjennison.klippercompanion

import org.json.JSONObject

/**
 * Why a printer stopped a print, in its own words: Moonraker's print_stats.exception {id, index, code, message, level}
 * (the Snapmaker U1's defect detection uses id 532; the object is {} when there is none). A number the printer did not
 * give is null. The desktop does the same (PrinterSnapshot.cpp, read_pause_reason / shown_pause_reason).
 */
data class PauseReason(val message: String, val id: Int? = null, val index: Int? = null, val code: Int? = null, val level: Int? = null) {
    companion object {
        /** A printer's sentence is shown as it is, but never more of it than this. */
        const val MAX_MESSAGE = 300

        /**
         * The reason to show for [stats] (print_stats): only while it says paused or error. The exception's message, else
         * print_stats.message (with no numbers, which belong to the exception). Null when the printer gives none.
         */
        fun shown(stats: JSONObject?): PauseReason? {
            val state = stats?.opt("state") as? String ?: return null
            if (state != "paused" && state != "error") return null
            val exception = stats.optJSONObject("exception")
            fun number(key: String): Int? = when (val v = exception?.opt(key)) {
                is Int -> v
                is Long -> v.toInt().takeIf { it.toLong() == v }
                else -> null
            }
            val own = words(exception?.opt("message"))
            if (own.isNotEmpty()) return PauseReason(own, number("id"), number("index"), number("code"), number("level"))
            val job = words(stats.opt("message"))
            return if (job.isEmpty()) null else PauseReason(job)
        }

        private fun words(value: Any?): String =
            (value as? String).orEmpty().map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(MAX_MESSAGE)
    }
}
