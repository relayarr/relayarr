package relayarr.apps

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import org.slf4j.LoggerFactory

/**
 * On Windows, Relayarr's process in a Job object that ends every process in it when its last handle closes, which is
 * when Relayarr's process ends, however it ends (a crash, Task Manager, the service killed after its stop timeout).
 * The apps it starts, and what they start in turn (SABnzbd's par2 and unrar), are in the job from their first
 * instruction, so none is left running, holding its port and database, when Relayarr isn't. On Linux the container
 * does this, and on a Mac launchd, which ends what's left of its job's process group. Nothing happens here on either.
 */
object EndWithRelayarr {
    private val log = LoggerFactory.getLogger(EndWithRelayarr::class.java)

    /** The four calls it needs from kernel32 (JNA Platform has none of them). */
    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun CreateJobObjectW(attributes: Pointer?, name: WString?): Pointer?
        fun SetInformationJobObject(job: Pointer, infoClass: Int, info: Pointer, length: Int): Boolean
        fun AssignProcessToJobObject(job: Pointer, process: Pointer): Boolean
        fun GetCurrentProcess(): Pointer
    }

    /** `JobObjectExtendedLimitInformation`. */
    private const val EXTENDED_LIMITS = 9

    /** `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`. */
    private const val KILL_ON_JOB_CLOSE = 0x2000

    /**
     * `JOBOBJECT_EXTENDED_LIMIT_INFORMATION` on x64 (the only Windows Relayarr's installer is for): 144 bytes, its
     * `BasicLimitInformation.LimitFlags` at 16, after two 8-byte time limits.
     */
    private const val LIMITS_SIZE = 144
    private const val LIMIT_FLAGS_AT = 16L

    /** The job's handle, kept open for as long as Relayarr's process runs (never closed: its closing is the point). */
    @Volatile private var job: Pointer? = null

    /** Puts this process in the job, once. False where it couldn't (and says why in the log), or isn't Windows. */
    @Synchronized
    fun install(): Boolean {
        if (job != null) return true
        if (!Manifest.windows) return false
        return runCatching {
            val kernel = Native.load("kernel32", Kernel32::class.java)
            val handle = kernel.CreateJobObjectW(null, null) ?: error("CreateJobObject: ${Native.getLastError()}")
            val limits = Memory(LIMITS_SIZE.toLong()).apply { clear() }
            limits.setInt(LIMIT_FLAGS_AT, KILL_ON_JOB_CLOSE)
            check(kernel.SetInformationJobObject(handle, EXTENDED_LIMITS, limits, LIMITS_SIZE)) { "SetInformationJobObject: ${Native.getLastError()}" }
            check(kernel.AssignProcessToJobObject(handle, kernel.GetCurrentProcess())) { "AssignProcessToJobObject: ${Native.getLastError()}" }
            job = handle
            true
        }.getOrElse {
            log.warn("The apps Relayarr runs won't be ended with it if it stops without stopping them: {}", it.message)
            false
        }
    }
}
