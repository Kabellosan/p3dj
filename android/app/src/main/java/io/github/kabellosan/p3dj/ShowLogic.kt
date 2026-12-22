package io.github.kabellosan.p3dj

import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import kotlin.random.Random

/** What you can feel like. [words] are the starts of words that ask for it, in English and Danish; "=x" means exactly x. */
enum class Mood(val label: String, words: String) {
    SATIRE("Satire", "satir parod"),
    FUNNY("Something funny", "fun =funny humor humour comed laugh joke sjov grin morsom komik skør silly light"),
    RELIGION("Faith and religion", "relig church kirke christian krist faith =tro =gud god's =jesus bibel bible pray bøn andagt spirit åndelig worship gudstjen"),
    CRIME("Crime and mystery", "crime murder myster krimi forbryd =mord mordet mordg detective kriminel criminal heist gangster prison thriller drab"),
    SPOOKY("Spooky", "spook scary creepy ghost horror uhygg =gys gyser spøgels haunt"),
    NEWS("News", "news nyhed headline current aktuel update"),
    DEEP("Deep dives", "deep dyk dybd documentar dokumentar in-depth investigat fordyb"),
    POLITICS("Danish politics", "politic politik christiansborg government regering folketing debat"),
    WORLD("The world", "world verden udland foreign international global usa america amerika"),
    TECH("Tech and AI", "tech =ai artificial kunstig internet computer digital robot gadget"),
    SCIENCE("Science and nature", "scien viden natur biolog space univers rummet ufo alien animal dyr climate klima"),
    HISTORY("History", "histor fortid queen dronning =war krig dictator diktator ancient past"),
    CULTURE("Books and culture", "cultur kultur book =bog bøger bogen litera theat teater film movie =art =arts =kunst"),
    PEOPLE("People and big talks", "interview talk conversation samtale celebrit kendis =people menneske personal life livet"),
    THINKING("Philosophy and life", "philosoph filosof psykolog psycholog meaning mening think tænk wise reflect"),
    HEALTH("Health", "health sund helbred fitness exercise motion longevity diet"),
    LOVE("Love and relationships", "love kærlig dating sex relationship forhold romance romanti"),
    MUSIC("Music stories", "music musik artist band singer sanger"),
    SPORT("Sport", "sport football fodbold soccer handball håndbold cycling cykling olymp");

    private val keys = words.split(" ")
    fun asked(said: List<String>) = said.any { w -> keys.any { k -> if (k.startsWith("=")) w == k.drop(1) else w.startsWith(k) } }
}

/** A DR show with an open podcast feed. [aka] are other ways of saying its name. */
data class Show(val slug: String, val title: String, val moods: List<Mood>, val aka: List<String> = emptyList()) {
    /** Old episodes are stale. */
    val news get() = Mood.NEWS in moods
}

data class Episode(val show: String, val id: String, val title: String, val about: String, val url: String,
                   val seconds: Int, val dateMs: Long, val image: String? = null) {
    val key get() = "$show:$id"
    /** "2:6 - Title" or "Title 2:3": which part of how many. Long countdowns such as "22:24" don't build on each other. */
    val part: Int? get() = PART.find(title)?.let { m ->
        val (n, of) = m.destructured
        n.toInt().takeIf { of.toInt() in 2..12 && it in 1..of.toInt() }
    }
    companion object { private val PART = Regex("""(?<![\d.:])(\d{1,2}):(\d{1,2})(?![\d:])""") }
}

/** A podcast feed: what the show is about, and its episodes, newest first. */
data class FeedData(val about: String, val episodes: List<Episode>)

object Feed {
    private class Enough : SAXException("enough")

