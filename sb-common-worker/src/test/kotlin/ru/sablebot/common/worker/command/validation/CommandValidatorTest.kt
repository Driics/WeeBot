package ru.sablebot.common.worker.command.validation

import ru.sablebot.common.model.CommandCategory
import ru.sablebot.common.worker.command.model.SlashCommandArguments
import ru.sablebot.common.worker.command.model.context.ApplicationCommandContext
import ru.sablebot.common.worker.command.model.dsl.SlashCommandDeclaration
import ru.sablebot.common.worker.command.model.dsl.SlashCommandExecutor
import ru.sablebot.common.worker.command.model.dsl.SlashCommandGroupDeclaration
import ru.sablebot.common.worker.message.model.commands.options.ApplicationCommandOptions
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CommandValidatorTest {

    private val validator = CommandValidator()

    private fun executor(configure: ApplicationCommandOptions.() -> Unit = {}): SlashCommandExecutor {
        val opts = ApplicationCommandOptions().apply(configure)
        return object : SlashCommandExecutor() {
            override val options = opts
            override suspend fun execute(context: ApplicationCommandContext, args: SlashCommandArguments) {}
        }
    }

    private fun cmd(
        name: String,
        description: String = "a description",
        executor: SlashCommandExecutor? = executor(),
        subcommands: List<SlashCommandDeclaration> = emptyList(),
        groups: List<SlashCommandGroupDeclaration> = emptyList()
    ) = SlashCommandDeclaration(
        name, description, false, CommandCategory.GENERAL, UUID.randomUUID(),
        null, emptySet(), null, executor, subcommands, groups
    )

    @Test
    fun `a well-formed command set passes`() {
        validator.validate(listOf(cmd("play"), cmd("skip"), cmd("now-playing")))
    }

    @Test
    fun `duplicate command names are rejected`() {
        val ex = assertFailsWith<IllegalStateException> { validator.validate(listOf(cmd("play"), cmd("play"))) }
        assertTrue(ex.message!!.contains("Duplicate"))
    }

    @Test
    fun `non-lowercase or over-length names are rejected`() {
        assertFailsWith<IllegalStateException> { validator.validate(listOf(cmd("Play"))) }
        assertFailsWith<IllegalStateException> { validator.validate(listOf(cmd("a".repeat(33)))) }
        assertFailsWith<IllegalStateException> { validator.validate(listOf(cmd("has space"))) }
    }

    @Test
    fun `over-length descriptions are rejected`() {
        assertFailsWith<IllegalStateException> { validator.validate(listOf(cmd("play", description = "x".repeat(101)))) }
        assertFailsWith<IllegalStateException> { validator.validate(listOf(cmd("play", description = ""))) }
    }

    @Test
    fun `a required option after an optional one is rejected`() {
        val command = cmd("play", executor = executor { optionalString("first", "first"); string("second", "second") })
        val ex = assertFailsWith<IllegalStateException> { validator.validate(listOf(command)) }
        assertTrue(ex.message!!.contains("required but follows an optional"))
    }

    @Test
    fun `required-before-optional ordering passes`() {
        validator.validate(listOf(cmd("play", executor = executor { string("first", "first"); optionalString("second", "second") })))
    }

    @Test
    fun `a command with both a root executor and subcommands is rejected`() {
        val command = cmd("parent", executor = executor(), subcommands = listOf(cmd("child")))
        val ex = assertFailsWith<IllegalStateException> { validator.validate(listOf(command)) }
        assertTrue(ex.message!!.contains("both a root executor"))
    }

    @Test
    fun `a leaf command without an executor is rejected`() {
        assertFailsWith<IllegalStateException> { validator.validate(listOf(cmd("play", executor = null))) }
    }

    @Test
    fun `a parent with subcommands and no root executor passes`() {
        validator.validate(listOf(cmd("parent", executor = null, subcommands = listOf(cmd("child")))))
    }

    @Test
    fun `exceeding the 100 global command cap is rejected`() {
        val many = (1..101).map { cmd("c$it") }
        val ex = assertFailsWith<IllegalStateException> { validator.validate(many) }
        assertTrue(ex.message!!.contains("Too many global commands"))
    }
}
