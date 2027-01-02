package relayarr.setup

import relayarr.Config.Place.Of

/** What's said while a folder Relayarr's own apps save in can't be used: what's missing, what waits, then what to do. */
class DriveWords(private val on: On) {
    /** Where Relayarr runs, which decides what there is to do. */
    enum class On {
        WINDOWS, MAC,

        /** In a container that's started again when it ends, where Relayarr looks for a drive by itself. */
        RESTARTED,

        /** In another, which sees a drive that's back only once someone starts it again. */
        CONTAINER,
    }

    /** The [folder] of [of], as Couchdog sees it, and how it is. */
    data class Gone(val of: Of, val folder: String, val state: Library.State) {
        val driveGone get() = state is Library.State.Away && state.driveGone
        val away get() = state is Library.State.Away
    }

    /** One line for each missing drive with a letter, and one for each other folder. */
    fun of(gone: List<Gone>): List<String> {
        val (lettered, others) = gone.partition(::lettered)
        return lettered.groupBy(::letter).map { (drive, on) ->
            "Can't find drive $drive. ${onIt(on)} ${waits(on.map { it.of })} Connect the drive. If it's connected, Windows may have given it " +
                "another letter. In Disk Management, change it back to $drive."
        } + others.map { "${missing(it)} ${waits(listOf(it.of), if (it.away) "it's back" else "that's fixed")} ${toDo(it)}" }
    }

    /** For someone waiting for a title: what's in the way, and what to do, in as few words as a notification has. */
    fun short(gone: Gone): String = when {
        lettered(gone) -> "Can't find drive ${letter(gone)}. Connect it, and the download starts again."
        gone.away -> "Can't find the ${name(gone.of)} folder. If it's on another drive, connect it, and the download starts again."
        else -> "Can't save in the ${name(gone.of)} folder."
    }

    /** The answer to asking for a title while its drive is away. */
    fun asked(gone: Gone): String = when {
        lettered(gone) -> "It downloads once drive ${letter(gone)} is connected."
        gone.away -> "It downloads once the drive with the ${name(gone.of)} folder is connected."
        else -> "It downloads once Relayarr can save in the ${name(gone.of)} folder."
    }

    private fun lettered(gone: Gone) = on == On.WINDOWS && gone.driveGone && LETTER.containsMatchIn(gone.folder)

    private fun letter(gone: Gone) = gone.folder.take(2).uppercase()

    private fun missing(gone: Gone) = "Can't ${if (gone.away) "find" else "save in"} your ${name(gone.of)} folder, ${gone.folder}."

    private fun toDo(gone: Gone) = when {
        gone.away -> when (on) {
            // Its drive is there, or it's on another computer.
            On.WINDOWS -> if (gone.folder.startsWith("\\\\")) "Check that the computer it's on is turned on." else "If it was moved or renamed, put it back."
            On.MAC -> "If it's on another drive, connect the drive. If it's connected, allow Relayarr on the Mac it runs on, in System Settings › Privacy & Security › Files and Folders."
            On.RESTARTED -> "If it's on another drive, connect the drive. Relayarr finds it within a few minutes."
            On.CONTAINER -> "If it's on another drive, connect the drive, then start Relayarr's container again."
        }
        on == On.MAC -> "If the drive was formatted for Windows (NTFS), a Mac can only read it. Otherwise, check that the folder is yours."
        on == On.WINDOWS -> "Make sure your Windows account can change what's in it."
        else -> "If it's on another drive, check that the drive is connected. Otherwise, give the folder to the user Relayarr runs as (PUID and PGID)."
    }

    private fun name(of: Of) = when (of) { Of.MOVIES -> "movies"; Of.SHOWS -> "TV"; Of.DOWNLOADS -> "downloads" }

    private fun onIt(gone: List<Gone>): String {
        val names = gone.map { if (it.of == Of.SHOWS) "shows" else name(it.of) }
        return "Your ${if (names.size < 2) names.single() else names.dropLast(1).joinToString(", ") + " and " + names.last()} are on it."
    }

    private fun waits(what: List<Of>, until: String = "it's back") = when {
        Of.DOWNLOADS in what -> "Downloads"
        Of.MOVIES in what && Of.SHOWS in what -> "New movies and shows"
        Of.MOVIES in what -> "New movies"
        else -> "New episodes"
    } + " wait until $until."

    private companion object {
        val LETTER = Regex("^[A-Za-z]:")
    }
}
