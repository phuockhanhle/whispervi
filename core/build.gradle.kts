plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin { jvmToolchain(17) }

dependencies {
    // Android and desktop ship the same Java API, so each app brings its own copy.
    compileOnly("com.microsoft.onnxruntime:onnxruntime:1.20.0")

    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.20.0")
    testImplementation("junit:junit:4.13.2")
}
