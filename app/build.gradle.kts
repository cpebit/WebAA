import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Collections
import java.util.Locale

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.protobuf)
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protoc.get()}"
    }
    generateProtoTasks {
        all().configureEach {
            builtins {
                create("java") { option("lite") }
            }
        }
    }
}

// signing configs moved to prop file, outside of git
//val keystorePropertiesFile = rootProject.file("keystore.properties")
//val keystoreProperties = Properties()
//keystoreProperties.load(FileInputStream(keystorePropertiesFile))

// Robolectric 4.17 executes tests on API 36 and can load its latest SDK (37)
// for compile-time resources. Resolve separately to avoid version conflict resolution.
val robolectricSdks = listOf("16-robolectric-13921718-i7", "17-robolectric-15733970-i7").map { version ->
    configurations.detachedConfiguration(dependencies.create("org.robolectric:android-all-instrumented:$version")).apply {
        isTransitive = false
    }
}
val robolectricSdkDir = layout.buildDirectory.dir("robolectric-sdk")
val prepareRobolectricSdk = tasks.register<Sync>("prepareRobolectricSdk") {
    from(robolectricSdks)
    into(robolectricSdkDir)
}

android {
    namespace = "it.cpeb.teslaa"
    compileSdk = 36

    buildFeatures {
        viewBinding = false
        dataBinding = false
        buildConfig = true
    }


  /*  signingConfigs {
        create("config") {
            keyAlias = keystoreProperties["keyAlias"] as String
            keyPassword = keystoreProperties["keyPassword"] as String
            storeFile = file(keystoreProperties["storeFile"] as String)
            storePassword = keystoreProperties["storePassword"] as String
        }
    }
*/

    defaultConfig {
        applicationId = "it.cpeb.teslaa"
        minSdk = 26
        targetSdk = 36
        vectorDrawables.useSupportLibrary = true
        versionCode = 110
        buildConfigField("boolean", "PRIVATE_TEST_JOURNAL", "false")
        val sourceRevision = providers.environmentVariable("GITHUB_SHA").orElse("local").get()
        require(sourceRevision == "local" || sourceRevision.matches(Regex("[0-9a-fA-F]{40}")))
        buildConfigField("String", "SOURCE_REVISION", "\"$sourceRevision\"")
        versionName = "WebAA - Web Interface for Android Auto 4.2"
        multiDexEnabled = true
    }

    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android.txt"), "proguard-rules.pro")
//            signingConfig = signingConfigs.getByName("config")
        }
        debug {
            // Single private distribution variant; keep installed package and
            // signing identity for an in-place upgrade of the accepted R8 APK.
            isDebuggable = false
            buildConfigField("boolean", "PRIVATE_TEST_JOURNAL", "true")
            isMinifyEnabled = true
            applicationIdSuffix = ".upstreamtest"
            versionNameSuffix = " - Final (R8)"
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            //signingConfig signingConfigs.config
        }
    }

    flavorDimensions += "app"

    productFlavors {
        create("germanstore") {
            dimension = "app"
            applicationId = "it.cpeb.webaa"
            resValue("string", "app_name", "Web Interface for Android Auto™")
            versionName = "WebAA - Web Interface for Android Auto™ 4.2"
        }
    }

    sourceSets.getByName("main").res.srcDir(layout.buildDirectory.dir("generated/webaa-identities/res"))
    sourceSets.getByName("main").res.srcDir(layout.buildDirectory.dir("generated/webaa-frontend/res"))

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Match the PR29 Robolectric/JDK 21 runtime configuration.
            it.jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED")
            it.systemProperty("java.awt.headless", "true")
            it.dependsOn(prepareRobolectricSdk)
            it.systemProperty("robolectric.dependency.dir", robolectricSdkDir.get().asFile.absolutePath)
            it.inputs.dir(robolectricSdkDir).withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}


dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    constraints {
        testImplementation("com.google.guava:guava:33.7.2-jre") {
            because("GHSA-xxph-c9ww-hj94; unit-test classpath only")
        }
    }
    implementation(libs.androidx.navigation)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.eventbus)
    implementation(libs.protobuf)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.work.runtime)
    implementation(libs.material)
    implementation(libs.dexmaker)
    implementation(libs.websocket)
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)
    implementation(libs.tasker)
    implementation(libs.bouncycastle.prov)
    // Certificate generation exists only in IdentityProvisioningTest.
    testImplementation(libs.bouncycastle.pkix)
    implementation(libs.zxing.core)
    implementation(libs.google.code.scanner)
}

/*
 * Developer-only provisioning. No old APK, no key material in Git, and no
 * distribution of an APK with absent, expired or mismatched identities.
 */
