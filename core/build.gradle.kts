// Everything that knows about printing. No Android code here, so it runs and is tested on any computer.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("com.android.lint")
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) } }
java { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    maxParallelForks = 3
    maxHeapSize = "512m"
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
