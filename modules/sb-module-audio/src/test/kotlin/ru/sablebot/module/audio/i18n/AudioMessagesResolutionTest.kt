package ru.sablebot.module.audio.i18n

import org.junit.jupiter.api.Test
import ru.sablebot.common.support.ModuleMessageSource
import ru.sablebot.common.support.SbMessageSource
import ru.sablebot.module.audio.model.EndReason
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Verifies the audio bundle is wired exactly as production resolves it: through SbMessageSource over
 * a ModuleMessageSource("audio") (the same type AudioModuleConfig now registers). A missing key would
 * throw NoSuchMessageException here, so this guards both the registration contract and key presence.
 */
class AudioMessagesResolutionTest {

    private val source = SbMessageSource(listOf(ModuleMessageSource("audio")))

    private fun en(key: String, vararg args: Any?) = source.getMessage(key, args, Locale.ENGLISH)
    private fun ru(key: String, vararg args: Any?) = source.getMessage(key, args, Locale("ru"))

    @Test
    fun `existing audio keys resolve to localized text, not the raw key`() {
        assertEquals("Playback paused", en(AudioMessages.PAUSE_SUCCESS))
        assertEquals("Воспроизведение приостановлено", ru(AudioMessages.PAUSE_SUCCESS))
        assertNotEquals(AudioMessages.ERROR_NOT_IN_VOICE, en(AudioMessages.ERROR_NOT_IN_VOICE))
    }

    @Test
    fun `newly added service-layer keys resolve`() {
        assertNotEquals(AudioMessages.ERROR_LAVALINK_UNAVAILABLE, en(AudioMessages.ERROR_LAVALINK_UNAVAILABLE))
        assertNotEquals(AudioMessages.ERROR_NOT_TEXT_CHANNEL, en(AudioMessages.ERROR_NOT_TEXT_CHANNEL))
        assertNotEquals(AudioMessages.ERROR_CONNECTION_TIMEOUT, en(AudioMessages.ERROR_CONNECTION_TIMEOUT))
    }

    @Test
    fun `every EndReason has a panel key in both locales`() {
        EndReason.entries.forEach { reason ->
            val key = AudioMessages.END_REASON_PREFIX + reason.name.lowercase()
            assertNotEquals(key, en(key), "missing EN key: $key")
            assertNotEquals(key, ru(key), "missing RU key: $key")
        }
    }

    @Test
    fun `parameterized queue-limit keys substitute their argument`() {
        val msg = en(AudioMessages.LIMIT_ITEMS, 7)
        assertTrue(msg.contains("7"), "expected the limit value substituted into: $msg")
        assertNotEquals(AudioMessages.LIMIT_DURATION, en(AudioMessages.LIMIT_DURATION, 30))
    }

    @Test
    fun `russian translations differ from english for added keys`() {
        assertNotEquals(en(AudioMessages.ERROR_NOT_CONNECTED), ru(AudioMessages.ERROR_NOT_CONNECTED))
    }

    @Test
    fun `catch-fallback key is placeholder-free so zero-arg resolution is safe`() {
        // Every command catch resolves `e.message ?: ERROR_UNEXPECTED` with `*e.arguments`, which is
        // empty for no-arg exceptions. AbstractMessageSource skips MessageFormat when args are empty,
        // so a placeholder in this key would ship a literal "{0}" to users. Guard against that.
        assertFalse(en(AudioMessages.ERROR_UNEXPECTED).contains("{0}"))
        assertFalse(ru(AudioMessages.ERROR_UNEXPECTED).contains("{0}"))
    }

    @Test
    fun `newly added command keys resolve and substitute their arguments`() {
        assertTrue(en(AudioMessages.SKIP_TO_JUMPED, "Song").contains("Song"))
        assertTrue(en(AudioMessages.REMOVE_TITLE, "Song").contains("Song"))
        assertTrue(en(AudioMessages.PLAYLIST_LOADING, 5).contains("5"))
        assertNotEquals(AudioMessages.SKIP_SIMPLE, en(AudioMessages.SKIP_SIMPLE))
        assertNotEquals(AudioMessages.MOVE_FAILED, en(AudioMessages.MOVE_FAILED))
        assertNotEquals(AudioMessages.REMOVE_FAILED, en(AudioMessages.REMOVE_FAILED))
        assertNotEquals(AudioMessages.ERROR_POSITION_OUT_OF_RANGE, en(AudioMessages.ERROR_POSITION_OUT_OF_RANGE))
        assertNotEquals(AudioMessages.LYRICS_NO_TRACK, en(AudioMessages.LYRICS_NO_TRACK))
    }

    @Test
    fun `embed label keys resolve in both locales`() {
        listOf(
            AudioMessages.QUEUE_HEADER, AudioMessages.QUEUE_NO_UPCOMING,
            AudioMessages.PLAYLIST_TOTAL, AudioMessages.LYRICS_ARTIST,
            AudioMessages.LYRICS_PAGE, AudioMessages.LYRICS_SOURCE
        ).forEach { key ->
            assertNotEquals(key, en(key), "missing EN key: $key")
            assertNotEquals(key, ru(key), "missing RU key: $key")
        }
        assertTrue(en(AudioMessages.PANEL_BY, "Artist").contains("Artist"))
        assertTrue(en(AudioMessages.QUEUE_MORE, 3).contains("3"))
        assertTrue(en(AudioMessages.LYRICS_PAGE, 2, 5).let { it.contains("2") && it.contains("5") })
    }
}
