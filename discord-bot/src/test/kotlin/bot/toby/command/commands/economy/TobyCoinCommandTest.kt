package bot.toby.command.commands.economy

import bot.toby.command.CommandTest
import bot.toby.command.CommandTest.Companion.event
import bot.toby.command.CommandTest.Companion.guild
import bot.toby.command.CommandTest.Companion.interactionHook
import bot.toby.command.DefaultCommandContext
import bot.toby.economy.TobyCoinChartRenderer
import common.economy.Coin
import database.dto.economy.TobyCoinMarketDto
import database.dto.user.UserDto
import common.economy.TobyCoinEngine
import database.service.economy.EconomyTradeService
import database.service.economy.EconomyTradeService.TradeOutcome
import database.service.economy.TobyCoinMarketService
import database.service.economy.UserCoinHoldingService
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import net.dv8tion.jda.api.interactions.commands.OptionMapping
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant

internal class TobyCoinCommandTest : CommandTest {
    private lateinit var tradeService: EconomyTradeService
    private lateinit var marketService: TobyCoinMarketService
    private lateinit var holdingService: UserCoinHoldingService
    private lateinit var chartRenderer: TobyCoinChartRenderer
    private lateinit var command: TobyCoinCommand

    private val discordId = 1L
    private val guildId = 1L

    @BeforeEach
    fun setUp() {
        setUpCommonMocks()
        tradeService = mockk(relaxed = true)
        marketService = mockk(relaxed = true)
        holdingService = mockk(relaxed = true)
        chartRenderer = mockk(relaxed = true)
        command = TobyCoinCommand(marketService, tradeService, holdingService, chartRenderer)
        every { guild.name } returns "Test Guild"
        every { tradeService.loadOrCreateMarket(guildId) } returns market(100.0)
    }

    @AfterEach
    fun tearDown() {
        tearDownCommonMocks()
        clearAllMocks()
    }

    private fun intOpt(value: Long): OptionMapping {
        val o = mockk<OptionMapping>(relaxed = true)
        every { o.asLong } returns value
        return o
    }

    private fun strOpt(value: String): OptionMapping {
        val o = mockk<OptionMapping>(relaxed = true)
        every { o.asString } returns value
        return o
    }

    private fun market(price: Double = 100.0) = TobyCoinMarketDto(
        guildId = guildId,
        price = price,
        lastTickAt = Instant.now()
    )

    @Test
    fun `buy delegates to EconomyTradeService with the amount option`() {
        val user = UserDto(discordId = discordId, guildId = guildId)
        every { event.subcommandName } returns "buy"
        every { event.getOption("amount") } returns intOpt(5L)
        every { tradeService.buy(discordId, guildId, 5L) } returns TradeOutcome.Ok(
            amount = 5L,
            transactedCredits = 500L,
            newCoins = 5L,
            newCredits = 500L,
            newPrice = 100.2
        )

        command.handle(DefaultCommandContext(event), user, 5)

        verify(exactly = 1) { tradeService.buy(discordId, guildId, 5L) }
    }

    @Test
    fun `sell delegates to EconomyTradeService with the amount option`() {
        val user = UserDto(discordId = discordId, guildId = guildId)
        every { event.subcommandName } returns "sell"
        every { event.getOption("amount") } returns intOpt(4L)
        every { tradeService.sell(discordId, guildId, 4L) } returns TradeOutcome.Ok(
            amount = 4L,
            transactedCredits = 400L,
            newCoins = 0L,
            newCredits = 400L,
            newPrice = 99.84
        )

        command.handle(DefaultCommandContext(event), user, 5)

        verify(exactly = 1) { tradeService.sell(discordId, guildId, 4L) }
    }

    @Test
    fun `balance reads coin and credit fields without hitting trade service`() {
        val user = UserDto(discordId = discordId, guildId = guildId).apply {
            socialCredit = 250L
            tobyCoins = 7L
        }
        every { event.subcommandName } returns "balance"

        command.handle(DefaultCommandContext(event), user, 5)

        verify(exactly = 0) { tradeService.buy(any(), any(), any()) }
        verify(exactly = 0) { tradeService.sell(any(), any(), any()) }
    }

