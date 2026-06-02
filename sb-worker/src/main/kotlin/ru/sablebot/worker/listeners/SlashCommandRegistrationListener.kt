package ru.sablebot.worker.listeners

import dev.minn.jda.ktx.interactions.commands.Option
import io.github.oshai.kotlinlogging.KotlinLogging
import net.dv8tion.jda.api.entities.Role
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel
import net.dv8tion.jda.api.events.session.ReadyEvent
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions
import net.dv8tion.jda.api.interactions.commands.build.*
import org.springframework.beans.factory.annotation.Autowired
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclaration
import ru.sablebot.common.worker.command.model.dsl.SlashCommandGroupDeclaration
import ru.sablebot.common.worker.command.service.CommandsHolderService
import ru.sablebot.common.worker.command.validation.CommandValidator
import ru.sablebot.common.worker.event.DiscordEvent
import ru.sablebot.common.worker.event.listeners.DiscordEventListener
import ru.sablebot.common.worker.message.model.commands.options.*
import java.util.concurrent.atomic.AtomicBoolean


@DiscordEvent
class SlashCommandRegistrationListener @Autowired constructor(
    private val holderService: CommandsHolderService,
    private val commandValidator: CommandValidator,
) : DiscordEventListener() {
    companion object {
        private val logger = KotlinLogging.logger {}
    }

    // ReadyEvent fires once per shard, but global commands are application-wide, so register exactly once.
    private val registered = AtomicBoolean(false)

    override fun onReady(event: ReadyEvent) {
        if (!registered.compareAndSet(false, true)) {
            logger.debug { "Slash commands already registered; skipping for shard ${event.jda.shardInfo.shardId}" }
            return
        }

        logger.info { "=== Starting slash command registration ===" }

        val commands = holderService.dslCommands.values

        // Fail fast on malformed declarations instead of pushing a known-bad set that Discord rejects with an opaque 400.
        try {
            commandValidator.validate(commands)
        } catch (e: IllegalStateException) {
            logger.error(e) { "Slash command validation FAILED — commands will NOT be registered. Fix the declarations." }
            return
        }

        // updateCommands() is a bulk overwrite (HTTP PUT): Discord no-ops a byte-identical set, so calling it
        // unconditionally every startup is safe and idempotent — no local/remote diff needed.
        try {
            val allCommands = commands.map { toDslJdaDeclaration(it) }
            logger.info { "Registering ${allCommands.size} command(s) to Discord (bulk overwrite)" }
            event.jda.updateCommands()
                .addCommands(allCommands)
                .queue(
                    { logger.info { "Successfully registered ${allCommands.size} command(s) to Discord" } },
                    { error -> logger.error(error) { "Failed to update commands to Discord" } }
                )
        } catch (e: Exception) {
            logger.error(e) { "Failed to register global commands" }
        }
    }

    /**
         * Преобразует DSL-описание слэш-команды в объект JDA SlashCommandData с поддержкой подкоманд и групп.
         *
         * @param declaration DSL-описание команды, включая имя, описание, опции исполнителя, подкоманды и группы.
         * @return Экземпляр `SlashCommandData`, соответствующий передённому описанию и готовый к регистрации в JDA.
         */
    private fun toDslJdaDeclaration(declaration: SlashCommandDeclaration): SlashCommandData =
        Commands.slash(declaration.name, declaration.description).apply {
            // Apply default member permissions if set
            declaration.defaultMemberPermissions?.let {
                defaultPermissions = it
            }

            isNSFW = declaration.nsfw

            if (declaration.subcommands.isNotEmpty() || declaration.subcommandGroups.isNotEmpty()) {
                if (declaration.executor != null)
                    error("Command ${declaration::class.simpleName} has a root executor, but it also has subcommand/subcommand groups!")


                addSubcommands(*declaration.subcommands.map(::toSubcommandData).toTypedArray())
                addSubcommandGroups(*declaration.subcommandGroups.map(::toSubcommandGroupData).toTypedArray())
            } else {
                val executor = declaration.executor

                if (executor != null) {
                    for (ref in executor.options.registeredOptions) {
                        try {
                            addOptions(*createOption(ref).toTypedArray())
                        } catch (e: Exception) {
                            logger.error(e) { "Something went wrong while trying to add options of $executor" }
                        }
                    }
                }
            }
        }

    /**
         * Преобразует описание подкоманды в объект SubcommandData для JDA.
         *
         * Если у подкоманды задан executor, его зарегистрированные опции добавляются в результат.
         *
         * @param subcommand Описание подкоманды (SlashCommandDeclaration).
         * @return SubcommandData с именем, описанием и, при наличии, опциями подкоманды.
         */
    private fun toSubcommandData(subcommand: SlashCommandDeclaration): SubcommandData =
        SubcommandData(subcommand.name, subcommand.description).apply {
            // Add options from the subcommand's executor
            subcommand.executor?.let { executor ->
                for (reference in executor.options.registeredOptions) {
                    try {
                        addOptions(*createOption(reference).toTypedArray())
                    } catch (e: Exception) {
                        logger.error(e) { "Failed to register subcommand option: ${reference.name}" }
                    }
                }
            }
        }

    /**
         * Преобразует декларацию группы сабкоманд в объект SubcommandGroupData с вложенными сабкомандами.
         *
         * @return Экземпляр SubcommandGroupData, содержащий имя и описание группы и все её SubcommandData.
         */
    private fun toSubcommandGroupData(group: SlashCommandGroupDeclaration): SubcommandGroupData =
        SubcommandGroupData(group.name, group.description).apply {
            // Add all subcommands in this group
            group.subcommands.forEach { subcommand ->
                addSubcommands(toSubcommandData(subcommand))
            }
        }

    private fun createOption(interactionOption: OptionReference<*>): List<OptionData> {
        when (interactionOption) {
            is DiscordOptionReference -> {
                when (interactionOption) {
                    is StringDiscordOptionReference -> return listOf(
                        Option<String>(
                            interactionOption.name,
                            interactionOption.description,
                            interactionOption.required
                        ).apply {
                            // Wire declared choices into JDA, otherwise the option registers as free text.
                            interactionOption.choices.forEach { choice ->
                                when (choice) {
                                    is StringDiscordOptionReference.Choice.RawChoice ->
                                        addChoice(choice.name, choice.value)
                                }
                            }
                            // Apply the declared length range (choices and length are mutually exclusive in
                            // Discord, but a command should not declare both).
                            interactionOption.range?.let { range ->
                                setMinLength(range.first)
                                setMaxLength(range.last)
                            }
                            // Autocomplete is intentionally NOT enabled: nothing dispatches
                            // CommandAutoCompleteInteractionEvent to autocompleteExecutor yet, so emitting the
                            // flag would advertise a never-resolving feature.
                            // TODO(autocomplete): wire a dispatcher, then set isAutoComplete when an executor exists.
                        }
                    )

                    is BooleanDiscordOptionReference<*> -> return listOf(
                        Option<Boolean>(
                            interactionOption.name,
                            interactionOption.description,
                            interactionOption.required
                        )
                    )

                    is ChannelDiscordOptionReference -> {
                        return listOf(
                            Option<GuildChannel>(
                                interactionOption.name,
                                interactionOption.description,
                                interactionOption.required
                            )
                        )
                    }

                    is UserDiscordOptionReference -> {
                        return listOf(
                            Option<User>(
                                interactionOption.name,
                                interactionOption.description,
                                interactionOption.required
                            )
                        )
                    }

                    is RoleDiscordOptionReference -> {
                        return listOf(
                            Option<Role>(
                                interactionOption.name,
                                interactionOption.description,
                                interactionOption.required
                            )
                        )
                    }
                }
            }
        }
    }
}
