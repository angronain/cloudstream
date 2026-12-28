package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.OperatingSystem

/**
 * An official VLC to download. Everything about it is fixed here: what a server sends is only used when it is exactly
 * this file.
 *
 * For a newer VLC change [VERSION], and the sizes and checksums below to the ones in VideoLAN's own .sha256 files
 * (https://download.videolan.org/pub/videolan/vlc/), then release the app. Its first start downloads the new VLC, and
 * the old copy is used until the start after that.
 */
data class VlcPackage(
    val version: String,
    /** The processor it is for, as in [NativeArch] */
    val arch: String,
    val os: OperatingSystem,
    /** Under the vlc folder of VideoLAN's servers */
    val path: String,
    val bytes: Long,
    val sha256: String,
    /** Rather too much than too little, only to know if it will fit */
    val unpackedBytes: Long,
) {
    val fileName: String get() = path.substringAfterLast('/')
    /** The name of its folder. With the processor, the Intel app may be replaced by the Apple Silicon one. */
    val folderName: String get() = "$version-$arch"

    /** The first picks a mirror nearby, the second is VideoLAN's own server */
    val urls: List<String> get() = listOf("https://get.videolan.org/vlc/$path", "https://download.videolan.org/pub/videolan/vlc/$path")

    companion object {
        const val VERSION = "3.0.24"
        private const val MB = 1024L * 1024

        private val all = listOf(
            VlcPackage(
                VERSION, "arm64", OperatingSystem.MacOS, "$VERSION/macosx/vlc-$VERSION-arm64.dmg", 56_960_605,
                "64a89d93cdd30b0e97131743e246373db82d6826ea882d265d46d74b136da2b7", 200 * MB,
            ),
            VlcPackage(
                VERSION, "x86_64", OperatingSystem.MacOS, "$VERSION/macosx/vlc-$VERSION-intel64.dmg", 63_465_193,
                "1ef6c903e2dc026d4e58ddf7b2a9ed0eb6f8caf80a9a9f46f96490340b962707", 200 * MB,
            ),
            VlcPackage(
                VERSION, "x86_64", OperatingSystem.Windows, "$VERSION/win64/vlc-$VERSION-win64.zip", 82_765_861,
                "fcf30850371ad10c9373cc4f0f4501e7dee49e3e9ae9f20c72fb2661a1ca6323", 300 * MB,
            ),
        )

        /** Null where VideoLAN has none that fits, which is all of Linux */
        fun of(os: OperatingSystem, arch: String): VlcPackage? = all.firstOrNull { it.os == os && it.arch == arch }
    }
}
