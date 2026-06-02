package ru.sablebot.module.audio.service.impl

import dev.arbjerg.lavalink.client.player.*
import dev.arbjerg.lavalink.protocol.v4.Message
import dev.arbjerg.lavalink.protocol.v4.Omissible
import dev.arbjerg.lavalink.protocol.v4.PlayerUpdateTrack
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.*
import kotlinx.coroutines.reactor.awaitSingle
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import org.springframework.context.annotation.Lazy
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.stereotype.Service
import ru.sablebot.common.model.exception.DiscordException
import ru.sablebot.common.service.MusicConfigService
import ru.sablebot.common.worker.configuration.WorkerProperties
import ru.sablebot.common.worker.event.service.ContextService
import ru.sablebot.common.worker.feature.service.FeatureSetService
import ru.sablebot.common.worker.shared.service.DiscordService
import ru.sablebot.module.audio.i18n.AudioMessages
import ru.sablebot.module.audio.model.*
import ru.sablebot.module.audio.service.IFilterService
import ru.sablebot.module.audio.service.ILavalinkV4AudioService
import ru.sablebot.module.audio.service.PlayerServiceV4
import ru.sablebot.module.audio.service.helper.AudioMessageManager
import ru.sablebot.module.audio.service.helper.PlayerListenerAdapter
import ru.sablebot.module.audio.service.helper.ValidationService
import java.util.*

