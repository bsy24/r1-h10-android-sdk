import java.util.Properties

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

val captureSettings = Properties().apply {
    val configFile = rootProject.file("capture.local.properties")
    if (configFile.isFile) configFile.inputStream().use { load(it) }
}
fun captureSetting(key: String, format: Regex): String {
    val value = captureSettings.getProperty(key, "").trim()
    require(value.isEmpty() || format.matches(value)) { "Invalid $key in capture.local.properties" }
    return value
}
val addressPattern = Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
android { namespace = "com.ringfitness.capture.demo"; compileSdk = 36
 defaultConfig {
    applicationId = "com.ringfitness.capture.joint"; minSdk = 30; targetSdk = 36; versionCode = 17; versionName = "1.0.16"
    resValue("string", "cloud_share", captureSetting("CLOUD_SHARE", Regex("[A-Za-z0-9_-]{1,128}")))
    resValue("string", "ring_address", captureSetting("RING_ADDRESS", addressPattern))
    resValue("string", "polar_address", captureSetting("POLAR_ADDRESS", addressPattern))
 }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
 testOptions.unitTests.isIncludeAndroidResources = true
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) } }
dependencies {
 implementation(project(":sdk"))
 testImplementation("junit:junit:4.13.2")
 testImplementation("org.robolectric:robolectric:4.16.1")
}
