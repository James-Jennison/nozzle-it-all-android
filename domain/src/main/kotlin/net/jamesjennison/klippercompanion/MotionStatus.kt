package net.jamesjennison.klippercompanion

import org.json.JSONObject

/**
 * Where the toolhead is and where it may go, read in one query: which axes are homed, the position, the travel limits,
 * and whether the printer has replaced the standard homing or move commands with macros of its own.
 */
data class MotionStatus(
    val ready: Boolean, val printState: String, val homed: Set<String>,
    val position: Map<String, Double>, val minimum: Map<String, Double>, val maximum: Map<String, Double>,
    val changedCommands: Set<String>,
)

object MotionReading {
    val AXES = listOf("x", "y", "z")
    /** Commands a printer may have replaced by a macro; the phone's moves use them. */
    val WATCHED = listOf("G0", "G1", "G28", "G90", "G91", "SAVE_GCODE_STATE", "RESTORE_GCODE_STATE")
    val FIELDS = mapOf("webhooks" to "state", "print_stats" to "state", "toolhead" to "homed_axes,position,axis_minimum,axis_maximum", "configfile" to "settings")

    fun parse(result: JSONObject): MotionStatus {
        val status = result.getJSONObject("status")
        val toolhead = status.optJSONObject("toolhead")
        fun axes(name: String): Map<String, Double> {
            val array = toolhead?.optJSONArray(name) ?: return emptyMap()
            return AXES.withIndex().mapNotNull { (i, axis) -> array.optDouble(i).takeIf { it.isFinite() }?.let { axis to it } }.toMap()
        }
        val homed = (toolhead?.optString("homed_axes", "") ?: "").lowercase().filter { it in "xyz" }.map { it.toString() }.toSet()
        val settings = status.optJSONObject("configfile")?.optJSONObject("settings")
        val changed = if (settings == null) WATCHED.toSet()
            else WATCHED.filter { cmd -> settings.keys().asSequence().any { it.equals("gcode_macro $cmd", true) } }.toSet()
        return MotionStatus(status.optJSONObject("webhooks")?.optString("state") == "ready",
            status.optJSONObject("print_stats")?.optString("state", "unknown") ?: "unknown",
            homed, axes("position"), axes("axis_minimum"), axes("axis_maximum"), changed)
    }
}
