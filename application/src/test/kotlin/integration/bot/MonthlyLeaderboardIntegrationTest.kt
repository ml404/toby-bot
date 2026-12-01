package integration.bot

import app.Application
import bot.configuration.TestAppConfig
import bot.configuration.TestBotConfig
import bot.configuration.TestManagerConfig
import bot.toby.scheduling.GuildHourGate
import bot.toby.scheduling.MonthlyLeaderboardJob
import common.configuration.TestCachingConfig
import database.configuration.TestDatabaseConfig
import database.dto.activity.UbiDailyDto
import database.dto.activity.VoiceSessionDto
import database.dto.user.UserDto
import database.persistence.activity.VoiceSessionPersistence
import database.service.activity.UbiDailyService
import database.service.activity.VoiceCreditDailyService
import database.service.activity.VoiceSessionService
import database.service.economy.MonthlyCoinHoldingSnapshotService
import database.service.economy.MonthlyCreditSnapshotService
import database.service.economy.UserCoinHoldingService
import database.service.guild.ConfigService
import database.service.social.SocialCreditAwardService
import database.service.user.UserService
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.utils.cache.SnowflakeCacheView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Plays a month of activity through the real award, UBI, voice and snapshot
 * services against Postgres, then runs the monthly job the way the scheduler
 * does on the 1st (00:00 freeze, 12:00 post) and checks the posted board.
 *
 * The month mixes earnings with UBI, casino losses and spending, which is
 * what emptied the November 2026 board: deriving "earned" from the balance
 * change minus UBI netted every member down to 0.
 */
@SpringBootTest(
    classes = [
        Application::class,
        TestCachingConfig::class,
        TestDatabaseConfig::class,
        TestManagerConfig::class,
        TestAppConfig::class,
        TestBotConfig::class,
    ]
)
@ActiveProfiles("test")
@Transactional
class MonthlyLeaderboardIntegrationTest {

    @Autowired lateinit var userService: UserService
    @Autowired lateinit var awardService: SocialCreditAwardService
    @Autowired lateinit var ubiDailyService: UbiDailyService
    @Autowired lateinit var voiceSessionPersistence: VoiceSessionPersistence
    @Autowired lateinit var voiceSessionService: VoiceSessionService
    @Autowired lateinit var voiceCreditDailyService: VoiceCreditDailyService
    @Autowired lateinit var snapshotService: MonthlyCreditSnapshotService
    @Autowired lateinit var configService: ConfigService
    @Autowired lateinit var coinHoldingService: UserCoinHoldingService
    @Autowired lateinit var coinHoldingSnapshotService: MonthlyCoinHoldingSnapshotService

    private val guildId = 9_120_001L
    private val alice = 1L
    private val bob = 2L
    private val carol = 3L
    private val dave = 4L
    private val tobyBot = 5L

    private lateinit var jda: JDA
    private lateinit var guild: Guild
    private lateinit var channel: TextChannel
    private val posted = mutableListOf<MessageEmbed>()

    @BeforeEach
    fun setUp() {
        jda = mockk(relaxed = true)
        guild = mockk(relaxed = true)
        channel = mockk(relaxed = true)
        val cache: SnowflakeCacheView<Guild> = mockk(relaxed = true)
        every { jda.guildCache } returns cache
        every { cache.iterator() } answers { mutableListOf(guild).iterator() }
        every { guild.idLong } returns guildId
        every { guild.id } returns guildId.toString()
        every { guild.systemChannel } returns channel
        every { guild.selfMember.hasPermission(channel, *anyVararg<Permission>()) } returns true
        val embed = slot<MessageEmbed>()
        every { channel.sendMessageEmbeds(capture(embed)) } answers {
            posted += embed.captured
            mockk(relaxed = true)
        }
        member(alice, "Alice")
        member(bob, "Bob")
        member(carol, "Carol")
        member(dave, "Dave")
        member(tobyBot, "TobyBot", isBot = true)
    }

