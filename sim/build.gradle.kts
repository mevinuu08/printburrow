// A pretend printer and a command-line server, for testing on a computer. Not part of the app.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) } }
java { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }

dependencies {
    implementation(project(":core"))
    implementation("org.apache.pdfbox:pdfbox:3.0.5")
}

application { mainClass.set("phoneprint.sim.MainKt") }