    /** The newest [max] real episodes of a podcast feed, newest first. Leaves out trailers for the DR Lyd app. */
    fun parse(show: String, xml: InputStream, max: Int = 60): FeedData {
        val out = mutableListOf<Episode>()
        val handler = object : DefaultHandler() {
            var text = StringBuilder()
            var item: MutableMap<String, String>? = null
            var image: String? = null
            var about: String? = null
            override fun startElement(uri: String?, local: String?, q: String, a: Attributes) {
                text = StringBuilder()
                when (q) {
                    "item" -> item = mutableMapOf()
                    "enclosure" -> item?.put("url", a.getValue("url") ?: "")
                    "itunes:image" -> (a.getValue("href"))?.let { h ->
                        val small = h.replace(Regex("""Resize=\(\d+,\d+\)"""), "Resize=(600,600)")
                        item?.put("image", small) ?: run { image = small }
                    }
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) { text.append(ch, start, length) }
            override fun endElement(uri: String?, local: String?, q: String) {
                if (item == null && q == "description" && about == null) about = plainText(text.toString())
                val it = item ?: return
                if (q != "item") { if (q in FIELDS) it[q] = text.toString().trim(); return }
                item = null
                val e = Episode(show, it["guid"].orEmpty(), it["title"].orEmpty(),
                    plainText(it["description"].orEmpty()).take(600),
                    it["url"].orEmpty(), seconds(it["itunes:duration"]), date(it["pubDate"]), it["image"] ?: image)
                if (real(e)) out += e
                if (out.size >= max) throw Enough()
            }
            // DR's feeds have no DTDs, so nothing outside the feed is ever fetched.
            override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(java.io.StringReader(""))
        }
        try { SAXParserFactory.newInstance().newSAXParser().parse(xml, handler) } catch (_: Enough) {}
        return FeedData(handler.about.orEmpty(), out.sortedByDescending { it.dateMs })      // keeps the feed's order for parts published together
    }

    /** Without the tags and the "hear it in DR Lyd" links. */
    private fun plainText(s: String) = s.replace(Regex("<a [^>]*>.*?</a>", RegexOption.DOT_MATCHES_ALL), " ").replace(Regex("<[^>]*>"), " ").trim()
    private val FIELDS = setOf("guid", "title", "description", "itunes:duration", "pubDate")
    private fun real(e: Episode) = e.url.startsWith("http") && e.id.isNotEmpty() && e.seconds >= 120 &&
        !e.title.contains("teaser", true) && !e.title.contains("trailer", true)
    fun seconds(s: String?): Int = s.orEmpty().split(":").fold(0) { n, p -> n * 60 + (p.trim().toIntOrNull() ?: 0) }
    fun date(s: String?): Long = runCatching { SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).parse(s!!)!!.time }.getOrDefault(0)
}

/** What you've heard and what you like. Learned from listening, kept on the phone. */
class Taste(json: String? = null) {
    private val shows = mutableMapOf<String, Double>()
    private val moods = mutableMapOf<String, Double>()
    private val spots = mutableMapOf<String, Int>()             // unfinished episodes: seconds in
    private val done = LinkedHashSet<String>()                  // finished or turned down

    init {
        json?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { j ->
            j.optJSONObject("shows")?.let { o -> o.keys().forEach { shows[it] = o.getDouble(it) } }
            j.optJSONObject("moods")?.let { o -> o.keys().forEach { moods[it] = o.getDouble(it) } }
            j.optJSONObject("spots")?.let { o -> o.keys().forEach { spots[it] = o.getInt(it) } }
            j.optJSONArray("done")?.let { a -> for (i in 0 until a.length()) done += a.getString(i) }
        }
    }

    fun toJson(): String = JSONObject()
        .put("shows", JSONObject(shows as Map<*, *>)).put("moods", JSONObject(moods as Map<*, *>))
        .put("spots", JSONObject(spots as Map<*, *>)).put("done", JSONArray(done.toList().takeLast(3000))).toString()

    fun tried(show: Show) = show.slug in shows
    fun isDone(e: Episode) = e.key in done
    fun spot(e: Episode) = spots[e.key] ?: 0
    fun started(e: Episode) = spot(e) > 60
    fun likes(show: Show): Double =
        (shows[show.slug] ?: 0.0) + 0.5 * show.moods.sumOf { moods[it.name] ?: 0.0 } / show.moods.size.coerceAtLeast(1)

