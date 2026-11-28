plugins { kotlin("jvm"); application }
dependencies { implementation(project(":core")); implementation(project(":jvm-adapters")) }
application { mainClass.set("dev.aicamera.demo.MainKt"); applicationDefaultJvmArgs = listOf("-Djava.awt.headless=true") }

tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir }
