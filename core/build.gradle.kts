import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure Kotlin on the JVM: android.* and androidx.* are not on the classpath, so importing them fails the build.
plugins {
    alias(libs.plugins.kotlin.jvm)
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
    testImplementation(libs.junit)
}

tasks.test {
    systemProperty("pagepatch.root", rootDir.absolutePath)
    // An optional folder of PDFs for CorpusTest: ./gradlew :core:test -Dpagepatch.corpus=/path/to/pdfs
    providers.systemProperty("pagepatch.corpus").orNull?.let { systemProperty("pagepatch.corpus", it) }
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
