import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.android.multiplatform.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Pairing with a short code needs a password authenticated key exchange, which no platform has. Bouncy Castle's J-PAKE
 * is used as it is, only its package is renamed and everything it does not need is left out: an extension that brings
 * its own Bouncy Castle would otherwise get half of its classes from the app.
 */
abstract class RelocateJpake : DefaultTask() {
    @get:InputFiles
    @get:Classpath
    abstract val library: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licence: RegularFileProperty

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun relocate() {
        val from = "org/bouncycastle/"
        val to = "com/lagradost/cloudstream4/sync/bouncycastle/"
        val waiting = ArrayDeque(listOf(from + "crypto/agreement/jpake/JPAKEParticipant"))
        val seen = waiting.toMutableSet()
        val remapper = object : Remapper(org.objectweb.asm.Opcodes.ASM9) {
            override fun map(name: String): String {
                if (!name.startsWith(from)) return name
                if (seen.add(name)) waiting.add(name)
                return to + name.removePrefix(from)
            }
        }
        ZipFile(library.singleFile).use { zip ->
            ZipOutputStream(output.get().asFile.outputStream()).use { out ->
                fun write(name: String, bytes: ByteArray) {
                    // A fixed time, so the same input gives the same file
                    out.putNextEntry(ZipEntry(name).apply { time = 0 })
                    out.write(bytes)
                    out.closeEntry()
                }
                write(to + "LICENSE.txt", licence.get().asFile.readBytes())
                while (waiting.isNotEmpty()) {
                    val name = waiting.removeFirst()
                    val entry = zip.getEntry("$name.class") ?: continue
                    val writer = ClassWriter(0)
                    ClassReader(zip.getInputStream(entry)).accept(ClassRemapper(writer, remapper), 0)
                    write(to + name.removePrefix(from) + ".class", writer.toByteArray())
                }
            }
        }
    }
}

val bouncycastle by configurations.creating { isTransitive = false }
dependencies { bouncycastle(libs.bouncycastle) }
val relocateJpake by tasks.registering(RelocateJpake::class) {
    library.from(bouncycastle)
    licence.set(layout.projectDirectory.file("bouncycastle-license.txt"))
    output.set(layout.buildDirectory.file("jpake/jpake.jar"))
}

kotlin {
    android {
        // Must be unique
        namespace = "com.lagradost.cloudstream4"
        compileSdk = libs.versions.compileSdk.get().toInt()
        minSdk = libs.versions.minSdk.get().toInt()

        androidResources {
            enable = true
        }
    }

    jvm()

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        all {
            languageSettings {
                optIn("com.lagradost.cloudstream3.InternalAPI")
                optIn("com.lagradost.cloudstream3.Prerelease")
            }
        }

        commonMain.dependencies {
            implementation(libs.coil.network.ktor3)
            implementation(libs.bundles.compose)
            implementation(libs.kotlinx.collections.immutable)
            implementation(project(":library"))
        }

        // Syncing with the desktop app, it uses the sockets and cryptography that Android and desktop Java share
        val jvmCommonMain = create("jvmCommonMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.nicehttp) // For OkHttp, the storage of the sync away from home
                implementation(files(relocateJpake.flatMap { it.output }))
            }
        }
        androidMain { dependsOn(jvmCommonMain) }
        jvmMain { dependsOn(jvmCommonMain) }

        androidMain.dependencies {
            implementation(libs.activity.compose)
            implementation(libs.preference.ktx)
            implementation(libs.ktor.client.android)
        }

        /*
        appleMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        */

        jvmMain.dependencies {
            implementation(libs.ktor.client.java)
        }
    }
}

dependencies {
    androidRuntimeClasspath(libs.compose.ui.tooling)
}

compose.resources {
    publicResClass = true
    packageOfResClass = "com.lagradost.cloudstream4.generated.resources"
    generateResClass = auto
}