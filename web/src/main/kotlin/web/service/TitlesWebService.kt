package web.service

import common.leveling.LevelCurve
import common.logging.DiscordLogger
import database.dto.guild.TitleDto
import database.service.economy.EconomyTradeService
import database.service.guild.TitlePurchasePolicy
import database.service.guild.TitleService
import database.service.economy.TobyCoinMarketService
import database.service.user.UserService
import net.dv8tion.jda.api.JDA
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import web.util.GuildMembership

@Service
class TitlesWebService(
    private val jda: JDA,
    private val userService: UserService,
    private val titleService: TitleService,
    private val titleRoleService: TitleRoleService,
    private val introWebService: IntroWebService,
    private val marketService: TobyCoinMarketService,
    private val tradeService: EconomyTradeService,
    private val membership: GuildMembership,
) {
    companion object {
        private val logger = DiscordLogger(TitlesWebService::class.java)
    }

    private fun <T> safely(label: String, default: T, block: () -> T): T =
        runCatching(block)
            .onFailure { logger.warn("Title shop enrichment failed ($label): ${it::class.simpleName}: ${it.message}") }
            .getOrDefault(default)

    fun getMemberGuilds(accessToken: String, discordId: Long): List<TitlesGuildCard> {
        return introWebService.getMutualGuilds(accessToken).mapNotNull { info ->
            val guildId = info.id.toLongOrNull() ?: return@mapNotNull null
            if (!isMember(discordId, guildId)) return@mapNotNull null
            val user = userService.getUserById(discordId, guildId)
            val equippedTitle = safely("equipped title for $discordId@$guildId", null as TitleDto?) {
                user?.activeTitleId?.let { titleService.getById(it) }
            }
            TitlesGuildCard(
                id = info.id,
                name = info.name,
                iconUrl = info.iconUrl,
                balance = user?.socialCredit ?: 0L,
                equippedTitle = equippedTitle?.label
            )
        }.sortedBy { it.name.lowercase() }
    }

    fun isMember(discordId: Long, guildId: Long): Boolean = membership.isMember(discordId, guildId)

    fun getTitlesForGuild(guildId: Long, actorDiscordId: Long): TitleShopView {
        val catalog = safely("title catalog", emptyList()) {
            titleService.listAll()
        }.map { t ->
            TitleShopEntry(
                id = t.id ?: 0,
                label = t.label,
                cost = t.cost,
                description = t.description,
                colorHex = t.colorHex,
                requiredLevel = t.requiredLevel
            )
        }
        val ownedIds: Set<Long> = safely("owned titles", emptyList()) {
            titleService.listOwned(actorDiscordId)
        }.mapTo(HashSet()) { it.titleId }
        val actorDto = userService.getUserById(actorDiscordId, guildId)
        val equippedId = actorDto?.activeTitleId
        val balance = actorDto?.socialCredit ?: 0L
        val tobyCoins = actorDto?.tobyCoins ?: 0L
        val actorLevel = LevelCurve.levelForXp(actorDto?.xp ?: 0L)
        val marketPrice = safely("market price for $guildId", 0.0) {
            marketService.getMarket(guildId)?.price ?: 0.0
        }
        // Credits the player could raise by liquidating every coin they hold
        // — drives the "Buy with coins" button gating across all coins.
        val liquidationCapacity = safely("liquidation capacity for $actorDiscordId@$guildId", 0L) {
            tradeService.liquidationCapacity(actorDiscordId, guildId)
        }
        return TitleShopView(
            catalog = catalog,
            ownedTitleIds = ownedIds,
            equippedTitleId = equippedId,
            balance = balance,
            tobyCoins = tobyCoins,
            marketPrice = marketPrice,
            liquidationCapacity = liquidationCapacity,
            actorLevel = actorLevel
        )
    }

    fun buyTitle(actorDiscordId: Long, guildId: Long, titleId: Long): String? {
        if (jda.getGuildById(guildId) == null) return "Bot is not in that server."
        val title = titleService.getById(titleId) ?: return "Title not found."
        val actor = userService.getUserById(actorDiscordId, guildId) ?: return "You don't have a profile in that server yet."
        if (titleService.owns(actorDiscordId, titleId)) return "You already own this title."
        when (val gate = TitlePurchasePolicy.check(title, actor.xp)) {
            is TitlePurchasePolicy.Result.LevelLocked ->
                return "Requires Level ${gate.required} to buy this title — you are Level ${gate.actor}."
            TitlePurchasePolicy.Result.Ok -> Unit
        }
        val balance = actor.socialCredit ?: 0L
        if (balance < title.cost) return "Not enough credits. You need ${title.cost}, you have $balance."
        actor.socialCredit = balance - title.cost
        userService.updateUser(actor)
        titleService.recordPurchase(actorDiscordId, titleId)
        return null
    }

    /**
     * One-click purchase that tops up the credit shortfall by selling TobyCoins
     * at the live market price. Runs in a single transaction so either the user
     * both sells TOBY and owns the title, or neither happens.
     */
    @Transactional
    fun buyTitleWithTobyCoin(actorDiscordId: Long, guildId: Long, titleId: Long): BuyWithTobyOutcome {
        if (jda.getGuildById(guildId) == null) {
            return BuyWithTobyOutcome.Error("Bot is not in that server.")
        }
        val title = titleService.getById(titleId) ?: return BuyWithTobyOutcome.Error("Title not found.")

        // Lock the user row first — same order as EconomyTradeService to avoid deadlock.
        val actor = userService.getUserByIdForUpdate(actorDiscordId, guildId)
            ?: return BuyWithTobyOutcome.Error("You don't have a profile in that server yet.")

        // Re-check ownership INSIDE the lock. Two concurrent callers can both
        // pre-check `owns=false`; if the check lived before the lock, the loser
        // would proceed past the gate and trip user_owned_title's PK on insert.
        // Inside the lock the loser observes the winner's commit and returns
        // AlreadyOwns cleanly.
        if (titleService.owns(actorDiscordId, titleId)) {
            return BuyWithTobyOutcome.AlreadyOwns
        }
        // Level gate runs INSIDE the lock too, so the level read is consistent
        // with the same transaction's XP snapshot — and we bail before touching
        // the market or selling any TOBY.
        when (val gate = TitlePurchasePolicy.check(title, actor.xp)) {
            is TitlePurchasePolicy.Result.LevelLocked ->
                return BuyWithTobyOutcome.LevelLocked(required = gate.required, actor = gate.actor)
            TitlePurchasePolicy.Result.Ok -> Unit
        }
        val currentCredits = actor.socialCredit ?: 0L
        val shortfall = (title.cost - currentCredits).coerceAtLeast(0L)

        var soldCoins = 0L
        var priceAfterSell = marketService.getMarket(guildId)?.price ?: 0.0
        if (shortfall > 0L) {
            // Liquidate across ALL the player's coins (TOBY first), the same
            // path the casino auto top-up uses — so MOON/RUFF/TOBL can fund a
            // title too. sellToCover handles price impact + the jackpot fee and
            // sells nothing if it can't reach the shortfall.
            val result = tradeService.sellToCover(
                actorDiscordId, guildId, shortfall, tradeService.sellFeeRate(guildId)
            )
            if (!result.covered) {
                return if (result.capacity <= 0L) {
                    BuyWithTobyOutcome.Error("No market yet for this server — try a Discord trade first.")
                } else {
                    // needed/have are CREDITS now: the shortfall vs. the most
                    // the player's whole portfolio could raise.
                    BuyWithTobyOutcome.InsufficientCoins(needed = shortfall, have = result.capacity)
                }
            }
            soldCoins = result.tobyCoinsSold
            result.tobyNewPrice?.let { priceAfterSell = it }
        }

        // Re-read under the same transaction; persistence context returns the
        // already-mutated managed entity after the nested sell.
        val refreshed = userService.getUserByIdForUpdate(actorDiscordId, guildId)
            ?: return BuyWithTobyOutcome.Error("User vanished mid-transaction.")
        refreshed.socialCredit = (refreshed.socialCredit ?: 0L) - title.cost
        userService.updateUser(refreshed)
        titleService.recordPurchase(actorDiscordId, titleId)

        return BuyWithTobyOutcome.Ok(
            soldTobyCoins = soldCoins,
            newCoins = refreshed.tobyCoins,
            newCredits = refreshed.socialCredit ?: 0L,
            newPrice = priceAfterSell
        )
    }

    fun equipTitle(actorDiscordId: Long, guildId: Long, titleId: Long): String? {
        val guild = jda.getGuildById(guildId) ?: return "Bot is not in that server."
        val member = guild.getMemberById(actorDiscordId) ?: return "You are not a member of that server."
        val actor = userService.getUserById(actorDiscordId, guildId) ?: return "No profile in that server."
        val title = titleService.getById(titleId) ?: return "Title not found."
        if (!titleService.owns(actorDiscordId, titleId)) return "You don't own this title."
        val ownedIds = titleService.listOwned(actorDiscordId).map { it.titleId }.toSet()
        return when (val r = titleRoleService.equip(guild, member, title, ownedIds)) {
            is TitleRoleResult.Ok -> {
                actor.activeTitleId = titleId
                userService.updateUser(actor)
                null
            }
            is TitleRoleResult.Error -> r.message
        }
    }

    fun unequipTitle(actorDiscordId: Long, guildId: Long): String? {
        val guild = jda.getGuildById(guildId) ?: return "Bot is not in that server."
        val member = guild.getMemberById(actorDiscordId) ?: return "You are not a member of that server."
        val actor = userService.getUserById(actorDiscordId, guildId) ?: return "No profile in that server."
        val ownedIds = titleService.listOwned(actorDiscordId).map { it.titleId }.toSet()
        return when (val r = titleRoleService.unequip(guild, member, ownedIds)) {
            is TitleRoleResult.Ok -> {
                actor.activeTitleId = null
                userService.updateUser(actor)
                null
            }
            is TitleRoleResult.Error -> r.message
        }
    }
}

