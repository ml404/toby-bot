package bot.toby.scheduling

import database.dto.guild.ConfigDto
import database.dto.economy.MonthlyCoinHoldingSnapshotDto
import database.dto.economy.MonthlyCreditSnapshotDto
import database.dto.economy.UserCoinHoldingDto
import database.dto.user.UserDto
import database.service.guild.ConfigService
import database.service.economy.MonthlyCoinHoldingSnapshotService
import database.service.economy.MonthlyCreditSnapshotService
import database.service.economy.UserCoinHoldingService
import database.service.activity.VoiceCreditDailyService
import database.service.user.UserService
import database.service.activity.VoiceSessionService
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import net.dv8tion.jda.api.utils.cache.SnowflakeCacheView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class MonthlyLeaderboardJobTest {

    private lateinit var jda: JDA
    private lateinit var userService: UserService
    private lateinit var voiceSessionService: VoiceSessionService
    private lateinit var snapshotService: MonthlyCreditSnapshotService
    private lateinit var configService: ConfigService
    private lateinit var voiceCreditDailyService: VoiceCreditDailyService
    private lateinit var coinHoldingService: UserCoinHoldingService
    private lateinit var coinHoldingSnapshotService: MonthlyCoinHoldingSnapshotService
    private lateinit var hourGate: GuildHourGate
    private lateinit var guild: Guild
    private lateinit var channel: TextChannel
    private lateinit var job: MonthlyLeaderboardJob

    private val guildId = 100L

    // The job only runs on the 1st, so pin the clock to a real month
    // boundary: 1 Dec 2026 at 12:00 UTC, the default MONTHLY_LEADERBOARD_HOUR.
    // The board then reports November 2026.
    private val today: LocalDate = LocalDate.of(2026, 12, 1)
    private val prevMonth: LocalDate = LocalDate.of(2026, 11, 1)
    private val clock: Clock = clockAt(today, 12)

    @BeforeEach
    fun setup() {
        jda = mockk(relaxed = true)
        userService = mockk(relaxed = true)
        voiceSessionService = mockk(relaxed = true)
        snapshotService = mockk(relaxed = true)
        configService = mockk(relaxed = true)
        voiceCreditDailyService = mockk(relaxed = true)
        coinHoldingService = mockk(relaxed = true)
        coinHoldingSnapshotService = mockk(relaxed = true)
        // Relaxed configService → getConfigByName null → gate uses default hour 12.
        hourGate = GuildHourGate(configService)
        guild = mockk(relaxed = true)
        channel = mockk(relaxed = true)

        val cache: SnowflakeCacheView<Guild> = mockk(relaxed = true)
        every { jda.guildCache } returns cache
        every { cache.iterator() } returns mutableListOf(guild).iterator()
        every { guild.idLong } returns guildId
        every { guild.id } returns guildId.toString()
        every { guild.name } returns "Test Guild"
        every { guild.systemChannel } returns channel
        every { guild.selfMember.hasPermission(channel, *anyVararg<Permission>()) } returns true
        val createAction = mockk<MessageCreateAction>(relaxed = true)
        every { channel.sendMessageEmbeds(any<MessageEmbed>()) } returns createAction
        // Default: the boundary freeze echoes back the dto it was given, so the
        // frozen end-of-month total equals the user's balance unless a test
        // overrides upsertIfMissing to simulate a pre-existing boundary row.
        every { snapshotService.upsertIfMissing(any()) } answers { firstArg() }

        job = MonthlyLeaderboardJob(
            jda, userService, voiceSessionService, snapshotService, configService,
            voiceCreditDailyService, hourGate, coinHoldingService, coinHoldingSnapshotService, clock,
        )
    }

    private fun clockAt(date: LocalDate, hour: Int): Clock =
        Clock.fixed(date.atTime(hour, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    /** Build a job whose clock is fixed at [hour] UTC on [date] (default 1 Dec 2026). */
    private fun jobAtHour(hour: Int, date: LocalDate = today): MonthlyLeaderboardJob =
        MonthlyLeaderboardJob(
            jda, userService, voiceSessionService, snapshotService, configService,
            voiceCreditDailyService, hourGate, coinHoldingService, coinHoldingSnapshotService,
            clockAt(date, hour),
        )

    private fun startOf(date: LocalDate): Instant = date.atStartOfDay().toInstant(ZoneOffset.UTC)

    /** Stub the default system channel and capture the embed the job sends. */
    private fun captureEmbed(): io.mockk.CapturingSlot<MessageEmbed> {
        val embedSlot = slot<MessageEmbed>()
        every { channel.sendMessageEmbeds(capture(embedSlot)) } returns mockk(relaxed = true)
        return embedSlot
    }

    private fun member(id: Long, name: String, isBot: Boolean = false): Member {
        val m = mockk<Member>(relaxed = true)
        val user = mockk<User>(relaxed = true)
        every { user.isBot } returns isBot
        every { m.user } returns user
        every { m.effectiveName } returns name
        every { guild.getMemberById(id) } returns m
        return m
    }

    @Test
    fun `postMonthlyLeaderboard skips a guild when the current UTC hour is not its hour`() {
        // Default leaderboard hour is 12; running the hourly tick at 09:00 UTC
        // should gate the guild out before any user/snapshot lookup.
        jobAtHour(9).postMonthlyLeaderboard()

        verify(exactly = 0) { userService.listGuildUsers(any()) }
        verify(exactly = 0) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
        verify(exactly = 0) { snapshotService.upsertIfMissing(any()) }
    }

    @Test
    fun `postMonthlyLeaderboard skips guilds with no tracked users`() {
        every { userService.listGuildUsers(guildId) } returns emptyList()

        job.postMonthlyLeaderboard()

        verify(exactly = 0) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
        verify(exactly = 0) { snapshotService.upsertIfMissing(any()) }
    }

    @Test
    fun `postMonthlyLeaderboard writes snapshot for each user for the current month`() {
        val alice = UserDto(discordId = 1L, guildId = guildId)
            .apply { socialCredit = 500L; tobyCoins = 7L }
        val bob = UserDto(discordId = 2L, guildId = guildId)
            .apply { socialCredit = 300L; tobyCoins = 11L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice, bob)
        member(1L, "Alice")
        member(2L, "Bob")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()
        every { configService.getConfigByName(any(), guildId.toString()) } returns null

        val snapshots = mutableListOf<MonthlyCreditSnapshotDto>()
        every { snapshotService.upsertIfMissing(capture(snapshots)) } answers { firstArg() }

        job.postMonthlyLeaderboard()

        assertEquals(2, snapshots.size)
        val byUser = snapshots.associateBy { it.discordId }
        assertEquals(500L, byUser[1L]?.socialCredit)
        assertEquals(300L, byUser[2L]?.socialCredit)
        // Regression guard: the scheduler must also snapshot the user's TOBY
        // balance, otherwise the wallet "+/- this month" delta permanently
        // reads as 0 (or current, depending on the fallback) after the next
        // month rolls over.
        assertEquals(7L, byUser[1L]?.tobyCoins)
        assertEquals(11L, byUser[2L]?.tobyCoins)
    }

    @Test
    fun `postMonthlyLeaderboard freezes each non-TOBY coin holding for the current month`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L; tobyCoins = 7L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()
        every { configService.getConfigByName(any(), guildId.toString()) } returns null
        // Alice holds two non-TOBY coins at the boundary.
        every { coinHoldingService.listForGuild(guildId) } returns listOf(
            UserCoinHoldingDto(discordId = 1L, guildId = guildId, coin = "MOON", amount = 20L),
            UserCoinHoldingDto(discordId = 1L, guildId = guildId, coin = "RUFF", amount = 5L),
        )
        val frozen = mutableListOf<MonthlyCoinHoldingSnapshotDto>()
        every { coinHoldingSnapshotService.upsertIfMissing(capture(frozen)) } answers { firstArg() }

        job.postMonthlyLeaderboard()

        val byCoin = frozen.associateBy { it.coin }
        assertEquals(20L, byCoin["MOON"]?.amount, "MOON balance must be frozen at the boundary")
        assertEquals(5L, byCoin["RUFF"]?.amount, "RUFF balance must be frozen at the boundary")
        assertEquals(1L, byCoin["MOON"]?.discordId)
    }

    @Test
    fun `postMonthlyLeaderboard sends embed to leaderboard channel when configured`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()

        val configuredChannel = mockk<TextChannel>(relaxed = true)
        val configDto = ConfigDto(
            name = "LEADERBOARD_CHANNEL",
            value = "777",
            guildId = guildId.toString()
        )
        every { configService.getConfigByName(any(), guildId.toString()) } answers {
            val name = firstArg<String>()
            if (name == "LEADERBOARD_CHANNEL") configDto else null
        }
        every { guild.getTextChannelById(777L) } returns configuredChannel
        every { guild.selfMember.hasPermission(configuredChannel, *anyVararg<Permission>()) } returns true
        val createAction = mockk<MessageCreateAction>(relaxed = true)
        every { configuredChannel.sendMessageEmbeds(any<MessageEmbed>()) } returns createAction

        job.postMonthlyLeaderboard()

        verify(exactly = 1) { configuredChannel.sendMessageEmbeds(any<MessageEmbed>()) }
        verify(exactly = 0) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
    }

    @Test
    fun `postMonthlyLeaderboard falls back to system channel when configured channel absent`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()
        every { configService.getConfigByName(any(), guildId.toString()) } returns null

        val createAction = mockk<MessageCreateAction>(relaxed = true)
        every { channel.sendMessageEmbeds(any<MessageEmbed>()) } returns createAction

        job.postMonthlyLeaderboard()

        verify(exactly = 1) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
    }

    @Test
    fun `credits earned come from last month's earnings ledger`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { voiceCreditDailyService.sumEarnedInRangeByUser(guildId, prevMonth, today) } returns mapOf(1L to 300L)
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns mapOf(1L to 3600L)
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        val description = embedSlot.captured.description ?: ""
        assertTrue(description.contains("Alice — 300 credits · 500 total · 1h 0m"), description)
    }

    @Test
    fun `run on the 1st reads exactly the calendar month that just ended`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        // Earnings ledger: November's days only, [1 Nov, 1 Dec).
        verify(exactly = 1) {
            voiceCreditDailyService.sumEarnedInRangeByUser(guildId, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 1))
        }
        // Voice: sessions that started in [1 Nov 00:00Z, 1 Dec 00:00Z).
        verify(exactly = 1) {
            voiceSessionService.sumCountedSecondsInRangeByUser(
                guildId, Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z")
            )
        }
        assertEquals("Monthly Social Credit Leaderboard — November 2026", embedSlot.captured.title)
    }

    @Test
    fun `run on 1 January reports December of the previous year`() {
        val newYear = LocalDate.of(2027, 1, 1)
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every {
            voiceCreditDailyService.sumEarnedInRangeByUser(guildId, LocalDate.of(2026, 12, 1), newYear)
        } returns mapOf(1L to 42L)
        val embedSlot = captureEmbed()

        jobAtHour(12, newYear).postMonthlyLeaderboard()

        assertEquals("Monthly Social Credit Leaderboard — December 2026", embedSlot.captured.title)
        assertTrue((embedSlot.captured.description ?: "").contains("42 credits"))
        verify(exactly = 1) {
            voiceSessionService.sumCountedSecondsInRangeByUser(
                guildId, startOf(LocalDate.of(2026, 12, 1)), startOf(newYear)
            )
        }
    }

    @Test
    fun `ranks by credits earned and keeps only the top ten`() {
        val users = (1L..12L).map { id ->
            UserDto(discordId = id, guildId = guildId).apply { socialCredit = 1000L }
        }
        every { userService.listGuildUsers(guildId) } returns users
        users.forEach { member(it.discordId, "User${it.discordId}") }
        // User N earned N * 10 credits, so User12 leads and User1/User2 drop off.
        every { voiceCreditDailyService.sumEarnedInRangeByUser(guildId, prevMonth, today) } returns
            users.associate { it.discordId to it.discordId * 10L }
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        val lines = (embedSlot.captured.description ?: "").lines()
        assertEquals(10, lines.size)
        assertTrue(lines.first().startsWith("**#1** User12 — 120 credits"), lines.first())
        assertTrue(lines.last().startsWith("**#10** User3 — 30 credits"), lines.last())
    }

    @Test
    fun `postMonthlyLeaderboard excludes bots and users without positive activity`() {
        val tobyBot = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 0L }
        val fratLayton = UserDto(discordId = 2L, guildId = guildId).apply { socialCredit = 1880L }
        val alice = UserDto(discordId = 3L, guildId = guildId).apply { socialCredit = 100L }
        every { userService.listGuildUsers(guildId) } returns listOf(tobyBot, fratLayton, alice)
        member(1L, "TobyBot", isBot = true)
        member(2L, "FratLayton")
        member(3L, "Alice")
        // The bot "earned" (it shouldn't, but the board must not trust that),
        // FratLayton earned nothing and had no voice, Alice earned 100.
        every { voiceCreditDailyService.sumEarnedInRangeByUser(guildId, prevMonth, today) } returns
            mapOf(1L to 50L, 3L to 100L)
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        verify(exactly = 1) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
        val description = embedSlot.captured.description ?: ""
        assertFalse(description.contains("TobyBot"), "Bot users must not appear on the leaderboard")
        assertFalse(description.contains("FratLayton"), "Users with no activity must not appear")
        assertTrue(description.contains("Alice — 100 credits"), "Users with activity should appear: $description")
    }

    @Test
    fun `voice time alone is enough to make the board`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 100L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns mapOf(1L to 5400L)
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        assertTrue((embedSlot.captured.description ?: "").contains("Alice — 0 credits · 100 total · 1h 30m"))
    }

    @Test
    fun `postMonthlyLeaderboard shows no-activity message when only bots and inactive users exist`() {
        val tobyBot = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 0L }
        val fratLayton = UserDto(discordId = 2L, guildId = guildId).apply { socialCredit = 1880L }
        every { userService.listGuildUsers(guildId) } returns listOf(tobyBot, fratLayton)
        member(1L, "TobyBot", isBot = true)
        member(2L, "FratLayton")
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        val description = embedSlot.captured.description ?: ""
        assertTrue(description.startsWith("No activity recorded for November 2026"), "Expected no-activity message, got: $description")
    }

    @Test
    fun `a balance with no earnings last month is not reported as earnings`() {
        // Regression: the board must never treat a user's balance as "earned
        // last month". No ledger rows and no voice means no row on the board.
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 5000L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        val description = embedSlot.captured.description ?: ""
        assertTrue(description.startsWith("No activity recorded"), description)
        assertFalse(description.contains("5000"), description)
    }

    @Test
    fun `spending and gambling losses do not cancel out credits earned`() {
        // Regression for the empty November 2026 board. Alice started November
        // at 1000, earned 600 from activity, got 900 UBI and lost 2000 at the
        // casino, ending on 500. The old balance-delta maths gave
        // max(0, 500 - 1000 - 900) = 0 and dropped her from the board.
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, prevMonth) } returns
            listOf(MonthlyCreditSnapshotDto(discordId = 1L, guildId = guildId, snapshotDate = prevMonth, socialCredit = 1000L))
        every { voiceCreditDailyService.sumEarnedInRangeByUser(guildId, prevMonth, today) } returns mapOf(1L to 600L)
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        assertTrue((embedSlot.captured.description ?: "").contains("Alice — 600 credits · 500 total"))
    }

    @Test
    fun `postMonthlyLeaderboard still writes snapshot even if posting fails`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()
        every { configService.getConfigByName(any(), guildId.toString()) } returns null
        // No channel exists at all → nothing to post to, but snapshot still written.
        every { guild.systemChannel } returns null

        val snapshots = mutableListOf<MonthlyCreditSnapshotDto>()
        every { snapshotService.upsertIfMissing(capture(snapshots)) } answers { firstArg() }

        job.postMonthlyLeaderboard()

        verify(exactly = 0) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
        assertEquals(1, snapshots.size)
    }

    @Test
    fun `system channel failing the permission check is still attempted as the last resort`() {
        // Same contract as NotificationRouter: a computed-permission "no"
        // must degrade to an attempted send (failure logged by JDA's
        // callback), never a silent drop, while a channel exists.
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()
        every { configService.getConfigByName(any(), guildId.toString()) } returns null
        every { guild.selfMember.hasPermission(channel, *anyVararg<Permission>()) } returns false

        job.postMonthlyLeaderboard()

        verify(exactly = 1) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
    }

    @Test
    fun `unwritable configured channel is preferred over the system channel in the best-effort attempt`() {
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 500L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()

        val configuredChannel = mockk<TextChannel>(relaxed = true)
        val configDto = ConfigDto(name = "LEADERBOARD_CHANNEL", value = "777", guildId = guildId.toString())
        every { configService.getConfigByName(any(), guildId.toString()) } answers {
            if (firstArg<String>() == "LEADERBOARD_CHANNEL") configDto else null
        }
        every { guild.getTextChannelById(777L) } returns configuredChannel
        // Nothing passes the perm check; the attempt goes to the
        // admin-configured channel, not the system channel.
        every { guild.selfMember.hasPermission(any<TextChannel>(), *anyVararg<Permission>()) } returns false

        job.postMonthlyLeaderboard()

        verify(exactly = 1) { configuredChannel.sendMessageEmbeds(any<MessageEmbed>()) }
        verify(exactly = 0) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
    }

    // ---------------------------------------------------------------------
    // The board must post a SNAPSHOT of last month, frozen at the midnight
    // month boundary — not a figure derived from the live balance at the
    // (later) posting hour. The three tests below pin that contract.
    // ---------------------------------------------------------------------

    @Test
    fun `end-of-month total comes from the frozen boundary, not the live balance`() {
        // Alice ended November at 400 (frozen at midnight) but has since spent
        // down to 50. The board is a snapshot of November, so it shows 400.
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 50L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.upsertIfMissing(any()) } answers {
            val dto = firstArg<MonthlyCreditSnapshotDto>()
            if (dto.snapshotDate == today)
                MonthlyCreditSnapshotDto(discordId = dto.discordId, guildId = guildId, snapshotDate = today, socialCredit = 400L)
            else dto
        }
        every { voiceCreditDailyService.sumEarnedInRangeByUser(guildId, prevMonth, today) } returns mapOf(1L to 300L)
        val embedSlot = captureEmbed()

        job.postMonthlyLeaderboard()

        val description = embedSlot.captured.description ?: ""
        assertTrue(description.contains("300 credits · 400 total"), "expected frozen total of 400, got: $description")
    }

    @Test
    fun `boundary snapshot is frozen at the midnight tick even when the guild posts later`() {
        // A guild posts at the default hour (12:00). At the 00:00 tick the job
        // must still freeze the authoritative month-boundary snapshot for that
        // guild (so the noon post reflects midnight) without posting yet.
        val alice = UserDto(discordId = 1L, guildId = guildId).apply { socialCredit = 250L }
        every { userService.listGuildUsers(guildId) } returns listOf(alice)
        member(1L, "Alice")
        every { snapshotService.listForGuildDate(guildId, any()) } returns emptyList()
        every { voiceSessionService.sumCountedSecondsInRangeByUser(guildId, any(), any()) } returns emptyMap()
        every { configService.getConfigByName(any(), guildId.toString()) } returns null

        jobAtHour(0).postMonthlyLeaderboard()

        // Frozen the boundary for the user at midnight…
        verify(atLeast = 1) {
            snapshotService.upsertIfMissing(match { it.discordId == 1L && it.snapshotDate == today })
        }
        // …but did NOT post (the guild's posting hour is 12:00, not 00:00).
        verify(exactly = 0) { channel.sendMessageEmbeds(any<MessageEmbed>()) }
    }
}
