package ru.sablebot.module.audio.model

import dev.arbjerg.lavalink.client.player.LavalinkPlayer
import io.mockk.mockk
import net.dv8tion.jda.api.JDA
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Pure-logic characterization tests for the queue/cursor state machine.
 * No JDA/Lavalink behavior is exercised — the player/jda mocks are only structural.
 */
class PlaybackInstanceTest {

    private val jda = mockk<JDA>(relaxed = true)

    private fun instance() = PlaybackInstance(GUILD, mockk<LavalinkPlayer>(relaxed = true))

    private fun track(id: String, memberId: Long = MEMBER, stream: Boolean = false) = TrackRequest(
        encodedTrack = id,
        jda = jda,
        guildId = GUILD,
        channelId = CHANNEL,
        memberId = memberId,
        identifier = id,
        title = id,
        uri = "uri:$id",
        isStream = stream,
    )

    // ==================== enqueue ====================

    @Test
    fun `enqueue on empty queue returns the track to start and sets cursor to 0`() {
        val instance = instance()
        val a = track("A")

        val started = instance.enqueue(a)

        assertSame(a, started)
        assertEquals(0, instance.cursor)
        assertSame(a, instance.currentOrNull())
    }

    @Test
    fun `enqueue while playing returns null and appends to the queue`() {
        val instance = instance()
        instance.enqueue(track("A"))
        val b = track("B")

        val started = instance.enqueue(b)

        assertNull(started)
        assertEquals(2, instance.queueSize())
        assertEquals(1, instance.upcomingCount())
    }

    // ==================== nextToPlay across repeat modes ====================

    @Test
    fun `nextToPlay in NONE advances the cursor and returns null past the end`() {
        val instance = instance()
        val a = track("A"); val b = track("B")
        instance.enqueue(a); instance.enqueue(b)

        val next = instance.nextToPlay()
        assertSame(b, next)
        assertEquals(1, instance.cursor)

        assertNull(instance.nextToPlay())
        assertEquals(1, instance.cursor)
    }

    @Test
    fun `nextToPlay in CURRENT replays the same track without moving the cursor`() {
        val instance = instance()
        val a = track("A"); instance.enqueue(a); instance.enqueue(track("B"))
        instance.mode = RepeatMode.CURRENT

        val next = instance.nextToPlay()

        assertSame(a, next)
        assertEquals(0, instance.cursor)
    }

    @Test
    fun `nextToPlay in ALL wraps back to the first track at the end`() {
        val instance = instance()
        val a = track("A"); val b = track("B")
        instance.enqueue(a); instance.enqueue(b)
        instance.mode = RepeatMode.ALL
        instance.nextToPlay() // -> B (cursor 1)

        val wrapped = instance.nextToPlay()

        assertSame(a, wrapped)
        assertEquals(0, instance.cursor)
    }

    // ==================== removeByIndex (full-playlist index contract) ====================

    @Test
    fun `removeByIndex refuses to remove the currently playing track`() {
        val instance = instance()
        instance.enqueue(track("A")) // current at index 0

        assertNull(instance.removeByIndex(0))
        assertEquals(1, instance.queueSize())
    }

    @Test
    fun `removeByIndex removes an upcoming track and keeps the cursor on current`() {
        val instance = instance()
        val a = track("A"); val b = track("B"); val c = track("C")
        instance.enqueue(a); instance.enqueue(b); instance.enqueue(c) // current=A@0

        val removed = instance.removeByIndex(1) // remove B

        assertSame(b, removed)
        assertSame(a, instance.currentOrNull())
        assertEquals(2, instance.queueSize())
    }

    // ==================== moveTo ====================

    @Test
    fun `moveTo rejects moves that touch the current cursor position`() {
        val instance = instance()
        instance.enqueue(track("A")); instance.enqueue(track("B")) // current=A@0

        assertFalse(instance.moveTo(0, 1)) // from == cursor
        assertFalse(instance.moveTo(1, 0)) // to == cursor
    }

    // ==================== skipTo ====================

    @Test
    fun `skipTo sets the cursor to a valid index and returns that track`() {
        val instance = instance()
        instance.enqueue(track("A")); instance.enqueue(track("B")); val c = track("C")
        instance.enqueue(c)

        val jumped = instance.skipTo(2)

        assertSame(c, jumped)
        assertEquals(2, instance.cursor)
        assertNull(instance.skipTo(99))
    }

    // ==================== clear ====================

    @Test
    fun `clear keeps the current track and reports the number removed`() {
        val instance = instance()
        instance.enqueue(track("A")); val b = track("B"); instance.enqueue(b); instance.enqueue(track("C"))
        instance.nextToPlay() // current = B @1

        val removed = instance.clear()

        assertEquals(2, removed)
        assertEquals(1, instance.queueSize())
        assertSame(b, instance.currentOrNull())
        assertEquals(0, instance.cursor)
    }

    // ==================== snapshots / counts ====================

