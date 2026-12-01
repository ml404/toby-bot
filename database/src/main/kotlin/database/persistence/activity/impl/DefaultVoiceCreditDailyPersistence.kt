package database.persistence.activity.impl

import database.dto.activity.VoiceCreditDailyDto
import database.persistence.activity.VoiceCreditDailyPersistence
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import jakarta.persistence.TypedQuery
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

@Repository
@Transactional
class DefaultVoiceCreditDailyPersistence : VoiceCreditDailyPersistence {

    @PersistenceContext
    private lateinit var entityManager: EntityManager

    override fun get(discordId: Long, guildId: Long, date: LocalDate): VoiceCreditDailyDto? {
        val q: TypedQuery<VoiceCreditDailyDto> =
            entityManager.createNamedQuery("VoiceCreditDailyDto.get", VoiceCreditDailyDto::class.java)
        q.setParameter("discordId", discordId)
        q.setParameter("guildId", guildId)
        q.setParameter("earnDate", date)
        return q.resultList.firstOrNull()
    }

    override fun upsert(row: VoiceCreditDailyDto): VoiceCreditDailyDto {
        val existing = get(row.discordId, row.guildId, row.earnDate)
        return if (existing == null) {
            entityManager.persist(row)
            entityManager.flush()
            row
        } else {
            existing.credits = row.credits
            entityManager.merge(existing)
            entityManager.flush()
            existing
        }
    }

    override fun countDaysSince(discordId: Long, guildId: Long, from: LocalDate): Long {
        val q = entityManager.createNamedQuery(
            "VoiceCreditDailyDto.countDaysSince", Long::class.javaObjectType
        )
        q.setParameter("discordId", discordId)
        q.setParameter("guildId", guildId)
        q.setParameter("from", from)
        return q.singleResult ?: 0L
    }

    @Suppress("UNCHECKED_CAST")
    override fun sumEarnedInRangeByUser(guildId: Long, from: LocalDate, until: LocalDate): Map<Long, Long> {
        val q = entityManager.createNamedQuery("VoiceCreditDailyDto.sumEarnedInRangeByUser")
        q.setParameter("guildId", guildId)
        q.setParameter("from", from)
        q.setParameter("until", until)
        val rows = q.resultList as List<Array<Any?>>
        return rows.associate {
            (it[0] as Number).toLong() to ((it[1] as? Number)?.toLong() ?: 0L)
        }
    }
}
