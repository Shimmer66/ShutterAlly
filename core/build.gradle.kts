plugins { kotlin("jvm"); kotlin("plugin.serialization"); `java-library` }
dependencies { api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0") }
tasks.processResources { from(rootProject.file("docs/contracts")) { into("contracts") } }