    @Test
    fun `queueSnapshot returns current followed by upcoming tracks`() {
        val instance = instance()
        val a = track("A"); val b = track("B"); val c = track("C")
        instance.enqueue(a); instance.enqueue(b); instance.enqueue(c)

        assertEquals(listOf(a, b, c), instance.queueSnapshot())

        instance.nextToPlay() // current = B
        assertEquals(listOf(b, c), instance.queueSnapshot())
    }

    @Test
    fun `upcomingCount counts only tracks after the cursor`() {
        val instance = instance()
        instance.enqueue(track("A")); instance.enqueue(track("B")); instance.enqueue(track("C"))

        assertEquals(2, instance.upcomingCount())
        instance.nextToPlay()
        assertEquals(1, instance.upcomingCount())
    }

    @Test
    fun `reset empties the queue so the next enqueue starts a fresh track (24-7 re-play)`() {
        val instance = instance()
        instance.enqueue(track("A")); instance.enqueue(track("B"))
        instance.nextToPlay() // advance to B

        instance.reset()

        assertEquals(0, instance.queueSize())
        assertEquals(-1, instance.cursor)
        val started = instance.enqueue(track("C"))
        assertEquals("C", started?.title, "after reset, the next enqueue must return a track to start")
        assertEquals(0, instance.cursor)
    }

    @Test
    fun `shuffleUpcoming returns false when there is nothing after the cursor`() {
        val instance = instance()
        instance.enqueue(track("A"))

        assertFalse(instance.shuffleUpcoming())
    }

    @Test
    fun `shuffleUpcoming preserves the current track and the upcoming set`() {
        val instance = instance()
        val a = track("A")
        instance.enqueue(a)
        val upcoming = (1..10).map { track("T$it") }
        upcoming.forEach { instance.enqueue(it) }

        val before = instance.queueSnapshot().drop(1).toSet()
        val shuffled = instance.shuffleUpcoming()

        assertTrue(shuffled)
        assertSame(a, instance.currentOrNull())
        assertEquals(before, instance.queueSnapshot().drop(1).toSet())
    }

    // ==================== upcoming-relative ops (queue is displayed 1-based after the current track) ====================

    private fun PlaybackInstance.upcomingTitles() = queueSnapshot().drop(1).map { it.title }

    @Test
    fun `removeUpcoming uses 1-based positions relative to the first upcoming track`() {
        val instance = instance()
        listOf("A", "B", "C", "D").forEach { instance.enqueue(track(it)) } // current = A@0

        val removed = instance.removeUpcoming(1) // displayed "1." == B

        assertEquals("B", removed?.title)
        assertEquals(listOf("C", "D"), instance.upcomingTitles())
        assertEquals("A", instance.currentOrNull()?.title)
    }

    @Test
    fun `removeUpcoming is relative to the cursor, not the full playlist`() {
        val instance = instance()
        listOf("A", "B", "C", "D").forEach { instance.enqueue(track(it)) }
        instance.nextToPlay() // current = B@1, upcoming = [C, D]

        val removed = instance.removeUpcoming(1) // displayed "1." == C

        assertEquals("C", removed?.title)
        assertEquals(listOf("D"), instance.upcomingTitles())
    }

    @Test
    fun `removeUpcoming rejects positions below 1 and beyond the queue`() {
        val instance = instance()
        listOf("A", "B").forEach { instance.enqueue(track(it)) }

        assertNull(instance.removeUpcoming(0))
        assertNull(instance.removeUpcoming(99))
    }

    @Test
    fun `moveUpcoming moves a track within the upcoming list using 1-based positions`() {
        val instance = instance()
        listOf("A", "B", "C", "D").forEach { instance.enqueue(track(it)) } // current = A, upcoming = [B, C, D]

        val moved = instance.moveUpcoming(1, 3) // move B to the 3rd upcoming slot

        assertTrue(moved)
        assertEquals(listOf("C", "D", "B"), instance.upcomingTitles())
    }

    @Test
    fun `skipToUpcoming jumps to the Nth upcoming track`() {
        val instance = instance()
        listOf("A", "B", "C", "D").forEach { instance.enqueue(track(it)) } // current = A@0

        val jumped = instance.skipToUpcoming(2) // displayed "2." == C

        assertEquals("C", jumped?.title)
        assertEquals("C", instance.currentOrNull()?.title)
        assertNull(instance.skipToUpcoming(0))
    }

    @Test
    fun `historySnapshot returns already-played tracks most-recent-first, excluding the current`() {
        val instance = instance()
        listOf("A", "B", "C", "D").forEach { instance.enqueue(track(it)) }
        instance.nextToPlay(); instance.nextToPlay() // current = C@2, played = [A, B]

        assertEquals(listOf("B", "A"), instance.historySnapshot().map { it.title })
    }

    @Test
    fun `historySnapshot is empty while the first track is playing`() {
        val instance = instance()
        listOf("A", "B").forEach { instance.enqueue(track(it)) } // current = A@0

        assertTrue(instance.historySnapshot().isEmpty())
    }

    companion object {
        private const val GUILD = 100L
        private const val CHANNEL = 200L
        private const val MEMBER = 1L
    }
}
