package ru.sablebot.module.audio.service.impl

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import net.dv8tion.jda.api.entities.Guild
import org.junit.jupiter.api.Test
import ru.sablebot.common.persistence.entity.MusicConfig
import ru.sablebot.common.service.MusicConfigService
import ru.sablebot.module.audio.service.ILavalinkV4AudioService
import kotlin.test.assertEquals
import kotlin.test.assertSame

class PlayerServiceImplTest {

    private val lava = mockk<ILavalinkV4AudioService>(relaxed = true)
    private val musicConfigService = mockk<MusicConfigService>(relaxed = true)

    private fun newService(): PlayerServiceImpl =
        PlayerServiceImpl(
            messageManager = mockk(relaxed = true),
            discordService = mockk(relaxed = true),
            musicConfigService = musicConfigService,
            contextService = mockk(relaxed = true),
            lavaAudioService = lava,
            validationService = mockk(relaxed = true),
            featureSetService = mockk(relaxed = true),
            workerProperties = mockk(relaxed = true),
            taskExecutor = mockk(relaxed = true),
            meterRegistry = SimpleMeterRegistry(),
            filterService = mockk(relaxed = true),
        )

    /**
     * C1 regression: the first getOrCreate for a guild (empty instance map) must not throw
     * IllegalStateException("Recursive update"), which happens when a same-key put runs inside
     * a ConcurrentHashMap.computeIfAbsent mapping function on an empty bin.
     */
    @Test
    fun `getOrCreate on a fresh guild returns an instance without a recursive-update crash`() {
        every { lava.player(any()) } returns mockk(relaxed = true)
        every { musicConfigService.getOrCreate(any<Long>()) } returns mockk<MusicConfig>(relaxed = true)
        val service = newService()
        val guild = mockk<Guild>(relaxed = true)
        every { guild.idLong } returns 4242L

        val instance = service.getOrCreate(guild)

        assertEquals(4242L, instance.guildId)
        assertSame(instance, service.get(guild), "second lookup must return the same cached instance")
    }
}
