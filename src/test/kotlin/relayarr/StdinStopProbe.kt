package relayarr

import relayarr.update.stopWithLauncher

/**
 * A Relayarr stand-in for [WindowsLauncherTest]: a JVM of its own that watches its real standard input as Relayarr does
 * under Windows' launcher (`LAUNCHER_STOP=stdin`), with the default stop (the JVM's shutdown, its hooks run), and says
 * so on its output.
 */
object StdinStopProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        java.lang.Runtime.getRuntime().addShutdownHook(Thread { println("stopped cleanly") })
        println(if (stopWithLauncher(System.getenv(), windows = true)) "watching" else "not watching")
        Thread.sleep(60_000)
        println("never asked")
    }
}
