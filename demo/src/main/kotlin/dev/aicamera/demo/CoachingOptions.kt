package dev.aicamera.demo

import dev.aicamera.core.ExpressionGoal
import dev.aicamera.core.PoseCatalog
import java.nio.file.Path
import java.util.UUID

internal data class CoachingOptions(
    val list: Boolean,
    val automatic: Boolean,
    val manual: Boolean,
    val scenario: String,
    val pose: String,
    val expression: ExpressionGoal,
    val workspace: Path,
    val replay: Path?,
    val image: Path?
) {
    companion object {
        fun parse(args: Array<String>): CoachingOptions {
            val flags = setOf("--list", "--auto", "--capture")
            val options = setOf("--scenario", "--pose", "--expression", "--workspace", "--replay", "--input")
            val values = mutableMapOf<String, String>()
            var index = 0
            while (index < args.size) {
                val key = args[index++]
                require(key in flags || key in options) { "Unknown option: $key" }
                require(key !in values) { "Repeated option: $key" }
                values[key] = if (key in flags) "true" else {
                    require(index < args.size && !args[index].startsWith("--")) { "Missing value: $key" }
                    args[index++].also { require(it.isNotBlank()) { "Empty value: $key" } }
                }
            }
            require(!values.containsKey("--list") || values.size == 1) { "--list must be used alone" }
            require(!(values.containsKey("--auto") && values.containsKey("--capture"))) { "Choose --auto or --capture" }
            val scenario = values["--scenario"] ?: "ready"
            require(scenario in setOf("ready", "cancel", "stale", "switch", "skip")) { "Unknown scenario: $scenario" }
            val pose = values["--pose"] ?: if (scenario == "skip") "lively-left-arm" else "natural-turn"
            PoseCatalog.get(pose)
            val image = values["--input"]?.let(Path::of)
            require(image == null || "--auto" in values || "--capture" in values) { "--input requires --auto or --capture" }
            return CoachingOptions(
                list = "--list" in values,
                automatic = "--auto" in values,
                manual = "--capture" in values,
                scenario = scenario,
                pose = pose,
                expression = ExpressionGoal.valueOf(values["--expression"] ?: "NEUTRAL"),
                workspace = Path.of(values["--workspace"] ?: "work/coaching-${UUID.randomUUID()}").toAbsolutePath().normalize(),
                replay = values["--replay"]?.let(Path::of),
                image = image
            )
        }
    }
}