    /** Topics you picked yourself, and "more like this". */
    fun pickTopics(topics: Set<Mood>) { for (m in Mood.entries) { val v = moods[m.name] ?: 0.0
        if (m in topics && v < 2) moods[m.name] = 2.0 else if (m !in topics && v > 0) moods -= m.name } }
    fun topics(): Set<Mood> = Mood.entries.filter { (moods[it.name] ?: 0.0) >= 0.5 }.toSet()
    fun more(show: Show) = learn(show, 1.0)

    /** What it has worked out, in words, strongest first. */
    fun summary(all: List<Show>): List<String> {
        fun say(v: Double) = when { v >= 2 -> "a lot"; v > 0 -> "a bit"; v > -1.5 -> "less"; else -> "rarely" }
        val m = Mood.entries.mapNotNull { x -> moods[x.name]?.takeIf { it != 0.0 }?.let { x.label to it } }
        val s = all.mapNotNull { x -> shows[x.slug]?.takeIf { it != 0.0 }?.let { x.title to it } }
        return (m + s).sortedByDescending { it.second }.map { "${it.first}: ${say(it.second)}" }
    }
    /** Forgets what you like. Keeps your place in episodes and which ones you've heard. */
    fun forget() { shows.clear(); moods.clear() }

    private fun learn(show: Show, by: Double) {
        shows[show.slug] = ((shows[show.slug] ?: 0.0) + by).coerceIn(-5.0, 5.0)
        for (m in show.moods) moods[m.name] = ((moods[m.name] ?: 0.0) + by / 2).coerceIn(-5.0, 5.0)
    }

    fun remember(e: Episode, atSeconds: Int) { if (e.key !in done) spots[e.key] = atSeconds }

    /**
     * You left an episode at [atSeconds] after hearing [heardSeconds] of it this time. Only moving on by
     * yourself ([movedOn]) within two minutes counts against a show: a pause or a parked car doesn't.
     */
    fun left(show: Show, e: Episode, atSeconds: Int, heardSeconds: Int, movedOn: Boolean) {
        if (e.key in done) return
        remember(e, atSeconds)
        when {
            e.seconds > 0 && atSeconds >= e.seconds * 0.93 -> { finished(show, e); return }
            heardSeconds >= 600 || (e.seconds > 0 && heardSeconds >= e.seconds * 0.4) -> learn(show, 0.5)
            heardSeconds < 120 && movedOn -> learn(show, -0.4)
        }
    }
    fun finished(show: Show, e: Episode) { if (e.key !in done) learn(show, 1.0); done += e.key; spots -= e.key }
    fun notForMe(show: Show, e: Episode) { learn(show, -2.0); done += e.key; spots -= e.key }
}

data class Pick(val show: Show, val episode: Episode, val why: String)

object Picker {
    private const val DAY = 86_400_000L

    /** The episode to play from a show: one you're in the middle of, or else the newest you haven't heard, from part 1. */
    fun next(show: Show, episodes: List<Episode>, taste: Taste): Episode? {
        val open = episodes.filter { !taste.isDone(it) }
        open.firstOrNull { taste.started(it) }?.let { return it }
        if (show.slug == "radioavisen") return open.firstOrNull()
        val newest = open.firstOrNull { !it.title.startsWith("bonus", true) } ?: open.firstOrNull() ?: return null
        return firstPart(newest, episodes, taste)
    }

    /** Part 3 of a series is a bad place to start: walk back to the first part you haven't heard. */
    private fun firstPart(e: Episode, episodes: List<Episode>, taste: Taste): Episode {
        var part = e.part ?: return e
        var best = e
        for (older in episodes.drop(episodes.indexOf(e) + 1)) {
            if (part == 1 || older.part != part - 1) break
            part--
            if (taste.isDone(older)) break
            best = older
        }
        return best
    }

