// dotrino-native: la parte del ecosistema que una app NATIVA necesita para hablar con la
// bóveda sin WebView. Es un puerto MÍNIMO del pilar JS (@dotrino/identity + el cable de
// @dotrino/proxy-client), y cada pieza se comprueba contra vectores que genera el propio
// pilar JS (`../../test-vectors/gen.mjs`): si el JS cambia, estas pruebas lo dicen.
import java.util.Properties

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// La Identidad MÍNIMA que exige esta librería: sube solo con un cambio incompatible (ver el archivo).
val identityVersion = Properties().apply { file("../identity-version.properties").reader().use { load(it) } }
val identityMinCode: String = identityVersion.getProperty("minVersionCode") ?: error("identity-version.properties: minVersionCode missing")

android {
    namespace = "com.dotrino.sdk"
    compileSdk = 36
    defaultConfig {
        minSdk = 31
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")   // R8 en las apps (ver el archivo)
        buildConfigField("long", "IDENTITY_MIN_VERSION_CODE", "${identityMinCode}L")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests.isReturnDefaultValues = false
        // El buzón en partes se prueba con más de 128 MB (dos partes de 64 MB y un trozo).
        unitTests.all { it.maxHeapSize = "2g" }
    }
    // Los MISMOS vectores de oro que prueba iOS: un solo archivo, sacado del pilar JS.
    sourceSets["test"].resources.srcDir("../../Tests/DotrinoNativeTests/Resources")
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // QR (DotrinoQr): ZXing core — Java puro, sin red ni telemetría. Android no trae un lector
    // de QR sin los servicios de Google, y eso sí sería un SDK de terceros en el aparato.
    implementation("com.google.zxing:core:3.5.3")
    // The web screen of the profile (DotrinoWebActivity): the bridge to the identity, by origin.
    implementation("androidx.webkit:webkit:1.12.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}
