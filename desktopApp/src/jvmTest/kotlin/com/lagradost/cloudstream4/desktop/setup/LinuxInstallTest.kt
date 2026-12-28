package com.lagradost.cloudstream4.desktop.setup

import com.lagradost.cloudstream4.desktop.player.setup.LinuxInstall
import com.lagradost.cloudstream4.desktop.player.setup.LinuxInstallState
import com.lagradost.cloudstream4.desktop.player.setup.LinuxInstaller
import com.lagradost.cloudstream4.desktop.player.setup.LinuxPlan
import com.lagradost.cloudstream4.desktop.player.setup.LinuxProblem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With a pkexec and package managers made here, the only ones in the folders the app looks in. Nothing real is started. */
class LinuxInstallTest {
    private val temp = Files.createTempDirectory("vlc-linux").toFile()
    private val programs = File(temp, "bin").apply { mkdirs() }
    private val calls = File(temp, "calls.txt")

    @AfterTest
    fun cleanUp() {
        temp.deleteRecursively()
    }

    private fun program(name: String, script: String) = File(programs, name).apply {
        writeText("#!/bin/sh\n$script\n")
        setExecutable(true)
    }

    private fun plan(osRelease: String, sandboxed: Boolean = false) =
        LinuxPlan.of(osRelease, isOstree = false, isReadOnly = false, isSandboxed = sandboxed, folders = listOf(programs.path))

    /** Asks nothing and starts what it gets, like the real one with the right password */
    private fun acceptingPkexec() = program("pkexec", "echo \"\$@\" >> '$calls'\nshift\nexec \"\$@\"")

    private fun installer(osRelease: String = "ID=ubuntu", isInstalled: () -> Boolean = { true }) = LinuxInstaller({ plan(osRelease) }, temp, isInstalled)

    private fun end(installer: LinuxInstaller) = runBlocking {
        withTimeout(10_000) { installer.state.first { it is LinuxInstallState.Idle || it is LinuxInstallState.Failed } }
    }

    private val hasShell = File("/bin/sh").exists()

    @Test
    fun theCommandIsPickedByTheNameOfTheSystemThenByWhatItIsMadeFrom() {
        fun of(text: String) = LinuxInstall.of(text)
        assertEquals(LinuxInstall.Apt, of("NAME=\"Debian GNU/Linux\"\nID=debian"))
        assertEquals(LinuxInstall.Apt, of("ID=linuxmint\nID_LIKE=\"ubuntu debian\""))
        assertEquals(LinuxInstall.Dnf, of("ID=fedora\nVARIANT_ID=workstation"))
        assertEquals(LinuxInstall.Dnf, of("ID=nobara\nID_LIKE=\"fedora\""))
        assertEquals(LinuxInstall.DnfRhel, of("ID=\"rocky\"\nID_LIKE=\"rhel centos fedora\""))
        assertEquals(LinuxInstall.Pacman, of("ID=manjaro\nID_LIKE=arch"))
        assertEquals(LinuxInstall.Zypper, of("ID=\"opensuse-tumbleweed\"\nID_LIKE=\"opensuse suse\""))
        assertEquals(LinuxInstall.Emerge, of("ID=gentoo"))
        assertNull(of("ID=something"))
        assertNull(of(""))
    }

    @Test
    fun systemsThatCannotBeWrittenToAreLeftAlone() {
        assertNull(LinuxInstall.of("ID=steamos\nID_LIKE=arch"))
        assertNull(LinuxInstall.of("ID=nixos"))
        assertNull(LinuxInstall.of("ID=ubuntu", isReadOnly = true))
        assertNull(LinuxInstall.of("ID=endless\nID_LIKE=debian", isOstree = true))
        assertEquals(LinuxInstall.RpmOstree, LinuxInstall.of("ID=bazzite\nID_LIKE=\"fedora\"", isOstree = true))
        assertEquals(LinuxInstall.TransactionalUpdate, LinuxInstall.of("ID=\"opensuse-microos\"\nID_LIKE=\"suse opensuse opensuse-tumbleweed\""))
        for (install in listOf(LinuxInstall.RpmOstree, LinuxInstall.TransactionalUpdate, LinuxInstall.Emerge)) assertNull(install.commands({ "/usr/bin/$it" }))
        assertTrue(LinuxPlan.isReadOnly("/dev/sda1 / btrfs ro,relatime 0 0"))
        assertTrue(LinuxPlan.isReadOnly("/dev/sda1 / ext4 rw,relatime 0 0\n/dev/sda2 /usr ext4 ro 0 0"))
        assertFalse(LinuxPlan.isReadOnly("/dev/sda1 / ext4 rw,errors=remount-ro 0 0\n/dev/loop0 /snap/x squashfs ro 0 0"))
    }

