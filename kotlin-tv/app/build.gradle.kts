import java.util.Properties

plugins { id("com.android.application"); kotlin("android") }
val signingProperties = Properties().apply { val config = rootProject.file("keystore.properties"); if (config.exists()) config.inputStream().use { load(it) } }
fun signingValue(env: String, key: String): String? = System.getenv(env) ?: signingProperties.getProperty(key)
// The repair package has its own update channel and must keep its original signing key.
val sideBySide = providers.gradleProperty("hongguotv.sideBySide").orNull == "true"
if (sideBySide) {
    require(!signingValue("HONGGUOTV_KEYSTORE", "storeFile").isNullOrBlank()) {
        "Playback-fix builds require the retained signing key via HONGGUOTV_KEYSTORE or keystore.properties."
    }
}

android {
    namespace = "com.hongguotv.nativeapp"
    compileSdk = 36
    defaultConfig {
        applicationId = if (sideBySide) "com.hongguotv.nativeapp.playbackfix" else "com.hongguotv.nativeapp"
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = System.getenv("HONGGUOTV_TEST_RUNNER") ?: "com.hongguotv.nativeapp.TvAcceptance"
        versionCode = System.getenv("HONGGUOTV_VERSION_CODE")?.toInt() ?: if (sideBySide) 35 else 66
        versionName = System.getenv("HONGGUOTV_VERSION_NAME") ?: if (sideBySide) "0.14.20-playbackfix" else "0.14.51-local"
        manifestPlaceholders["appLabel"] = if (sideBySide) "红果客厅影院 兼容版" else "红果客厅影院"
        buildConfigField("boolean", "SIDE_BY_SIDE", sideBySide.toString())
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        create("delivery") {
            storeFile = signingValue("HONGGUOTV_KEYSTORE", "storeFile")?.let { file(it) }
            storePassword = signingValue("HONGGUOTV_STORE_PASSWORD", "storePassword")
            keyAlias = signingValue("HONGGUOTV_KEY_ALIAS", "keyAlias")
            keyPassword = signingValue("HONGGUOTV_KEY_PASSWORD", "keyPassword")
        }
    }
    buildTypes {
        if (sideBySide) getByName("debug") { signingConfig = signingConfigs.getByName("delivery") }
        getByName("release") { signingConfig = signingConfigs.getByName("delivery"); isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17; isCoreLibraryDesugaringEnabled = true }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    packaging { resources.excludes += setOf("META-INF/versions/**", "META-INF/*.kotlin_module") }
}
dependencies {
    implementation("androidx.core:core:1.8.0")
    implementation("androidx.recyclerview:recyclerview:1.3.0")
    implementation("com.google.zxing:core:3.5.3")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(project(":core")) { exclude(group = "org.json") }
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-effect:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
