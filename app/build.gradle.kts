import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Signing secrets live outside the build script: keystore/keystore.properties (git-ignored) or env vars.
val ksProps = Properties().also { p ->
    rootProject.file("keystore/keystore.properties").takeIf { it.isFile }?.inputStream()?.use { p.load(it) }
}
fun ks(key: String, env: String): String? = System.getenv(env) ?: ksProps.getProperty(key)
val hasReleaseKey = ks("storePassword", "SHAREON_STORE_PASSWORD") != null

// OAuth apps for Dropbox / OneDrive / Box, registered by the developer: oauth.properties (git-ignored) or env vars.
// Empty values hide that provider; a company can still supply its own through managed configuration.
val oauthProps = Properties().also { p ->
    rootProject.file("oauth.properties").takeIf { it.isFile }?.inputStream()?.use { p.load(it) }
}
fun oauth(key: String, env: String): String = (System.getenv(env) ?: oauthProps.getProperty(key) ?: "").replace("\"", "")

android {
    namespace = "app.shareon"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.shareon"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "1.4.0"
        buildConfigField("String", "DROPBOX_APP_KEY", "\"${oauth("dropbox.appKey", "SHAREON_DROPBOX_APP_KEY")}\"")
        buildConfigField("String", "ONEDRIVE_CLIENT_ID", "\"${oauth("onedrive.clientId", "SHAREON_ONEDRIVE_CLIENT_ID")}\"")
        buildConfigField("String", "BOX_CLIENT_ID", "\"${oauth("box.clientId", "SHAREON_BOX_CLIENT_ID")}\"")
        buildConfigField("boolean", "GDRIVE_ENABLED", (oauth("google.enabled", "SHAREON_GDRIVE_ENABLED") == "true").toString())
        buildConfigField("String", "BOX_CLIENT_SECRET", "\"${oauth("box.clientSecret", "SHAREON_BOX_CLIENT_SECRET")}\"")
    }

    signingConfigs {
        if (hasReleaseKey) create("release") {
            storeFile = rootProject.file("keystore/" + (ks("storeFile", "SHAREON_STORE_FILE") ?: "shareon-upload.jks"))
            storePassword = ks("storePassword", "SHAREON_STORE_PASSWORD")
            keyAlias = ks("keyAlias", "SHAREON_KEY_ALIAS") ?: "shareon"
            keyPassword = ks("keyPassword", "SHAREON_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/**/module-info.class",
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*",
                "META-INF/*.kotlin_module", "META-INF/INDEX.LIST",
                "META-INF/BCKEY.*", "META-INF/BC*.SF", "META-INF/BC*.RSA", "META-INF/BC*.DSA",
            )
        }
    }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        disable += setOf("MissingTranslation", "GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

dependencies {
    implementation(project(":core"))
    implementation("org.slf4j:slf4j-nop:2.0.20")

    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")

    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.biometric:biometric:1.4.0")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // Keyed app states: status reported back to the MDM console.
    implementation("androidx.enterprise:enterprise-feedback:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    // Robolectric 4.14.1 brings guava 33.3.1-jre (GHSA-xxph-c9ww-hj94); unit tests only (ADR-59).
    testImplementation("com.google.guava:guava:33.8.0-jre")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
