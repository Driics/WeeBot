package ru.sablebot.module.audio.command

import org.springframework.stereotype.Component
import ru.sablebot.common.model.CommandCategory
import ru.sablebot.common.model.exception.DiscordException
import ru.sablebot.common.worker.command.model.SlashCommandArguments
import ru.sablebot.common.worker.command.model.context.ApplicationCommandContext
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclarationWrapper
import ru.sablebot.common.worker.command.model.dsl.SlashCommandExecutor
import ru.sablebot.common.worker.command.model.dsl.slashCommand
import ru.sablebot.common.worker.message.model.commands.options.ApplicationCommandOptions
import ru.sablebot.common.worker.message.service.MessageService
import ru.sablebot.module.audio.i18n.AudioMessages
import ru.sablebot.module.audio.service.ILyricsService
import ru.sablebot.module.audio.service.PlayerServiceV4
import java.util.*

@Component
class LyricsCommand(
    private val lyricsService: ILyricsService,
    private val playerService: PlayerServiceV4,
    private val messageService: MessageService
) : SlashCommandDeclarationWrapper {
    override fun command() = slashCommand(
        "lyrics", "Show lyrics for the current or specified track",
        CommandCategory.MUSIC, UUID.fromString("a1b2c3d4-e5f6-7890-abcd-ef1234567819")
    ) {
        executor = LyricsExecutor()
    }

    inner class LyricsExecutor : SlashCommandExecutor() {
        override val options = Options()

        inner class Options : ApplicationCommandOptions() {
            val query = optionalString("query", "Song name to search lyrics for")
            val page = optionalString("page", "Page number for long lyrics")
        }

        override suspend fun execute(context: ApplicationCommandContext, args: SlashCommandArguments) {
            try {
                val queryParam = args[options.query]
                val pageNum = args[options.page]?.toIntOrNull()?.coerceAtLeast(1) ?: 1

                // Fetch lyrics based on query or the current track. NOTE: optionalString is typed
                // non-null but is null at runtime when omitted, so guard with isNullOrBlank().
                val result = if (!queryParam.isNullOrBlank()) {
                    lyricsService.searchLyrics(queryParam)
                } else {
                    val guild = context.guild
                    val instance = AudioCommandPreconditions.requireActivePlayer(guild, playerService)
                    val current = instance.currentOrNull()
                        ?: throw DiscordException(AudioMessages.LYRICS_NO_TRACK)

                    val trackName = current.title ?: throw DiscordException(AudioMessages.ERROR_UNABLE_TO_DETERMINE_TRACK)
                    val artistName = current.author

                    if (artistName != null) {
                        lyricsService.getLyrics(trackName, artistName)
                    } else {
                        lyricsService.searchLyrics(trackName)
                    }
                }

                val lyrics = result?.plainLyrics
                if (lyrics.isNullOrBlank()) {
                    throw DiscordException(AudioMessages.LYRICS_NOT_FOUND)
                }

                // Split lyrics into pages (max 4000 chars per page for safety)
                val charsPerPage = 4000
                val pages = lyrics.chunked(charsPerPage)
                val totalPages = pages.size
                val page = pageNum.coerceIn(1, totalPages)
                val pageContent = pages[page - 1]

                context.reply(ephemeral = false) {
                    embed {
                        title = messageService.getMessage(AudioMessages.LYRICS_TITLE, result.trackName)
                        description = pageContent
                        color = 0x2F3136

                        footer {
                            name = buildString {
                                append(messageService.getMessage(AudioMessages.LYRICS_ARTIST, result.artistName))
                                if (totalPages > 1) {
                                    append(" | " + messageService.getMessage(AudioMessages.LYRICS_PAGE, page, totalPages))
                                }
                                append(" | " + messageService.getMessage(AudioMessages.LYRICS_SOURCE, "LRCLIB"))
                            }
                        }
                    }
                }
            } catch (e: DiscordException) {
                context.reply(ephemeral = true, messageService.getMessage(e.message ?: AudioMessages.ERROR_UNEXPECTED, *e.arguments))
            }
        }
    }
}
