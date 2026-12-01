package database.service.economy

import database.dto.guild.ConfigDto
import database.dto.economy.TobyCoinMarketDto
import database.dto.economy.TobyCoinPricePointDto
import database.dto.economy.TobyCoinTradeDto
import database.dto.user.UserDto
import common.economy.Coin
import common.economy.TobyCoinEngine
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import kotlin.math.ceil
import kotlin.math.floor
import database.persistence.economy.UserCoinHoldingPersistence
import database.service.guild.ConfigService
import database.service.economy.JackpotService
import database.service.economy.TobyCoinMarketService
import database.service.user.UserService

/**
 * Shared trade path for the Toby Coin economy. Both the Discord
 * `/tobycoin` command and the web `/economy` page call through here so
 * the debit/credit maths and price-pressure application only live in
 * one place.
 *
 * The service is intentionally thin: it owns the atomic mutation of
 * user balances + market price + history append, and returns a
 * descriptive result so the caller can render messaging in whatever
 * form suits (Discord embed, web JSON, etc.).
 *
 * Pricing: an order is charged the exact area under the coin's price
 * curve (see [TobyCoinEngine.buyGross] / [TobyCoinEngine.sellGross]),
 * so the trader pays more for each extra coin they buy and gets less
 * for each extra coin they sell. Because the curve is exponential, a
 * buy then sell of the same size returns the price to where it started
 * and refunds exactly what was paid, so round trips are break-even
 * before fees, and splitting an order into chunks changes nothing.
 * The price recorded on the trade ledger is the average fill price
 * (gross ÷ coins).
 *
 * Fees: a per-guild fee (default [TobyCoinEngine.TRADE_FEE]) is skimmed
 * off each leg and routed into the per-guild jackpot pool
 * ([JackpotService]). It is the only cost of flipping coins. The
 * pool is paid out to casino minigame winners that hit the jackpot
 * roll, so trade activity directly seeds gambling rewards.
 */
