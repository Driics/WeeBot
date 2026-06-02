package ru.sablebot.common.worker.command.service

import ru.sablebot.common.model.CommandCategory
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclarationBuilder
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclarationWrapper
import ru.sablebot.common.worker.command.model.dsl.slashCommand
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandsHolderServiceImplTest {

    private fun wrapper(builder: () -> SlashCommandDeclarationBuilder) =
        object : SlashCommandDeclarationWrapper {
            override fun command() = builder()
        }

    private fun id() = UUID.randomUUID()

    private val holder = CommandsHolderServiceImpl(
        listOf(
            wrapper { slashCommand("ping", "Ping the bot", CommandCategory.GENERAL, id()) {} },
            wrapper {
                slashCommand("playlist", "Manage playlists", CommandCategory.GENERAL, id()) {
                    subcommand("save", "Save the queue", id()) {}
                    subcommand("load", "Load a playlist", id()) {}
                }
            },
            wrapper {
                slashCommand("config", "Configuration", CommandCategory.GENERAL, id()) {
                    subcommandGroup("automod", "Automod settings") {
                        subcommand("toggle", "Toggle automod", id()) {}
                    }
                }
            },
        )
    )

    @Test
    fun `top-level command resolves by name`() {
        assertEquals("ping", holder.getDslCommandByFullPath("ping")?.name)
    }

    @Test
    fun `subcommands resolve by full path`() {
        assertEquals("save", holder.getDslCommandByFullPath("playlist save")?.name)
        assertEquals("load", holder.getDslCommandByFullPath("playlist load")?.name)
    }

    @Test
    fun `a subcommand inside a group resolves by full path`() {
        assertEquals("toggle", holder.getDslCommandByFullPath("config automod toggle")?.name)
    }

    @Test
    fun `the parent of subcommands is also registered by its name`() {
        assertNotNull(holder.getDslCommandByFullPath("playlist"))
    }

    @Test
    fun `isAnyCommand is case-insensitive over full paths and rejects unknown ones`() {
        assertTrue(holder.isAnyCommand("ping"))
        assertTrue(holder.isAnyCommand("PlayList Save"))
        assertTrue(holder.isAnyCommand("config automod toggle"))
        assertFalse(holder.isAnyCommand("does not exist"))
        assertNull(holder.getDslCommandByFullPath("nope"))
    }
}
