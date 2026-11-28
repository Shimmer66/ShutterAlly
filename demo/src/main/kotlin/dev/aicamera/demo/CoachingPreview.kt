package dev.aicamera.demo

import dev.aicamera.core.CoachSnapshot
import dev.aicamera.core.CoachingPresenter
import dev.aicamera.core.PoseCatalog
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.*

private val previewJson = Json { encodeDefaults = true }

private fun previewResource(name: String): ByteArray = checkNotNull(
    PoseCatalog::class.java.getResourceAsStream("/$name")
) { "Missing preview resource: $name" }.use { it.readBytes() }

/** Only presentation data goes to the viewer; diagnostics remain in coach-report.json. */
internal fun writeCoachingPreview(workspace: Path, report: JsonObject) {
    val events = report.getValue("events").jsonArray
    require(events.isNotEmpty())
    val payload = buildJsonObject {
        put("events", JsonArray(events.map { item ->
            val event = item.jsonObject
            val snapshot = previewJson.decodeFromJsonElement(CoachSnapshot.serializer(), event.getValue("state"))
            buildJsonObject {
                put("atNs", event.getValue("atNs"))
                put("screen", previewJson.encodeToJsonElement(CoachingPresenter.present(snapshot)))
            }
        }))
    }
    val data = previewJson.encodeToString(JsonObject.serializer(), payload).replace("<", "\\u003c")
    val html = previewResource("coaching/preview.html").toString(Charsets.UTF_8)
        .replace("__COACHING_DATA__", data)
    Files.writeString(workspace.resolve("coach-preview.html"), html)
    for (suffix in listOf("css", "js")) {
        Files.write(workspace.resolve("coach-preview.$suffix"), previewResource("coaching/preview.$suffix"))
    }
    for (template in PoseCatalog.templates) {
        val path = workspace.resolve(template.illustration)
        Files.createDirectories(path.parent)
        Files.write(path, previewResource(template.illustration))
    }
}
