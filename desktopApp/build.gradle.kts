import java.util.Properties
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

/**
 * ONNX Runtime ships the native library of every platform with debug symbols, 56 MB. Installers are built on the
 * platform they are for, so only that platform's library is kept. It has none for Intel Macs, which sync subtitles
 * with a simpler speech detector instead.
 */
val onnxruntime by configurations.creating { isTransitive = false }
dependencies { onnxruntime(libs.onnxruntime) }
val onnxPlatform = run {
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch") in setOf("aarch64", "arm64")
    when {
        "mac" in os -> if (arm) "osx-aarch64" else "osx-x64"
        "win" in os -> "win-x64"
        else -> if (arm) "linux-aarch64" else "linux-x64"
    }
}
val onnxruntimeJar by tasks.registering(Jar::class) {
    archiveFileName.set("onnxruntime-$onnxPlatform.jar")
    destinationDirectory.set(layout.buildDirectory.dir("onnxruntime"))
    from({ zipTree(onnxruntime.singleFile) }) {
        exclude { it.path.startsWith("ai/onnxruntime/native/") && !it.path.startsWith("ai/onnxruntime/native/$onnxPlatform") }
        exclude("**/*.dSYM/**")
    }
}

kotlin {
    jvm {}
    sourceSets {
        all {
            languageSettings {
                optIn("com.lagradost.cloudstream3.InternalAPI")
                optIn("com.lagradost.cloudstream3.Prerelease")
            }
        }
        jvmMain.dependencies {
            implementation(libs.bundles.compose)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.kotlinx.collections.immutable)
            implementation(compose.desktop.currentOs) {
                // compose.desktop.currentOs imports the wrong material 2, so we exclude it
                exclude(group = "org.jetbrains.compose.material", module = "material")
            }
            implementation(project(":shared"))
            implementation(project(":library"))

            // The library only exposes these as implementation details, but we use them directly
            implementation(libs.nicehttp)
            implementation(libs.jackson.module.kotlin)
            implementation(libs.kotlin.reflect)
            implementation(libs.coil.network.ktor3)
            implementation(libs.ktor.client.java)

            // Video playback through the system LibVLC
            implementation(libs.vlcj)
            // Runs the Silero speech detector that syncs subtitles
            implementation(files(onnxruntimeJar))
            // Converts Android-only (.cs3 / dex) extensions to JVM bytecode
            implementation(libs.dex2jar.translator)
            // Finds the streams of trailers on YouTube, the library already brings it along
            implementation(libs.newpipeextractor)
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
        }
    }
}

/**
 * Extensions are built for Android and reference Android classes in code paths desktop never runs
 * (settings screens). The bytecode verifier would reject those classes up front, so it is turned off
 * for classes outside the JDK, missing classes then only fail if that code actually runs.
 */
val extensionJvmArgs = arrayOf("-XX:+UnlockDiagnosticVMOptions", "-XX:-BytecodeVerificationRemote")

tasks.withType<JavaExec> {
    // java.lang.System::load has been called by org.jetbrains.skiko.LibraryLoader in an unnamed module
    jvmArgs("--enable-native-access=ALL-UNNAMED", *extensionJvmArgs)
}

// Tests must never read or change the settings and progress of the app installed on this computer
tasks.withType<Test> {
    val home = layout.buildDirectory.dir("test-home").get().asFile.path
    systemProperty("user.home", home)
    // For checks that need a file nobody has by default, see TranslationModelCheck
    listOf("translate.model", "translate.server").forEach { name -> providers.systemProperty(name).orNull?.let { systemProperty(name, it) } }
    listOf("APPDATA", "LOCALAPPDATA", "XDG_DATA_HOME", "XDG_CACHE_HOME").forEach { environment(it, home) }
}

compose.resources {
    packageOfResClass = "com.lagradost.cloudstream4.desktop.generated.resources"
    generateResClass = always
}

// CI passes the version from the release tag (desktop-v1.2.3 -> 1.2.3) so updates compare correctly
val appVersion = (findProperty("desktopVersion") as String?)?.takeIf { it.isNotBlank() } ?: libs.versions.versionName.get()
// GitHub repository whose releases the app updates itself from
val updateRepository = (findProperty("desktopUpdateRepo") as String?) ?: "angronain/cloudstream"

