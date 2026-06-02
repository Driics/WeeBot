package ru.sablebot.module.audio.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import ru.sablebot.common.support.ModuleMessageSource

@Configuration
class AudioModuleConfig {

    /**
     * Registers the audio_*.properties bundle as a [ModuleMessageSource] so it is aggregated into the
     * primary SbMessageSource (which only collects beans of type ModuleMessageSource). Without this,
     * none of the audio.* keys resolve and users see raw key strings.
     */
    @Bean("audioMessageSource")
    fun audioMessageSource(): ModuleMessageSource = ModuleMessageSource("audio")
}
