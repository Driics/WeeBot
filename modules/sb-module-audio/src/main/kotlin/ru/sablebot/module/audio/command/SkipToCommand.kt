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
import ru.sablebot.module.audio.service.PlayerServiceV4
import java.util.*

@Component
class SkipToCommand(
    private val playerService: PlayerServiceV4,
    private val messageService: MessageService
) : SlashCommandDeclarationWrapper {
    override fun command() = slashCommand(
        "skipto", "Jump to a specific track in the queue",
        CommandCategory.MUSIC, UUID.fromString("a1b2c3d4-e5f6-7890-abcd-ef1234567815")
    ) {
        executor = SkipToExecutor()
    }

    inner class SkipToExecutor : SlashCommandExecutor() {
        override val options = Options()

        inner class Options : ApplicationCommandOptions() {
            val position = string("position", "Position of the track to jump to")
        }

        override suspend fun execute(context: ApplicationCommandContext, args: SlashCommandArguments) {
            try {
                val member = context.member
                val guild = context.guild
                AudioCommandPreconditions.requireSameChannel(member, guild, playerService)
                AudioCommandPreconditions.requireActivePlayer(guild, playerService)

                val index = args[options.position].toIntOrNull()
                    ?: throw DiscordException(AudioMessages.ERROR_INVALID_TRACK_NUMBER)

                val track = playerService.skipToUpcoming(guild, index)
                if (track != null) {
                    context.reply(ephemeral = false, messageService.getMessage(AudioMessages.SKIP_TO_JUMPED, track.title ?: "Unknown"))
                } else {
                    context.reply(ephemeral = true, messageService.getMessage(AudioMessages.ERROR_POSITION_OUT_OF_RANGE))
                }
            } catch (e: DiscordException) {
                context.reply(ephemeral = true, messageService.getMessage(e.message ?: AudioMessages.ERROR_UNEXPECTED, *e.arguments))
            }
        }
    }
}
