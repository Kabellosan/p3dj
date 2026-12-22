package io.github.kabellosan.p3dj

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowsTest {
    private val shows = Catalogue.shows
    private val now = Feed.date("Tue, 22 Dec 2026 08:00:00 +0100")
    private val day = 86_400_000L
    private fun show(slug: String) = Catalogue.bySlug.getValue(slug)
    private fun ep(show: String, id: Int, title: String = "Afsnit $id", daysOld: Int = id, about: String = "") =
        Episode(show, "$id", title, about, "https://x/$id.mp3", 1800, now - daysOld * day)
    private val feeds = shows.associate { s -> s.slug to (1..5).map { ep(s.slug, it) } }

    private fun play(text: String): String? = (Asker.parse(text, shows) as? Ask.Play)?.show?.slug
    private fun find(text: String, f: Map<String, List<Episode>> = feeds, t: Taste = Taste()) =
        Asker.find(Asker.parse(text, shows) as Ask.Find, shows, f, t, now)

    // ---------- DR's feed ----------
    private val xml = """<?xml version="1.0" encoding="utf-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Kup</title>
<itunes:image href="https://a/show.jpg?im=Resize=(2000,2000)" />
<item><guid>9</guid><title>TEASER: Snart</title><pubDate>Tue, 22 Dec 2026 05:00:00 +0100</pubDate><itunes:duration>00:03:37</itunes:duration><enclosure url="https://a/9.mp3"/></item>
<item><guid>8</guid><title>Hør alle episoder</title><pubDate>Mon, 21 Dec 2026 05:00:00 +0100</pubDate><itunes:duration>00:00:28</itunes:duration><enclosure url="https://a/8.mp3"/></item>
<item><guid>3</guid><title>2:2 - Kup &amp; flugt</title><description>Om &lt;a href="x"&gt;kup&lt;/a&gt;</description><pubDate>Sun, 20 Dec 2026 05:00:00 +0100</pubDate><itunes:duration>01:02:03</itunes:duration><enclosure url="https://a/3.mp3?a=1&amp;b=2"/></item>
<item><guid>2</guid><title>1:2 - Start</title><pubDate>Sun, 20 Dec 2026 05:00:00 +0100</pubDate><itunes:duration>00:20:00</itunes:duration><enclosure url="https://a/2.mp3"/></item>
</channel></rss>"""

    @Test fun readsAFeedWithoutItsTrailers() {
        val e = Feed.parse("kup", ("\uFEFF" + xml).byteInputStream()).episodes
        assertEquals(listOf("3", "2"), e.map { it.id })
        assertEquals("2:2 - Kup & flugt", e[0].title)
        assertEquals("https://a/3.mp3?a=1&b=2", e[0].url)
        assertEquals(3723, e[0].seconds)
        assertEquals("Om", e[0].about)
        assertEquals("https://a/show.jpg?im=Resize=(600,600)", e[0].image)
    }
    @Test fun stopsAtTheMaximum() = assertEquals(1, Feed.parse("kup", xml.byteInputStream(), 1).episodes.size)

    // ---------- What you said ----------
    @Test fun namesAShow() {
        assertEquals("prompt", play("I'd love to hear the latest prompt episode"))
        assertTrue((Asker.parse("the latest prompt episode", shows) as Ask.Play).latest)
        assertFalse((Asker.parse("play prompt", shows) as Ask.Play).latest)
        assertEquals("genstart", play("spil genstart"))
        assertEquals("genstart-dox", play("play Genstart Dox"))
        assertEquals("djaevlen-i-detaljen", play("play djævelen i detaljen"))
        assertEquals("daarlig-stemning", play("dårlig stemning"))
        assertEquals("i-god-tro", play("put on i god tro please"))
        assertEquals("jagten-paa-det-evige-liv", play("jagten på det evige liv"))
    }

    @Test fun captainsMoods() {
        assertEquals("daarlig-stemning", find("find me some fun satire").first().show.slug)
        assertTrue(Mood.RELIGION in find("I'm feeling religious").first().show.moods)
        assertTrue(Mood.CRIME in find("feeling murder mystery").first().show.moods)
        assertTrue(Mood.DEEP in find("feeling deep dive on a news topic").first().show.moods)
        assertTrue(Mood.NEWS in find("feeling deep dive on a news topic").first().show.moods)
        assertTrue(Mood.CRIME in find("jeg har lyst til en krimi").first().show.moods)
        assertTrue(Mood.RELIGION in find("noget om tro").first().show.moods)
        assertTrue(find("en god historie om krig").none { Mood.RELIGION in it.show.moods })
    }

    @Test fun looksForATopic() {
        val f = feeds + ("genstart" to listOf(ep("genstart", 1), ep("genstart", 2, "Generalen vælter Bibi", about = "Israel har valgt")))
        assertEquals("2", find("deep dive on Israel", f).first().episode.id)
        assertTrue(find("something about kangaroos").isEmpty())
        val g = feeds + ("tiden" to listOf(ep("tiden", 1, "Valg i Grønland")))
        assertEquals("tiden", find("tell me about Greenland", g).first().show.slug)
        assertEquals(listOf(Mood.TECH), (Asker.parse("artificial intelligence", shows) as Ask.Find).moods)
    }

    @Test fun otherRequests() {
        assertEquals(Ask.Options, Asker.parse("what else have you got", shows))
        assertEquals(Ask.Options, Asker.parse("hvad kan du ellers spille", shows))
        assertEquals(Ask.Surprise, Asker.parse("surprise me", shows))
        assertEquals(Ask.Another, Asker.parse("play something else", shows))
        assertEquals(Ask.Radio, Asker.parse("play P3", shows))
        assertEquals(Ask.Choose(1), Asker.parse("the second one", shows, true))
        assertEquals(Ask.Choose(0), Asker.parse("one", shows, true))
        assertEquals(Ask.Choose(2), Asker.parse("den tredje", shows, true))
        assertTrue("numbers mean nothing without options", Asker.parse("the second one", shows) !is Ask.Choose)
    }

    // ---------- Which episode ----------
    private val series = listOf(ep("kup", 5, "3:3 Diamanten", 1), ep("kup", 4, "2:3 Diamanten", 1), ep("kup", 3, "1:3 Diamanten", 1), ep("kup", 2, "2:2 Louvre", 9))

    @Test fun seriesStartAtPartOne() {
        val t = Taste()
        assertEquals("3", Picker.next(show("kup"), series, t)!!.id)
        t.finished(show("kup"), series[2])
        assertEquals("4", Picker.next(show("kup"), series, t)!!.id)
        assertEquals("4", Picker.following(series[2], series, t)!!.id)
        assertNull(Picker.following(series[0], series, t))
    }
    @Test fun countdownsAndClockTimesAreNotSeries() {
        assertNull(ep("fodboldlisten", 1, "22:24 - Franks bold").part)
        assertNull(ep("radioavisen", 1, "Seneste nyt kl. 07:00").part)
    }
    @Test fun carriesOnWhereYouLeft() {
        val t = Taste(); val e = feeds["prompt"]!!
        t.left(show("prompt"), e[3], 700, 700, true)
        assertEquals(e[3], Picker.next(show("prompt"), e, t))
        assertEquals(700, Taste(t.toJson()).spot(e[3]))
    }

    // ---------- Learning ----------
    @Test fun finishingRaisesAndSkippingLowers() {
        val t = Taste(); val s = show("kup"); val e = feeds["kup"]!!
        t.left(s, e[0], 1790, 1790, false)
        assertTrue(t.isDone(e[0])); assertTrue(t.likes(s) > 1)
        assertTrue("crime in general too", t.likes(show("faengsel")) > 0)
        val before = t.likes(s)
        t.left(s, e[1], 20, 20, false)
        assertEquals("a pause says nothing", before, t.likes(s), 0.0)
        t.left(s, e[2], 20, 20, true)
        assertTrue(t.likes(s) < before)
        assertEquals(t.likes(s), Taste(t.toJson()).likes(s), 1e-9)
    }
    @Test fun finishingCountsOnce() {
        val t = Taste(); val s = show("kup"); val e = feeds["kup"]!![0]
        t.finished(s, e); val once = t.likes(s)
        t.left(s, e, 1800, 1800, true)
        assertEquals(once, t.likes(s), 0.0)
    }
    @Test fun suggestionsFollowYourTaste() {
        val t = Taste()
        for (i in 0..2) t.finished(show("i-god-tro"), feeds["i-god-tro"]!![i])
        val p = Picker.suggest(shows, feeds, t, now)
        assertEquals("i-god-tro", p.first().show.slug)
        assertEquals("one per show", p.size, p.map { it.show }.toSet().size)
        assertTrue("room for something new", p.take(4).any { !t.tried(it.show) })
        assertEquals("steady through the day", p, Picker.suggest(shows, feeds, t, now + 1000))
        t.notForMe(show("i-god-tro"), feeds["i-god-tro"]!![3]); t.notForMe(show("i-god-tro"), feeds["i-god-tro"]!![4])
        assertNotEquals("i-god-tro", Picker.suggest(shows, feeds, t, now).first().show.slug)
    }
    @Test fun oldNewsIsNotSuggested() {
        val old = mapOf("tiden" to listOf(ep("tiden", 1, daysOld = 60)), "kup" to listOf(ep("kup", 1, daysOld = 900)))
        assertEquals("kup", Picker.suggest(shows, old, Taste(), now).first().show.slug)
    }
    @Test fun topicsYouPickCountAndCanBeForgotten() {
        val t = Taste()
        t.pickTopics(setOf(Mood.RELIGION))
        assertEquals(setOf(Mood.RELIGION), t.topics())
        assertTrue(Mood.RELIGION in Picker.suggest(shows, feeds, t, now).first().show.moods)
        assertEquals(listOf("Faith and religion: a lot"), t.summary(shows))
        t.finished(show("kup"), feeds["kup"]!![0])
        t.forget()
        assertTrue(t.summary(shows).isEmpty())
        assertTrue("still knows what you've heard", t.isDone(feeds["kup"]!![0]))
    }

    /** Not run by itself: set DR_FEEDS to a folder of downloaded feeds to see the answers with real shows. */
    @Test fun realFeeds() {
        val dir = System.getenv("DR_FEEDS") ?: return
        val f = shows.associate { s -> s.slug to java.io.File(dir, s.slug + ".xml").inputStream().use { Feed.parse(s.slug, it) }.episodes }
        for (s in shows) assertTrue(s.slug, f[s.slug]!!.isNotEmpty())
        println("SUGGEST"); Picker.suggest(shows, f, Taste(), now).forEach { println("  ${it.show.title}: ${it.episode.title} (${it.why})") }
        for (q in listOf("I'd love to hear the latest prompt episode", "find me some fun satire", "feeling religious", "feeling murder mystery",
                "deep dive on a news topic", "something about Trump", "noget om ulve", "deep dive on artificial intelligence", "jeg vil gerne høre noget sjovt", "tell me about Greenland")) {
            println("> $q")
            when (val a = Asker.parse(q, shows)) {
                is Ask.Play -> println("  ${a.show.title}: ${f[a.show.slug]!!.first().title}")
                is Ask.Find -> { println("  $a"); Asker.find(a, shows, f, Taste(), now).forEach { println("  ${it.show.title}: ${it.episode.title}") } }
                else -> println("  $a")
            }
        }
    }
}
