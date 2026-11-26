import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ===== The only settings you might ever change: the built-in model =====
val MODEL_URL = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
val MODEL_CTX = 1280          // context window baked into that .task file (the "ekv" number)
val MODEL_TEMPLATE = "chatml" // "chatml" for Qwen, "gemma" for Gemma models
// Slot for YOUR fine-tuned model (tools/finetune/ produces tuned.task). Must match how convert.py was run.
val TUNED_CTX = 1280          // = --kv-len used by tools/finetune/convert.py
val TUNED_TEMPLATE = "gemma"  // tools/finetune/ fine-tunes Gemma 3 1B by default
// =======================================================================

val modelDir = File(rootDir, "model-cache")   // only used when bundleModel=true in gradle.properties
val bundleModel = providers.gradleProperty("bundleModel").orNull == "true"

android {
    namespace = "com.example.einkchat"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.einkchat"
        minSdk = 26
        targetSdk = 35   // 34 is rejected by the release lint check ("ExpiredTargetSdkVersion")
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }   // Kompakt (Helio G99) is arm64
        buildConfigField("int", "BUILTIN_CTX", "$MODEL_CTX")
        buildConfigField("String", "BUILTIN_TEMPLATE", "\"$MODEL_TEMPLATE\"")
        buildConfigField("int", "TUNED_CTX", "$TUNED_CTX")
        buildConfigField("String", "TUNED_TEMPLATE", "\"$TUNED_TEMPLATE\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug") // sideload-ready
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { jniLibs { useLegacyPackaging = true } }
    androidResources { noCompress += "task" }          // keep the model uncompressed so it can be streamed out fast
    if (bundleModel) sourceSets.getByName("main").assets.srcDir(modelDir)
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
}

// Only runs when bundleModel=true (gradle.properties). Never fails the build; without the model the app asks you for the file.
val downloadModel by tasks.registering {
    val out = File(modelDir, "builtin.task")
    outputs.file(out)
    doLast {
        if (out.exists()) return@doLast
        val part = File(rootDir, "model-tmp/builtin.task.part")
        part.parentFile.mkdirs(); modelDir.mkdirs()
        try {
            logger.lifecycle("Downloading the built-in model (~1.6 GB, one time)...")
            val c = URL(MODEL_URL).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true; c.connectTimeout = 30_000; c.readTimeout = 120_000
            c.setRequestProperty("User-Agent", "EinkChat-build")
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}")
            val total = c.contentLengthLong; var done = 0L; var next = 100L shl 20
            c.inputStream.use { i -> part.outputStream().use { o ->
                val buf = ByteArray(1 shl 20); var n = i.read(buf)
                while (n >= 0) {
                    o.write(buf, 0, n); done += n
                    if (done >= next) { logger.lifecycle("  ${done shr 20} MB"); next += 100L shl 20 }
                    n = i.read(buf)
                } } }
            if (total > 0 && done != total) error("incomplete download")
            Files.move(part.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING)
            logger.lifecycle("Model ready.")
        } catch (e: Exception) {
            part.delete()
            logger.warn("WARNING: could not download the model (${e.message}). The app will still build; see README.")
        }
    }
}
if (bundleModel) tasks.named("preBuild") { dependsOn(downloadModel) }