val identitiesDir = layout.buildDirectory.dir("generated/webaa-identities/res/raw")
val verifyWebaaIdentities = tasks.register("verifyWebaaIdentities") {
    val identities = identitiesDir.get().asFile
    inputs.files(identities.resolve("aa_cert.p12"), identities.resolve("server.p12"))
    doLast {
        fun verify(name: String, password: String, hostname: String?) {
            val file = identities.resolve(name)
            check(file.isFile && file.length() in 1..65536) {
                "Missing or invalid WebAA identity: $name. Run bash tools/provision-identities.sh as a developer."
            }
            val store = KeyStore.getInstance("PKCS12")
            val pass = password.toCharArray()
            file.inputStream().use { store.load(it, pass) }
            val entries = Collections.list(store.aliases()).filter { store.isKeyEntry(it) }
            check(entries.size == 1) { "$name must contain exactly one private-key entry" }
            val alias = entries.single()
            val key = store.getKey(alias, pass) as? PrivateKey ?: error("$name has no private key")
            val leaf = store.getCertificate(alias) as? X509Certificate ?: error("$name has no X.509 certificate")
            leaf.checkValidity(Date())
            if (hostname != null) {
                leaf.checkValidity(Date(System.currentTimeMillis() + 7L * 86400000L))
                check(leaf.subjectAlternativeNames.orEmpty().any { it.size >= 2 && it[0] == 2 && hostname.equals(it[1].toString(), ignoreCase = true) }) {
                    "$name does not cover $hostname"
                }
            }
            val algorithm = when (key.algorithm.uppercase(Locale.ROOT)) {
                "RSA" -> "SHA256withRSA"
                "EC" -> "SHA256withECDSA"
                else -> error("Unsupported private-key algorithm in $name")
            }
            val sig = Signature.getInstance(algorithm)
            val challenge = "WebAA identity verification".toByteArray()
            sig.initSign(key)
            sig.update(challenge)
            val proof = sig.sign()
            sig.initVerify(leaf.publicKey)
            sig.update(challenge)
            check(sig.verify(proof)) { "$name key does not match certificate" }
            logger.lifecycle("WebAA verified $name; expires " + leaf.notAfter)
        }
        verify("aa_cert.p12", "webaa", null)
        verify("server.p12", "aa", "api.androidwheels.com")
    }
}
tasks.named("preBuild") { dependsOn(verifyWebaaIdentities) }


// frontend/src is the only editable browser implementation. The Android
// resource names and local endpoint are packaging differences, not a fork.
val frontendDir = rootProject.file("frontend/src")
val embeddedRaw = layout.buildDirectory.dir("generated/webaa-frontend/res/raw")
val embeddedRevision = android.defaultConfig.versionCode.toString()
val generateEmbeddedFrontend = tasks.register("generateEmbeddedFrontend") {
    // Capture serializable local values, not the Kotlin build script, in doLast.
    val sourceDirectory = frontendDir
    val outputDirectory = embeddedRaw.get().asFile
    val revision = embeddedRevision
    val assets = mapOf(
        "main.js" to "main.js",
        "async_decoder.js" to "async_decoder.js",
        "Decoder.js" to "decoder.js",
        "pcm-player.min.js" to "pcm_player.js",
        "mute.svg" to "mute.svg",
        "favicon.ico" to "favicon.ico",
        "index.html" to "index.html"
    )
    inputs.files(assets.keys.map { sourceDirectory.resolve(it) } + sourceDirectory.resolve("styles.css"))
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    inputs.property("assetMapping", assets)
    inputs.property("embeddedRevision", revision)
    outputs.dir(outputDirectory)
    outputs.cacheIf("Only public, deterministic frontend assets") { true }
    doLast {
        val output = outputDirectory
        output.mkdirs()
        val apiPlaceholder = 36.toChar().toString() + "{API_URL}"
        for ((source, target) in assets) {
            val input = sourceDirectory.resolve(source)
            val destination = output.resolve(target)
            when (source) {
                "main.js" -> destination.writeText(input.readText()
                    .replace("https://api.androidwheels.com:8081/getsocketport", "/getsocketport")
                    .replace("api.androidwheels.com", apiPlaceholder)
                    .replace("./async_decoder.js", "./async_decoder.js?v=$revision"))
                "async_decoder.js" -> destination.writeText(input.readText()
                    .replace("Decoder.js", "decoder.js?v=$revision")
                    .replace("api.androidwheels.com", apiPlaceholder))
                "index.html" -> destination.writeText(input.readLines()
                    .filterNot { it.contains("fonts.googleapis.com") || it.contains("fonts.gstatic.com") }
                    .joinToString("\n")
                    .replace("pcm-player.min.js", "pcm_player.js?v=$revision")
                    .replace("src=\"main.js\"", "src=\"main.js?v=$revision\"")
                    .replace("href=\"favicon.ico\"", "href=\"favicon.ico?v=$revision\"")
                    .replace("src=\"mute.svg\"", "src=\"mute.svg?v=$revision\"")
                    .replace("<link rel=\"stylesheet\" href=\"styles.css\">",
                        "<style>\n" + sourceDirectory.resolve("styles.css").readText() + "\n</style>"))
                else -> input.copyTo(destination, overwrite = true)
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(generateEmbeddedFrontend) }

// Keep both OSV reports identical to Gradle's standard dependency report,
// but resolve them in one invocation rather than configuring twice.
mapOf("runtime" to "germanstoreDebugRuntimeClasspath",
      "tests" to "germanstoreDebugUnitTestRuntimeClasspath").forEach { (report, configurationName) ->
    tasks.register<org.gradle.api.tasks.diagnostics.DependencyReportTask>("webaaDependencies" + report.replaceFirstChar { it.uppercaseChar() }) {
        setConfigurations(setOf(project.configurations.getByName(configurationName)))
        setOutputFile(rootProject.layout.buildDirectory.file("reports/dependencies/$report.txt").get().asFile)
    }
}
