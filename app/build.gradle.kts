plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    id("com.google.gms.google-services") apply false // Firebase
    id("com.google.firebase.crashlytics")  // Firebase Crashlytics
}

// Load keystore properties
import java.util.Properties
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) load(keystorePropertiesFile.inputStream())
}
val localPropertiesFile = rootProject.file("local.properties")
val localProperties = Properties().apply {
    if (localPropertiesFile.exists()) load(localPropertiesFile.inputStream())
}

fun configValue(key: String, defaultValue: String): String {
    return providers.gradleProperty(key).orNull
        ?: localProperties.getProperty(key)
        ?: defaultValue
}

val releaseBaseUrl = "https://api.avoqado.io/api/v1"
val defaultDebugBaseUrl = "https://patchiest-noncommemorational-willia.ngrok-free.dev/api/v1"
// Sin diagonal final, como `releaseBaseUrl`: el código arma `"${ApiConstants.BASE_URL}/mobile/…"` y Retrofit le pone su propia "/".
// Con `-Pavoqado.devBaseUrl=http://…/api/v1/` salía `/api/v1//mobile/…` y 24 pruebas de rutas exactas fallaban (hz:9520ac8a:D3).
val debugBaseUrl = configValue("avoqado.devBaseUrl", defaultDebugBaseUrl).trim().trimEnd('/')
// Isolated device QA can coexist with DEV and production without replacing their sessions.
val debugApplicationIdSuffix = configValue("avoqado.devApplicationIdSuffix", ".dev").trim()
check(debugApplicationIdSuffix.matches(Regex("\\.[a-z][a-z0-9_]*"))) { "Invalid development application suffix" }
// An isolated local QA package has no Firebase client. Regular DEV/release keep their configuration.
if (debugApplicationIdSuffix == ".dev") {
    apply(plugin = "com.google.gms.google-services")
} else {
    check(gradle.startParameter.taskNames.none { it.contains("release", ignoreCase = true) }) {
        "An isolated local QA package cannot be used for a release build"
    }
}

check(debugBaseUrl != releaseBaseUrl) {
    "Debug/development BASE_URL must not point to production. " +
        "Set avoqado.devBaseUrl in local.properties or pass -Pavoqado.devBaseUrl=..."
}

// Base del DASHBOARD (dominio distinto al del API). Es donde vive la página de
// recibo del cliente final — la que tiene calificación Y autofactura (CFDI).
// Sólo se usa como RESPALDO para el QR del ticket: lo normal es que el server
// mande la URL ya armada en `digitalReceipt.receiptUrl`. Espeja el FRONTEND_URL
// del backend (avoqado-server/render.yaml).
val releaseDashboardUrl = "https://dashboard.avoqado.io"
// 🔴 El debug apunta al dashboard de PRODUCCIÓN a propósito (2026-09-18).
//
// Antes el default era `https://develop.avoqado-web-dashboard.pages.dev`, un dominio que **no
// resuelve** — medido ese día con `host` desde la Mac y visto en una Sunmi: Chrome abría con
// `DNS_PROBE_FINISHED_NXDOMAIN`. Nadie lo había notado porque esta constante sólo se usaba como
// respaldo del QR del ticket, y el servidor normalmente manda la URL ya armada.
//
// Al añadir el directorio «Configurar en el panel web» (22 enlaces al dashboard) la constante
// pasó a usarse de verdad, y cada enlace caía en esa pantalla de error. No existe un dashboard de
// desarrollo al que mandar a nadie, y el negocio que el founder mira desde el APK dev es el REAL,
// así que producción es el destino correcto. Quien tenga uno propio lo pasa con
// `-Pavoqado.devDashboardUrl=...`, que sigue funcionando igual.
val defaultDebugDashboardUrl = releaseDashboardUrl
val debugDashboardUrl = configValue("avoqado.devDashboardUrl", defaultDebugDashboardUrl).trim()

