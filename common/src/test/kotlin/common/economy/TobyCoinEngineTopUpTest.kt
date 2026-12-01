package common.economy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pure-math tests for the sell-to-cover-shortfall helper used by
 * [web.service.TitlesWebService] and [database.service.casino.CasinoTopUpHelper].
 * Pinned to the same sale arithmetic [database.service.economy.EconomyTradeService]
 * applies — drift between the two would mean the chosen N would land
 * a few credits short of the shortfall after the fee + price impact land,
 * which is exactly what these helpers are written to prevent.
 */
class TobyCoinEngineTopUpTest {

    @Test
    fun `proceedsForSell matches the trade engine math`() {
        // Reference values: P=2.5, N=205, k=0.0001. gross = floor(2.5 ×
        // (1 − e^(−0.0205)) / 0.0001) = floor(507.28) = 507. fee = floor(5.07) = 5.
        assertEquals(502L, TobyCoinEngine.proceedsForSell(2.5, 205))
    }

    @Test
    fun `proceedsForSell is zero when coins is non-positive`() {
        assertEquals(0L, TobyCoinEngine.proceedsForSell(2.5, 0))
        assertEquals(0L, TobyCoinEngine.proceedsForSell(2.5, -10))
    }

    @Test
    fun `proceedsForSell is zero when price is zero`() {
        assertEquals(0L, TobyCoinEngine.proceedsForSell(0.0, 100))
    }

    @Test
    fun `coinsNeededForShortfall covers cleanly when ceil already works`() {
        // Tiny shortfall, large price — no price-impact / fee bump needed.
        assertEquals(1L, TobyCoinEngine.coinsNeededForShortfall(50L, 100.0))
    }

    @Test
    fun `coinsNeededForShortfall bumps for fee + price impact`() {
        // Reference: shortfall=500, P=2.5. ceil=200 nets 491; bumps to 205.
        assertEquals(205L, TobyCoinEngine.coinsNeededForShortfall(500L, 2.5))
    }

    @Test
    fun `coinsNeededForShortfall returns the true required N regardless of caller balance`() {
        // The engine helper doesn't peek at the user — caller compares
        // against their balance and surfaces "insufficient coins".
        val needed = TobyCoinEngine.coinsNeededForShortfall(1_000L, 1.0)
        assertTrue(needed >= 1_000L, "1000-credit shortfall at price=1 needs at least 1000 coins (was $needed)")
    }

    @Test
    fun `coinsNeededForShortfall is zero on a zero shortfall`() {
        assertEquals(0L, TobyCoinEngine.coinsNeededForShortfall(0L, 100.0))
    }

    @Test
    fun `proceedsForSell honours an admin-overridden fee rate`() {
        // P=2.5, N=205, default 1% fee → 502 (covered above).
        // With a 5% override: gross still 507, fee = floor(507 * 0.05) = 25,
        // proceeds = 482.
        assertEquals(482L, TobyCoinEngine.proceedsForSell(2.5, 205, feeRate = 0.05))
    }

    @Test
    fun `coinsNeededForShortfall bumps further when fee rate is higher`() {
        // Same shortfall as the 1% test (500 credits, P=2.5) but at 5% fee
        // — the helper must size up beyond 205 to cover the extra fee load.
        val needed = TobyCoinEngine.coinsNeededForShortfall(500L, 2.5, feeRate = 0.05)
        assertTrue(needed > 205L, "5% fee should require more coins than the 1% baseline of 205 (was $needed)")
        assertTrue(
            TobyCoinEngine.proceedsForSell(2.5, needed, feeRate = 0.05) >= 500L,
            "chosen N must actually cover the shortfall under the elevated fee"
        )
    }
}