    /** The part after this one, if the episode belongs to a series. */
    fun following(e: Episode, episodes: List<Episode>, taste: Taste): Episode? {
        val part = e.part ?: return null
        val i = episodes.indexOfFirst { it.key == e.key }
        return episodes.getOrNull(i - 1)?.takeIf { it.part == part + 1 && !taste.isDone(it) }
    }

    fun score(show: Show, e: Episode, taste: Taste, now: Long, dice: Random): Double {
        val days = (now - e.dateMs).toDouble() / DAY
        val fresh = when { days < 2 -> 0.6; days < 8 -> 0.3; show.news && days > 14 -> -3.0; show.news && days > 5 -> -0.5; else -> 0.0 }
        return taste.likes(show) + fresh + (if (taste.started(e)) 0.8 else 0.0) + dice.nextDouble(0.0, 0.5)
    }

    /**
     * The best next episodes, one per show and in a mix of moods, with something you've never tried among the
     * first few. The order is steady through a day ([now]) so the list doesn't jump around.
     */
    fun suggest(shows: List<Show>, feeds: Map<String, List<Episode>>, taste: Taste, now: Long, count: Int = 6,
                skip: Set<String> = emptySet()): List<Pick> {
        val left = shows.mapNotNull { s ->
            val e = next(s, feeds[s.slug].orEmpty(), taste)?.takeIf { it.key !in skip } ?: return@mapNotNull null
            Triple(s, e, score(s, e, taste, now, Random(s.slug.hashCode() * 31L + now / DAY)))
        }.toMutableList()
        val out = mutableListOf<Pick>()
        while (out.size < count && left.isNotEmpty()) {
            val used = out.flatMap { it.show.moods }
            val wantNew = out.size == 2 && out.all { taste.tried(it.show) }
            val pool = if (wantNew) left.filter { !taste.tried(it.first) && taste.likes(it.first) > -1 }.ifEmpty { left } else left
            val best = pool.maxBy { (s, _, v) -> v - 0.35 * s.moods.count { it in used } }
            left -= best
            out += Pick(best.first, best.second, why(best.first, best.second, taste, now))
        }
        return out
    }

    fun why(show: Show, e: Episode, taste: Taste, now: Long): String = when {
        taste.started(e) -> "Carry on where you left off"
        taste.likes(show) >= 1 && taste.tried(show) -> "You like ${show.title}"
        now - e.dateMs < DAY -> "New today"
        !taste.tried(show) -> "New to you: " + show.moods.first().label.lowercase()
        else -> show.moods.first().label
    }
}

/** What you asked for, out loud. */
sealed class Ask {
    data class Play(val show: Show, val latest: Boolean) : Ask()
    /** A mood, a topic or both. */
    data class Find(val moods: List<Mood>, val words: List<String>) : Ask()
    data class Choose(val index: Int) : Ask()
    object Options : Ask()
    object Surprise : Ask()
    object Another : Ask()
    object Radio : Ask()
}

object Asker {
    fun words(s: String): List<String> = s.lowercase(Locale.ROOT).replace('’', '\'').split(Regex("[^\\p{L}\\p{N}'-]+")).filter { it.isNotEmpty() }

    /** Spelled the plain way, so that "Dårlig", "daarlig" and "dorlig" come out close. */
    private fun plain(s: String) = s.lowercase(Locale.ROOT).replace("æ", "ae").replace("ø", "o").replace("å", "a").replace("aa", "a").replace("oe", "o")
        .filter { it.isLetterOrDigit() }

    fun likeness(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val nx = IntArray(b.length + 1); nx[0] = i
            for (j in 1..b.length) nx[j] = minOf(nx[j - 1] + 1, row[j] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            row = nx
        }
        return 1.0 - row[b.length].toDouble() / maxOf(a.length, b.length)
    }

