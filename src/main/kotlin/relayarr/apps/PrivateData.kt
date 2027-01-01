package relayarr.apps

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclFileAttributeView
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps an app's data to those who may have Relayarr's. On Windows, Sonarr, Radarr and Prowlarr let everyone on the PC
 * change their data folder each time they start, for an install shared by all of a PC's users. Relayarr's is one person's,
 * and being inside a folder that's closed doesn't keep others out: Windows checks only the file that's named. So
 * before they start, [own] makes the folder Relayarr's account's to change and no more: not even as its owner, whom Windows
 * otherwise lets say who may have it. [keep] looks all the same, should one of them find a way.
 */
internal object PrivateData {
    private val log = LoggerFactory.getLogger(PrivateData::class.java)
    private const val EVERYONE = "S-1-1-0"
    private const val NAME = 256

    /** What icacls calls Modify: all but changing who may have it, and its owner. */
    private const val CHANGE = "0x1301bf"
    private const val FILE = 1
    private const val DENIED = 5
    private const val DACL = 4
    private const val PROTECTED = 0x80000000.toInt()
    private const val TOKEN_QUERY = 8

    @Suppress("FunctionName") // Windows' own names.
    private interface Advapi32 : Library {
        fun ConvertStringSidToSidW(text: WString, sid: PointerByReference): Boolean
        fun GetNamedSecurityInfoW(name: WString, type: Int, what: Int, owner: PointerByReference?, group: PointerByReference?, dacl: PointerByReference?, sacl: PointerByReference?, descriptor: PointerByReference): Int
        fun SetNamedSecurityInfoW(name: WString, type: Int, what: Int, owner: Pointer?, group: Pointer?, dacl: Pointer?, sacl: Pointer?): Int
        fun ConvertStringSecurityDescriptorToSecurityDescriptorW(text: WString, revision: Int, descriptor: PointerByReference, size: IntByReference?): Boolean
        fun ConvertSecurityDescriptorToStringSecurityDescriptorW(descriptor: Pointer, revision: Int, what: Int, text: PointerByReference, length: IntByReference?): Boolean
        fun GetSecurityDescriptorDacl(descriptor: Pointer, present: IntByReference, dacl: PointerByReference, defaulted: IntByReference): Boolean
        fun OpenProcessToken(process: Pointer, access: Int, token: PointerByReference): Boolean
        fun GetTokenInformation(token: Pointer, what: Int, into: Memory, size: Int, needed: IntByReference): Boolean
        fun ConvertSidToStringSidW(sid: Pointer, text: PointerByReference): Boolean
        fun LookupAccountSidW(system: WString?, sid: Pointer, name: Memory, nameLength: IntByReference, domain: Memory, domainLength: IntByReference, use: IntByReference): Boolean

        companion object {
            val ALL: Advapi32 by lazy { Native.load("advapi32", Advapi32::class.java) }
        }
    }

    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun GetCurrentProcess(): Pointer
        fun CloseHandle(handle: Pointer): Boolean
        fun LocalFree(memory: Pointer): Pointer?

