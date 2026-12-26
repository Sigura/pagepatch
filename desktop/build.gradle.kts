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
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
}

compose.desktop {
    application {
        mainClass = "com.pagepatch.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Deb)
            packageName = "pagepatch"
            packageVersion = "0.1.0"
            description = "PDF viewer and editor"
            linux {
                debMaintainer = "Artur Dudnik"
                menuGroup = "Office"
                appCategory = "office"
                shortcut = true
            }
        }
    }
}

// A relative path in --args is read from the repository root, where the command is typed, not from desktop/.
tasks.withType<JavaExec>().configureEach {
    workingDir = rootDir
}
