package ru.sablebot.common.model.exception

open class DiscordException : Exception {

    /**
     * MessageFormat arguments for the i18n key carried in [message]. Exposed so the reply layer can
     * resolve parameterized messages, e.g. messageService.getMessage(message, *arguments).
     */
    val arguments: Array<out Any?>

    constructor() : super() {
        this.arguments = emptyArray()
    }

    constructor(message: String, vararg args: Any?) : super(message) {
        this.arguments = args
    }

    constructor(message: String, cause: Throwable?, vararg args: Any?) : super(message, cause) {
        this.arguments = args
    }

    constructor(
        message: String,
        cause: Throwable?,
        enableSuppression: Boolean,
        writableStackTrace: Boolean,
        vararg args: Any?
    ) : super(message, cause, enableSuppression, writableStackTrace) {
        this.arguments = args
    }
}
