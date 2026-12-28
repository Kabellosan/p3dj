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
    private fun find(text: String, f: Map<String, List<Episode>> = feeds, t: Taste = Taste(clock = { now })) =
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
        for ((said, id) in listOf("play P3" to "p3", "the radio" to null, "P4 please" to "p4", "afspil P4 Østjylland" to "p4aarhus",
            "P4 Midt og Vest" to "p4vest", "p5 bornholm" to "p5bornholm", "P6 Beat" to "p6"))
            assertEquals(said, Ask.Radio(id), Asker.parse(said, shows))
        assertEquals(Ask.Choose(1), Asker.parse("the second one", shows, true))
        assertEquals(Ask.Choose(0), Asker.parse("one", shows, true))
        assertEquals(Ask.Choose(2), Asker.parse("den tredje", shows, true))
        assertTrue("numbers mean nothing without options", Asker.parse("the second one", shows) !is Ask.Choose)
    }

    @Test fun channels() {
        assertEquals(25, Channels.all.size)
        assertEquals("ids and streams are all different", 50, Channels.all.flatMap { listOf(it.id, it.code) }.toSet().size)
        assertEquals(10, Channels.inFamily("p5").size)
        assertTrue(Channels.all.none { it.id == "radio" || it.id in Channels.REGIONAL })
    }

    // ---------- Which episode ----------
    private val series = listOf(ep("kup", 5, "3:3 Diamanten", 1), ep("kup", 4, "2:3 Diamanten", 1), ep("kup", 3, "1:3 Diamanten", 1), ep("kup", 2, "2:2 Louvre", 9))

    @Test fun seriesStartAtPartOne() {
        val t = Taste(clock = { now })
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
        val t = Taste(clock = { now }); val e = feeds["prompt"]!!
        t.left(show("prompt"), e[3], 700, 700, true)
        assertEquals(e[3], Picker.next(show("prompt"), e, t))
        assertEquals(700, Taste(t.toJson()) { now }.spot(e[3]))
    }

    // ---------- Learning ----------
    @Test fun finishingRaisesAndSkippingLowers() {
        val t = Taste(clock = { now }); val s = show("kup"); val e = feeds["kup"]!!
        t.left(s, e[0], 1790, 1790, false)
        assertTrue(t.isDone(e[0])); assertTrue(t.likes(s) > 0)
        assertTrue("crime in general too", t.likes(show("faengsel")) > 0)
        val before = t.likes(s)
        t.left(s, e[1], 20, 20, false)
        assertEquals("a pause says nothing", before, t.likes(s), 0.0)
        t.left(s, e[2], 20, 20, true)
        assertTrue(t.likes(s) < before)
        assertEquals(t.likes(s), Taste(t.toJson()) { now }.likes(s), 1e-9)
    }
    @Test fun finishingCountsOnce() {
        val t = Taste(clock = { now }); val s = show("kup"); val e = feeds["kup"]!![0]
        t.finished(s, e); val once = t.likes(s)
        t.left(s, e, 1800, 1800, true)
        assertEquals(once, t.likes(s), 0.0)
    }
    @Test fun moreLikeThisCountsOnceAndCanBeUndone() {
        var at = now
        val t = Taste(clock = { at }); val s = show("prompt")
        t.finished(s, feeds["prompt"]!![0]); val before = t.likes(s)
        t.more(s); val once = t.likes(s)
        assertTrue(once > before && t.wantsMore(s))
        repeat(5) { t.more(s) }
        assertEquals(once, t.likes(s), 0.0)
        val saved = Taste(t.toJson()) { now }
        assertTrue(saved.wantsMore(s)); saved.more(s)
        assertEquals("also after a restart", once, saved.likes(s), 1e-9)
        t.undoMore(s)
        assertFalse(t.wantsMore(s))
        assertEquals(before, t.likes(s), 1e-9)
        // Undone later, when it has half faded, it still leaves nothing behind.
        val u = Taste(clock = { at }); u.more(s); at += 30 * day; u.undoMore(s)
        assertTrue(u.learned(shows).isEmpty()); assertFalse(u.tried(s))
        // And after a long while you can ask again.
        t.more(s); at += 60 * day
        assertFalse(t.wantsMore(s))
    }
    @Test fun notForMeOverrulesMoreLikeThis() {
        val t = Taste(clock = { now }); val s = show("prompt")
        t.more(s); t.notForMe(s, feeds["prompt"]!![0])
        assertFalse(t.wantsMore(s)); assertTrue(t.likesShow(s) < -0.5)
    }
    /** What Captain's phone had after six taps on "More like this", when each of them still counted. */
    @Test fun repeatedTapsFromBeforeAreSetBackToOne() {
        fun old(plus: Double) = """{"shows":{"prompt":[$plus,0,$now],"kup":[1,0,$now]},"moods":{"TECH":[${plus / 2},0,$now],"DEEP":[${plus / 2 + 0.5},0,$now],"CRIME":[0.5,0,$now]}}"""
        val fixed = Taste(old(13.0)) { now }
        val right = Taste(clock = { now }).apply { finished(show("prompt"), feeds["prompt"]!![0]); more(show("prompt")); finished(show("kup"), feeds["kup"]!![0]) }
        for (s in listOf("prompt", "kup")) assertEquals(right.likesShow(show(s)), fixed.likesShow(show(s)), 1e-9)
        for (m in listOf(Mood.TECH, Mood.DEEP, Mood.CRIME)) assertEquals(right.likesMood(m), fixed.likesMood(m), 1e-9)
        assertTrue(fixed.wantsMore(show("prompt")))
        assertEquals("only once", fixed.likes(show("prompt")), Taste(fixed.toJson()) { now }.likes(show("prompt")), 1e-9)
        assertFalse("an ordinary profile is left alone", Taste(old(3.0)) { now }.wantsMore(show("prompt")))
    }
    private fun binge(t: Taste, slug: String, n: Int) = (100 until 100 + n).forEach { t.finished(show(slug), ep(slug, it)) }
    private fun lead(p: Pick) = p.show.moods.first()

    @Test fun suggestionsFollowYourTaste() {
        val t = Taste(clock = { now })
        binge(t, "i-god-tro", 6); binge(t, "prompt", 5)          // prompt last, so religion isn't what was just on
        val p = Picker.suggest(shows, feeds, t, now)
        assertTrue("i-god-tro" in p.take(2).map { it.show.slug })
        assertEquals("You like I god tro", p.first { it.show.slug == "i-god-tro" }.why)
        assertEquals("steady through the day", p, Picker.suggest(shows, feeds, t, now + 1000))
        t.notForMe(show("i-god-tro"), feeds["i-god-tro"]!![0]); t.notForMe(show("i-god-tro"), feeds["i-god-tro"]!![1])
        assertFalse("i-god-tro" in Picker.suggest(shows, feeds, t, now).map { it.show.slug })
    }

    // ---------- Not getting stuck ----------
    @Test fun aHeavyStartInOneTopicDoesntBoxYouIn() {
        val t = Taste(clock = { now })
        for (s in listOf("kup", "faengsel", "djaevlen-i-detaljen")) binge(t, s, 10)
        for (d in 0..30) {
            val p = Picker.suggest(shows, feeds, t, now + d * day)
            assertEquals("six different topics", 6, p.map(::lead).toSet().size)
            assertTrue(p[2].why.startsWith("Something different") && lead(p[2]) != Mood.CRIME && !t.tried(p[2].show))
        }
        val seen = (0..30).flatMap { d -> Picker.suggest(shows, feeds, t, now + d * day).map(::lead) }.toSet()
        assertTrue("nearly every topic turns up within a month, got ${seen.size}", seen.size >= shows.map { it.moods.first() }.toSet().size - 2)
    }
    @Test fun oneListenBarelyCounts() {
        val t = Taste(clock = { now }); val s = show("kup")
        binge(t, "kup", 1); val one = t.likes(s)
        binge(t, "kup", 9); val ten = t.likes(s)
        assertTrue("$one vs $ten", one < 0.45 && ten > 2 * one)
    }
    @Test fun oldListeningFades() {
        var time = now
        val t = Taste { time }; binge(t, "kup", 5)
        val fresh = t.likes(show("kup")); time += 180 * day
        assertTrue(t.likes(show("kup")) < fresh / 3)
    }
    @Test fun skippingNeverCountsAgainstATopic() {
        val t = Taste(clock = { now })
        repeat(50) { t.left(show("kup"), ep("kup", 200 + it), 10, 10, true) }
        assertTrue(t.likes(show("kup")) < 0)
        assertEquals(0.0, t.likesMood(Mood.CRIME), 0.0)
        assertEquals(0.0, t.likes(show("faengsel")), 0.0)
    }
    @Test fun nayMeansRarelyNotNever() {
        val t = Taste(clock = { now }); t.say(Mood.SPORT, false); t.say(Mood.CRIME, false)
        assertEquals(false, Taste(t.toJson()) { now }.said(Mood.SPORT))
        val leads = (0 until 300).map { d -> Picker.suggest(shows, feeds, t, now + d * day).map(::lead) }
        for (m in listOf(Mood.SPORT, Mood.CRIME)) {
            val days = leads.count { m in it }
            assertTrue("$m on $days of 300 days", days in 1..45)
        }
        assertTrue("asking still finds it", find("true crime", t = t).isNotEmpty())
    }
    @Test fun nayToEverythingStillSuggests() {
        val t = Taste(clock = { now }); Mood.entries.forEach { t.say(it, false) }
        assertEquals(6, Picker.suggest(shows, feeds, t, now).size)
    }
    @Test fun aListenCanBeLeftOut() {
        val t = Taste(clock = { now }); val e = feeds["kup"]!!
        t.left(show("kup"), e[0], 900, 900, true, count = false)
        t.finished(show("kup"), e[1], count = false)
        assertEquals(0.0, t.likes(show("kup")), 0.0)
        assertEquals(900, t.spot(e[0])); assertTrue(t.isDone(e[1]))
        assertTrue(t.learned(shows).isEmpty())
    }
    @Test fun oldNewsIsNotSuggested() {
        val old = mapOf("tiden" to listOf(ep("tiden", 1, daysOld = 60)), "kup" to listOf(ep("kup", 1, daysOld = 900)))
        assertEquals("kup", Picker.suggest(shows, old, Taste(), now).first().show.slug)
    }
    @Test fun topicsYouPickCountAndCanBeForgotten() {
        val t = Taste(clock = { now })
        t.say(Mood.RELIGION, true)
        assertEquals(true, Taste(t.toJson()) { now }.said(Mood.RELIGION))
        assertTrue(Picker.suggest(shows, feeds, t, now).take(2).any { lead(it) == Mood.RELIGION })
        t.finished(show("kup"), feeds["kup"]!![0])
        val l = t.learned(shows)
        assertEquals(setOf("KUP", "Crime and mystery", "Deep dives"), l.map { it.name }.toSet())
        t.forget(l.first { it.name == "KUP" })
        assertEquals(setOf("Crime and mystery", "Deep dives"), t.learned(shows).map { it.name }.toSet())
        t.forget()
        assertTrue(t.learned(shows).isEmpty())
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
