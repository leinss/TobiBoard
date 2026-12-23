import com.android.build.api.variant.ApplicationVariant
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import java.io.File

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.serialization") version "2.4.21"
    kotlin("plugin.compose") version "2.4.21"
}

android {
    compileSdk = 36

    val configuredKeystore = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let {
        val candidate = File(it)
        if (candidate.isAbsolute) candidate else project.file(it)
    }
    val configuredStorePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
    val configuredKeyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }
    val configuredKeyPassword = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    val releaseSigningConfigured = configuredKeystore != null
            && configuredStorePassword != null
            && configuredKeyAlias != null
            && configuredKeyPassword != null
    val requestedReleaseBuild = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
    // Only the maintainer's own release path (`make build-release` / `make release`) sets
    // REQUIRE_SIGNED_RELEASE=1 to guard against accidentally publishing an unsigned APK.
    // F-Droid's buildserver builds an UNSIGNED release and signs it with its own key, so a
    // plain `gradlew assembleRelease` (no keystore, no REQUIRE_SIGNED_RELEASE) must succeed
    // and simply produce an unsigned APK rather than failing the build.
    val requireSignedRelease = !System.getenv("REQUIRE_SIGNED_RELEASE").isNullOrBlank()
    if (requestedReleaseBuild && requireSignedRelease && !releaseSigningConfigured) {
        throw GradleException("REQUIRE_SIGNED_RELEASE is set but release signing is incomplete; provide KEYSTORE_FILE, KEYSTORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD.")
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = configuredKeystore
                storePassword = configuredStorePassword
                keyAlias = configuredKeyAlias
                keyPassword = configuredKeyPassword
            }
        }
    }

    defaultConfig {
        applicationId = "xyz.leinss.TobiBoard"
        minSdk = 21
        targetSdk = 36
        versionCode = 6901
        versionName = "6.9.1"
        buildConfigField("boolean", "ALLOW_USER_SUPPLIED_JNI", "false")
        buildConfigField("boolean", "ENABLE_GESTURE_DATA_GATHERING", "false")
        manifestPlaceholders["gestureDataProviderEnabled"] = "false"
        ndk {
            abiFilters.clear()
            abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64"))
        }
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Run instrumentation tests against the unminified variant — the minified debug build
    // strips androidx.test transitive deps the R8 link expects, and instrumentation has no
    // production size constraint.
    @Suppress("UnstableApiUsage") testBuildType = "debugNoMinify"

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            isDebuggable = false
            isJniDebuggable = false
            vcsInfo { include = false } // no commit data in the APK
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            // "normal" debug has minify for smaller APK to fit the GitHub 25 MB limit when zipped
            // and for better performance in case users want to install a debug APK
            isMinifyEnabled = true
            isJniDebuggable = false
            applicationIdSuffix = ".debug"
            buildConfigField("boolean", "ALLOW_USER_SUPPLIED_JNI", "true")
            buildConfigField("boolean", "ENABLE_GESTURE_DATA_GATHERING", "true")
            manifestPlaceholders["gestureDataProviderEnabled"] = "true"
        }
        create("debugNoMinify") { // for faster builds in IDE
            isDebuggable = true
            isMinifyEnabled = false
            isJniDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".debug"
            buildConfigField("boolean", "ALLOW_USER_SUPPLIED_JNI", "true")
            buildConfigField("boolean", "ENABLE_GESTURE_DATA_GATHERING", "true")
            manifestPlaceholders["gestureDataProviderEnabled"] = "true"
        }
        base.archivesBaseName = "TobiBoard_" + defaultConfig.versionName
        // got a little too big for GitHub after some dependency upgrades, so we remove the largest dictionary
        androidComponents.onVariants { variant: ApplicationVariant ->
            if (variant.buildType == "debug") {
                variant.androidResources.ignoreAssetsPatterns = listOf("main_ro.dict")
                variant.proguardFiles = emptyList()
                //noinspection ProguardAndroidTxtUsage we intentionally use the "normal" file here
                variant.proguardFiles.add(project.layout.buildDirectory.file(getDefaultProguardFile("proguard-android.txt").absolutePath))
                variant.proguardFiles.add(project.layout.buildDirectory.file(project.buildFile.parent + "/proguard-rules.pro"))
            }
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        compose = true
    }

    externalNativeBuild {
        ndkBuild {
            path = File("src/main/jni/Android.mk")
        }
    }
    ndkVersion = "28.0.13004108"

    packaging {
        jniLibs {
            // shrinks APK by 3 MB, zipped size unchanged
            useLegacyPackaging = true
        }
        resources {
            // Build metadata that the app does not read (no kotlin-reflect): licence copies, multi-release
            // class files, Kotlin builtins and the coroutines debug probes (report TURTLEBOARD-PERF-001).
            excludes += setOf(
                "META-INF/versions/**", "META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*",
                "META-INF/**/LICENSE*", "META-INF/**/NOTICE*", "DebugProbesKt.bin", "kotlin/**",
            )
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
        managedDevices {
            localDevices {
                create("pixel6Api34") {
                    device = "Pixel 6"
                    apiLevel = 34
                    systemImageSource = "google_apis"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // see https://github.com/HeliBorg/HeliBoard/issues/477
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    namespace = "helium314.keyboard.latin"
    lint {
        abortOnError = true
        baseline = file("lint-baseline.xml")
    }
}

// The Kotlin 2.4 Gradle plugin fixes CVE-2026-53914 (report TURTLEBOARD-SEC-010). R8 and lint in AGP 8.13
// cannot read Kotlin 2.4 metadata, so the code and the stdlib stay on Kotlin 2.2 until the move to AGP 9.
kotlin {
    coreLibrariesVersion = "2.2.21"
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
    }
}

dependencies {
    // androidx
    implementation("androidx.core:core-ktx:1.16.0") // 1.17 requires SDK 36
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.autofill:autofill:1.3.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.security:security-crypto:1.0.0") // encrypted prefs for the API key

    // on-device STT — sherpa-onnx AAR is fetched by `make fetch-native-libs`,
    // gitignored (~54 MB). See docs/EMULATOR.md.
    val sherpaOnnxAar = project.file("libs/sherpa-onnx-1.13.2.aar")
    if (!sherpaOnnxAar.exists()) {
        logger.warn(
            "\n[TobiBoard] Native library missing: ${sherpaOnnxAar.relativeTo(rootProject.projectDir)}\n" +
            "            This AAR is not vendored in the repo. Fetch it before building:\n" +
            "                make fetch-native-libs\n" +
            "            (or run `make build-debug-fast`, which fetches it automatically).\n"
        )
    }
    implementation(files(sherpaOnnxAar))

    // on-device text-fix — MediaPipe LLM Inference loads Gemma .task bundles
    implementation("com.google.mediapipe:tasks-genai:0.10.35")

    // kotlin
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    // compose
    // newer than 2025.11.01 contains androidx.compose.material:material-android:1.10.0, which requires minSdk 23
    // maybe it's possible to use tools:overrideLibrary="androidx.compose.material" as it's not used explicitly, but probably this is just going to crash
    implementation(platform("androidx.compose:compose-bom:2025.11.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.navigation:navigation-compose:2.9.6")
    implementation("sh.calvin.reorderable:reorderable:2.4.3") // for easier re-ordering, todo: check 3.0.0
    implementation("com.github.skydoves:colorpicker-compose:1.1.3") // for user-defined colors

    // test
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.17.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:runner:1.6.2")
    testImplementation("androidx.test:core:1.6.1")

    // androidTest (instrumentation) — runs on emulator / connected device
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.11.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    // Drives the IME itself: keys are drawn by a custom view, so the keyboard can only be
    // touched through injected input events rather than through view/compose matchers.
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")

    // ui-test-manifest declares the empty ComponentActivity that createComposeRule() hosts.
    // It has to be on the variant the instrumentation tests are built against, and that is
    // debugNoMinify (see `testBuildType` above), not debug — `debugImplementation` alone would
    // put it on a variant the test APK never links against.
    // Only on debugNoMinify, which is testBuildType. Adding it to `debug` too would put an
    // exported ComponentActivity into the sideloadable APK that users actually install.
    add("debugNoMinifyImplementation", "androidx.compose.ui:ui-test-manifest")
}
