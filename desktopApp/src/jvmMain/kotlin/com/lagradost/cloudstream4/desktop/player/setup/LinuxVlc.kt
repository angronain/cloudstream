package com.lagradost.cloudstream4.desktop.player.setup

import java.io.File

/**
 * VideoLAN makes no VLC for Linux, every distribution has its own. These are the commands that install it, fixed here:
 * what the system says about itself only picks one, nothing of it becomes part of a command. They only use the
 * repositories the system already has.
 */
internal enum class LinuxInstall(
    /** The name of the package manager, looked up in the system's folders */
    private val program: String,
    private val arguments: List<String>,
    /** Without questions, only for the app: nobody can answer them there */
    private val unattended: String?,
    /** False where the app only shows the command */
    val canRun: Boolean = true,
) {
    Apt("apt-get", listOf("install", "vlc"), "-y"),

    /** The player only recommends the plugin with most formats, which some systems are set not to install */
    Dnf("dnf", listOf("install", "vlc", "vlc-plugin-ffmpeg"), "-y"),
    /** Without that name, in case their VLC comes from another repository than Fedora's */
    DnfRhel("dnf", listOf("install", "vlc"), "-y"),
    Zypper("zypper", listOf("install", "vlc"), "--non-interactive"),

    /**
     * The player alone comes without FFmpeg and subtitles there. Without -y, which Arch does not support: a package from
     * newer lists on a system that was not updated can break others. So it installs the version the system knows, and
     * when the servers no longer have that one the person has to update the system first.
     */
    Pacman("pacman", listOf("-S", "--needed", "vlc", "vlc-plugins-all"), "--noconfirm"),
    Xbps("xbps-install", listOf("vlc"), "-y"),
    Eopkg("eopkg", listOf("install", "vlc"), "-y"),

    /** Builds it for hours, with options the person has to pick */
    Emerge("emerge", listOf("media-video/vlc"), null, canRun = false),

    /** Systems that cannot be written to, these add it to the next start */
    RpmOstree("rpm-ostree", listOf("install", "vlc", "vlc-plugin-ffmpeg"), null, canRun = false),
    TransactionalUpdate("transactional-update", listOf("pkg", "install", "vlc"), null, canRun = false);

    /** For a terminal */
    val text: String get() = (listOf("sudo", program) + arguments).joinToString(" ")

    val needsRestart: Boolean get() = this == RpmOstree || this == TransactionalUpdate

    /** The commands the app runs, null when it cannot. [find] gives the path of a program. */
    fun commands(find: (String) -> String?, newLists: Boolean = false): List<List<String>>? {
        if (!canRun || unattended == null) return null
        val pkexec = find("pkexec") ?: return null
        val manager = find(program) ?: return null
        // Its own agent would ask in the terminal the app was started from, where nobody looks
        val asRoot = listOf(pkexec, "--disable-internal-agent", manager)
        // zypper only takes it before the command, xbps-install is the command itself
        val install = if (this == Zypper || this == Xbps) listOf(unattended) + arguments else arguments.take(1) + unattended + arguments.drop(1)
        return listOfNotNull((asRoot + "update").takeIf { newLists && this == Apt }, asRoot + install)
    }

    companion object {
        private val images = setOf("opensuse-microos", "opensuse-aeon", "opensuse-kalpa", "opensuse-leap-micro", "sle-micro", "sl-micro")

        /**
         * [osRelease] is the text of /etc/os-release. [isOstree] is for Fedora's kinds that are one image, [isReadOnly] for
         * any other system that cannot be written to. Null when there is no command for it.
         */
        fun of(osRelease: String, isOstree: Boolean = false, isReadOnly: Boolean = false): LinuxInstall? {
            val values = osRelease.lines().mapNotNull { line ->
                line.trim().split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].trim('"', '\'').lowercase() }
            }.toMap()
            val id = values["ID"].orEmpty()
            if (id in images) return TransactionalUpdate
            // Its own name first, then the ones it is made from
            val names = listOf(id) + values["ID_LIKE"].orEmpty().split(' ')
            if (isOstree) return RpmOstree.takeIf { names.any { it in setOf("fedora", "rhel", "centos") } }
            // The system of a Steam Deck is replaced by its updates, with whatever was installed in it
            if (isReadOnly || id == "steamos" || id == "nixos") return null
            return names.firstNotNullOfOrNull { name ->
                when {
                    name == "debian" || name == "ubuntu" -> Apt
                    name == "fedora" -> Dnf
                    name == "rhel" || name == "centos" -> DnfRhel
                    name.startsWith("opensuse") || name == "suse" || name == "sles" -> Zypper
                    name == "arch" -> Pacman
                    name == "void" -> Xbps
                    name == "solus" -> Eopkg
                    name == "gentoo" -> Emerge
                    else -> null
                }
            }
        }
    }
}

/** What can be done about a missing VLC on one Linux system */
internal data class LinuxPlan(
    /** Null when it is not known how */
    val install: LinuxInstall?,
    /** What the app would run, null when it can only show the command */
    val commands: List<List<String>>?,
    val find: (String) -> String? = { null },
) {
    companion object {
        /** Only these, so a program someone put in the user's own folders is never run as root */
        private val folders = listOf("/usr/bin", "/usr/sbin", "/bin", "/sbin")

        /** Reads a few small files */
        val ofThisComputer: LinuxPlan by lazy {
            val release = listOf("/etc/os-release", "/usr/lib/os-release").map(::File).firstOrNull { it.isFile }
            of(
                osRelease = runCatching { release?.readText() }.getOrNull().orEmpty(),
                isOstree = File("/run/ostree-booted").exists(),
                isReadOnly = isReadOnly(runCatching { File("/proc/mounts").readText() }.getOrDefault("")),
                isSandboxed = File("/.flatpak-info").exists() || System.getenv("SNAP") != null,
                folders = folders,
            )
        }

        fun of(osRelease: String, isOstree: Boolean, isReadOnly: Boolean, isSandboxed: Boolean, folders: List<String>): LinuxPlan {
            val install = LinuxInstall.of(osRelease, isOstree, isReadOnly)
            val find = { name: String -> folders.map { File(it, name) }.firstOrNull { it.canExecute() }?.path }
            // Nothing of the system can be reached from inside a Flatpak or Snap
            return LinuxPlan(install, if (isSandboxed) null else install?.commands(find), find)
        }

        /** If the folder with the programs cannot be written to, from /proc/mounts */
        fun isReadOnly(mounts: String): Boolean {
            val options = mounts.lines().map { it.split(' ') }.filter { it.size >= 4 }.associate { it[1] to it[3].split(',') }
            return (options["/usr"] ?: options["/"])?.contains("ro") == true
        }

        /** The libraries of a VLC from Snap or Flatpak only work inside of it */
        fun isUsableFolder(path: String): Boolean =
            listOf("/snap/", "/var/lib/snapd/", "/var/lib/flatpak/", "/.local/share/flatpak/", "/.var/app/").none { it in "$path/" }
    }
}
