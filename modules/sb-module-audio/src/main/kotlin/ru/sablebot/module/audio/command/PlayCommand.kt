package ru.sablebot.module.audio.command

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import org.springframework.stereotype.Component
import ru.sablebot.common.model.CommandCategory
import ru.sablebot.common.model.exception.DiscordException
import ru.sablebot.module.audio.i18n.AudioMessages
import ru.sablebot.common.worker.command.model.SlashCommandArguments
import ru.sablebot.common.worker.command.model.context.ApplicationCommandContext
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclarationWrapper
import ru.sablebot.common.worker.command.model.dsl.SlashCommandExecutor
import ru.sablebot.common.worker.command.model.dsl.slashCommand
import ru.sablebot.common.worker.command.util.CommandUuidGenerator
import ru.sablebot.common.worker.message.model.commands.options.ApplicationCommandOptions
import ru.sablebot.common.worker.message.service.MessageService
import ru.sablebot.module.audio.service.PlayerServiceV4

@Component
class PlayCommand(
    private val playerService: PlayerServiceV4,
    private val uuidGenerator: CommandUuidGenerator,
    private val messageService: MessageService
) : SlashCommandDeclarationWrapper {

    private val logger = KotlinLogging.logger {}

    override fun command() = slashCommand(
        "play", "Play a track or search for music",
        CommandCategory.MUSIC, uuidGenerator.generate(CommandCategory.MUSIC, "play")
    ) {
        executor = PlayExecutor()
    }

    inner class PlayExecutor : SlashCommandExecutor() {
        override val options = Options()

        inner class Options : ApplicationCommandOptions() {
            val query = string("query", "Track URL or search query")
        }

        override suspend fun execute(context: ApplicationCommandContext, args: SlashCommandArguments) {
            val member = context.member
            try {
                AudioCommandPreconditions.requireVoiceChannel(member)
            } catch (e: DiscordException) {
                context.reply(ephemeral = true, messageService.getMessage(e.message ?: AudioMessages.ERROR_UNEXPECTED, *e.arguments))
                return
            }

            // Resolve the channel before acknowledging so a non-text channel can't leave a hung "thinking" reply.
            val channel = context.channel as? TextChannel
            if (channel == null) {
                context.reply(ephemeral = true, messageService.getMessage(AudioMessages.ERROR_NOT_TEXT_CHANNEL))
                return
            }

            val hook = context.deferChannelMessage(false)
            try {
                playerService.loadAndPlay(channel, member, args[options.query])
                hook.jdaHook.deleteOriginal().queue(null) {}
            } catch (e: CancellationException) {
                throw e
            } catch (e: DiscordException) {
                hook.editOriginal { content = messageService.getMessage(e.message ?: AudioMessages.ERROR_UNEXPECTED, *e.arguments) }
            } catch (e: Exception) {
                logger.warn(e) { "Failed to load/play track in guild ${member.guild.idLong}" }
                hook.editOriginal { content = messageService.getMessage(AudioMessages.ERROR_LOAD_FAILED) }
            }
        }
    }
}
