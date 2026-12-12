plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.lordmacu.inspector"
    compileSdk = 36
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.lordmacu.inspector"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("x86_64", "arm64-v8a") }
        // libinspector corre dentro de cada callback JVMTI de la app: siempre optimizado (tambien en el APK debug).
        // AGP pasa -DCMAKE_BUILD_TYPE=Debug a la variante debug; el argumento propio va despues y gana.
        externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } }
    }
    externalNativeBuild {
        cmake {
            path = file("../agent/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildTypes {
        release {
            // Firmado con la clave debug para que el APK de release sea instalable sin
            // configurar un keystore propio (es una herramienta de research, no va a Play).
            // Sin minify: la app usa reflexión y JVMTI, R8 la rompería.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging { jniLibs.useLegacyPackaging = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Pruebas de rendimiento opt-in: ./gradlew ... -Dinspector.perf=true
        unitTests.all { it.systemProperty("inspector.perf", System.getProperty("inspector.perf") ?: "false") }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("org.json:json:20231013") // org.json real en JVM puro (UiTreeTest); android.jar solo trae stubs
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
