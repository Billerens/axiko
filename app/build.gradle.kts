import java.security.KeyStore
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// SHA-256 of the signing certificate on official APKs distributed through GitHub Releases.
val updateSignerSha256 = "5c84ebf638cee21b0c39455ff3faa32e03f6591ba072a5b3e6bec42c22dcea9a"
val releaseKeystore = providers.gradleProperty("axikoReleaseKeystore")

// A separate installation for inspecting the factory state without touching the owner's app.
// Use: gradlew.bat assembleDebug -PcleanPreview -Pphone
val cleanPreview = providers.gradleProperty("cleanPreview").isPresent
if (cleanPreview) {
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("clean-preview/app"))
}

android {
    namespace = "app.axiko"
    compileSdk = 36

    defaultConfig {
        applicationId = if (cleanPreview) "app.axiko.cleanpreview" else "app.axiko"
        manifestPlaceholders["axikoLabel"] = if (cleanPreview) "Axiko · чистая" else "Axiko"
        minSdk = 30
        // Deliberately below the device's level: restrictions that Android 14+ switches on
        // only for apps targeting it (typed foreground services, read-only dynamic code,
        // tighter background launches) stay off for a personal, sideloaded app.
        targetSdk = 33
        versionCode = 20
        versionName = "0.3.16"
        resValue("string", "update_signer_sha256", updateSignerSha256)
        // The phone needs arm64 only; x86_64 is for the emulator. `-Pphone` leaves it out (about 70 MB less).
        ndk { abiFilters += if (project.hasProperty("phone")) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64") }
    }

    signingConfigs {
        // Android refuses an update signed with another key, and every machine has a debug key of
        // its own. A machine that builds for the owner's phone gets the key the installed app was
        // signed with as ~/.android/debug-axiko.keystore (standard debug alias and passwords);
        // without that file the machine's own debug key is used, as before.
        val debugSigning = getByName("debug") {
            val shared = File(System.getProperty("user.home"), ".android/debug-axiko.keystore")
            if (shared.isFile) storeFile = shared
        }
        create("axikoRelease") {
            initWith(debugSigning)
            releaseKeystore.orNull?.let { storeFile = rootProject.file(it) }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("axikoRelease")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // PRoot ships as native libraries and is run as a program: it must be unpacked on disk.
        jniLibs.useLegacyPackaging = true
        // LLMEdge is used only for diffusion. Axiko has its own language and speech runtimes.
        jniLibs.excludes += setOf("**/libbark_jni.so", "**/libsmollm*.so", "**/libwhisper_jni.so")
        resources.excludes += "META-INF/*.kotlin_module"
        resources.merges += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val releaseSigning = android.signingConfigs.getByName("axikoRelease")
val releaseSigningFile = releaseSigning.storeFile
val releaseSigningAlias = releaseSigning.keyAlias
val releaseSigningPassword = releaseSigning.storePassword
val checkAxikoReleaseSigner = tasks.register("checkAxikoReleaseSigner") {
    group = "verification"
    description = "Verifies the signing certificate used for official Axiko releases."
    doLast {
        val keystoreFile = releaseSigningFile
        if (keystoreFile == null || !keystoreFile.isFile) {
            throw GradleException("The Axiko release keystore is missing. Set -PaxikoReleaseKeystore to its path.")
        }
        val alias = requireNotNull(releaseSigningAlias) { "The Axiko release signing alias is missing." }
        val password = requireNotNull(releaseSigningPassword) { "The Axiko release keystore password is missing." }
        val keystore = KeyStore.getInstance(keystoreFile, password.toCharArray())
        val certificate = keystore.takeIf { it.isKeyEntry(alias) }?.getCertificate(alias)
        val fingerprint = certificate?.let {
            MessageDigest.getInstance("SHA-256").digest(it.encoded).joinToString("") { byte -> "%02x".format(byte) }
        }
        if (fingerprint != updateSignerSha256) {
            throw GradleException("The release key does not match Axiko's published signing certificate. Set -PaxikoReleaseKeystore to the official keystore.")
        }
    }
}

tasks.configureEach {
    if (name == "validateSigningRelease") dependsOn(checkAxikoReleaseSigner)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// sherpa-onnx and the TinyAudio Java bindings require different versioned ORT symbols.
// Keep both libraries, giving the Java binding's dependency its own ELF SONAME.
val tinyAudioOrt by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val isolatedOrtAar = layout.buildDirectory.file("dependencies/onnxruntime-tinyaudio.aar")
val isolateTinyAudioOrt = tasks.register("isolateTinyAudioOrt") {
    inputs.files(tinyAudioOrt)
    outputs.file(isolatedOrtAar)
    doLast {
        val input = tinyAudioOrt.singleFile
        val output = isolatedOrtAar.get().asFile
        output.parentFile.mkdirs()
        val oldName = "libonnxruntime.so"
        val newName = "libaxiko_ort__.so"
        val old = (oldName + '\u0000').toByteArray(Charsets.US_ASCII)
        val replacement = (newName + '\u0000').toByteArray(Charsets.US_ASCII)
        check(old.size == replacement.size)
        ZipFile(input).use { archive ->
            ZipOutputStream(output.outputStream().buffered()).use { zip ->
                for (entry in archive.entries()) {
                    val library = entry.name.startsWith("jni/") &&
                        entry.name.substringAfterLast('/') in setOf(oldName, "libonnxruntime4j_jni.so")
                    val name = if (library) entry.name.replace(oldName, newName) else entry.name
                    zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                    archive.getInputStream(entry).use { stream ->
                        if (library) {
                            val data = stream.readBytes()
                            val offsets = ArrayList<Int>(1)
                            for (i in 0..data.size - old.size) {
                                if (data[i] == old[0] && old.indices.all { data[i + it] == old[it] }) offsets.add(i)
                            }
                            check(offsets.size == 1) { "Unexpected ONNX Runtime native dependency in " + entry.name }
                            replacement.copyInto(data, offsets.single())
                            zip.write(data)
                        } else stream.copyTo(zip)
                    }
                    zip.closeEntry()
                }
            }
        }
    }
}

dependencies {
    implementation("org.mozilla:rhino:1.9.2")
    // Generates subclasses at runtime: scripts extend abstract Android classes (BroadcastReceiver…).
    implementation("com.linkedin.dexmaker:dexmaker:2.28.6")
    implementation("androidx.webkit:webkit:1.14.0")
    // Speech recognition runtime; fetched by scripts/fetch-libs.ps1.
    implementation(files("libs/sherpa-onnx-2.0.1.aar"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Speech model packs come as .tar.bz2.
    implementation("org.apache.commons:commons-compress:1.21")
    // In stock for the agent's modules, which cannot add dependencies at runtime:
    // mail over IMAP/SMTP and HTML parsing.
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
    implementation("org.jsoup:jsoup:1.17.2")
    // Draws an SVG where no page runs: the button over other apps (sense/BubbleLook.kt).
    implementation("com.caverock:androidsvg-aar:1.4")
    // The rights of ADB without a computer, when the owner runs Shizuku.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Language models on the device itself (Google AI Edge, the LiteRT-LM runtime).
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    implementation("com.google.mlkit:translate:17.0.3")
    tinyAudioOrt("com.microsoft.onnxruntime:onnxruntime-android:1.23.2@aar")
    implementation(files(isolatedOrtAar).builtBy(isolateTinyAudioOrt))
    implementation("net.ladenthin:llama-android:6.0.0")
    implementation("com.duckduckgo.translatekit:translate-kit-android:0.5.0")
    implementation("io.github.aatricks:llmedge:0.4.7.2") {
        exclude(group = "io.gitlab.shubham0204", module = "sentence-embeddings")
        exclude(group = "com.tom-roush", module = "pdfbox-android")
        exclude(group = "com.google.mlkit", module = "text-recognition")
        exclude(group = "com.google.mlkit", module = "image-labeling")
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
