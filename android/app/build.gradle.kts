import com.android.build.api.variant.BuildConfigField
import com.google.gms.googleservices.GoogleServicesPlugin

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.google.services)
}

// Firebase needs a user-supplied app/google-services.json. Without it the app still builds;
// push registration is skipped at runtime (see push/RegisterDeviceWorker).
googleServices {
    missingGoogleServicesStrategy = GoogleServicesPlugin.MissingGoogleServicesStrategy.WARN
}

// GitHub Actions passes its run number, so every published build is newer than the last.
val buildNumber = (project.findProperty("buildNumber") as String?)?.toInt() ?: 1

android {
    namespace = "codes.thisguy.apps.flarephone"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "codes.thisguy.apps.flarephone"
        minSdk = 37
        targetSdk = 37
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }

    flavorDimensions += "backend"
    productFlavors {
        // In-process fake backend with loopback media: runs with no server.
        create("mock") {
            dimension = "backend"
        }
        // Real backend implementing docs/backend-api.yaml.
        create("prod") {
            dimension = "backend"
            val url = (project.findProperty("backendBaseUrl") as String?) ?: "https://api.flarephone.app/v1/"
            buildConfigField("String", "BACKEND_BASE_URL", "\"$url\"")
        }
    }

    buildTypes {
        // The private app of the Workspace, whatever the flavor: moving from mock to prod is then an
        // ordinary update. Google Play never lets a private app become public, so it has its own id
        // and leaves the main one free. GitHub Actions signs it.
        release {
            applicationIdSuffix = ".internal"
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // The build type the unit tests run against: release on main, where it is what gets published.
    testBuildType = (project.findProperty("testBuildType") as String?) ?: "debug"
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.jvmArgs("-XX:+UseParallelGC", "-XX:TieredStopAtLevel=1")
            it.inputs.file(rootProject.file("../docs/sealing-vector.json"))
        }
    }
    lint {
        // The lint tasks check everything; release builds would run a part of it a second time.
        checkReleaseBuilds = false
        ignoreTestSources = true
    }
}

androidComponents {
    // Beside a debug build of prod on the same phone.
    onVariants(selector().withName("mockDebug")) {
        it.applicationId.set("codes.thisguy.apps.flarephone.mock")
    }
    onVariants(selector().withFlavor("backend" to "prod")) {
        // Runs only when prod is built; the other flavor needs no id.
        it.buildConfigFields?.put("GOOGLE_CLIENT_ID", provider {
            val id = project.findProperty("googleClientId")
                ?: throw GradleException("The prod flavor needs -PgoogleClientId=<web client id>, see README.md")
            BuildConfigField("String", "\"$id\"", null)
        })
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    constraints {
        // play-services (via Firebase) drags in Fragment 1.1.0, whose FragmentActivity breaks the
        // ActivityResult APIs used for permission requests; require a compatible version.
        implementation(libs.androidx.fragment)
    }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.retrofit)
    implementation(libs.retrofit.serialization)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.coil.compose)
    implementation(libs.webrtc)

    // Sign-in with Google, the permission for Drive, the key of the backup, the code scanner, Play Integrity.
    // The mock flavor has local stand-ins.
    "prodImplementation"(libs.googleid)
    "prodImplementation"(libs.play.services.auth)
    "prodImplementation"(libs.play.services.blockstore)
    "prodImplementation"(libs.play.services.code.scanner)
    "prodImplementation"(libs.play.integrity)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.zxing) // reads the code for the other phone
}
