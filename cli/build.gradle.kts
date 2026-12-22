plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

kotlin { jvmToolchain(17) }

application {
    applicationName = "whispervi"
    mainClass = "com.phuockhanhle.whispervi.cli.MainKt"
}

// Only the native library for this computer is needed.
val platform = run {
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch") in listOf("aarch64", "arm64")
    when {
        "mac" in os -> if (arm) "osx-aarch64" else "osx-x64"
        "win" in os -> if (arm) "win-arm64" else "win-x64"
        else -> if (arm) "linux-aarch64" else "linux-x64"
    }
}

dependencies {
    implementation(project(":core"))
    implementation("com.microsoft.onnxruntime:onnxruntime:1.20.0")
    implementation("k2fsa:sherpa-onnx-jvm:2.0.4@jar")
    runtimeOnly("k2fsa:sherpa-onnx-native-lib-$platform:2.0.4@jar")
}