    /**
     * Regression guard for the format-string crash that committed the
     * trade to the DB but threw on the way to building the reply:
     * UnknownFormatConversionException because the composed message
     * contained literal `%)` (from the "1%)" breakdown text) before
     * being passed to String.format.
     */
    @Test
    fun `buy outcome with fee renders without throwing`() {
        val user = UserDto(discordId = discordId, guildId = guildId)
        every { event.subcommandName } returns "buy"
        every { event.getOption("amount") } returns intOpt(5L)
        every { tradeService.buy(discordId, guildId, 5L) } returns TradeOutcome.Ok(
            amount = 5L,
            transactedCredits = 1010L,
            newCoins = 5L,
            newCredits = 8990L,
            newPrice = 100.20,
            fee = 10L,
            feeRate = 0.01,
        )
        val sent = slot<String>()

        command.handle(DefaultCommandContext(event), user, 5)

        verify(exactly = 1) { tradeService.buy(discordId, guildId, 5L) }
        // Capture from the existing common-mock stub so we can assert
        // the composed message reaches the hook intact.
        verify(exactly = 1) { event.hook.sendMessage(capture(sent)) }
        // Both the fee breakdown (with the literal "1%)") and the
        // formatted price land in the same message, intact.
        assertTrue(sent.captured.contains("fee, 1%)")) { "missing fee breakdown: '${sent.captured}'" }
        assertTrue(sent.captured.contains("New price: 100.20")) { "missing formatted price: '${sent.captured}'" }
    }

    @Test
    fun `price subcommand looks up 24h history`() {
        every { event.subcommandName } returns "price"
        every { marketService.listHistory(guildId, any()) } returns emptyList()
        every { tradeService.loadOrCreateMarket(guildId) } returns market(TobyCoinEngine.INITIAL_PRICE)

        command.handle(DefaultCommandContext(event), UserDto(discordId, guildId), 5)

        verify(exactly = 1) { marketService.listHistory(guildId, any()) }
    }

    @Test
    fun `markets subcommand loads a market for every coin in the catalogue`() {
        every { event.subcommandName } returns "markets"
        every { tradeService.loadOrCreateMarket(guildId, any()) } returns market(100.0)
        every { marketService.listHistory(guildId, any(), any()) } returns emptyList()

        command.handle(DefaultCommandContext(event), UserDto(discordId, guildId), 5)

        Coin.entries.forEach { coin ->
            verify(exactly = 1) { tradeService.loadOrCreateMarket(guildId, coin) }
        }
    }

    @Test
    fun `buy routes to the coin chosen via the coin option`() {
        val user = UserDto(discordId = discordId, guildId = guildId)
        every { event.subcommandName } returns "buy"
        every { event.getOption("amount") } returns intOpt(5L)
        every { event.getOption("coin") } returns strOpt("MOON")
        every { tradeService.buy(discordId, guildId, 5L, coin = Coin.MOON) } returns TradeOutcome.Ok(
            amount = 5L, transactedCredits = 500L, newCoins = 5L, newCredits = 500L, newPrice = 100.2
        )

        command.handle(DefaultCommandContext(event), user, 5)

        verify(exactly = 1) { tradeService.buy(discordId, guildId, 5L, coin = Coin.MOON) }
        verify(exactly = 0) { tradeService.buy(discordId, guildId, 5L, coin = Coin.TOBY) }
    }

    @Test
    fun `buy with no coin option defaults to TOBY`() {
        val user = UserDto(discordId = discordId, guildId = guildId)
        every { event.subcommandName } returns "buy"
        every { event.getOption("amount") } returns intOpt(2L)
        every { event.getOption("coin") } returns null
        every { tradeService.buy(discordId, guildId, 2L, coin = Coin.TOBY) } returns TradeOutcome.Ok(
            amount = 2L, transactedCredits = 200L, newCoins = 2L, newCredits = 800L, newPrice = 100.1
        )

        command.handle(DefaultCommandContext(event), user, 5)

        verify(exactly = 1) { tradeService.buy(discordId, guildId, 2L, coin = Coin.TOBY) }
    }
}
