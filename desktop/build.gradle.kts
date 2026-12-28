import java.nio.file.Files
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":ui"))
    implementation(compose.desktop.currentOs)
    implementation(libs.cmp.material3)
    testImplementation(libs.junit)
}

compose.desktop {
    application {
        mainClass = "com.pagepatch.desktop.MainKt"
        buildTypes.release.proguard {
            configurationFiles.from(project.file("rules.pro"))
            // ProGuard's optimizer wrote duplicate LocalVariableTable entries into Compose's WindowState_desktopKt
            // (ClassFormatError at start); shrinking stays on.
            optimize.set(false)
        }
        nativeDistributions {
            targetFormats(TargetFormat.Deb)
            // The bundled font set, as the APK has it; the app finds it under compose.application.resources.dir.
            appResourcesRootDir.set(layout.buildDirectory.dir("app-resources"))
            packageName = "pagepatch"
            packageVersion = "0.1.0"
            description = "PDF viewer and editor"
            vendor = "Artur"
            linux {
                debMaintainer = "adudnik@gmail.com"
                menuGroup = "Office"
                appCategory = "office"
                shortcut = true
                // The .desktop entry lists PagePatch for PDFs, so file managers offer "Open with PagePatch".
                fileAssociation("application/pdf", "pdf", "PDF document")
            }
        }
    }
}

// jpackage writes the menu entry's Exec= without %F, so a file manager's "Open with" would start the app without
// the file, and it offers no way to change that line: the .deb is rebuilt with %F added (dpkg-deb, which jpackage
// itself needs for a .deb).
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
    val out = destinationDir
    doLast {
        fun run(vararg cmd: String) {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val log = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "${cmd.joinToString(" ")} failed: $log" }
        }
        for (deb in out.get().asFile.listFiles().orEmpty().filter { it.extension == "deb" }) {
            val tree = Files.createTempDirectory("pagepatch-deb").toFile()
            run("dpkg-deb", "-R", deb.absolutePath, tree.absolutePath)
            val entries = tree.walk().filter { it.isFile && it.extension == "desktop" && "/opt/" in it.path }.toList()
            check(entries.isNotEmpty()) { "No menu entry in $deb" }
            for (e in entries) e.writeText(e.readText().replace(Regex("(?m)^(Exec=\\S+)$"), "$1 %F"))
            run("dpkg-deb", "--root-owner-group", "-b", tree.absolutePath, deb.absolutePath)
            tree.deleteRecursively()
        }
    }
}

val bundledFonts = tasks.register<Sync>("bundledFonts") {
    from(rootDir.resolve("fonts"))
    into(layout.buildDirectory.dir("app-resources/common/fonts"))
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(bundledFonts) }

// A relative path in --args is read from the repository root, where the command is typed, not from desktop/.
// The bundled font set in fonts/ stands in for fonts that PDFs don't embed.
tasks.withType<JavaExec>().configureEach {
    workingDir = rootDir
    systemProperty("pagepatch.fonts", rootDir.resolve("fonts").absolutePath)
}

tasks.test {
    systemProperty("pagepatch.root", rootDir.absolutePath)
    systemProperty("pagepatch.data", layout.buildDirectory.dir("test-data").get().asFile.absolutePath)
    systemProperty("pagepatch.fonts", rootDir.resolve("fonts").absolutePath)
    testLogging { events("failed"); showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
