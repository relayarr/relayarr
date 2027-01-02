package relayarr.setup

import relayarr.Config.Place.Of

/** What's said while a folder Relayarr's own apps save in can't be used: what's missing, what waits, then what to do. */
object DriveWords {
    /** The [folder] of [of], as Couchdog sees it, and how it is. */
    data class Gone(val of: Of, val folder: String, val state: Library.State)

    /** One line for each drive on Windows, else for each folder; the folders that are there but can't be used, one each. */
    fun of(gone: List<Gone>, windows: Boolean): List<String> {
        val (away, unusable) = gone.partition { it.state == Library.State.Away }
        val (lettered, others) = away.partition { windows && LETTER.containsMatchIn(it.folder) }
        return lettered.groupBy { it.folder.take(2).uppercase() }.map { (drive, on) ->
            "Can't find drive $drive. ${onIt(on.map { it.of })} ${waits(on.map { it.of })} Connect the drive. If it's connected, Windows may have " +
                "given it another letter: in Disk Management, change it back to $drive."
        } + others.map {
            "Can't find your ${name(it.of)} folder, ${it.folder}. ${waits(listOf(it.of))} If it's on another drive, connect the drive."
        } + unusable.map { "Can't save in your ${name(it.of)} folder, ${it.folder}. Make sure Relayarr is allowed to change it." }
    }

    private fun name(of: Of) = when (of) { Of.MOVIES -> "movies"; Of.SHOWS -> "TV"; Of.DOWNLOADS -> "downloads" }

    private fun onIt(what: List<Of>): String {
        val names = what.map { if (it == Of.SHOWS) "shows" else name(it) }
        return "Your ${if (names.size < 2) names.single() else names.dropLast(1).joinToString(", ") + " and " + names.last()} are on it."
    }

    private fun waits(what: List<Of>) = if (Of.DOWNLOADS in what) "Downloads wait until it's back." else "New ${if (Of.MOVIES in what && Of.SHOWS in what) "movies and shows" else if (Of.MOVIES in what) "movies" else "shows"} wait until it's back."

    private val LETTER = Regex("^[A-Za-z]:")
}