    /** The show whose name was said, even if the speech recognition misspelled it. */
    fun showNamed(said: List<String>, shows: List<Show>): Show? {
        var best: Show? = null; var bestV = 0.0
        for (s in shows) for (name in listOf(s.title) + s.aka) {
            val want = plain(name); val n = words(name).size
            for (len in maxOf(1, n - 1)..n + 1) for (i in 0..said.size - len) {
                val v = likeness(plain(said.subList(i, i + len).joinToString("")), want)
                val need = when { want.length <= 5 -> 1.0; want.length <= 8 -> 0.8; else -> 0.75 }
                // The longer name wins a tie: "Genstart Dox" over "Genstart".
                if (v >= need && v + want.length * 0.01 > bestV) { best = s; bestV = v + want.length * 0.01 }
            }
        }
        return best
    }

    private val LATEST = setOf("latest", "newest", "recent", "seneste", "nyeste", "sidste", "new", "nye")
    private val ORDER = listOf(setOf("first", "første", "1st"), setOf("second", "anden", "andet", "2nd"), setOf("third", "tredje", "3rd", "last", "sidste"))
    private val COUNT = listOf(setOf("one", "1", "en", "et"), setOf("two", "2", "to"), setOf("three", "3", "tre"))
    private val FILLER = ("a an the i i'd i'm im i'll me my we you your it is are be to of for on in at and or with about from that this some any something anything " +
        "can could would will love like want feel feeling hear listen play playing find give put start show shows episode episodes podcast podcasts podcasten program programme " +
        "please tell hey ok okay hi just really good great nice little bit more else what what's kind topic subject story stories dive long short one mood want let's lets if " +
        "find app radio dj dr lyd today now " +
        "jeg vil gerne har lyst til høre hør noget nogle en et den det de der som om af på i og eller med fra for er at mig min mit du kan kunne find afspil spil start " +
        "afsnit afsnittet udsendelse god godt gode lidt mere andet emne historie hvad tak lige bare så nu i dag humør til").split(" ").toSet()

    /** The episodes are described in Danish. A few topics people ask for in English. */
    private val DANISH = ("greenland grønland denmark danmark danish dansk sweden sverige norway norge germany tyskland france frankrig russia rusland russian russisk " +
        "china kina ukraine ukraine israel israel europe europa eu eu putin putin wolf ulv wolves ulve whale hval shark haj dog hund cat kat bird fugl cancer kræft stress stress " +
        "sleep søvn food mad brain hjerne heart hjerte money penge housing bolig school skole children børn kids børn death død christmas jul moon måne mars mars earth jord " +
        "drugs narko police politi soldier soldat nazis nazis king konge election valg defence forsvar defense forsvar drones droner nuclear atom muslim muslim islam islam").split(" ")
        .chunked(2).associate { it[0] to it[1] }

    fun parse(text: String, shows: List<Show>, optionsOpen: Boolean = false): Ask {
        val said = words(text)
        val s = said.joinToString(" ")
        fun has(vararg phrases: String) = phrases.any { " $s ".contains(" $it ") }

        // "The second one" is number two, so look for second before one.
        if (optionsOpen && said.size <= 4) ORDER.forEachIndexed { i, set -> if (said.any { it in set }) return Ask.Choose(i) }
        if (optionsOpen && said.size <= 2) COUNT.forEachIndexed { i, set -> if (said.any { it in set }) return Ask.Choose(i) }
        val show = showNamed(said, shows)
        if (show != null) return Ask.Play(show, said.any { it in LATEST })
        if (has("p3", "live radio", "the radio", "radioen") && !has("podcast")) return Ask.Radio
        if (has("something else", "another one", "next one", "noget andet", "en anden", "næste")) return Ask.Another
        val moods = Mood.entries.filter { it.asked(said) }
        val topic = said.filter { w -> w !in FILLER && w !in LATEST && w.length > 1 && moods.none { it.asked(listOf(w)) } }
        if (moods.isEmpty()) {
            if (has("surprise me", "surprise", "overrask mig", "anything", "whatever", "hvad som helst")) return Ask.Surprise
            if (has("what else", "what can you", "what do you have", "what have you got", "what's there", "what is there", "suggest", "suggestion", "suggestions",
                    "recommend", "recommendations", "options", "hvad kan du", "hvad har du", "hvad ellers", "foreslå", "forslag", "anbefal") || topic.isEmpty()) return Ask.Options
        }
        return Ask.Find(moods, topic)
    }

