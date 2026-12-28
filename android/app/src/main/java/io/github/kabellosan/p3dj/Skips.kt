package io.github.kabellosan.p3dj

/** The radio songs you've skipped before, on any channel, kept on this phone. They're skipped by themselves the next time they're played. */
object Skips {
    private val list by lazy { SkipList(Spotify.pref("skipList")) }

    /** Skip them by itself? The list is kept, and still grows, while this is off. */
    var on: Boolean
        get() = Spotify.pref("skipAgain") != "0"
        set(v) = Spotify.setPref("skipAgain", if (v) "1" else "0")

    val songs: List<SkipList.Entry> get() = list.songs

    fun wants(title: String) = on && Spotify.loggedIn && title in list

    fun add(title: String) {
        if (!list.add(title)) return
        save()
        if (on) Dj.tell("Remembered: ${SkipList.label(title)} gets skipped by itself from now on.")
    }

    fun forget(title: String) {
        if (!list.remove(title)) return
        save()
        Dj.tell("Forgotten: ${SkipList.label(title)} plays again.")
    }

    fun forget(song: SkipList.Entry) = forget(song.title)

    private fun save() = Spotify.setPref("skipList", list.toJson())
}
