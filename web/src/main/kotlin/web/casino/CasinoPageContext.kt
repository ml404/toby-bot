package web.casino

import common.economy.Coin
import database.dto.user.UserDto
import database.service.economy.EconomyTradeService
import database.service.economy.JackpotGame
import database.service.economy.JackpotService
import database.service.economy.TobyCoinMarketService
import database.service.economy.UserCoinHoldingService
import database.service.user.UserService
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Guild
import org.springframework.security.oauth2.core.user.OAuth2User
import org.springframework.stereotype.Component
import org.springframework.ui.Model
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import web.service.EconomyWebService
import web.util.WebGuildAccess
import web.util.displayName

/**
 * Resolves the model attributes every casino-game page needs:
 * `guildId`, `guildName`, `balance`, `tobyCoins`, `marketPrice`,
 * `sellFeeRate`, `jackpotPool`, `jackpotWinPct`, `jackpotStakeAnchor`, `username`.
 * Returns the resolved [Guild] (or `null` when the bot has been
 * kicked from the guild between the auth check and now) so the caller
 * can short-circuit with a flash error.
 *
 * Each per-game page handler used to repeat ~15 lines of `addAttribute`
 * calls; centralising them here means a new common attribute (e.g. a
 * cosmetic theme, an account flag) is one edit instead of five.
 * Game-specific attributes (min/max stake, payout tables, anchors) are
 * still set by the controller after this returns.
 */
@Component
class CasinoPageContext(
    private val userService: UserService,
    private val jackpotService: JackpotService,
    private val marketService: TobyCoinMarketService,
    private val jda: JDA,
    private val holdingService: UserCoinHoldingService,
    private val tradeService: EconomyTradeService,
) {
    fun populate(
        model: Model,
        guildId: Long,
        discordId: Long,
        user: OAuth2User,
        game: JackpotGame? = null,
    ): Guild? {
        val guild = jda.getGuildById(guildId) ?: return null
        val profile = userService.getUserById(discordId, guildId)
        model.addAttribute("guildId", guildId.toString())
        model.addAttribute("guildName", guild.name)
        model.addAttribute("balance", profile?.socialCredit ?: 0L)
        model.addAttribute("tobyCoins", profile?.tobyCoins ?: 0L)
        model.addAttribute("marketPrice", marketService.getMarket(guildId)?.price ?: 0.0)
        // Every coin the player holds (TOBY from the legacy column, the rest
        // from user_coin_holding), as a JSON island the convert panel reads
        // so players can cash any coin into credits without leaving the game.
        model.addAttribute("coinHoldingsJson", coinHoldingsJson(discordId, guildId, profile))
        // The guild's real sell fee, so the "Bet (sell TOBY)" button sizes
        // the sell with the same fee the server will charge.
        model.addAttribute("sellFeeRate", tradeService.sellFeeRate(guildId))
        model.addAttribute("jackpotPool", jackpotService.getPool(guildId))
        model.addAttribute("jackpotWinPct", jackpotService.winProbabilityDisplay(guildId))
        model.addAttribute("jackpotStakeAnchor", jackpotService.stakeAnchor(guildId))
        // Serialised as a JSON array `[{weight, payoutPct}, ...]` for the
        // wheel renderer. Payout fractions become whole-number percents
        // for display; weights are positive ints already.
        model.addAttribute(
            "jackpotWheelSegments",
            jackpotService.wheelSegments(guildId).map { mapOf(
                "weight" to it.weight,
                "payoutPct" to (it.payoutPct * 100.0).toInt(),
            ) }
        )
        // Per-game eligibility — only set when caller declares which game
        // this page is for. Lottery / poker pages share the banner but
        // don't roll for the jackpot themselves, so they leave `game`
        // null and the banner stays in its eligible-by-default form.
        // Two ineligibility paths:
        //   - "structural": the game is globally carved out via
        //     `JackpotGame.eligibleForJackpot=false` (HighLow's case —
        //     honest RTP but win-rate would farm rolls). Wins skip the
        //     jackpot, losses still tribute.
        //   - "rtp": the per-guild `JACKPOT_RTP_MAX_PCT` ceiling gates
        //     this game out. Same player-facing effect, different reason.
        // The structural reason wins when both apply, since it's the
        // stronger (admin can't loosen it via config).
        if (game != null) {
            if (!game.eligibleForJackpot) {
                model.addAttribute("jackpotIneligible", true)
                model.addAttribute("jackpotIneligibleReason", "structural")
            } else if (!jackpotService.isEligibleByRtp(guildId, game)) {
                model.addAttribute("jackpotIneligible", true)
                model.addAttribute("jackpotIneligibleReason", "rtp")
                model.addAttribute("jackpotRtpMax", jackpotService.rtpMaxPct(guildId))
            }
        }
        model.addAttribute("username", user.displayName())
        return guild
    }

    /**
     * Serialises the player's non-empty coin balances to a small JSON
     * array `[{"symbol","name","amount","price"}, ...]`. TOBY's balance
     * comes from `user.toby_coins`; the rest from `user_coin_holding`.
     * Prices are the current per-coin market price (falling back to the
     * coin's initial price if a market hasn't been seeded yet). Built by
     * hand — coin symbols/names are alphanumeric so no escaping is needed.
     */
    private fun coinHoldingsJson(discordId: Long, guildId: Long, profile: UserDto?): String {
        val entries = Coin.entries.mapNotNull { coin ->
            val amount = if (coin == Coin.TOBY) profile?.tobyCoins ?: 0L
                         else holdingService.getAmount(discordId, guildId, coin)
            if (amount <= 0L) return@mapNotNull null
            val price = marketService.getMarket(guildId, coin)?.price ?: coin.initialPrice
            """{"symbol":"${coin.symbol}","name":"${coin.displayName}","amount":$amount,"price":$price,"impact":${coin.tradeImpact}}"""
        }
        return entries.joinToString(prefix = "[", postfix = "]", separator = ",")
    }
}

/**
 * Membership guard + page-context populate + bot-kicked fallback +
 * game-specific rules attributes — the GET-page boilerplate every
 * minigame controller used to copy verbatim. Returns the template
 * name to render or a `redirect:` string when guards fail.
 *
 * Extension (rather than a method on [CasinoPageContext]) so existing
 * tests that mock `populate` directly still work — extension dispatch
 * is static, but the inner `populate` call still routes through the
 * mocked instance.
 */
fun CasinoPageContext.renderMinigamePage(
    user: OAuth2User,
    guildId: Long,
    economyWebService: EconomyWebService,
    model: Model,
    ra: RedirectAttributes,
    template: String,
    lobbyPath: String = "/casino/guilds",
    game: JackpotGame? = null,
    addRulesAttributes: Model.() -> Unit,
): String = WebGuildAccess.requireMemberForPage(
    user, guildId, economyWebService, ra, lobbyPath = lobbyPath
) { discordId ->
    populate(model, guildId, discordId, user, game) ?: run {
        ra.addFlashAttribute("error", "Bot is not in that server.")
        return@requireMemberForPage "redirect:$lobbyPath"
    }
    model.addRulesAttributes()
    template
}
