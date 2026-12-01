package common.economy

import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure-math pricing logic for the Toby Coin market. No Spring, no I/O — so
 * it can be unit-tested with a seeded Random.
 *
 * The market uses a Geometric Brownian Motion random walk (same family of
 * model as Black-Scholes, so the chart has the jagged look real stock
 * charts do) plus a trade-pressure nudge when users buy/sell.
 *
 * Trade pricing follows an exponential curve: every coin bought multiplies
 * the price by `e^k` and every coin sold divides it by `e^k`, where `k` is
 * [Coin.tradeImpact]. An order of N coins is charged (or paid) the exact
 * area under that curve, not a single quoted price. Two properties fall
 * out of that, and they are what keep trading fair:
 *
 *  - Path independence. Buying N in one order or in ten chunks costs the
 *    same, so there is nothing to gain from splitting orders.
 *  - Round trips are break-even before fees. Buy N then sell N and the
 *    price lands exactly where it started and the trader gets back exactly
 *    what they paid, minus the fees. The fee is therefore the only thing
 *    that makes a quick flip lose money, and it is the dial to turn if
 *    flipping needs discouraging.
 *
 * The price can't go below [PRICE_FLOOR]. A sell large enough to reach the
 * floor is paid the curve down to the floor, then the floor price for each
 * coin beyond it.
 */
object TobyCoinEngine {

    /** Credits-per-coin a brand-new guild market starts at. */
    const val INITIAL_PRICE = 100.0

    /** Minimum allowed price — prevents floor-hugging or negative values. */
    const val PRICE_FLOOR = 1.0

    /** Scheduled tick cadence — also used as Δt in the GBM formula. */
    const val TICK_INTERVAL_SECONDS = 5L * 60L

    /**
     * Baseline annualised volatility — [Coin.TOBY]'s sigma. 1.5 ≈ memecoin
     * / small-cap territory — gives roughly ±0.5 % per 5-min tick and ±8 %
     * per day, dramatic enough that the chart visibly moves but recoverable
     * enough that holders aren't wiped out by a bad afternoon. Other coins
     * dial this up or down via [Coin.volatility].
     */
    const val VOLATILITY = 1.5

    /**
     * Slight positive drift on top of the lognormal Itô correction, so the
     * median path trends upward instead of being flat. With pure
     * `0.5 * σ²` the median is technically flat but human eyes read the
     * lognormal asymmetry as "always sinking"; a small bias counters that.
     * The bias is the same for every coin so none of them is a guaranteed
     * loser regardless of how wild its swings are.
     */
    const val DRIFT_BIAS = 0.05

    /** Baseline drift ([Coin.TOBY]). Retained for callers/tests that read it. */
    const val DRIFT = 0.5 * VOLATILITY * VOLATILITY + DRIFT_BIAS

    /**
     * Baseline per-coin trade impact on price ([Coin.TOBY]): each coin moves
     * the price by a factor of `e^0.0001`, so 1000 coins bought lifts it
     * ~10.5 % and 1000 sold drops it ~9.5 %. Other coins scale this via
     * [Coin.tradeImpact].
     */
    const val TRADE_IMPACT = 0.0001

    /**
     * Default flat fee charged on each trade leg when the per-guild
     * `TRADE_BUY_FEE_PCT` / `TRADE_SELL_FEE_PCT` config entries are
     * unset. The fee is skimmed off the trader's payment (or proceeds)
     * and routed into the per-guild jackpot pool, which casino
     * minigame wins can hit for a payout. 1 % per leg means a
     * buy-then-sell round trip pays ~2 % to the pool. Because the price
     * curve itself is break-even on a round trip, this fee is the whole
     * cost of flipping a coin.
     */
    const val TRADE_FEE = 0.01

    /**
     * Hard cap on the configurable per-guild trade fee. 25 % keeps
     * trading viable even with the most aggressive admin setting —
     * any higher and a buy-sell round trip costs over half the
     * principal, which would effectively disable the economy.
     */
    const val MAX_TRADE_FEE = 0.25

    private const val SECONDS_PER_YEAR = 365.0 * 24.0 * 60.0 * 60.0

