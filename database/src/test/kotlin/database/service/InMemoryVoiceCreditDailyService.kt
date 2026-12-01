package database.service

import database.dto.activity.VoiceCreditDailyDto
import database.service.activity.VoiceCreditDailyService
import java.time.LocalDate

/** Map-backed [VoiceCreditDailyService] shared by the award-path unit tests. */
internal class InMemoryVoiceCreditDailyService : VoiceCreditDailyService {
    private val rows = mutableMapOf<Triple<Long, Long, LocalDate>, VoiceCreditDailyDto>()

    override fun get(discordId: Long, guildId: Long, date: LocalDate): VoiceCreditDailyDto? =
        rows[Triple(discordId, guildId, date)]

    override fun upsert(row: VoiceCreditDailyDto): VoiceCreditDailyDto {
        rows[Triple(row.discordId, row.guildId, row.earnDate)] = row
        return row
    }

    override fun sumEarnedInRangeByUser(guildId: Long, from: LocalDate, until: LocalDate): Map<Long, Long> =
        rows.values
            .filter { it.guildId == guildId && !it.earnDate.isBefore(from) && it.earnDate.isBefore(until) }
            .groupBy { it.discordId }
            .mapValues { (_, days) -> days.sumOf { it.credits } }
}
