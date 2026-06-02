package ru.sablebot.common.persistence.repository

import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.stereotype.Repository
import ru.sablebot.common.persistence.entity.Playlist
import ru.sablebot.common.persistence.repository.base.GuildRepository
import java.util.Optional

@Repository
interface PlaylistRepository : GuildRepository<Playlist> {

    // items is @OneToMany(LAZY); these finders are consumed on Discord command coroutines with no
    // open-in-view session, so the collection must be fetched eagerly to avoid LazyInitializationException.

    @EntityGraph(attributePaths = ["items"])
    fun findAllByGuildId(guildId: Long): List<Playlist>

    @EntityGraph(attributePaths = ["items"])
    fun findByUuid(uuid: String): Playlist?

    @EntityGraph(attributePaths = ["items"])
    override fun findById(id: Long): Optional<Playlist>
}