    @Test
    fun theCommandsAreFixedLists() {
        fun of(install: LinuxInstall, newLists: Boolean = false) = install.commands({ "/usr/bin/$it" }, newLists)?.map { it.drop(2).joinToString(" ") }
        assertEquals(listOf("/usr/bin/apt-get install -y vlc"), of(LinuxInstall.Apt))
        assertEquals(listOf("/usr/bin/apt-get update", "/usr/bin/apt-get install -y vlc"), of(LinuxInstall.Apt, newLists = true))
        assertEquals(listOf("/usr/bin/dnf install -y vlc vlc-plugin-ffmpeg"), of(LinuxInstall.Dnf))
        assertEquals(listOf("/usr/bin/zypper --non-interactive install vlc"), of(LinuxInstall.Zypper))
        assertEquals(listOf("/usr/bin/xbps-install -y vlc"), of(LinuxInstall.Xbps))
        // Never -y, a partial upgrade
        assertEquals(listOf("/usr/bin/pacman -S --noconfirm --needed vlc vlc-plugins-all"), of(LinuxInstall.Pacman, newLists = true))
        assertEquals("sudo apt-get install vlc", LinuxInstall.Apt.text)
        // What the system calls itself never becomes part of a command
        assertEquals("sudo apt-get install vlc", LinuxInstall.of("ID=\"x; rm -rf ~\"\nID_LIKE=\"debian \$(id)\"")?.text)
    }

    @Test
    fun withoutPkexecOrInASandboxThereIsOnlyTheText() {
        assumeTrue(hasShell)
        program("apt-get", "exit 0")
        assertNull(plan("ID=ubuntu").commands)
        assertEquals(LinuxInstall.Apt, plan("ID=ubuntu").install)
        acceptingPkexec()
        assertEquals(1, plan("ID=ubuntu").commands?.size)
        assertNull(plan("ID=ubuntu", sandboxed = true).commands)
        // Known, but its package manager is not there
        assertNull(plan("ID=fedora").commands)
    }

    @Test
    fun aSnapOrFlatpakVlcDoesNotCount() {
        assertTrue(LinuxPlan.isUsableFolder("/usr/lib/x86_64-linux-gnu"))
        assertFalse(LinuxPlan.isUsableFolder("/snap/vlc/current/usr/lib"))
        assertFalse(LinuxPlan.isUsableFolder("/var/lib/flatpak/app/org.videolan.VLC/x86_64/stable/active/files/lib"))
        assertFalse(LinuxPlan.isUsableFolder("/home/someone/.local/share/flatpak/app/org.videolan.VLC/files/lib"))
    }

    @Test
    fun itInstallsAndLooksForVlcAgain() {
        assumeTrue(hasShell)
        acceptingPkexec()
        program("apt-get", "echo 'Unpacking vlc'\nsleep 0.5\ntouch '$temp/vlc'\necho 'Setting up vlc'")
        val installer = installer { File(temp, "vlc").exists() }
        installer.start()
        runBlocking { withTimeout(10_000) { installer.state.first { it == LinuxInstallState.Installing("Unpacking vlc") } } }
        // Nothing is stopped once the package manager runs
        installer.cancel()
        assertEquals(LinuxInstallState.Idle, end(installer))
        assertTrue(File(temp, "vlc").exists())
        assertEquals("--disable-internal-agent $programs/apt-get install -y vlc", calls.readText().trim())
    }

    @Test
    fun thePasswordWindowCanBeCancelled() = runBlocking<Unit> {
        assumeTrue(hasShell)
        // Not with exec: like the real one it keeps its name as long as it asks, the app goes by that on Linux
        program("pkexec", "touch '$temp/asking'\nsleep 5\ntrue")
        program("apt-get", "touch '$temp/vlc'")
        val installer = installer()
        installer.start()
        withTimeout(10_000) { while (!File(temp, "asking").exists()) delay(20) }
        assertEquals(LinuxInstallState.Asking, installer.state.value)
        installer.cancel()
        assertEquals(LinuxInstallState.Idle, end(installer))
        assertFalse(File(temp, "vlc").exists())
    }

