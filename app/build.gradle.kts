plugins {
    id("com.android.application")
}

val keystoreFile = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val keystorePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val keyAliasName = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }
val keyPasswordValue = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasReleaseSigning =
    keystoreFile != null && keystorePassword != null &&
        keyAliasName != null && keyPasswordValue != null

android {
    namespace = "io.github.jiuqian3.playupdateenhance"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.jiuqian3.playupdateenhance"
        minSdk = 26
        targetSdk = 34
        versionCode = 240
        versionName = "2.4.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystoreFile!!)
                storePassword = keystorePassword!!
                keyAlias = keyAliasName!!
                keyPassword = keyPasswordValue!!
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Without repository secrets, CI falls back to the debug key so the
            // build still produces an installable test APK. Such an APK cannot
            // overlay an install signed with the fixed release key.
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.version",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    // Provided by the LSPosed framework inside hooked processes.
    compileOnly("io.github.libxposed:api:102.0.0")
    // Bundled: module-side service client and XposedProvider.
    implementation("io.github.libxposed:service:102.0.0")
}