val generateBuildInfo by tasks.registering {
    val output = layout.buildDirectory.dir("generated/buildinfo/kotlin")
    val version = appVersion
    val repository = updateRepository
    inputs.property("version", version)
    inputs.property("repository", repository)
    outputs.dir(output)
    doLast {
        val file = output.get().file("com/lagradost/cloudstream4/desktop/BuildInfo.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package com.lagradost.cloudstream4.desktop
            |
            |object BuildInfo {
            |    const val VERSION = "$version"
            |    const val UPDATE_REPOSITORY = "$repository"
            |}
            |""".trimMargin()
        )
    }
}

kotlin.sourceSets.getByName("jvmMain").kotlin.srcDir(generateBuildInfo)

compose.desktop {
    application {
        mainClass = "com.lagradost.cloudstream4.MainKt"
        jvmArgs += listOf(
            "--enable-native-access=ALL-UNNAMED",
            // Converting a large Android extension takes up to 2 GB on its own, on top of the app
            "-Xmx4G",
            // Gives what that took back to the system a few minutes later, Java would keep it until the app quits
            "-XX:G1PeriodicGCInterval=120000",
            *extensionJvmArgs,
            // The macOS default library path includes /Network/Library/Java/Extensions, and looking there for JNA's
            // library makes macOS ask for network volume access on every launch. $APPDIR is set by the launcher.
            "-Djava.library.path=\$APPDIR",
            "-Djna.nosys=true",
        )

        nativeDistributions {
            targetFormats(
                TargetFormat.Dmg,
                TargetFormat.Msi,
                TargetFormat.Exe,
                TargetFormat.Deb,
                TargetFormat.Rpm,
            )
            packageName = "CloudStream"
            // Native installers require MAJOR.MINOR.PATCH with MAJOR > 0
            packageVersion = appVersion
            description = "Stream and browse media using CloudStream extensions"
            vendor = "recloudstream"
            copyright = "GPL-3.0"
            licenseFile.set(rootProject.file("LICENSE"))

            // From suggestRuntimeModules, plus what extensions commonly need at runtime
            // (DNS, XML, every charset and locale for parsing sites, extra crypto)
            modules(
                "java.instrument",
                "java.management",
                "java.naming",
                "java.net.http",
                "java.prefs",
                "java.scripting",
                "java.security.jgss",
                "java.sql",
                "java.xml",
                "jdk.charsets",
                "jdk.crypto.ec",
                "jdk.dynalink",
                "jdk.httpserver",
                "jdk.localedata",
                "jdk.management",
                "jdk.net",
                "jdk.unsupported",
                "jdk.zipfs",
            )

            val iconsRoot = project.file("src/desktop-icons")
            macOS {
                bundleID = "com.lagradost.cloudstream4"
                iconFile.set(iconsRoot.resolve("icon-mac.icns"))
                appCategory = "public.app-category.entertainment"
                // The first is said when macOS asks to allow the app on the local network, the first time the cast menu opens.
                // NSAppTransportSecurity is for the web pages opened for extensions, macOS refuses http ones otherwise
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSLocalNetworkUsageDescription</key>
                        <string>CloudStream looks for TVs on your network to play videos on them, for friends at home when you watch together, and syncs your library with your phone or TV when you turn that on.</string>
                        <key>NSAppTransportSecurity</key>
                        <dict>
                            <key>NSAllowsArbitraryLoadsInWebContent</key>
                            <true/>
                        </dict>
                        <key>CFBundleURLTypes</key>
                        <array>
                            <dict>
                                <key>CFBundleURLName</key>
                                <string>Watch together</string>
                                <key>CFBundleURLSchemes</key>
                                <array><string>cloudstreamtogether</string></array>
                            </dict>
                        </array>
                        <key>NSBonjourServices</key>
                        <array>
                            <string>_googlecast._tcp</string>
                            <string>_cloudstream._tcp</string>
                        </array>
                    """
                }
            }
            windows {
                iconFile.set(iconsRoot.resolve("icon-windows.ico"))
                menuGroup = "CloudStream"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                // Must stay the same between versions for upgrades to replace the old install
                upgradeUuid = "8d2b7a3e-4d6c-4f1e-9a57-3c0f3e9b6a21"
            }
            linux {
                iconFile.set(iconsRoot.resolve("icon-linux.png"))
                packageName = "cloudstream"
                debMaintainer = "cloudstream@users.noreply.github.com"
                menuGroup = "AudioVideo"
                appCategory = "Video"
                shortcut = true
            }
        }
    }
}

// Before the signing, what is in the app may not change after it
apply(from = "start-archive.gradle.kts")

// Signs the macOS app with a fixed certificate so macOS keeps the user's permissions across updates.
// Locally the settings come from local.properties, on CI from environment variables, unsigned builds stay ad-hoc.
val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

fun signingSetting(property: String, environment: String): String? =
    System.getenv(environment)?.takeIf { it.isNotBlank() } ?: localProperties.getProperty(property)?.takeIf { it.isNotBlank() }

val macSigningIdentity = signingSetting("macSigningIdentity", "MAC_SIGNING_IDENTITY")
val macSigningKeychain = signingSetting("macSigningKeychain", "MAC_SIGNING_KEYCHAIN")
val macSigningKeychainPassword = signingSetting("macSigningKeychainPassword", "MAC_SIGNING_KEYCHAIN_PASSWORD")
    ?: signingSetting("macSigningKeychainPasswordFile", "MAC_SIGNING_KEYCHAIN_PASSWORD_FILE")?.let { file(it).readText().trim() }

fun Exec.macSigning(script: String, target: File) {
    onlyIf { macSigningIdentity != null && System.getProperty("os.name").lowercase().contains("mac") }
    commandLine("sh", file("macos/$script").absolutePath, target.absolutePath, file("macos/entitlements.plist").absolutePath)
    environment("SIGN_IDENTITY", macSigningIdentity.orEmpty())
    macSigningKeychain?.let { environment("SIGN_KEYCHAIN", it) }
    macSigningKeychainPassword?.let { environment("SIGN_KEYCHAIN_PASSWORD", it) }
}

val macSignApp by tasks.registering(Exec::class) {
    dependsOn("createDistributable")
    macSigning("sign.sh", layout.buildDirectory.dir("compose/binaries/main/app/CloudStream.app").get().asFile)
}

// packageDmg builds and signs its own copy of the app with jpackage, so the DMG is signed again afterwards
val macSignDmg by tasks.registering(Exec::class) {
    dependsOn("packageDmg")
    macSigning("sign-dmg.sh", layout.buildDirectory.dir("compose/binaries/main/dmg").get().asFile.resolve("CloudStream-$appVersion.dmg"))
}

tasks.matching { it.name == "createDistributable" }.configureEach { finalizedBy(macSignApp) }
tasks.matching { it.name == "packageDmg" }.configureEach { finalizedBy(macSignDmg) }
