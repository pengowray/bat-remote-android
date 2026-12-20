import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

/* The phone page's folder (the bat-remote repository). `chime.dir` in local.properties
   names another place. */
val chimeDir = file(localProperties.getProperty("chime.dir") ?: "${rootProject.projectDir}/../batchi-remote")

/* The signing key is kept outside the repository. Without the file, release builds are
   left unsigned. */
val keystoreFile = file(
    localProperties.getProperty("keystore.properties")
        ?: "${System.getProperty("user.home")}/.config/batchi-remote-android/keystore.properties"
)
val keystoreProperties = Properties().apply {
    if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) }
}

android {
    namespace = "com.oversample.x8remote"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.oversample.x8remote"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    signingConfigs {
        if (keystoreFile.exists()) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (keystoreFile.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
    }
    sourceSets {
        getByName("main") {
            assets.srcDir(file("build/generated/chimeAssets"))
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.webkit:webkit:1.18.0")
    testImplementation("junit:junit:4.13.2")
}

/* Copies the phone page into the app's assets, as assets/page/.
   - The page's own files are not edited. index.html gets one more script tag, for
     x8_bt_native.js (app/src/main/assets/page/), straight before setup.js. The build fails
     when that place is not found.
   - page-commit.txt holds the page's commit, which the app's Connection log shows. */
val chimeCommit = providers.exec {
    workingDir = chimeDir
    commandLine("git", "describe", "--always", "--dirty", "--abbrev=7")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }

val copyChimePage = tasks.register("copyChimePage") {
    val from = chimeDir
    val into = layout.buildDirectory.dir("generated/chimeAssets/page")
    val commit = chimeCommit
    inputs.files(fileTree(from) { include("*.js", "*.css", "*.html", "LICENSE-*.txt") })
    inputs.property("commit", commit)
    outputs.dir(into)
    doLast {
        val out = into.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val files = from.listFiles { file ->
            file.isFile && (file.extension in setOf("js", "css", "html") || file.name.startsWith("LICENSE-"))
        } ?: throw GradleException("The phone page was not found at $from. Set chime.dir in local.properties.")
        if (files.none { it.name == "index.html" }) throw GradleException("No index.html in $from.")
        files.forEach { it.copyTo(File(out, it.name)) }

        val index = File(out, "index.html")
        val html = index.readText()
        val anchor = Regex("""<script src="setup\.js[^"]*"></script>""")
        val found = anchor.findAll(html).toList()
        if (found.size != 1) throw GradleException("index.html has ${found.size} script tags for setup.js; the build needs exactly one, to put x8_bt_native.js before it.")
        if (!html.contains("""<script src="x8_bt_tab.js""")) throw GradleException("index.html has no script tag for x8_bt_tab.js.")
        val tab = File(chimeDir, "x8_bt_tab.js").readText()
        listOf("B.onUserDisconnect", "X8BluetoothTab.attach = ", "X8BluetoothTab.devices = ").forEach { hook ->
            if (!tab.contains(hook)) throw GradleException("x8_bt_tab.js in $chimeDir has no \"$hook\", which x8_bt_native.js needs. The page is older than commit a44defe.")
        }
        index.writeText(html.replaceRange(found[0].range, """<script src="x8_bt_native.js"></script>""" + "\n" + found[0].value))
        File(out, "page-commit.txt").writeText(commit.get() + "\n")
    }
}

tasks.named("preBuild") { dependsOn(copyChimePage) }