    @Test
    fun whatWentWrongIsTold() {
        assumeTrue(hasShell)
        fun outcome(pkexec: String?, manager: String, osRelease: String = "ID=ubuntu", name: String = "apt-get", isInstalled: Boolean = true): LinuxInstallState.Failed {
            if (pkexec != null) program("pkexec", pkexec) else acceptingPkexec()
            program(name, manager)
            return installer(osRelease) { isInstalled }.let {
                it.start()
                end(it) as LinuxInstallState.Failed
            }
        }
        assertEquals(LinuxInstallState.Failed(LinuxProblem.Dismissed, ""), outcome("echo 'Error executing command as another user: Request dismissed' >&2; exit 126", ""))
        assertEquals(LinuxProblem.NotAllowed, outcome("echo 'Error executing command as another user: Not authorized' >&2; exit 127", "").problem)
        assertEquals(LinuxProblem.NoPasswordWindow, outcome("echo 'Error executing command as another user: No authentication agent found.' >&2; exit 127", "").problem)
        val locked = outcome(null, "echo 'Reading package lists...'\necho 'E: Could not get lock /var/lib/dpkg/lock-frontend. It is held by process 123 (apt)' >&2\nexit 100")
        assertEquals(LinuxProblem.Locked, locked.problem)
        assertTrue("held by process 123" in locked.output)
        assertEquals(LinuxProblem.StillMissing, outcome(null, "exit 0", isInstalled = false).problem)
        assertEquals(LinuxProblem.Other, outcome(null, "for i in 1 2 3 4 5 6 7 8 9 10 11 12; do echo line \$i; done; exit 1").also { assertTrue(it.output.startsWith("line 5\n") && it.output.endsWith("line 12")) }.problem)
        assertEquals(LinuxProblem.Locked, outcome(null, "echo 'error: failed to init transaction (unable to lock database)'; exit 1", "ID=arch", "pacman").problem)
    }

    @Test
    fun oldListsAreReadAgainFirst() {
        assumeTrue(hasShell)
        acceptingPkexec()
        program("apt-get", "if [ \"\$1\" = update ]; then touch '$temp/lists'; exit 0; fi\n[ -f '$temp/lists' ] && exit 0\necho 'E: Unable to locate package vlc'; exit 100")
        val installer = installer()
        installer.start()
        assertEquals(LinuxProblem.OldLists, (end(installer) as LinuxInstallState.Failed).problem)
        installer.start(newLists = true)
        assertEquals(LinuxInstallState.Idle, end(installer))
        assertEquals(3, calls.readLines().size)
    }

    @Test
    fun theAnswersOfThePackageManagersAreUnderstood() {
        fun of(output: String, code: Int = 1) = LinuxInstaller.problemOf(code, output)
        assertEquals(LinuxProblem.NoConnection, of("Err:1 http://deb.debian.org\n  Temporary failure resolving 'deb.debian.org'\nE: Failed to fetch", 100))
        assertEquals(LinuxProblem.OldLists, of("E: Failed to fetch http://x/vlc.deb  404  Not Found [IP: 1.2.3.4 80]", 100))
        assertEquals(LinuxProblem.OldLists, of("error: failed retrieving file 'vlc.pkg.tar.zst' from x : The requested URL returned error: 404"))
        assertEquals(LinuxProblem.NoConnection, of("error: failed retrieving file 'vlc.pkg.tar.zst' from x : Could not resolve host: x"))
        assertEquals(LinuxProblem.NotFound, of("Error: Unable to find a match: vlc"))
        assertEquals(LinuxProblem.Locked, of("System management is locked by the application with pid 4242 (/usr/bin/yast2).", 7))
        assertEquals(LinuxProblem.Other, of("Need to get 404 kB of archives.\nE: dpkg was interrupted", 100))
        // Of the package manager, not of pkexec
        assertEquals(LinuxProblem.Other, of("command not found", 127))
    }
}
