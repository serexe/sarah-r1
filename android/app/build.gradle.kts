import java.security.MessageDigest
import java.util.Properties

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }

// Private, one-candidate approval scope. Missing inputs disable recovery, never broaden it.
val recoveryApproval = Properties().apply {
 val source = rootProject.file(".local-review/exact-local-recovery.properties")
 if (source.isFile) source.inputStream().use { load(it) }
}
fun recoveryHash(name: String): String = (recoveryApproval.getProperty(name) ?: "").also {
 require(it.isEmpty() || it.matches(Regex("[0-9a-f]{12}"))) { "Invalid local recovery approval" }
}

android {
 namespace = "com.serexe.sarah"
 compileSdk = 35
 signingConfigs {
  create("localReview") {
   val secret = rootProject.file(".local-review/signing-pass")
   storeFile = rootProject.file(".local-review/review.jks")
   storePassword = if(secret.isFile) secret.readText().trim() else "not-configured"
   keyAlias = "sarah-review"
   keyPassword = storePassword
  }
 }
 defaultConfig {
  applicationId = "com.serexe.sarah"; minSdk = 26; targetSdk = 35
  testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  buildConfigField("String", "RECOVERY_REQUEST_HASH", "\"${recoveryHash("requestHash")}\"")
  buildConfigField("String", "RECOVERY_CONVERSATION_HASH", "\"${recoveryHash("conversationHash")}\"")
 }
 // Both flavors share applicationId, code, storage, Keystore namespace and signing.
 // Different version codes allow ordinary signed upgrades from v50/v52; never install both together.
 flavorDimensions += "device"
 productFlavors {
  create("phone") {
   dimension = "device"; versionCode = 69; versionName = "0.1.69-phone-core-isolation-review"
   testInstrumentationRunner = "com.serexe.sarah.PhoneHandoffRunner"
   buildConfigField("String", "WAKE_PHRASE", "\"Hey Sarah\"")
   buildConfigField("String", "WAKE_RESULT_ALIAS", "\"HEY_SARAH\"")
   buildConfigField("float", "WAKE_KEYWORD_THRESHOLD", "0.25f")
   buildConfigField("boolean", "CLARIFICATION_FOLLOWUP", "false")
   buildConfigField("boolean", "LENOVO_NOISE_TRIAL", "false")
   ndk { abiFilters += "arm64-v8a" }
  }
  create("lenovo") {
   dimension = "device"; versionCode = 70; versionName = "0.1.70-lenovo-core-isolation-review"
   testInstrumentationRunner = "com.serexe.sarah.LenovoCoreRunner"
   buildConfigField("String", "WAKE_PHRASE", "\"Nova\"")
   buildConfigField("String", "WAKE_RESULT_ALIAS", "\"NOVA\"")
   buildConfigField("float", "WAKE_KEYWORD_THRESHOLD", "0.24f")
   buildConfigField("boolean", "CLARIFICATION_FOLLOWUP", "true")
   buildConfigField("boolean", "LENOVO_NOISE_TRIAL", "true")
   ndk { abiFilters += "armeabi-v7a" }
  }
 }
 buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("localReview") }; release { isMinifyEnabled = false } }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
 buildFeatures { compose = true; buildConfig = true }
 packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
 testOptions { unitTests.isReturnDefaultValues = true }
}
val verifySherpaAar by tasks.registering {
 doLast {
  val digest = MessageDigest.getInstance("SHA-256").digest(file("libs/sherpa-onnx-2.0.1.aar").readBytes()).joinToString("") { "%02x".format(it) }
  check(digest == "a8d09d1d32f3eb8520482c6d3d43fae674681c5b050385967c70a3c2c9bf0ee7") { "Pinned sherpa-onnx AAR checksum mismatch" }
 }
}
tasks.named("preBuild") { dependsOn(verifySherpaAar) }

dependencies {
 implementation(files("libs/sherpa-onnx-2.0.1.aar"))
 implementation(platform("androidx.compose:compose-bom:2025.04.01"))
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation("androidx.compose.ui:ui")
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.foundation:foundation")
 implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
 implementation("com.squareup.okhttp3:okhttp:4.12.0")
 testImplementation("junit:junit:4.13.2")
 testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
 testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
 testImplementation("org.json:json:20240303")
 androidTestImplementation("androidx.test.ext:junit:1.2.1")
 androidTestImplementation("androidx.test:core:1.6.1")
 androidTestImplementation("androidx.test:runner:1.6.2")
}
