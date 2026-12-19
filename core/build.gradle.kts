plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val ortVersion = "1.20.0"
dependencies {
    // Same ai.onnxruntime API as onnxruntime-android; the app supplies the Android build.
    compileOnly("com.microsoft.onnxruntime:onnxruntime:$ortVersion")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:$ortVersion")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    systemProperty("assets", rootProject.file("app/src/main/assets").absolutePath)
    systemProperty("simOut", layout.buildDirectory.dir("sim").get().asFile.absolutePath)
    testLogging { showStandardStreams = true; events("passed", "failed") }
    maxHeapSize = "2g"
    System.getProperty("trace")?.let { systemProperty("trace", it) }
}
