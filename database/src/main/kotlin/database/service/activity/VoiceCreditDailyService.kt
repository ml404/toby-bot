package database.service.activity

import database.dto.activity.VoiceCreditDailyDto
import java.time.LocalDate

interface VoiceCreditDailyService {
    fun get(discordId: Long, guildId: Long, date: LocalDate): VoiceCreditDailyDto?
    fun upsert(row: VoiceCreditDailyDto): VoiceCreditDailyDto

    /**
     * Credits each user earned from activity in [guildId] on days in
     * `[from, until)`. This ledger holds every award that counts against the
     * daily cap (voice, commands, intros, web participation), so it is what a
     * user "earned": UBI, streak and achievement bonuses bypass the cap and
     * never land here, and spending, gambling, trades and tips never touch it.
     */
    fun sumEarnedInRangeByUser(guildId: Long, from: LocalDate, until: LocalDate): Map<Long, Long>
}
