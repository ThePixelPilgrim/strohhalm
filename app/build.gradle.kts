import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Single source of truth: version.properties holds only versionName=x.y.z.
// versionCode is derived so it always increases as long as x.y.z increases.
val versionProps = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val appVersionName: String = versionProps.getProperty("versionName")
    ?: error("versionName missing from version.properties")
val appVersionCode: Int = appVersionName.trim().split(".").let { parts ->
    require(parts.size == 3) { "versionName must be x.y.z, got '$appVersionName'" }
    val (major, minor, patch) = parts.map {
        it.toIntOrNull() ?: error("versionName component '$it' is not an integer")
    }
    require(minor in 0..99 && patch in 0..99) {
        "minor and patch must each be < 100 (got $appVersionName)"
    }
    major * 10000 + minor * 100 + patch
}

// Optional release signing: present only when app/keystore.properties exists
// (kept out of git). Without it, assembleRelease produces an unsigned APK.
val keystoreProps = Properties().apply {
    val f = rootProject.file("app/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasReleaseSigning = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "de.nereide.strohhalm"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.nereide.strohhalm"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")

                // v1 (JAR signing) is only needed below API 24; minSdk is 26.
                // v3 carries the proof-of-rotation lineage and is the ONLY
                // mechanism by which an Android signing key can ever be
                // rotated — without it, a compromised key means abandoning the
                // applicationId and every installed user.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // Must stay false: JGit and MINA SSHD rely on reflection and
            // ServiceLoader, which R8 would strip.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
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
    }

    packaging {
        resources {
            // JGit and MINA SSHD ship duplicate service/licence metadata.
            // org.eclipse.jgit and org.eclipse.jgit.ssh.apache both carry
            // about.html and the OSGi bundle localisation; neither is read on
            // Android. META-INF/services/** is deliberately NOT excluded — AGP
            // merges it, and SSHD resolves its SFTP FileSystemProvider through it.
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "about.html",
                "OSGI-INF/l10n/plugin.properties",
            )
        }
    }
}

// Room exports the schema JSON here so MigrationTestHelper can read it.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.jgit)
    implementation(libs.jgit.ssh.apache)
    implementation(libs.sshd.osgi)
    implementation(libs.eddsa)

    testImplementation(libs.junit)
    testImplementation(libs.jgit)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

// The design model in design/ is part of the build: a change that leaves the
// model with a fault, or that moves a file the model points at, fails here
// rather than at the next person who reads the model. Wired before every
// build and test on purpose — a check that has to be remembered is skipped.
val designCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Checks the design model in design/ with sdlint, warnings denied."

    val sdlint = providers.gradleProperty("sdlint")
        .orElse(providers.environmentVariable("SDLINT"))
        .orElse("${System.getProperty("user.home")}/Projects/bauaufsicht/target/release/sdlint")
    val root = rootProject.projectDir

    inputs.dir(File(root, "design"))
    // The model names source files; a moved or deleted one is a finding.
    inputs.files(fileTree(File(root, "app/src/main")) { include("**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("design-check/passed")
    outputs.file(stamp)

    workingDir = root
    doFirst {
        if (!File(sdlint.get()).canExecute()) {
            throw GradleException(
                "The design check needs sdlint at ${sdlint.get()}. Build it in " +
                    "~/Projects/bauaufsicht (cargo build --release), or point " +
                    "-Psdlint=… or \$SDLINT at the binary."
            )
        }
        commandLine(sdlint.get(), "check", "design", "--deny-warnings", "--source", ".")
    }
    doLast { stamp.get().asFile.apply { parentFile.mkdirs() }.writeText("passed\n") }
}

tasks.named("preBuild") { dependsOn(designCheck) }