@Service
class PlayerServiceImpl(
    @Lazy private val messageManager: AudioMessageManager,
    @Lazy private val discordService: DiscordService,
    private val musicConfigService: MusicConfigService,
    private val contextService: ContextService,
    private val lavaAudioService: ILavalinkV4AudioService,
    @Lazy private val validationService: ValidationService,
    private val featureSetService: FeatureSetService,
    private val workerProperties: WorkerProperties,
    private val taskExecutor: ThreadPoolTaskExecutor,
    meterRegistry: MeterRegistry,
    @Lazy private val filterService: IFilterService,
) : PlayerServiceV4,
    PlayerListenerAdapter(
        lavaAudioService,
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        meterRegistry
    ) {

    private val log = KotlinLogging.logger {}
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Connection metrics counters
    private val connectionRetriesCounter = meterRegistry?.counter("sablebot.audio.connection.retries")
    private val connectionSuccessCounter = meterRegistry?.counter("sablebot.audio.connection.success")
    private val connectionFailureCounter = meterRegistry?.counter("sablebot.audio.connection.failure")

    init {
        lavaAudioService.addOnConfiguredCallback { initializeListeners() }
    }

    companion object {
        private const val INACTIVE_TIMEOUT_MS = 5 * 60 * 1000L
    }

    // ==================== Instance Access ====================

    override fun instances(): Map<Long, PlaybackInstance> =
        Collections.unmodifiableMap(instancesByGuild)

    override fun get(guildId: Long, create: Boolean): PlaybackInstance? {
        instancesByGuild[guildId]?.let { return it }
        if (!create) return null

        // Perform DB + Lavalink I/O OUTSIDE computeIfAbsent: mutating the map from within a
        // ConcurrentHashMap mapping function throws IllegalStateException("Recursive update"),
        // and blocking network/DB calls must not run while holding the bin lock.
        musicConfigService.getOrCreate(guildId)
        val player = lavaAudioService.player(guildId)
        val created = PlaybackInstance(guildId, player)
        return instancesByGuild.putIfAbsent(guildId, created) ?: created
    }

    override fun get(guild: Guild): PlaybackInstance? = instancesByGuild[guild.idLong]

    override fun getOrCreate(guild: Guild): PlaybackInstance =
        get(guild.idLong, create = true)!!

    // ==================== Connection ====================

    @Throws(DiscordException::class)
    override suspend fun connectToChannel(instance: PlaybackInstance, member: Member): VoiceChannel {
        // Check Lavalink readiness before attempting connection
        if (!lavaAudioService.isReady()) {
            log.warn { "Lavalink unavailable for guild ${instance.guildId} - connection refused" }
            throw DiscordException(AudioMessages.ERROR_LAVALINK_UNAVAILABLE)
        }

        val voiceChannel = member.voiceState?.channel?.asVoiceChannel()
            ?: throw DiscordException(AudioMessages.ERROR_NOT_IN_VOICE)

        // Pre-create Lavalink Link to prevent race condition with JDA voice state updates
        lavaAudioService.lavalink.getOrCreateLink(instance.guildId)
        log.debug { "Pre-created Lavalink Link for guild ${instance.guildId} before voice connection" }

        // Retry logic with progressive backoff (3 attempts: 0ms, 500ms, 1000ms delays)
        repeat(3) { attempt ->
            try {
                log.debug { "Attempting voice connection for guild ${instance.guildId} (attempt ${attempt + 1}/3)" }
                if (!lavaAudioService.connectAndWait(voiceChannel)) {
                    throw DiscordException(AudioMessages.ERROR_CONNECTION_TIMEOUT)
                }
                log.debug { "Successfully connected to voice channel and synchronized voice state for guild ${instance.guildId}" }
                connectionSuccessCounter?.increment()
                return voiceChannel
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt < 2) {
                    val delayMs = 500L * (attempt + 1)
                    log.warn { "Connection attempt ${attempt + 1} failed for guild ${instance.guildId}, retrying in ${delayMs}ms: ${e.message}" }
                    connectionRetriesCounter?.increment()
                    delay(delayMs)
                } else {
                    log.error { "All connection attempts failed for guild ${instance.guildId}: ${e.message}" }
                    connectionFailureCounter?.increment()
                    throw e
                }
            }
        }

        // This should never be reached due to the return or throw above
        throw DiscordException(AudioMessages.ERROR_CONNECTION_TIMEOUT)
    }

    override fun isInChannel(member: Member): Boolean {
        val botChannel = connectedChannel(member.guild) ?: return false
        val memberChannel = member.voiceState?.channel ?: return false
        return botChannel.idLong == memberChannel.idLong
    }

    override fun hasAccess(member: Member): Boolean {
        val botChannel = connectedChannel(member.guild) ?: return true
        val memberChannel = member.voiceState?.channel ?: return false
        return botChannel.idLong == memberChannel.idLong
    }

    override fun memberChannel(member: Member): VoiceChannel? =
        member.voiceState?.channel?.asVoiceChannel()

    override fun connectedChannel(guild: Guild): VoiceChannel? =
        guild.audioManager.connectedChannel?.asVoiceChannel()

    override fun connectedChannel(guildId: Long): VoiceChannel? {
        val guild = discordService.shardManager.getGuildById(guildId) ?: return null
        return connectedChannel(guild)
    }

    override fun desiredChannel(member: Member): VoiceChannel? =
        connectedChannel(member.guild) ?: memberChannel(member)

    // ==================== Track Loading ====================

    override suspend fun loadAndPlay(channel: TextChannel, requestedBy: Member, identifier: String) {
        val resolvedIdentifier = resolveIdentifier(identifier)
        val guildId = channel.guild.idLong
        val link = lavaAudioService.lavalink.getOrCreateLink(guildId)

        val result = link.loadItem(resolvedIdentifier).awaitSingle()
            ?: throw DiscordException(AudioMessages.ERROR_LOAD_FAILED)

        val jda = channel.jda
        val channelId = channel.idLong
        val memberId = requestedBy.idLong

        when (result) {
            is TrackLoaded -> {
                val request = toTrackRequest(result.track, jda, guildId, channelId, memberId)
                play(request)
            }

            is PlaylistLoaded -> {
                val requests = result.tracks.map { track ->
                    toTrackRequest(track, jda, guildId, channelId, memberId)
                }
                if (requests.isNotEmpty()) {
                    playAll(requests)
                } else {
                    throw DiscordException(AudioMessages.ERROR_NO_MATCHES)
                }
            }

            is SearchResult -> {
                val track = result.tracks.firstOrNull()
                    ?: throw DiscordException(AudioMessages.ERROR_NO_MATCHES)
                val request = toTrackRequest(track, jda, guildId, channelId, memberId)
                play(request)
            }

            is NoMatches -> throw DiscordException(AudioMessages.ERROR_NO_MATCHES)
            is LoadFailed -> throw DiscordException(AudioMessages.ERROR_LOAD_FAILED)
        }
    }

    private fun toTrackRequest(
        track: Track,
        jda: net.dv8tion.jda.api.JDA,
        guildId: Long,
        channelId: Long,
        memberId: Long
    ): TrackRequest {
        val info = track.info
        return TrackRequest(
            encodedTrack = track.encoded,
            jda = jda,
            guildId = guildId,
            channelId = channelId,
            memberId = memberId,
            identifier = info.identifier,
            title = info.title,
            author = info.author,
            uri = info.uri,
            sourceName = info.sourceName,
            lengthMs = info.length,
            isStream = info.isStream,
            isSeekable = info.isSeekable,
            artworkUrl = info.artworkUrl,
            isrc = info.isrc
        )
    }

    private fun resolveIdentifier(identifier: String): String {
        if (identifier.startsWith("http://") || identifier.startsWith("https://")) {
            return identifier
        }
        val source = SearchSource.fromName(workerProperties.audio.searchProvider) ?: SearchSource.YOUTUBE
        return "${source.prefix}$identifier"
    }

    // ==================== Playback Control ====================

    @Throws(DiscordException::class)
    override suspend fun play(request: TrackRequest) {
        val guild = discordService.shardManager.getGuildById(request.guildId) ?: return
        val instance = getOrCreate(guild)

        val member = request.member()

        // Enforce per-guild MusicConfig limits (queue size, duration, duplicates, streams) BEFORE
        // announcing or enqueuing. Throws ValidationException (a DiscordException) on a breach.
        if (member != null) {
            validationService.validateSingle(request, member)
        }

        contextService.withContext(instance.guildId) {
            messageManager.onTrackAdd(request, instance)
        }

        if (member != null) {
            connectToChannel(instance, member)
        }

        val trackToStart = instance.enqueue(request)
        if (trackToStart != null) {
            startTrack(instance, trackToStart)
        }
    }

    override suspend fun playAll(requests: List<TrackRequest>): Int {
        if (requests.isEmpty()) return 0

        val first = requests.first()
        val member = first.member() ?: return 0
        val guild = discordService.shardManager.getGuildById(first.guildId) ?: return 0
        val instance = getOrCreate(guild)

        val filtered = validationService.filterPlaylist(requests, member, playlistRequested = true)
        if (filtered.isEmpty()) return 0

        connectToChannel(instance, member)

        var started = false
        for (request in filtered) {
            contextService.withContext(instance.guildId) {
                messageManager.onTrackAdd(request, instance)
            }
            val trackToStart = instance.enqueue(request)
            if (trackToStart != null && !started) {
                startTrack(instance, trackToStart)
                started = true
            }
        }
        return filtered.size
    }

    private suspend fun startTrack(instance: PlaybackInstance, request: TrackRequest) {
        val link = lavaAudioService.lavalink.getOrCreateLink(instance.guildId)
        link.createOrUpdatePlayer()
            .updateTrack(PlayerUpdateTrack(encoded = Omissible.of(request.encodedTrack)))
            .setVolume(instance.volume)
            .awaitSingle()
    }

    private suspend fun playNext(instance: PlaybackInstance): Boolean {
        val next = instance.nextToPlay() ?: return false
        startTrack(instance, next)
        return true
    }

    override fun skipTrack(member: Member, guild: Guild) {
        val instance = get(guild) ?: return
        val current = instance.currentOrNull()
        if (current != null) {
            current.endReason = EndReason.SKIPPED
            current.endMemberId = member.idLong
        }

        scope.launch {
            if (!playNext(instance)) {
                handleQueueExhausted(instance, notify = true)
            }
        }
    }

    override fun skipToUpcoming(guild: Guild, position: Int): TrackRequest? {
        val instance = get(guild) ?: return null
        val track = instance.skipToUpcoming(position) ?: return null
        scope.launch {
            startTrack(instance, track)
        }
        return track
    }

    override fun removeUpcoming(guild: Guild, position: Int): TrackRequest? =
        get(guild)?.removeUpcoming(position)

    override fun shuffle(guild: Guild): Boolean =
        get(guild)?.shuffleUpcoming() ?: false

    override fun stop(member: Member, guild: Guild): Boolean {
        val instance = get(guild) ?: return false
        val current = instance.currentOrNull()
        if (current != null) {
            current.endReason = EndReason.STOPPED
            current.endMemberId = member.idLong
        }
        clearInstance(instance, notify = true)
        return true
    }

    override suspend fun pause(guild: Guild): Boolean {
        get(guild) ?: return false
        val link = lavaAudioService.lavalink.getOrCreateLink(guild.idLong)
        link.createOrUpdatePlayer()
            .setPaused(true)
            .awaitSingle()
        return true
    }

    override suspend fun resume(guild: Guild, resetTrack: Boolean): Boolean {
        val instance = get(guild) ?: return false
        val link = lavaAudioService.lavalink.getOrCreateLink(guild.idLong)

        if (resetTrack) {
            val current = instance.currentOrNull()
            if (current != null) {
                current.resetOnResume = true
                link.createOrUpdatePlayer()
                    .updateTrack(PlayerUpdateTrack(encoded = Omissible.of(current.encodedTrack)))
                    .setPaused(false)
                    .awaitSingle()
                return true
            }
        }

        link.createOrUpdatePlayer()
            .setPaused(false)
            .awaitSingle()
        return true
    }

    override suspend fun seek(guild: Guild, positionMs: Long): Boolean {
        val instance = get(guild) ?: return false
        val current = instance.currentOrNull() ?: return false
        if (!current.isSeekable) return false

        val link = lavaAudioService.lavalink.getOrCreateLink(guild.idLong)
        link.createOrUpdatePlayer()
            .setPosition(positionMs)
            .awaitSingle()
        return true
    }

    override suspend fun setVolume(guild: Guild, volume: Int): Boolean {
        val instance = get(guild) ?: return false
        val clamped = volume.coerceIn(0, 1000)

        val link = lavaAudioService.lavalink.getOrCreateLink(guild.idLong)
        link.createOrUpdatePlayer()
            .setVolume(clamped)
            .awaitSingle()
        instance.volume = clamped
        return true
    }

    override suspend fun applyFilter(guild: Guild, preset: FilterPreset): Boolean {
        get(guild) ?: return false
        filterService.apply(guild.idLong, preset)
        return true
    }

    override fun moveUpcoming(guild: Guild, from: Int, to: Int): Boolean =
        get(guild)?.moveUpcoming(from, to) ?: false

    override fun clearQueue(guild: Guild): Int =
        get(guild)?.clear() ?: 0

    override fun set247(guild: Guild, enabled: Boolean) {
        val instance = getOrCreate(guild)
        instance.twentyFourSeven = enabled
    }

    // ==================== Status ====================

    override fun isActive(guild: Guild): Boolean {
        return isActive(get(guild) ?: return false)
    }

    override fun isActive(instance: PlaybackInstance): Boolean =
        instance.currentOrNull() != null

    override fun activeCount(): Long =
        instancesByGuild.values.count { isActive(it) }.toLong()

    // ==================== Monitoring ====================

    @Scheduled(fixedDelay = 60_000L)
    override fun monitor() {
        val now = System.currentTimeMillis()
        val toDisconnect = mutableListOf<PlaybackInstance>()

        instancesByGuild.values.forEach { instance ->
            if (!instance.twentyFourSeven && !isActive(instance)) {
                if (now - instance.activeTime > INACTIVE_TIMEOUT_MS) {
                    toDisconnect.add(instance)
                }
            }
        }

        toDisconnect.forEach { instance ->
            log.debug { "Auto-disconnecting inactive instance for guild ${instance.guildId}" }
            clearInstance(instance, notify = false)
        }

        messageManager.monitor(instancesByGuild.keys)
    }

    // ==================== Track Event Handlers ====================

    override suspend fun onTrackStart(instance: PlaybackInstance) {
        instance.tick()
        val request = instance.currentOrNull()

        if (request != null && request.timeCode > 0 && request.isSeekable) {
            if (request.lengthMs > request.timeCode) {
                val link = lavaAudioService.lavalink.getOrCreateLink(instance.guildId)
                link.createOrUpdatePlayer()
                    .setPosition(request.timeCode)
                    .awaitSingle()
            }
        }

        contextService.withContext(instance.guildId) {
            messageManager.onTrackStart(instance.currentOrNull())
        }
    }

    override suspend fun onTrackEnd(
        instance: PlaybackInstance,
        endReason: Message.EmittedEvent.TrackEndEvent.AudioTrackEndReason
    ) {
        notifyCurrentEnd(instance, endReason)

        if (endReason.mayStartNext) {
            if (playNext(instance)) return
            instance.currentOrNull()?.let { current ->
                contextService.withContext(current.guildId) {
                    messageManager.onQueueEnd(current)
                }
            }
        }

        if (endReason != Message.EmittedEvent.TrackEndEvent.AudioTrackEndReason.REPLACED) {
            scope.launch(Dispatchers.IO) {
                handleQueueExhausted(instance, notify = false)
            }
        }
    }

    override suspend fun onTrackException(instance: PlaybackInstance, exception: TrackException) {
        log.error {
            "Track exception in guild ${instance.guildId}: ${exception.message} (severity: ${exception.severity})"
        }
        // Do NOT advance or tear down here: lavaplayer always emits a trailing
        // TrackEndEvent (LOAD_FAILED / FINISHED, mayStartNext=true) after a track exception, and
        // onTrackEnd drives advancement + queue-exhaustion. Calling playNext here skips an extra track.
    }

    override suspend fun onTrackStuck(instance: PlaybackInstance, thresholdMs: Long) {
        log.warn { "Track stuck in guild ${instance.guildId} (threshold: ${thresholdMs}ms)" }

        // A stuck track never terminates, so (unlike an exception) it produces no autonomous
        // TrackEndEvent — we must advance the queue ourselves here.
        if (!playNext(instance)) {
            scope.launch(Dispatchers.IO) {
                handleQueueExhausted(instance, notify = true)
            }
        }
    }

    // ==================== Internal ====================

    /**
     * Invoked when the queue has no further track. In 24/7 mode the bot stays connected and resets
     * to an idle/empty session so the next /play starts cleanly; otherwise the session is torn down.
     * (monitor() separately reaps lingering idle non-24/7 instances on its schedule.)
     */
    private fun handleQueueExhausted(instance: PlaybackInstance, notify: Boolean) {
        if (instance.twentyFourSeven) {
            if (notify) {
                notifyCurrentEnd(instance, Message.EmittedEvent.TrackEndEvent.AudioTrackEndReason.STOPPED)
            }
            instance.reset()
            messageManager.clear(instance.guildId)
        } else {
            clearInstance(instance, notify)
        }
    }

    private fun clearInstance(instance: PlaybackInstance, notify: Boolean) {
        if (!instance.stop()) return

        if (notify) {
            notifyCurrentEnd(instance, Message.EmittedEvent.TrackEndEvent.AudioTrackEndReason.STOPPED)
        }

        discordService.shardManager.getGuildById(instance.guildId)?.let {
            lavaAudioService.disconnect(it)
        }

        messageManager.clear(instance.guildId)
        instancesByGuild.remove(instance.guildId)
        unregisterInstance(instance)
    }

    private fun notifyCurrentEnd(
        instance: PlaybackInstance,
        endReason: Message.EmittedEvent.TrackEndEvent.AudioTrackEndReason
    ) {
        instance.currentOrNull()?.let { current ->
            if (current.endReason == null) {
                current.endReason = EndReason.getForLavaPlayer(endReason)
            }
            contextService.withContext(current.guildId) {
                messageManager.onTrackEnd(current)
            }
        }
    }

    // ==================== Lifecycle ====================

    @PreDestroy
    fun destroy() {
        scope.cancel("PlayerServiceImpl shutting down")

        instancesByGuild.values.toList().forEach { instance ->
            runCatching {
                instance.currentOrNull()?.endReason = EndReason.SHUTDOWN
                clearInstance(instance, notify = true)
            }.onFailure { e ->
                log.warn(e) { "Error cleaning up instance for guild ${instance.guildId}" }
            }
        }
    }
}
