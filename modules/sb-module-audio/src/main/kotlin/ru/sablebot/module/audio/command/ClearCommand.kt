package ru.sablebot.module.audio.command

import org.springframework.stereotype.Component
import ru.sablebot.common.model.CommandCategory
import ru.sablebot.common.model.exception.DiscordException
import ru.sablebot.common.worker.command.model.SlashCommandArguments
import ru.sablebot.common.worker.command.model.context.ApplicationCommandContext
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclarationWrapper
import ru.sablebot.common.worker.command.model.dsl.SlashCommandExecutor
import ru.sablebot.common.worker.command.model.dsl.slashCommand
import ru.sablebot.common.worker.message.service.MessageService
import ru.sablebot.module.audio.i18n.AudioMessages
import ru.sablebot.module.audio.service.PlayerServiceV4
import java.util.*

@Component
class ClearCommand(
    private val playerService: PlayerServiceV4,
    private val messageService: MessageService
) : SlashCommandDeclarationWrapper {
    override fun command() = slashCommand(
        "clear", "Clear the queue but keep the current track",
        CommandCategory.MUSIC, UUID.fromString("a1b2c3d4-e5f6-7890-abcd-ef1234567813")
    ) {
        executor = ClearExecutor()
    }

    inner class ClearExecutor : SlashCommandExecutor() {
        override suspend fun execute(context: ApplicationCommandContext, args: SlashCommandArguments) {
            try {
                val member = context.member
                val guild = context.guild
                AudioCommandPreconditions.requireSameChannel(member, guild, playerService)
                AudioCommandPreconditions.requireActivePlayer(guild, playerService)
                val removed = playerService.clearQueue(guild)
                if (removed > 0) {
                    context.reply(ephemeral = false, messageService.getMessage(AudioMessages.CLEAR_SUCCESS, removed))
                } else {
                    context.reply(ephemeral = true, messageService.getMessage(AudioMessages.QUEUE_EMPTY))
                }
            } catch (e: DiscordException) {
                context.reply(ephemeral = true, messageService.getMessage(e.message ?: AudioMessages.ERROR_UNEXPECTED, *e.arguments))
            }
        }
    }
}
