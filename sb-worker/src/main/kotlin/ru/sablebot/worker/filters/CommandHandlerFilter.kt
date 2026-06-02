package ru.sablebot.worker.filters

import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import ru.sablebot.common.worker.command.service.CommandHandler
import ru.sablebot.common.worker.event.intercept.Filter
import ru.sablebot.common.worker.event.intercept.FilterChain
import ru.sablebot.common.worker.event.intercept.MemberMessageFilter

@Component
@Order(Filter.HANDLE_FILTER)
class CommandHandlerFilter @Autowired constructor(
    private val handlers: List<CommandHandler>,
    private val meterRegistry: MeterRegistry,
): MemberMessageFilter() {
    companion object {
        private val log = KotlinLogging.logger {}
    }

    override fun doInternal(event: SlashCommandInteractionEvent, chain: FilterChain<SlashCommandInteractionEvent>) {
        log.info("{}: {}", event.name, event.user.name)

        var handled = false
        for (handler in handlers) {
            try {
                if (handler.handleSlashCommand(event)) {
                    handled = true
                    break
                }
            } catch (e: Exception) {
                // A handler recognised the command but failed synchronously. Surface it: meter it and tell the
                // user, instead of a silent "application did not respond" with only a swallowed warn log.
                // (Exception, not Throwable, so Errors still propagate.)
                log.error("Command handler failed for /{}", event.name, e)
                meterRegistry.counter("sablebot.commands.errors", "command", event.name, "type", "handler").increment()
                if (!event.isAcknowledged) {
                    event.reply("An error occurred while handling this command.").setEphemeral(true).queue(null) {}
                }
                handled = true
                break
            }
        }

        if (!handled) {
            chain.doFilter(event)
        }
    }
}