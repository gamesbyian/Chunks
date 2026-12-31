// The Android module of AYA, unmodified. PIN.md names the revision and says how to check it.
plugins { id("com.android.library") }

android {
    namespace = "dev.aya.android"
    compileSdk = 37
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { checkReleaseBuilds = false }
}

dependencies { implementation("androidx.core:core:1.15.0") }