data class TitlesGuildCard(
    val id: String,
    val name: String,
    val iconUrl: String?,
    val balance: Long,
    val equippedTitle: String?
)

data class TitleShopEntry(
    val id: Long,
    val label: String,
    val cost: Long,
    val description: String?,
    val colorHex: String?,
    val requiredLevel: Int = 0
)

data class TitleShopView(
    val catalog: List<TitleShopEntry>,
    val ownedTitleIds: Set<Long>,
    val equippedTitleId: Long?,
    val balance: Long,
    val tobyCoins: Long = 0L,
    val marketPrice: Double = 0.0,
    /** Credits the player could raise by selling every coin they hold. */
    val liquidationCapacity: Long = 0L,
    val actorLevel: Int = 0
)

sealed interface BuyWithTobyOutcome {
    data class Ok(
        val soldTobyCoins: Long,
        val newCoins: Long,
        val newCredits: Long,
        val newPrice: Double
    ) : BuyWithTobyOutcome

    data class InsufficientCoins(val needed: Long, val have: Long) : BuyWithTobyOutcome
    data object AlreadyOwns : BuyWithTobyOutcome
    data class LevelLocked(val required: Int, val actor: Int) : BuyWithTobyOutcome
    data class Error(val message: String) : BuyWithTobyOutcome
}