    /** Episodes that fit a mood and/or topic, best first, one per show. Empty if nothing really fits. */
    fun find(ask: Ask.Find, shows: List<Show>, feeds: Map<String, List<Episode>>, taste: Taste, now: Long, count: Int = 3): List<Pick> {
        val stems = ask.words.map { DANISH[it] ?: if (it.length > 6) it.dropLast(1) else it }
        fun hits(text: String): Int { val ws = words(text); return stems.count { st -> ws.any { it.startsWith(st) } } }
        val found = shows.mapNotNull { s ->
            val dice = Random(s.slug.hashCode() * 31L + now / 86_400_000L)
            val fits = ask.moods.count { it in s.moods }
            // Its first mood is what a show is about, the others are more of a flavour.
            val lead = if (s.moods.first() in ask.moods) 0.7 else 0.0
            val eps = feeds[s.slug].orEmpty()
            val onTopic = if (stems.isEmpty()) null else eps.filter { !taste.isDone(it) }.take(40)
                .map { it to 2 * hits(it.title) + hits(it.about) }.filter { it.second > 0 }.maxByOrNull { it.second }
            val e = onTopic?.first ?: Picker.next(s, eps, taste) ?: return@mapNotNull null
            if (fits == 0 && onTopic == null) return@mapNotNull null
            val v = 2.0 * fits + lead + 2.0 * (onTopic?.second ?: 0) + 0.5 * Picker.score(s, e, taste, now, dice)
            Pick(s, e, Picker.why(s, e, taste, now)) to v
        }
        return found.sortedByDescending { it.second }.take(count).map { it.first }
    }
}