        companion object {
            val ALL: Kernel32 by lazy { Native.load("kernel32", Kernel32::class.java) }
        }
    }

    /**
     * Makes [folder], and all that's in it, Relayarr's account's to change, and Windows' and administrators' alone beside it:
     * nothing from the folder above, nothing anyone was given before. Its owner gets no more than that (`OW`, OWNER RIGHTS),
     * and the account is refused the right to say who may have it (`D;…WDWO`), which it would otherwise have as an administrator
     * where Windows' UAC is off. So nothing run as Relayarr can open it again, this included: one that's so already is left, and
     * so is one that someone who may has changed since, while it still has that refusal.
     */
    fun own(folder: Path) {
        Files.createDirectories(folder)
        give(folder, owned)
    }

    /** What [own] gives a folder. */
    internal val owned: String by lazy {
        listOf("$CHANGE;;;$account", "$CHANGE;;;OW", "FA;;;SY", "FA;;;BA").joinToString("", "D:P(D;OICI;WDWO;;;$account)") { "(A;OICI;$it)" }
    }

    internal fun give(folder: Path, wanted: String) {
        val made = PointerByReference()
        check(Advapi32.ALL.ConvertStringSecurityDescriptorToSecurityDescriptorW(WString(wanted), 1, made, null)) { "Windows doesn't take $wanted" }
        try {
            // Both as Windows writes them: it has names of its own for some accounts.
            val (has, wants) = rules(access(folder)) to rules(written(made.value))
            if (has == wants) return
            val dacl = PointerByReference()
            check(Advapi32.ALL.GetSecurityDescriptorDacl(made.value, IntByReference(), dacl, IntByReference())) { "No list in $wanted" }
            val said = Advapi32.ALL.SetNamedSecurityInfoW(WString(folder.toString()), FILE, DACL or PROTECTED, null, null, dacl.value, null)
            if (said == DENIED && wants.second.any { it.startsWith("(D;") && it in has.second }) {
                log.warn("Who may use {} was changed by someone else, and Relayarr can't put it right. The app starts all the same, as it can't open it to anyone: {}", folder, has.second.joinToString(""))
                return
            }
            if (said != 0) throw java.io.IOException("Windows didn't keep $folder to Relayarr's account (error $said)")
        } finally {
            Kernel32.ALL.LocalFree(made.value)
        }
    }

    /** Who may do what with [folder], as Windows writes it (SDDL). */
    fun access(folder: Path): String {
        val found = PointerByReference()
        val said = Advapi32.ALL.GetNamedSecurityInfoW(WString(folder.toString()), FILE, DACL, null, null, null, null, found)
        if (said != 0) throw java.io.IOException("Who may use $folder can't be told (error $said)")
        try {
            return written(found.value)
        } finally {
            Kernel32.ALL.LocalFree(found.value)
        }
    }

    private fun written(descriptor: Pointer): String {
        val text = PointerByReference()
        check(Advapi32.ALL.ConvertSecurityDescriptorToStringSecurityDescriptorW(descriptor, 1, DACL, text, null)) { "Windows can't write an access list" }
        return text.value.getWideString(0).also { Kernel32.ALL.LocalFree(text.value) }
    }

    /** Whether it takes any from the folder above, and its rules: what's compared, as Windows adds marks of its own. */
    private fun rules(sddl: String): Pair<Boolean, Set<String>> = ('P' in sddl.substringBefore('(')) to Regex("\\([^)]*\\)").findAll(sddl).map { it.value }.toSet()

    /** The account Relayarr runs as, a person's or a service's: its SID. */
    internal val account: String by lazy {
        val token = PointerByReference()
        check(Advapi32.ALL.OpenProcessToken(Kernel32.ALL.GetCurrentProcess(), TOKEN_QUERY, token)) { "Relayarr's account can't be told" }
        try {
            val user = Memory(NAME.toLong())
            check(Advapi32.ALL.GetTokenInformation(token.value, 1, user, NAME, IntByReference())) { "Relayarr's account can't be told" }
            val text = PointerByReference()
            check(Advapi32.ALL.ConvertSidToStringSidW(user.getPointer(0), text)) { "Relayarr's account can't be told" }
            text.value.getWideString(0).also { Kernel32.ALL.LocalFree(text.value) }
        } finally {
            Kernel32.ALL.CloseHandle(token.value)
        }
    }

    /** The app does it early in its start, and only then: looked at every [every] until [within] has passed. */
    suspend fun keep(folder: Path, within: Duration = 2.minutes, every: Duration = 1.seconds) {
        val until = System.nanoTime() + within.inWholeNanoseconds
        while (System.nanoTime() < until) {
            if (openToEveryone(folder)) close(folder)
            delay(every)
        }
    }

    fun openToEveryone(folder: Path): Boolean = runCatching {
        if (!Files.isDirectory(folder)) return false
        val everyone = folder.fileSystem.userPrincipalLookupService.lookupPrincipalByName(everyoneName)
        Files.getFileAttributeView(folder, AclFileAttributeView::class.java).acl.any { it.principal() == everyone }
    }.getOrElse { log.warn("Whether {} is open to everyone on this PC can't be told: {}", folder, it.toString()); false }

    /** By Windows' own icacls, which takes it from everything inside as well. */
    fun close(folder: Path) {
        val icacls = Path.of(System.getenv("SystemRoot") ?: "C:\\Windows", "System32", "icacls.exe").toString()
        val process = ProcessBuilder(icacls, folder.toString(), "/remove:g", "*$EVERYONE", "/Q").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (!process.waitFor(1, TimeUnit.MINUTES)) process.destroyForcibly()
        else if (process.exitValue() != 0) log.warn("{} is left open to everyone on this PC: icacls ended with {}", folder, process.exitValue())
    }

    /** What Windows calls everyone here: "Everyone", "Jeder", "Tout le monde". */
    private val everyoneName: String by lazy {
        val sid = PointerByReference()
        check(Advapi32.ALL.ConvertStringSidToSidW(WString(EVERYONE), sid)) { "No account $EVERYONE" }
        val name = Memory(NAME * 2L)
        val domain = Memory(NAME * 2L)
        check(Advapi32.ALL.LookupAccountSidW(null, sid.value, name, IntByReference(NAME), domain, IntByReference(NAME), IntByReference())) { "No name for $EVERYONE" }
        name.getWideString(0)
    }
}