    @Test
    fun `board on 1 December ranks November's earnings despite UBI, gambling and spending`() {
        createUser(alice, credits = 1000)
        createUser(bob, credits = 200)
        createUser(carol, credits = 50)
        createUser(dave, credits = 0)
        createUser(tobyBot, credits = 0)

        // October activity that must not count towards November.
        earn(bob, 40, at("2026-10-31T23:59:59Z"))
        voice(bob, from = at("2026-10-31T23:30:00Z"), counted = Duration.ofHours(3))

        // 1 Nov 00:00: the job freezes the start-of-November balances.
        runJobAt("2026-11-01T00:00:00Z")

        // November. Alice: 80 a day for 20 days and 2h of voice on 10 of them,
        // but she pours 4000 into the casino.
        (0L until 20L).forEach { day ->
            val noon = at("2026-11-01T00:00:00Z").plus(Duration.ofDays(day))
            earn(alice, 80, noon)
            if (day % 2 == 0L) voice(alice, from = noon, counted = Duration.ofHours(2))
        }
        spend(alice, 4000)
        // Bob: 30 a day for the last 10 days (the last one at 23:59:59 on the
        // 30th), an hour of voice, and he buys a 250-credit title.
        (0L until 10L).forEach { day -> earn(bob, 30, at("2026-11-21T23:59:59Z").plus(Duration.ofDays(day))) }
        voice(bob, from = at("2026-11-15T20:00:00Z"), counted = Duration.ofHours(1))
        spend(bob, 250)
        // Dave: one 45-minute voice session, which paid 15 credits.
        voice(dave, from = at("2026-11-09T19:00:00Z"), counted = Duration.ofMinutes(45))
        earn(dave, 15, at("2026-11-09T19:45:00Z"))
        // The bot's own user row picks up credits too; it must never be ranked.
        earn(tobyBot, 10, at("2026-11-03T10:00:00Z"))
        // Everyone collects 50 UBI every day of November. Carol does nothing else.
        listOf(alice, bob, carol, dave).forEach { user ->
            (1..30).forEach { day -> ubi(user, LocalDate.of(2026, 11, day), 50) }
        }

        // 1 Dec 00:00: the job freezes end-of-November balances.
        runJobAt("2026-12-01T00:00:00Z")
        assertEquals(0, posted.size, "the board posts at the guild's hour, not at midnight")

        // December activity before the noon post must not leak into November.
        earn(alice, 50, at("2026-12-01T05:00:00Z"))
        voice(dave, from = at("2026-12-01T01:00:00Z"), counted = Duration.ofHours(4))
        spend(bob, 1000)

        runJobAt("2026-12-01T12:00:00Z")

        assertEquals(1, posted.size)
        val board = posted.single()
        assertEquals("Monthly Social Credit Leaderboard — November 2026", board.title)
        // Alice: 1000 + 1600 earned + 1500 UBI - 4000 = 100 at month end.
        // Bob: 240 + 300 earned + 1500 UBI - 250 = 1790 at month end.
        // Dave: 0 + 15 earned + 1500 UBI = 1515 at month end.
        assertEquals(
            listOf(
                "**#1** Alice — 1600 credits · 100 total · 20h 0m",
                "**#2** Bob — 300 credits · 1790 total · 1h 0m",
                "**#3** Dave — 15 credits · 1515 total · 45m",
            ),
            board.description!!.lines(),
        )
    }

    @Test
    fun `board does not need a start-of-month snapshot`() {
        // The bot was down for the whole of 1 November, so no start-of-month
        // snapshot exists. Earnings come from the ledger, so the board is
        // still right.
        createUser(alice, credits = 300)
        earn(alice, 70, at("2026-11-12T08:00:00Z"))
        earn(alice, 20, at("2026-11-13T08:00:00Z"))

        runJobAt("2026-12-01T12:00:00Z")

        assertEquals(
            listOf("**#1** Alice — 90 credits · 390 total · 0m"),
            posted.single().description!!.lines(),
        )
    }

    @Test
    fun `earnings ledger is summed per user over a half-open date range`() {
        createUser(alice, credits = 0)
        createUser(bob, credits = 0)
        earn(alice, 10, at("2026-10-31T12:00:00Z"))
        earn(alice, 20, at("2026-11-01T00:00:00Z"))
        earn(alice, 30, at("2026-11-30T23:59:59Z"))
        earn(alice, 40, at("2026-12-01T00:00:00Z"))
        earn(bob, 5, at("2026-11-15T12:00:00Z"))
        ubi(bob, LocalDate.of(2026, 11, 15), 500)

        val earned = voiceCreditDailyService.sumEarnedInRangeByUser(
            guildId, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 1)
        )

        assertEquals(mapOf(alice to 50L, bob to 5L), earned)
    }

    private fun member(id: Long, name: String, isBot: Boolean = false) {
        val m = mockk<Member>(relaxed = true)
        every { m.user.isBot } returns isBot
        every { m.effectiveName } returns name
        every { guild.getMemberById(id) } returns m
    }

    private fun at(iso: String): Instant = Instant.parse(iso)

    private fun createUser(id: Long, credits: Long) {
        userService.createNewUser(UserDto(discordId = id, guildId = guildId).apply { socialCredit = credits })
    }

    private fun earn(id: Long, amount: Long, at: Instant) {
        val granted = awardService.award(id, guildId, amount, reason = "activity", at = at)
        assertEquals(amount, granted, "award to $id at $at was capped")
    }

    private fun ubi(id: Long, date: LocalDate, amount: Long) {
        awardService.award(
            id, guildId, amount, reason = "ubi", countsAgainstDailyCap = false,
            at = date.atTime(12, 0).toInstant(ZoneOffset.UTC),
        )
        ubiDailyService.upsert(UbiDailyDto(discordId = id, guildId = guildId, grantDate = date, creditsGranted = amount))
    }

    private fun spend(id: Long, amount: Long) {
        val user = userService.getUserById(id, guildId)!!
        user.socialCredit = (user.socialCredit ?: 0L) - amount
        userService.updateUser(user)
    }

    private fun voice(id: Long, from: Instant, counted: Duration) {
        voiceSessionPersistence.openSession(
            VoiceSessionDto(discordId = id, guildId = guildId, channelId = 1L, joinedAt = from)
        ).also {
            it.leftAt = from.plus(counted)
            it.countedSeconds = counted.seconds
            voiceSessionPersistence.closeSession(it)
        }
    }

    private fun runJobAt(iso: String) {
        MonthlyLeaderboardJob(
            jda, userService, voiceSessionService, snapshotService, configService,
            voiceCreditDailyService, GuildHourGate(configService), coinHoldingService,
            coinHoldingSnapshotService, Clock.fixed(at(iso), ZoneOffset.UTC),
        ).postMonthlyLeaderboard()
    }
}
