@file:Suppress("UNUSED_VARIABLE")

import com.android.build.gradle.AppExtension
import com.android.build.gradle.BaseExtension
import java.net.URL
import java.util.*

buildscript {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases")
    }
    dependencies {
        classpath(libs.build.android)
        classpath(libs.build.kotlin.common)
        classpath(libs.build.kotlin.serialization)
        classpath(libs.build.ksp)
        classpath(libs.build.golang)
    }
}

subprojects {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases")
    }

    val isApp = name == "app"

    apply(plugin = if (isApp) "com.android.application" else "com.android.library")

    fun queryConfigProperty(key: String): Any? {
        val localProperties = Properties()
        val localPropertiesFile = rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            localProperties.load(localPropertiesFile.inputStream())
        } else {
            return null
        }
        return localProperties.getProperty(key)
    }

    val allAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")

    // MihomoExit: optional local.properties key `build.abis` (comma separated) to build only a
    // subset of ABIs locally, e.g. `build.abis=x86_64` for the emulator. Defaults to all four.
    fun queryBuildAbis(): List<String> {
        val configured = (queryConfigProperty("build.abis") as? String)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it in allAbis }
            ?: emptyList()
        return configured.ifEmpty { allAbis }
    }

    // MihomoExit: monotonic build number used for auto-update.
    //   * CI passes -PbuildNumber=<github.run_number>
    //   * local builds: local.properties `build.number=<n>` (default 0)
    // versionCode = 211039 + buildNumber, versionName = 2.11.39-build.<n> (when n > 0).
    val baseVersionName = "2.11.39"
    val baseVersionCode = 211039

    fun queryBuildNumber(): Int {
        val fromProperty = (rootProject.findProperty("buildNumber") as? String)?.trim()
        val raw = fromProperty?.takeIf { it.isNotEmpty() }
            ?: (queryConfigProperty("build.number") as? String)?.trim()
        return raw?.toIntOrNull()?.coerceAtLeast(0) ?: 0
    }

    val buildNumber = queryBuildNumber()
    val effectiveVersionName = if (buildNumber > 0) "$baseVersionName-build.$buildNumber" else baseVersionName
    val effectiveVersionCode = baseVersionCode + buildNumber

    // MihomoExit: auto-update manifest URL. Defaults to the latest GitHub Release asset; can be
    // overridden for local testing via -PupdateManifestUrl=... or local.properties `update.manifest.url`.
    val defaultUpdateManifestUrl =
        "https://github.com/fdvecbtwdh/MihomoExitAndroid/releases/latest/download/latest-android.json"
    val updateManifestUrl: String = (rootProject.findProperty("updateManifestUrl") as? String)?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: (queryConfigProperty("update.manifest.url") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: defaultUpdateManifestUrl

    // MihomoExit: fork signing key (kept outside the repo). CI provides it via env vars decoded
    // from GitHub Secrets; locally it comes from local.properties `mihomoexit.signing.*`.
    // When absent, debug builds fall back to the default debug keystore (old behaviour).
    fun queryForkSigning(): Properties? {
        val props = Properties()
        val envPath = System.getenv("MIHOMOEXIT_KEYSTORE_PATH")
        if (!envPath.isNullOrBlank()) {
            props.setProperty("keystore", envPath)
            props.setProperty("storePassword", System.getenv("MIHOMOEXIT_KEYSTORE_PASSWORD").orEmpty())
            props.setProperty("alias", System.getenv("MIHOMOEXIT_KEY_ALIAS").orEmpty())
            props.setProperty("keyPassword", System.getenv("MIHOMOEXIT_KEY_PASSWORD").orEmpty())
        } else {
            props.setProperty(
                "keystore",
                (queryConfigProperty("mihomoexit.signing.keystore") as? String)?.trim().orEmpty()
            )
            props.setProperty(
                "storePassword",
                (queryConfigProperty("mihomoexit.signing.password") as? String)?.trim().orEmpty()
            )
            props.setProperty(
                "alias",
                (queryConfigProperty("mihomoexit.signing.alias") as? String)?.trim().orEmpty()
            )
            props.setProperty(
                "keyPassword",
                (queryConfigProperty("mihomoexit.signing.key.password") as? String)?.trim().orEmpty()
            )
        }
        val file = File(props.getProperty("keystore", ""))
        if (!file.isFile || props.getProperty("alias", "").isBlank() ||
            props.getProperty("storePassword", "").isBlank()
        ) {
            return null
        }
        if (props.getProperty("keyPassword", "").isBlank()) {
            props.setProperty("keyPassword", props.getProperty("storePassword"))
        }
        return props
    }

    val forkSigning = queryForkSigning()

    extensions.configure<BaseExtension> {
        buildFeatures.buildConfig = true
        defaultConfig {
            if (isApp) {
                val customApplicationId = queryConfigProperty("custom.application.id") as? String?
                applicationId = customApplicationId.takeIf { it?.isNotBlank() == true } ?: "org.mihomoexit.android"
            }

            project.name.let { name ->
                namespace = if (name == "app") "com.github.kr328.clash"
                else "com.github.kr328.clash.$name"
            }

            minSdk = 21
            targetSdk = 35

            versionName = effectiveVersionName
            versionCode = effectiveVersionCode

            if (isApp) {
                buildConfigField("String", "UPDATE_MANIFEST_URL", "\"$updateManifestUrl\"")
                buildConfigField("int", "BASE_VERSION_CODE", baseVersionCode.toString())
                buildConfigField("int", "BUILD_NUMBER", buildNumber.toString())
            }

            resValue("string", "release_name", "v${effectiveVersionName}")
            resValue("integer", "release_code", "${effectiveVersionCode}")

            ndk {
                abiFilters += queryBuildAbis()
            }

            externalNativeBuild {
                cmake {
                    abiFilters(*queryBuildAbis().toTypedArray())
                }
            }

            if (!isApp) {
                consumerProguardFiles("consumer-rules.pro")
            } else {
                setProperty("archivesBaseName", "mihomoexit-$effectiveVersionName")
            }
        }

        ndkVersion = "29.0.14206865"

        compileSdkVersion(defaultConfig.targetSdk!!)

        if (isApp) {
            packagingOptions {
                resources {
                    excludes.add("DebugProbesKt.bin")
                }
            }
        }

        productFlavors {
            flavorDimensions("feature")

            val removeSuffix = (queryConfigProperty("remove.suffix") as? String)?.toBoolean() == true

            create("alpha") {
                isDefault = true
                dimension = flavorDimensionList[0]
                if (!removeSuffix) {
                    versionNameSuffix = ".Alpha"
                }


                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")

                resValue("string", "launch_name", "@string/launch_name_alpha")
                resValue("string", "application_name", "@string/application_name_alpha")

                // MihomoExit: no applicationIdSuffix, the package id stays org.mihomoexit.android
                // for every flavor so it can coexist with CMFA / Clash Meta.
            }

            create("meta") {

                dimension = flavorDimensionList[0]
                if (!removeSuffix) {
                    versionNameSuffix = ".Meta"
                }

                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")

                resValue("string", "launch_name", "@string/launch_name_meta")
                resValue("string", "application_name", "@string/application_name_meta")

                // MihomoExit: see alpha flavor above (no applicationIdSuffix).
            }
        }

        sourceSets {
            getByName("meta") {
                java.srcDirs("src/foss/java")
            }
            getByName("alpha") {
                java.srcDirs("src/foss/java")
            }
        }

        signingConfigs {
            val keystore = rootProject.file("signing.properties")
            if (keystore.exists()) {
                create("release") {
                    val prop = Properties().apply {
                        keystore.inputStream().use(this::load)
                    }

                    storeFile = rootProject.file("release.keystore")
                    storePassword = prop.getProperty("keystore.password")!!
                    keyAlias = prop.getProperty("key.alias")!!
                    keyPassword = prop.getProperty("key.password")!!
                }
            }
            if (forkSigning != null) {
                create("fork") {
                    storeFile = File(forkSigning.getProperty("keystore"))
                    storePassword = forkSigning.getProperty("storePassword")
                    keyAlias = forkSigning.getProperty("alias")
                    keyPassword = forkSigning.getProperty("keyPassword")
                    // MihomoExit: AGP defaults to v1+v2 only. Some devices/ROMs reject APKs that
                    // lack an APK Signature Scheme v3 block ("missing certificate"), so sign with
                    // v1 (older Android) + v2 + v3 explicitly. Verified in CI with apksigner.
                    enableV1Signing = true
                    enableV2Signing = true
                    enableV3Signing = true
                    enableV4Signing = false
                }
            }
        }

        buildTypes {
            named("release") {
                isMinifyEnabled = isApp
                isShrinkResources = isApp
                signingConfig = signingConfigs.findByName("fork")
                    ?: signingConfigs.findByName("release")
                    ?: signingConfigs["debug"]
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
                )
            }
            named("debug") {
                versionNameSuffix = ".debug"
                // Stable fork signature so update APKs can be installed over older ones.
                signingConfigs.findByName("fork")?.let { signingConfig = it }
            }
        }

        buildFeatures.apply {
            dataBinding {
                isEnabled = name != "hideapi"
            }
        }

        if (isApp) {
            this as AppExtension

            splits {
                abi {
                    isEnable = true
                    isUniversalApk = true
                    reset()
                    include(*queryBuildAbis().toTypedArray())
                }
            }
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }
    }
}

task("clean", type = Delete::class) {
    delete(rootProject.buildDir)
}

tasks.wrapper {
    distributionType = Wrapper.DistributionType.ALL

    doLast {
        val sha256 = URL("$distributionUrl.sha256").openStream()
            .use { it.reader().readText().trim() }

        file("gradle/wrapper/gradle-wrapper.properties")
            .appendText("distributionSha256Sum=$sha256")
    }
}