plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }

// The phone companion: watches and controls printers, starts prints prepared elsewhere, does not slice.
// A new app beside the old one (:app). It takes the old app's printer clients (:transport, :domain) and nothing of its
// screens, slicer or start path. Plan and rules: NIA-wxWidget/report/COMPANION_PLAN.md.
android {
 namespace = "com.nozzleitall.companion"
 compileSdk = 36
 defaultConfig {
  // The companion takes over the old app's Play record. Debug builds carry a suffix so that a look-build installs
  // beside the old app on a test phone and never replaces it or its saved printers.
  applicationId = "com.nozzleitall.app"; minSdk = 28; targetSdk = 36
  versionCode = (providers.gradleProperty("companionVersionCode").orNull ?: "1").toInt()
  versionName = providers.gradleProperty("companionVersionName").orNull ?: "0.0.1"
  testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
 }
 buildTypes {
  // -PcompanionIdSuffix=.companion.devtest builds the debug app under another ID, with its own data, for the on-phone
  // tests: a phone whose debug app holds real job records keeps them, and the tests still find an empty job folder.
  // -PcompanionAppLabel names that copy on the phone's launcher.
  debug { applicationIdSuffix = providers.gradleProperty("companionIdSuffix").orNull ?: ".companion.debug"; versionNameSuffix = "-debug"
   manifestPlaceholders["appLabel"] = providers.gradleProperty("companionAppLabel").orNull ?: "@string/app_name" }
  release { manifestPlaceholders["appLabel"] = "@string/app_name" }
 }
 buildFeatures { compose = true }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
 // As in :app: Netty's jars (through the MQTT client in :transport) each carry a copy of these files.
 packaging { resources { excludes += "META-INF/INDEX.LIST"; pickFirsts += "META-INF/io.netty.versions.properties" } }
}
dependencies {
 implementation(project(":transport"))
 implementation(platform("androidx.compose:compose-bom:2026.06.00"))
 implementation("androidx.activity:activity-compose:1.11.0")
 implementation("androidx.compose.material3:material3")
 // Material icons (Apache 2.0): the controls page and the upload screens. R8 keeps only the icons used in a release build.
 implementation("androidx.compose.material:material-icons-extended")
 implementation("androidx.compose.ui:ui")
 implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
 // The home-screen widget, as in the old app.
 implementation("androidx.glance:glance-appwidget:1.2.0")
 // The developer's Scan probe only (src/debug): the Turntable capture path through CameraX (Apache 2.0;
 // THIRD_PARTY_NOTICES.md). Debug builds only for now.
 debugImplementation("androidx.camera:camera-core:1.7.0")
 debugImplementation("androidx.camera:camera-camera2:1.7.0")
 debugImplementation("androidx.camera:camera-lifecycle:1.7.0")
 // The developer's Scan probe only (src/debug): ARCore, under Google's ARCore Additional Terms of Service (not an open
 // source licence; THIRD_PARTY_NOTICES.md). Not in release builds.
 debugImplementation("com.google.ar:core:1.58.0")
 testImplementation("junit:junit:4.13.2")
 testImplementation("org.json:json:20240303")
 androidTestImplementation("androidx.test:runner:1.6.2")
 androidTestImplementation("junit:junit:4.13.2")
}