object Catalogue {
    /** Shows checked by hand in December 2026. DR keeps some of its shows, such as Sara & Monopolet, inside DR Lyd. */
    val shows: List<Show> = listOf(
        Show("prompt", "Prompt", listOf(Mood.TECH, Mood.DEEP), listOf("promt", "prompt podcast")),
        Show("genstart", "Genstart", listOf(Mood.NEWS, Mood.DEEP), listOf("gen start", "gain start")),
        Show("genstart-dox", "Genstart Dox", listOf(Mood.DEEP, Mood.CRIME)),
        Show("tiden", "Tiden", listOf(Mood.NEWS)),
        Show("radioavisen", "Radioavisen", listOf(Mood.NEWS), listOf("radio avisen")),
        Show("orientering", "Udsyn", listOf(Mood.WORLD, Mood.DEEP)),
        Show("p1-debat", "P1 Debat", listOf(Mood.POLITICS, Mood.NEWS)),
        Show("verden-ifoelge-gram", "Verden ifølge Gram", listOf(Mood.WORLD, Mood.NEWS)),
        Show("stjerner-og-striber-podcast", "Stjerner og striber", listOf(Mood.WORLD, Mood.POLITICS)),
        Show("slotsholmen", "Magten", listOf(Mood.POLITICS, Mood.NEWS)),
        Show("svingdoeren", "Svingdøren", listOf(Mood.POLITICS, Mood.PEOPLE)),
        Show("akkurat-med-clement", "Akkurat med Clement", listOf(Mood.NEWS, Mood.WORLD), listOf("clement")),
        Show("daarlig-stemning", "Dårlig stemning", listOf(Mood.SATIRE, Mood.FUNNY)),
        Show("ring-til-regeringen", "Ring til regeringen", listOf(Mood.POLITICS)),
        Show("guld-og-groenne-skove", "Guld og grønne skove", listOf(Mood.SCIENCE, Mood.POLITICS)),
        Show("galt-nok", "Galt nok", listOf(Mood.FUNNY)),
        Show("elskovspony", "Elskovspony", listOf(Mood.LOVE, Mood.FUNNY)),
        Show("dragehjerter-podcasten", "Dragehjerter", listOf(Mood.LOVE)),
        Show("ubegribeligt", "Ubegribeligt", listOf(Mood.SCIENCE, Mood.FUNNY), listOf("huxi bach")),
        Show("tyran", "Tyran", listOf(Mood.HISTORY, Mood.CRIME)),
        Show("kup", "KUP", listOf(Mood.CRIME, Mood.DEEP), listOf("podcasten kup")),
        Show("djaevlen-i-detaljen", "Djævlen i detaljen", listOf(Mood.CRIME)),
        Show("forbrydelsens-anatomi", "Forbrydelsens anatomi", listOf(Mood.CRIME, Mood.HISTORY)),
        Show("faengsel", "Fængsel", listOf(Mood.CRIME, Mood.PEOPLE)),
        Show("gys", "GYS: Bellas mysterie", listOf(Mood.SPOOKY), listOf("gys", "bellas mysterie")),
        Show("bakspejl", "Bakspejl", listOf(Mood.HISTORY, Mood.DEEP)),
        Show("dronningeriget", "Dronningeriget", listOf(Mood.HISTORY)),
        Show("hagekors-over-danmark", "Hagekors over Danmark", listOf(Mood.HISTORY, Mood.DEEP)),
        Show("i-god-tro", "I god tro", listOf(Mood.RELIGION)),
        Show("morgenandagten", "Morgenandagten", listOf(Mood.RELIGION), listOf("morgen andagten")),
        Show("doede-foraeldres-klub", "Døde Forældres Klub", listOf(Mood.PEOPLE, Mood.THINKING)),
        Show("maa-jeg-leve-mens-du-forsvinder", "Må jeg leve mens du forsvinder?", listOf(Mood.LOVE, Mood.DEEP)),
        Show("supertanker", "Supertanker", listOf(Mood.THINKING), listOf("super tanker")),
        Show("brinkmanns-briks", "Brinkmanns briks", listOf(Mood.THINKING, Mood.HEALTH), listOf("brinkmann")),
        Show("jagten-paa-det-evige-liv", "Jagten på det evige liv", listOf(Mood.HEALTH, Mood.SCIENCE)),
        Show("verdens-navle", "Verdens navle", listOf(Mood.SCIENCE, Mood.HISTORY)),
        Show("vildt-naturligt", "Vildt naturligt", listOf(Mood.SCIENCE)),
        Show("flyvende-tallerken", "Flyvende tallerken", listOf(Mood.SCIENCE, Mood.SPOOKY)),
        Show("hvem-er", "Hvem er...", listOf(Mood.MUSIC, Mood.PEOPLE), listOf("podcasten hvem er")),
        Show("damerne-foerst", "Damerne først", listOf(Mood.PEOPLE, Mood.CULTURE)),
        Show("det-en-klassiker", "Det' en klassiker", listOf(Mood.CULTURE, Mood.PEOPLE), listOf("det er en klassiker")),
        Show("det-sidste-maaltid", "Det sidste måltid", listOf(Mood.PEOPLE)),
        Show("kulturbunkeren", "Kulturbunkeren", listOf(Mood.CULTURE, Mood.PEOPLE)),
        Show("meget-mere-matador", "Meget mere Matador", listOf(Mood.CULTURE, Mood.HISTORY), listOf("matador")),
        Show("fodboldlisten", "Fodboldlisten", listOf(Mood.SPORT, Mood.FUNNY)),
        Show("sommeren-86", "Sommeren '86", listOf(Mood.SPORT, Mood.HISTORY)),
    )
    val bySlug = shows.associateBy { it.slug }
}