@Service
@Transactional
class EconomyTradeService(
    private val userService: UserService,
    private val marketService: TobyCoinMarketService,
    private val jackpotService: JackpotService,
    private val configService: ConfigService,
    private val holdingPersistence: UserCoinHoldingPersistence,
) {

    sealed interface TradeOutcome {
        data class Ok(
            val amount: Long,
            val transactedCredits: Long,
            val newCoins: Long,
            val newCredits: Long,
            val newPrice: Double,
            // Fee skimmed off this trade and routed to the jackpot pool.
            // Defaulted so existing test fixtures keep compiling.
            val fee: Long = 0L,
            // Fee rate that produced [fee], so callers can quote it.
            val feeRate: Double = 0.0,
            // Average price per coin before the fee (curve area ÷ coins).
            // Bigger orders move the price more, so this is what each coin
            // actually cost — the same figure the trade ledger records.
            val averagePrice: Double = 0.0,
        ) : TradeOutcome

        data class InsufficientCredits(val needed: Long, val have: Long) : TradeOutcome
        data class InsufficientCoins(val needed: Long, val have: Long) : TradeOutcome
        data object InvalidAmount : TradeOutcome
        data object UnknownUser : TradeOutcome
    }

    fun loadOrCreateMarket(guildId: Long, coin: Coin = Coin.DEFAULT): TobyCoinMarketDto {
        val existing = marketService.getMarket(guildId, coin)
        if (existing != null) return existing
        val now = Instant.now()
        val fresh = TobyCoinMarketDto(
            guildId = guildId,
            coin = coin.symbol,
            price = coin.initialPrice,
            lastTickAt = now
        )
        marketService.saveMarket(fresh)
        marketService.appendPricePoint(
            TobyCoinPricePointDto(guildId = guildId, coin = coin.symbol, sampledAt = now, price = fresh.price)
        )
        return fresh
    }

    fun buy(
        discordId: Long,
        guildId: Long,
        amount: Long,
        reason: String = REASON_USER,
        coin: Coin = Coin.DEFAULT,
    ): TradeOutcome {
        if (amount <= 0) return TradeOutcome.InvalidAmount
        // Lock order — user, then (for non-TOBY) the holding row, then the
        // market. The same order is used in sell() to avoid deadlock.
        val user = userService.getUserByIdForUpdate(discordId, guildId)
            ?: return TradeOutcome.UnknownUser
        val balance = lockBalance(user, coin)
        val market = loadOrCreateMarketForUpdate(guildId, coin)

        val prePrice = market.price
        val newPrice = TobyCoinEngine.applyBuyPressure(prePrice, amount, coin)
        val exactGross = TobyCoinEngine.buyGross(prePrice, amount, coin)
        val executionPrice = exactGross / amount
        val feeRate = buyFeeRate(guildId)
        val credits = user.socialCredit ?: 0L
        // The curve grows exponentially, so a huge order can cost more
        // than a Long holds. Reject it before the Long maths below can
        // saturate and overflow into a negative cost.
        if (exactGross > credits) {
            return TradeOutcome.InsufficientCredits(ceil(exactGross * (1.0 + feeRate)).toLong(), credits)
        }
        // Buyer pays the curve cost plus the fee on top — the fee
        // lives in the jackpot pool, not on the user's coin allotment.
        val gross = ceil(exactGross).toLong()
        val fee = ceil(gross * feeRate).toLong()
        val cost = gross + fee
        if (credits < cost) return TradeOutcome.InsufficientCredits(cost, credits)

        user.socialCredit = credits - cost
        val newCoins = balance.add(amount)
        userService.updateUser(user)

        if (fee > 0L) jackpotService.addToPool(guildId, fee)

        commitPriceChange(market, newPrice, executionPrice, discordId, "BUY", amount, reason, coin)

        return TradeOutcome.Ok(
            amount = amount,
            transactedCredits = cost,
            newCoins = newCoins,
            newCredits = user.socialCredit ?: 0L,
            newPrice = newPrice,
            fee = fee,
            feeRate = feeRate,
            averagePrice = executionPrice,
        )
    }

    fun sell(
        discordId: Long,
        guildId: Long,
        amount: Long,
        reason: String = REASON_USER,
        coin: Coin = Coin.DEFAULT,
    ): TradeOutcome {
        if (amount <= 0) return TradeOutcome.InvalidAmount
        // Lock order — user, then (for non-TOBY) the holding row, then the
        // market. The same order is used in buy() to avoid deadlock.
        val user = userService.getUserByIdForUpdate(discordId, guildId)
            ?: return TradeOutcome.UnknownUser
        val balance = lockBalance(user, coin)
        val market = loadOrCreateMarketForUpdate(guildId, coin)

        if (balance.current < amount) return TradeOutcome.InsufficientCoins(amount, balance.current)

        val prePrice = market.price
        val newPrice = TobyCoinEngine.applySellPressure(prePrice, amount, coin)
        val exactGross = TobyCoinEngine.sellGross(prePrice, amount, coin)
        val executionPrice = exactGross / amount
        // Seller's fee is taken off the curve proceeds before they
        // hit the wallet — the fee feeds the jackpot pool.
        val gross = floor(exactGross).toLong()
        val feeRate = sellFeeRate(guildId)
        val fee = floor(gross * feeRate).toLong()
        val proceeds = gross - fee
        val newCoins = balance.add(-amount)
        user.socialCredit = (user.socialCredit ?: 0L) + proceeds
        userService.updateUser(user)

        if (fee > 0L) jackpotService.addToPool(guildId, fee)

        commitPriceChange(market, newPrice, executionPrice, discordId, "SELL", amount, reason, coin)

        return TradeOutcome.Ok(
            amount = amount,
            transactedCredits = proceeds,
            newCoins = newCoins,
            newCredits = user.socialCredit ?: 0L,
            newPrice = newPrice,
            fee = fee,
            feeRate = feeRate,
            averagePrice = executionPrice,
        )
    }

    /**
     * Outcome of [sellToCover]. [creditsRaised] is what the liquidation
     * actually banked; [covered] is whether it reached the target. The
     * `toby*` fields carry the TOBY leg specifically so casino receipts
     * (which only ever named TOBY) keep working — non-TOBY legs still
     * raise credits, they just don't get a per-coin receipt line.
     * [capacity] is the most the player could raise by selling everything.
     */
    data class SellToCoverResult(
        val creditsRaised: Long,
        val covered: Boolean,
        val tobyCoinsSold: Long,
        val tobyNewPrice: Double?,
        val capacity: Long,
    )

    /**
     * Raise at least [shortfall] credits by selling the player's coins,
     * TOBY first (so the common case is identical to the old TOBY-only
     * top-up and keeps its receipt), then the other coins by descending
     * liquidation value. Used by the casino auto-top-up so a player who
     * holds MOON/RUFF/TOBL but not TOBY can still fund a wager.
     *
     * Sells nothing and reports `covered=false` when even liquidating
     * everything can't reach [shortfall], so the caller can reject cleanly
     * rather than leaving the player part-sold but still short.
     */
    fun sellToCover(
        discordId: Long,
        guildId: Long,
        shortfall: Long,
        feeRate: Double = TobyCoinEngine.TRADE_FEE,
    ): SellToCoverResult {
        if (shortfall <= 0L) return SellToCoverResult(0L, covered = true, 0L, null, 0L)

        val legs = coinLegs(discordId, guildId)
        val capacity = legs.sumOf { TobyCoinEngine.proceedsForSell(it.price, it.held, feeRate, it.coin) }
        if (capacity < shortfall) {
            return SellToCoverResult(0L, covered = false, 0L, null, capacity)
        }

        // TOBY first, then the most valuable holdings, so the fewest coins
        // and the friendliest receipt cover the gap.
        val ordered = legs.sortedWith(
            compareByDescending<Leg> { it.coin == Coin.TOBY }
                .thenByDescending { TobyCoinEngine.proceedsForSell(it.price, it.held, feeRate, it.coin) }
        )
        var raised = 0L
        var tobyCoinsSold = 0L
        var tobyNewPrice: Double? = null
        for (leg in ordered) {
            if (raised >= shortfall) break
            val remaining = shortfall - raised
            val need = TobyCoinEngine
                .coinsNeededForShortfall(remaining, leg.price, feeRate, leg.coin)
                .coerceAtMost(leg.held)
            if (need <= 0L) continue
            val outcome = sell(discordId, guildId, need, REASON_CASINO_TOPUP, leg.coin)
            if (outcome is TradeOutcome.Ok) {
                raised += outcome.transactedCredits
                if (leg.coin == Coin.TOBY) {
                    tobyCoinsSold = need
                    tobyNewPrice = outcome.newPrice
                }
            }
        }
        return SellToCoverResult(raised, covered = raised >= shortfall, tobyCoinsSold, tobyNewPrice, capacity)
    }

    /**
     * Credits the player could raise right now by liquidating every coin
     * they hold (TOBY + the holdings table), under price impact and
     * the given fee. Read-only — used to gate "buy with coins" buttons and
     * to pre-check [sellToCover].
     */
    fun liquidationCapacity(discordId: Long, guildId: Long, feeRate: Double = TobyCoinEngine.TRADE_FEE): Long =
        coinLegs(discordId, guildId).sumOf { TobyCoinEngine.proceedsForSell(it.price, it.held, feeRate, it.coin) }

    private fun coinLegs(discordId: Long, guildId: Long): List<Leg> {
        val tobyHeld = userService.getUserById(discordId, guildId)?.tobyCoins ?: 0L
        return buildList {
            priceFor(guildId, Coin.TOBY)?.let { p -> if (tobyHeld > 0L) add(Leg(Coin.TOBY, tobyHeld, p)) }
            for (coin in Coin.entries) {
                if (coin == Coin.TOBY) continue
                val held = holdingPersistence.getAmount(discordId, guildId, coin)
                if (held <= 0L) continue
                priceFor(guildId, coin)?.let { p -> add(Leg(coin, held, p)) }
            }
        }
    }

    private data class Leg(val coin: Coin, val held: Long, val price: Double)

    private fun priceFor(guildId: Long, coin: Coin): Double? =
        marketService.getMarket(guildId, coin)?.price?.takeIf { it > 0.0 }

    /**
     * Abstracts where a coin's balance lives: TOBY in [UserDto.tobyCoins]
     * (so titles / casino / leaderboard keep settling in it), every other
     * coin in its own `user_coin_holding` row. For the non-TOBY case the
     * row is fetched under a pessimistic lock so concurrent trades of the
     * same coin serialise the same way TOBY trades do via the user lock.
     */
    private fun lockBalance(user: UserDto, coin: Coin): CoinBalance {
        if (coin == Coin.TOBY) {
            return object : CoinBalance {
                override val current: Long get() = user.tobyCoins
                override fun add(delta: Long): Long {
                    user.tobyCoins += delta
                    return user.tobyCoins
                }
            }
        }
        val holding = holdingPersistence.getForUpdateOrCreate(user.discordId, user.guildId, coin)
        return object : CoinBalance {
            override val current: Long get() = holding.amount
            override fun add(delta: Long): Long {
                holding.amount += delta
                holdingPersistence.save(holding)
                return holding.amount
            }
        }
    }

    private interface CoinBalance {
        val current: Long
        fun add(delta: Long): Long
    }

    /**
     * Resolve the per-guild buy fee rate from config, falling back to
     * [TobyCoinEngine.TRADE_FEE] (1 %) when unset, unparseable, NaN,
     * infinite, or negative. Clamps anything above
     * [TobyCoinEngine.MAX_TRADE_FEE] (25 %) to the cap. The stored
     * config value is a decimal percent (`1.0` means 1 %).
     */
    fun buyFeeRate(guildId: Long): Double =
        readFeeConfig(guildId, ConfigDto.Configurations.TRADE_BUY_FEE_PCT)

    /** Per-guild sell fee rate. See [buyFeeRate] — same semantics. */
    fun sellFeeRate(guildId: Long): Double =
        readFeeConfig(guildId, ConfigDto.Configurations.TRADE_SELL_FEE_PCT)

    private fun readFeeConfig(guildId: Long, key: ConfigDto.Configurations): Double {
        val cfg = configService.getConfigByName(key.configValue, guildId.toString())
        val pct = cfg?.value?.toDoubleOrNull() ?: return TobyCoinEngine.TRADE_FEE
        if (pct.isNaN() || pct.isInfinite() || pct < 0.0) return TobyCoinEngine.TRADE_FEE
        return (pct / 100.0).coerceAtMost(TobyCoinEngine.MAX_TRADE_FEE)
    }

    companion object {
        /** Manual `/economy` or `/tobycoin` trade — the default attribution. */
        const val REASON_USER = "USER"

        /** TitlesWebService.buyTitleWithTobyCoin auto-sold to cover a credit shortfall. */
        const val REASON_TITLE_TOPUP = "TITLE_TOPUP"

        /** A casino minigame auto-sold to fund a wager. */
        const val REASON_CASINO_TOPUP = "CASINO_TOPUP"
    }

    // Seed the market row if missing, then re-read it with a write lock. Only
    // the first trade for a brand-new guild hits the seed branch; after that
    // `getMarketForUpdate` finds the row immediately.
    private fun loadOrCreateMarketForUpdate(guildId: Long, coin: Coin): TobyCoinMarketDto {
        marketService.getMarketForUpdate(guildId, coin)?.let { return it }
        loadOrCreateMarket(guildId, coin)
        return marketService.getMarketForUpdate(guildId, coin)
            ?: error("Market row for guild $guildId / $coin could not be locked after creation")
    }

    private fun commitPriceChange(
        market: TobyCoinMarketDto,
        newPrice: Double,
        executionPrice: Double,
        discordId: Long,
        side: String,
        amount: Long,
        reason: String,
        coin: Coin,
    ) {
        val now = Instant.now()
        market.price = newPrice
        market.lastTickAt = now
        marketService.saveMarket(market)
        marketService.appendPricePoint(
            TobyCoinPricePointDto(guildId = market.guildId, coin = coin.symbol, sampledAt = now, price = newPrice)
        )
        marketService.recordTrade(
            TobyCoinTradeDto(
                guildId = market.guildId,
                coin = coin.symbol,
                discordId = discordId,
                side = side,
                amount = amount,
                pricePerCoin = executionPrice,
                executedAt = now,
                reason = reason
            )
        )
    }
}
