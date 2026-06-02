package ru.sablebot.common.worker.command.validation

import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Service
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclaration
import ru.sablebot.common.worker.command.model.dsl.SlashCommandExecutor
import ru.sablebot.common.worker.message.model.commands.options.DiscordOptionReference

/**
 * Validates command declarations against Discord API constraints before registration.
 *
 * Fails fast (throws [IllegalStateException]) so a malformed command set surfaces loudly at startup
 * instead of as an opaque Discord HTTP 400 swallowed during the bulk `updateCommands()` call.
 *
 * Checks performed:
 * - Duplicate top-level command names (case-insensitive)
 * - Discord name constraints (1-32 chars, lowercase, `[a-z0-9_-]`) — for commands, subcommands and groups
 * - Discord description constraints (1-100 chars)
 * - Required options must precede optional ones
 * - A command must have either an executor or subcommands/groups, never both
 * - Global command count (<= 100)
 */
@Service
class CommandValidator {
    companion object {
        private val logger = KotlinLogging.logger {}
        private val NAME_REGEX = Regex("^[a-z0-9_-]{1,32}$")
        private const val MAX_GLOBAL_COMMANDS = 100
        private const val MAX_DESCRIPTION_LENGTH = 100
    }

    /**
     * Validates all command declarations.
     *
     * @param commands command declarations to validate
     * @throws IllegalStateException if any constraint is violated (all violations are reported at once)
     */
    fun validate(commands: Collection<SlashCommandDeclaration>) {
        logger.info { "Validating ${commands.size} command(s)" }
        val errors = mutableListOf<String>()

        if (commands.size > MAX_GLOBAL_COMMANDS) {
            errors += "Too many global commands: ${commands.size} (Discord allows at most $MAX_GLOBAL_COMMANDS)"
        }

        val seenNames = mutableSetOf<String>()
        for (command in commands) {
            if (!seenNames.add(command.name.lowercase())) {
                errors += "Duplicate command name '${command.name}'"
            }
            validateCommand(command, "command '${command.name}'", errors)
        }

        if (errors.isNotEmpty()) {
            val message = "Command validation failed with ${errors.size} error(s):\n" +
                errors.joinToString("\n") { " - $it" }
            throw IllegalStateException(message)
        }
        logger.info { "Validation passed for ${commands.size} command(s)" }
    }

    private fun validateCommand(command: SlashCommandDeclaration, path: String, errors: MutableList<String>) {
        validateName(command.name, path, errors)
        validateDescription(command.description, path, errors)

        val hasChildren = command.subcommands.isNotEmpty() || command.subcommandGroups.isNotEmpty()
        if (hasChildren) {
            if (command.executor != null) {
                errors += "$path has both a root executor and subcommands/groups, which Discord does not allow"
            }

            val subNames = mutableSetOf<String>()
            command.subcommands.forEach { sub ->
                if (!subNames.add(sub.name.lowercase())) errors += "$path has duplicate subcommand '${sub.name}'"
                validateCommand(sub, "$path > subcommand '${sub.name}'", errors)
            }

            command.subcommandGroups.forEach { group ->
                val groupPath = "$path > group '${group.name}'"
                validateName(group.name, groupPath, errors)
                validateDescription(group.description, groupPath, errors)
                val groupSubNames = mutableSetOf<String>()
                group.subcommands.forEach { sub ->
                    if (!groupSubNames.add(sub.name.lowercase())) errors += "$groupPath has duplicate subcommand '${sub.name}'"
                    validateCommand(sub, "$groupPath > subcommand '${sub.name}'", errors)
                }
            }
        } else if (command.executor == null) {
            errors += "$path has no executor and no subcommands/groups"
        } else {
            validateOptionOrdering(command.executor, path, errors)
        }
    }

    private fun validateOptionOrdering(executor: SlashCommandExecutor, path: String, errors: MutableList<String>) {
        var seenOptional = false
        for (option in executor.options.registeredOptions) {
            val required = (option as? DiscordOptionReference<*>)?.required ?: continue
            if (required && seenOptional) {
                errors += "$path option '${option.name}' is required but follows an optional option " +
                    "(Discord requires all required options before optional ones)"
            }
            if (!required) seenOptional = true
        }
    }

    private fun validateName(name: String, path: String, errors: MutableList<String>) {
        if (!NAME_REGEX.matches(name)) {
            errors += "$path has an invalid name '$name' (must be 1-32 chars, lowercase, matching [a-z0-9_-])"
        }
    }

    private fun validateDescription(description: String, path: String, errors: MutableList<String>) {
        if (description.isEmpty() || description.length > MAX_DESCRIPTION_LENGTH) {
            errors += "$path has an invalid description length ${description.length} (must be 1-$MAX_DESCRIPTION_LENGTH chars)"
        }
    }
}
