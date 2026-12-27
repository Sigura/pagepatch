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
    implementation(compose.material3)
    testImplementation(libs.junit)
}

compose.desktop {
    application {
        mainClass = "com.pagepatch.desktop.MainKt"
        buildTypes.release.proguard {
            configurationFiles.from(project.file("rules.pro"))
        }
        nativeDistributions {
            targetFormats(TargetFormat.Deb)
            packageName = "pagepatch"
            packageVersion = "0.1.0"
            description = "PDF viewer and editor"
            vendor = "Artur"
            linux {
                debMaintainer = "adudnik@gmail.com"
                menuGroup = "Office"
                appCategory = "office"
                shortcut = true
            }
        }
    }
}

// A relative path in --args is read from the repository root, where the command is typed, not from desktop/.
// The bundled font set in fonts/ stands in for fonts that PDFs don't embed.
tasks.withType<JavaExec>().configureEach {
    workingDir = rootDir
    systemProperty("pagepatch.fonts", rootDir.resolve("fonts").absolutePath)
}

tasks.test {
    systemProperty("pagepatch.root", rootDir.absolutePath)
    systemProperty("pagepatch.fonts", rootDir.resolve("fonts").absolutePath)
    testLogging { events("failed"); showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
