import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) FileInputStream(keystorePropertiesFile).use { load(it) }
}
val hasReleaseKeystore = keystorePropertiesFile.exists()
val selectedTestBuildType = providers.gradleProperty("solina.testBuildType").orElse("debug").get()

// Redesign v2: fetch Vazirmatn TTFs into src/main/res/font/ before the build,
// so Type.kt's R.font references resolve on any clean checkout or CI runner.
// The script is a no-op when the files already match their SHA-256 hashes.
// Deliberately a Gradle task, not a CI step: the GitHub App cannot edit
// workflow files (missing `workflows` permission), so the build must not
// depend on a workflow change.
val fetchVazirmatn = tasks.register<Exec>("fetchVazirmatn") {
    commandLine("bash", rootProject.file("app/fetch-vazirmatn.sh").absolutePath)
}

tasks.named("preBuild").configure {
    dependsOn(fetchVazirmatn)
}

android {
    namespace = "ir.solina.files"

    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "ir.solina.files"
        minSdk = 24
        targetSdk = 36
        versionCode = (project.property("solina.versionCode") as String).toInt()
        versionName = project.property("solina.versionName") as String

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        for (engine in listOf("listing", "stats", "search", "content", "archive", "duplicates", "order", "compare", "queue", "copy", "move", "rename", "trash", "unpack", "pack", "sync", "remote", "image", "tooling")) {
            val enabled = project.providers.gradleProperty("solina.native.$engine").orElse("true").get().toBooleanStrict()
            buildConfigField("boolean", "NATIVE_${engine.uppercase()}", enabled.toString())
        }
        vectorDrawables { useSupportLibrary = true }
    }

    // Share the real RAR regression fixtures with the native test suite.
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("native/tests/fixtures"))

    // Keep diagnostics entirely out of release. Debug instrumentation reuses
    // the debug implementation; minified/release instrumentation compiles it
    // into the test APK only, never the app APK.
    // AGP 9 built-in Kotlin reads extra Kotlin roots from .kotlin, not .java.
    sourceSets.named("debug") {
        kotlin.directories += "src/diagnostics/java"
    }
    if (selectedTestBuildType != "debug") {
        sourceSets.named("androidTest") {
            kotlin.directories += "src/diagnostics/java"
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
            val revision = project.providers.environmentVariable("GITHUB_SHA").orNull
                ?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: "local"
            buildConfigField("String", "DIAGNOSTICS_REVISION", "\"$revision\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        create("minified") {
            initWith(getByName("release"))
            proguardFile("proguard-minified-test.pro")
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".minified"
            matchingFallbacks += "release"
        }
    }
    testBuildType = selectedTestBuildType

    splits {
        abi {
            isEnable = providers.gradleProperty("solina.splitApks").map { it.toBoolean() }.getOrElse(false)
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    lint {
        checkReleaseBuilds = false
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // x86 has only transitive libraries, not Solina JNI or PDFium.
            excludes += "**/x86/*.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/DEPENDENCIES"
            excludes += "/META-INF/{LICENSE,LICENSE.txt,LICENSE.md,NOTICE,NOTICE.txt,NOTICE.md}"
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "/META-INF/{INDEX.LIST,DEPENDENCIES,maven/**}"
            excludes += "/**/module-info.class"
            excludes += "/META-INF/services/javax.annotation.processing.Processor"
            pickFirsts += "/META-INF/versions/9/module-info.class"
            merges += "/META-INF/services/**"
            excludes += "/META-INF/services/java.net.spi.InetAddressResolverProvider"
            excludes += "/META-INF/services/sun.net.spi.nameservice.NameServiceDescriptor"
            excludes += "/resources/api_database.ser"
            excludes += "/LICENSE"
        }
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xannotation-default-target=param-property")
    }
}

val nativeDir: File = rootProject.file("native")
val cargoHostBuild = tasks.register<Exec>("cargoHostBuild") {
    description = "Builds native/ for the host machine (used by JVM unit tests)."
    group = "build"
    workingDir = nativeDir
    commandLine(
        "sh", "-c",
        "if command -v cargo >/dev/null 2>&1; then cargo build --release; " +
            "else echo 'cargo not found: skipping host native build'; fi",
    )
    inputs.dir(nativeDir.resolve("src"))
    inputs.file(nativeDir.resolve("Cargo.toml"))
    inputs.file(nativeDir.resolve("build.rs"))
    outputs.file(nativeDir.resolve("target/release/libsolina_native.so"))
}
tasks.withType<Test>().configureEach {
    dependsOn(cargoHostBuild)
    systemProperty("java.library.path", nativeDir.resolve("target/release").absolutePath)
    systemProperty("solina.pdfium", nativeDir.resolve("third_party/pdfium/linux-x64/libpdfium.so").absolutePath)
    maxHeapSize = "2g"
}

configurations.configureEach {
    // dex2jar's bundled d2j-external artifact already contains a small subset
    // of ASM core classes. Keep the standalone ASM core out of packaged app
    // runtime classpaths to avoid duplicate classes in the APK. Unit-test
    // runtime keeps its own ASM dependency for Android Lint's test model.
    if (name.endsWith("RuntimeClasspath") && !name.contains("UnitTest")) {
        exclude(group = "org.ow2.asm", module = "asm")
    }
    resolutionStrategy {
        force(
            "org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlin.get()}",
            "org.jetbrains.kotlin:kotlin-stdlib-jdk7:${libs.versions.kotlin.get()}",
            "org.jetbrains.kotlin:kotlin-stdlib-jdk8:${libs.versions.kotlin.get()}",
            "org.ow2.asm:asm-tree:9.10.1",
            "org.ow2.asm:asm-commons:9.10.1",
            "org.ow2.asm:asm-util:9.10.1",
            "org.ow2.asm:asm-analysis:9.10.1",
        )
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.appcompat)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.coil.compose)
    implementation(libs.coil.video)
    implementation(libs.coil.gif)
    implementation(libs.coil.svg)
    implementation(libs.telephoto.zoomable.image.coil3)
    implementation(libs.material.kolor)
    implementation(libs.markdown.renderer.m3)
    implementation(libs.markdown.renderer.coil3)
    implementation(libs.markdown.renderer.code)
    implementation(libs.smbj)
    implementation(libs.dcerpc)
    implementation(libs.okhttp)
    implementation(libs.okhttp.digest)
    implementation(libs.ftpserver.core)
    implementation(libs.mina.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.ui.compose.material3)

    implementation(libs.jadx.core)
    implementation(libs.jadx.dex.input)
    implementation(libs.jadx.smali.input)
    implementation(libs.jadx.java.input)
    implementation(libs.smali.dexlib2)
    implementation(libs.smali.baksmali)
    implementation(libs.smali)
    implementation(libs.dex2jar)
    implementation(libs.r8)
    implementation(libs.arsclib)

    implementation(libs.commons.net)
    implementation(libs.dnsjava)
    implementation(libs.sshj)

    implementation(libs.commons.compress)
    implementation(libs.xz)
    implementation(libs.zstd.jni) { artifact { type = "aar" } }
    implementation(libs.zip4j)
    implementation(libs.apksig)
    implementation(libs.bouncycastle.pkix)
    implementation(libs.bouncycastle.prov)
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)

    implementation(platform(libs.sora.editor.bom))
    implementation(libs.sora.editor)
    implementation(libs.sora.language.textmate)

    implementation(libs.libsu.core)
    implementation(libs.libsu.service)
    implementation(libs.libsu.nio)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.dhizuku.api)
    implementation(libs.play.services.mlkit.text.recognition)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.kotlinx.coroutines.test)

    testImplementation(libs.junit)
    // Android-compatible org.json for JVM unit tests; the SDK mock jar has stub methods.
    testImplementation("com.vaadin.external.google:android-json:0.0.20131108.vaadin1")
    testImplementation("org.ow2.asm:asm:9.10.1")
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.zstd.jni)
    testImplementation(libs.sshd.core)
    testImplementation(libs.sshd.sftp)
    testImplementation(libs.tomcat.embed.core)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.truth)
}