    /**
     * Apply one GBM tick of length [dtSeconds] (default = one scheduled tick)
     * for [coin] — its [Coin.volatility] is the sigma that decides how wild
     * the move is. Uses [random] for reproducibility in tests. Defaults to
     * [Coin.TOBY] so legacy single-coin callers are unchanged.
     */
    fun tickRandomWalk(
        price: Double,
        coin: Coin = Coin.TOBY,
        dtSeconds: Long = TICK_INTERVAL_SECONDS,
        random: Random = Random.Default
    ): Double {
        val dt = dtSeconds.toDouble() / SECONDS_PER_YEAR
        val z = gaussian(random)
        val sigma = coin.volatility
        val drift = 0.5 * sigma * sigma + DRIFT_BIAS
        val factor = exp((drift - 0.5 * sigma * sigma) * dt + sigma * sqrt(dt) * z)
        return max(PRICE_FLOOR, price * factor)
    }

    /** Price after buying [coins]: `price × e^(k·coins)`. */
    fun applyBuyPressure(price: Double, coins: Long, coin: Coin = Coin.TOBY): Double =
        max(PRICE_FLOOR, price * exp(coin.tradeImpact * coins))

    /** Price after selling [coins]: `price × e^(−k·coins)`, never below [PRICE_FLOOR]. */
    fun applySellPressure(price: Double, coins: Long, coin: Coin = Coin.TOBY): Double =
        max(PRICE_FLOOR, price * exp(-coin.tradeImpact * coins))

    /**
     * Credits (before fees) to buy [coins] starting from [price]: the area
     * under the price curve, `price × (e^(k·N) − 1) / k`.
     */
    fun buyGross(price: Double, coins: Long, coin: Coin = Coin.TOBY): Double {
        if (coins <= 0L || price <= 0.0) return 0.0
        val k = coin.tradeImpact
        return price * expm1(k * coins) / k
    }

    /**
     * Credits (before fees) for selling [coins] starting from [price]: the
     * area under the price curve, `price × (1 − e^(−k·N)) / k`. If the sell
     * would push the price below [PRICE_FLOOR], the coins past that point
     * are paid at the floor price, matching [applySellPressure].
     */
    fun sellGross(price: Double, coins: Long, coin: Coin = Coin.TOBY): Double {
        if (coins <= 0L || price <= 0.0) return 0.0
        if (price <= PRICE_FLOOR) return coins * PRICE_FLOOR
        val k = coin.tradeImpact
        val coinsToFloor = ln(price / PRICE_FLOOR) / k
        if (coins <= coinsToFloor) return price * -expm1(-k * coins) / k
        return (price - PRICE_FLOOR) / k + (coins - coinsToFloor) * PRICE_FLOOR
    }

    /**
     * Net credits the seller actually receives for [coins] sold at
     * pre-trade [price]: the same math `EconomyTradeService.sell`
     * applies, exposed so callers that need to size a sell to a
     * target shortfall (Titles' "Buy with TOBY", casino top-up) don't
     * re-derive it.
     *
     * = floor(sellGross) − floor(floor(sellGross) × feeRate)
     */
    fun proceedsForSell(price: Double, coins: Long, feeRate: Double = TRADE_FEE, coin: Coin = Coin.TOBY): Long {
        if (coins <= 0L || price <= 0.0) return 0L
        val gross = kotlin.math.floor(sellGross(price, coins, coin)).toLong()
        val fee = kotlin.math.floor(gross * feeRate).toLong()
        return gross - fee
    }

    /**
     * Smallest coin count whose sell proceeds (after price impact + fee)
     * cover [shortfall]. The naive `ceil(shortfall / price)` undercounts
     * by a coin or two because each coin sold lowers the price for the
     * next and the fee goes to the jackpot pool. We bump iteratively; bounded for
     * safety against pathological `k × N` regimes.
     *
     * Returns the *true* required coin count regardless of what the
     * user actually holds — callers compare against the balance and
     * surface "insufficient coins" themselves.
     */
    fun coinsNeededForShortfall(shortfall: Long, price: Double, feeRate: Double = TRADE_FEE, coin: Coin = Coin.TOBY): Long {
        if (shortfall <= 0L || price <= 0.0) return 0L
        var n = kotlin.math.ceil(shortfall.toDouble() / price).toLong().coerceAtLeast(1L)
        // 16 iterations: empirically the loop converges in 1–2 for sane
        // shortfalls. The cap is just paranoia for adversarial inputs.
        repeat(16) {
            if (proceedsForSell(price, n, feeRate, coin) >= shortfall) return n
            n += 1L
        }
        return n
    }

    /** Box–Muller — Kotlin's stdlib has nextDouble() but no normal sampler. */
    private fun gaussian(random: Random): Double {
        var u1: Double
        do {
            u1 = random.nextDouble()
        } while (u1 <= 0.0)
        val u2 = random.nextDouble()
        return sqrt(-2.0 * ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
    }
}
