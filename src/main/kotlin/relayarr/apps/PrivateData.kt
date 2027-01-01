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
 * and being inside a folder that's closed doesn't keep others out: Windows checks only the file that's named. So what
 * they give everyone is taken away again.
 */
internal object PrivateData {
    private val log = LoggerFactory.getLogger(PrivateData::class.java)
    private const val EVERYONE = "S-1-1-0"
    private const val NAME = 256

    @Suppress("FunctionName") // Windows' own names.
    private interface Advapi32 : Library {
        fun ConvertStringSidToSidW(text: WString, sid: PointerByReference): Boolean
        fun LookupAccountSidW(system: WString?, sid: Pointer, name: Memory, nameLength: IntByReference, domain: Memory, domainLength: IntByReference, use: IntByReference): Boolean

        companion object {
            val ALL: Advapi32 by lazy { Native.load("advapi32", Advapi32::class.java) }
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