android {
    namespace = "com.avoqado.pos"
    // Android 16 (API 36). Play RECHAZA actualizaciones que no lo targeteen a
    // partir del 30/08/2026 — no es opcional ni cosmético.
    compileSdk = 36

    defaultConfig {
        applicationId = "com.avoqado.pos"
        minSdk = 26
        targetSdk = 36
        versionCode = 73
        versionName = "2.25.85"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "BASE_URL", "\"$releaseBaseUrl\"")
        buildConfigField("String", "DASHBOARD_URL", "\"$releaseDashboardUrl\"")
        buildConfigField("String", "ENVIRONMENT_NAME", "\"production\"")

        // App label per environment (overridden in debug below). Manifest reads ${appLabel}.
        // Corto A PROPÓSITO: el lanzador recorta a ~10-12 caracteres, así que
        // "Avoqado - Punto de venta" se leería "Avoqado - …" bajo el icono. El nombre
        // largo vive en el TÍTULO de la ficha de Play Store, que es lo que alimenta la
        // búsqueda de la tienda — `android:label` no influye en ese ranking.
        manifestPlaceholders["appLabel"] = "Avoqado"
    }

    signingConfigs {
        create("release") {
            storeFile = file("../${keystoreProperties["storeFile"] ?: "avoqado-release.keystore"}")
            storePassword = keystoreProperties["storePassword"] as? String ?: ""
            keyAlias = keystoreProperties["keyAlias"] as? String ?: "avoqado"
            keyPassword = keystoreProperties["keyPassword"] as? String ?: ""
        }
    }

    buildTypes {
        debug {
            // Distinct package so DEV (ngrok) and PROD (api.avoqado.io) coexist on the same device.
            applicationIdSuffix = debugApplicationIdSuffix
            versionNameSuffix = "-dev"
            manifestPlaceholders["appLabel"] = if (debugApplicationIdSuffix == ".dev") "Avoqado DEV" else "Avoqado QA"
            isMinifyEnabled = false
            buildConfigField("String", "BASE_URL", "\"$debugBaseUrl\"")
            buildConfigField("String", "DASHBOARD_URL", "\"$debugDashboardUrl\"")
            buildConfigField("String", "ENVIRONMENT_NAME", "\"development\"")
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            ndk { debugSymbolLevel = "FULL" }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric (pruebas de pantallas Compose en la JVM) lee el manifiesto y los recursos de la app.
        unitTests.isIncludeAndroidResources = true
        // Un solo proceso para toda la suite junta memoria de clase en clase (154 MB → 562 MB medido el 28-oct, y
        // creciendo con cada prueba nueva): reiniciarlo cada 150 clases la acota, por grande que sea la suite.
        unitTests.all {
            it.maxHeapSize = "2g"
            it.forkEvery = 150
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // Firebase (Crashlytics: reportar errores en producción, ej. una impresora que no responde,
    // que hoy mueren en la pantalla del cajero sin dejar rastro). Mismo BOM y patrón que
    // avoqado-tpv, que ya lo tiene en producción.
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-crashlytics-ktx")
    implementation("com.google.firebase:firebase-analytics-ktx")  // Requerido por Crashlytics

    // Compose BOM
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    // Navigation
    implementation(libs.navigation.compose)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // Networking
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.kotlinx.serialization.json)

    // Storage
    implementation(libs.security.crypto)
    implementation(libs.datastore.preferences)

    // Biometric
    implementation(libs.biometric)

    // Entrar con Google en una pestaña de incógnito de Chrome (Auth Tab efímera; hz:6bfcd3a1:D1)
    implementation(libs.browser)

    // Image Loading
    implementation(libs.coil.compose)

    // AndroidX Core
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.activity.compose)

    // Camera & Barcode
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
    implementation(libs.barcode.scanning)
    // QR para la pantalla del cliente (recibo digital) — misma versión que avoqado-tpv.
    implementation("com.google.zxing:core:3.5.3")

    // Impresora TÉRMICA INTEGRADA de los POS Sunmi (D3, T3, V2…). No es un
    // periférico: no aparece por USB, Bluetooth ni red — vive detrás del
    // servicio AIDL `woyou.aidlservice.jiuiv5`. Se usa el SDK oficial en vez de
    // escribir el AIDL a mano porque el orden de los métodos define los
    // transaction ids: equivocarse no falla, invoca OTRA función de la impresora.
    // En equipos no-Sunmi el bind falla y todo queda igual que antes.
    implementation("com.sunmi:printerlibrary:1.0.24")

    // Básculas USB/serial (RS-232 mediante adaptador USB y puertos virtuales USB).
    // El parser del protocolo sigue siendo propio y se activa sólo con un ScaleProfile
    // certificado por terminal.
    implementation("com.github.mik3y:usb-serial-for-android:3.10.0")

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Adaptive Layout
    implementation(libs.material3.window.size)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.turbine)
    testImplementation(libs.sqlite.jdbc)
    // Pantallas Compose en la JVM (SeccionAlLlegarPantallaTest): Robolectric + el probador de Compose; su actividad vive en el manifiesto de debug.
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // La misma que ya trae Robolectric, visible para compilar: con ella una prueba entrega en cada espera lo que contestó la red.
    testImplementation("androidx.test.espresso:espresso-idling-resource:3.6.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // `org.json` del SDK es un stub en los tests JVM (`unitTests.isReturnDefaultValues`): devuelve
    // valores por default en vez de parsear. Sin la implementación real, un test de parseo pasaría
    // con el código roto — que es exactamente lo que no queremos de un test.
    testImplementation("org.json:json:20231013")

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

// ─────────────────────────────────────────────────────────────────────────────
// Guardia: un emoji en el NOMBRE de un test rompe la caché de build de Gradle
// ─────────────────────────────────────────────────────────────────────────────
// Kotlin bautiza las clases anónimas de un test con el nombre del test, así que
// `fun \`🔴 el carrito cobra exacto\`() { ... }` genera un ARCHIVO llamado
// `…Test$🔴 el carrito cobra exacto$1.class`. El packer de la caché no puede hacer
// stat de ese archivo en este filesystem y `transformDebugUnitTestClassesWithAsm`
// revienta con «Could not get file mode for …» — un fallo que NO es del código, que
// no trae mensaje útil, y que ya costó una investigación completa (2026-08-20).
//
// Verificado ese mismo día: acentos y em-dash (—) SÍ funcionan; conviven 116 .class
// con ellos. Sólo los emoji rompen. En el KDoc o comentario de arriba el emoji es
// inofensivo: sólo el nombre entre backticks genera nombre de archivo.
val checkNoEmojiInTestNames by tasks.registering {
    group = "verification"
    description = "Falla si un nombre de test entre backticks trae emoji (rompe la caché de Gradle)"

    val testSources = fileTree("src/test") { include("**/*.kt") }
    val marker = layout.buildDirectory.file("tmp/checkNoEmojiInTestNames.ok")
    val root = projectDir
    inputs.files(testSources)
    outputs.file(marker)

    doLast {
        val funName = Regex("""fun\s+`([^`]*)`""")
        // Rangos por CODE POINT, no por char: el regex de Java trabaja por code point, así que
        // un par suplente (\uD83D\uDD34) NUNCA casa escrito como dos elementos de clase —
        // verificado con la sonda del 2026-08-20, que se escapaba en silencio.
        // \x{10000}+ = todo el plano astral (🔴 🟠 🟡 🟢 …); el resto, pictográficos del BMP
        // (✅ ❌ ⚠ ⚪) y el selector de variación. Acentos, em-dash, flechas y «» quedan fuera.
        val emoji = Regex("""[\x{10000}-\x{10FFFF}\x{2600}-\x{27BF}\x{2B00}-\x{2BFF}\x{FE0F}]""")
        val offenders = mutableListOf<String>()
        testSources.files.sorted().forEach { file ->
            file.readLines().forEachIndexed { idx, line ->
                val name = funName.find(line)?.groupValues?.get(1) ?: return@forEachIndexed
                if (emoji.containsMatchIn(name)) {
                    offenders += "${file.relativeTo(root)}:${idx + 1}  $name"
                }
            }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException(buildString {
                appendLine("Emoji en nombres de test — rompen la caché de build de Gradle:")
                offenders.forEach { appendLine("    $it") }
                appendLine()
                appendLine("Kotlin nombra las clases anónimas con el nombre del test, y el packer de la caché")
                appendLine("no puede leer un archivo con emoji: transformDebugUnitTestClassesWithAsm falla con")
                appendLine("«Could not get file mode for …», sin decir que la causa es el nombre.")
                appendLine("Quita el emoji del nombre (la convención aquí es P1/P2/P3);")
                appendLine("en el KDoc o comentario de arriba sí puede quedarse.")
            })
        }
        marker.get().asFile.apply { parentFile.mkdirs(); writeText("ok\n") }
    }
}

tasks.withType<Test>().configureEach { dependsOn(checkNoEmojiInTestNames) }
