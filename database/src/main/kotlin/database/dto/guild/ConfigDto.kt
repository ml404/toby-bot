package database.dto.guild

import jakarta.persistence.*
import org.springframework.transaction.annotation.Transactional
import java.io.Serializable

@NamedQueries(
    NamedQuery(name = "ConfigDto.getAll", query = "select a from ConfigDto as a"),
    NamedQuery(name = "ConfigDto.getGuildAll", query = "select a from ConfigDto as a WHERE a.guildId = :guildId "),
    NamedQuery(
        name = "ConfigDto.getValue",
        query = "select a from ConfigDto as a WHERE a.name = :name AND (a.guildId = :guildId OR a.guildId = 'all')"
    )
)
@Entity
@Table(name = "config", schema = "public")
@Transactional
class ConfigDto(
    @Id
    @Column(name = "name")
    var name: String? = null,

    @Column(name = "\"value\"")
    var value: String? = null,

    @Id
    @Column(name = "guild_id")
    var guildId: String? = null
) : Serializable {

    enum class Configurations(val configValue: String) {
        INTRO_VOLUME("DEFAULT_INTRO_VOLUME"),

        // Server-wide intro switch. Boolean ("true"/"false"); opt-out, so a
        // guild with no row keeps playing intros exactly as before. "false"
        // suppresses both playback on join and the "you don't have an intro
        // yet" nudge — a server that doesn't want the feature shouldn't be
        // recruiting people into it.
        INTROS_ENABLED("INTROS_ENABLED"),

        // Voice channels exempt from intros, as a CSV of channel ids. For the
        // "study" / "meeting" / on-call channel where an intro is an
        // interruption rather than a greeting. Unparseable entries are
        // ignored rather than failing the whole list.
        INTRO_EXCLUDED_CHANNELS("INTRO_EXCLUDED_CHANNELS"),

        // Loudness normalisation. Boolean ("true"/"false"); opt-out. When on,
        // each intro's measured level (music_files.measured_rms, sampled on
        // first play) corrects its volume so two intros set to the same
        // number sound equally loud. Correction is clamped to 0.5x-2x, so
        // turning this off changes at most a factor of two either way.
        INTRO_NORMALISE_VOLUME("INTRO_NORMALISE_VOLUME"),

        // Longest an intro may play for, in whole seconds. Bounded by
        // common.intro.IntroClip.DURATION_SECONDS_RANGE; unset or invalid
        // means IntroClip.DEFAULT_DURATION_SECONDS. Checked when an intro
        // is set or edited, so lowering it doesn't retro-trim saved intros.
        INTRO_MAX_DURATION_SECONDS("INTRO_MAX_DURATION_SECONDS"),

        VOLUME("DEFAULT_VOLUME"),
        MOVE("DEFAULT_MOVE_CHANNEL"),
        DELETE_DELAY("DELETE_MESSAGE_DELAY"),
        // Inline [[card]] Magic lookups. Opt-out: enabled unless explicitly
        // set to "false" for the guild.
        CARD_MENTIONS("CARD_MENTIONS"),
        // Currency the /mtgcube preview's "cube value" total is reported in.
        // One of "usd", "eur" or "tix" (see common.mtg.MtgCurrency). Defaults
        // to USD when unset or unrecognised.
        CUBE_CURRENCY("CUBE_CURRENCY"),
        LEADERBOARD_CHANNEL("LEADERBOARD_CHANNEL"),
        // Per-guild UTC hour (0-23) at which MonthlyLeaderboardJob posts the
        // monthly leaderboard on the 1st of the month. Defaults to 12 (noon
        // UTC) when unset or invalid. The job runs hourly on the 1st and only
        // acts on a guild when the current UTC hour matches this value.
        MONTHLY_LEADERBOARD_HOUR("MONTHLY_LEADERBOARD_HOUR"),
        ACTIVITY_TRACKING("ACTIVITY_TRACKING"),
        ACTIVITY_TRACKING_NOTIFIED("ACTIVITY_TRACKING_NOTIFIED"),
        // Whole-number percentage (0-50) of every lost casino stake that
        // routes into the per-guild jackpot pool. Defaults to 10 if unset.
        JACKPOT_LOSS_TRIBUTE_PCT("JACKPOT_LOSS_TRIBUTE_PCT"),

        // Decimal percentage (0-50, decimals allowed e.g. 0.5) chance
        // that any casino-game win triggers the jackpot payout. Defaults
        // to 1 if unset. 0 disables jackpot wins entirely.
        JACKPOT_WIN_PCT("JACKPOT_WIN_PCT"),

        // Decimal percentage (0-25, decimals allowed e.g. 0.5) skimmed
        // off every Toby Coin BUY into the per-guild jackpot pool.
        // Defaults to 1 if unset.
        TRADE_BUY_FEE_PCT("TRADE_BUY_FEE_PCT"),

        // Decimal percentage (0-25, decimals allowed e.g. 0.5) skimmed
        // off every Toby Coin SELL into the per-guild jackpot pool.
        // Defaults to 1 if unset.
        TRADE_SELL_FEE_PCT("TRADE_SELL_FEE_PCT"),

        // Whole-number percentage (0-20) of every settled poker pot that
        // routes into the per-guild jackpot pool. Defaults to 5 if unset.
        POKER_RAKE_PCT("POKER_RAKE_PCT"),

        // v2 (PR #v2-2): per-guild poker table parameters. All defaults
        // come from `PokerService.companion` constants if unset; admins
        // can tune the limits via /setconfig (Discord) or the
        // /moderation web tab. Each table snapshots these values at
        // creation time so a mid-hand admin tweak doesn't break
        // invariants for the in-flight game.
        POKER_SMALL_BLIND("POKER_SMALL_BLIND"),
        POKER_BIG_BLIND("POKER_BIG_BLIND"),
        POKER_SMALL_BET("POKER_SMALL_BET"),
        POKER_BIG_BET("POKER_BIG_BET"),
        POKER_MIN_BUY_IN("POKER_MIN_BUY_IN"),
        POKER_MAX_BUY_IN("POKER_MAX_BUY_IN"),
        // 2-9 (Texas Hold'em practical max). Smaller values just cap a
        // table early; existing seats are not evicted on shrink.
        POKER_MAX_SEATS("POKER_MAX_SEATS"),
        // Per-actor decision deadline in seconds. 0 disables the clock
        // entirely; otherwise the table registry auto-folds whoever is
        // up if they don't act in time. Default 30s when unset.
        POKER_SHOT_CLOCK_SECONDS("POKER_SHOT_CLOCK_SECONDS"),

        // Per-guild blackjack table parameters. All defaults come from
        // `Blackjack.companion` constants if unset. Each table snapshots
        // these values at creation time so a mid-hand admin tweak doesn't
        // break invariants for the in-flight hand.
        // Whole-number percentage (0-20) of the multi-table losers' pool
        // routed to the jackpot pool. Default 5 if unset.
        BLACKJACK_RAKE_PCT("BLACKJACK_RAKE_PCT"),
        // Min/max ante per multi hand (also bounds for /blackjack solo
        // stakes). Defaults to 10 / 500.
        BLACKJACK_MIN_ANTE("BLACKJACK_MIN_ANTE"),
        BLACKJACK_MAX_ANTE("BLACKJACK_MAX_ANTE"),
        // 2-7 seats per multi table. Default 5.
        BLACKJACK_MAX_SEATS("BLACKJACK_MAX_SEATS"),
        // Per-actor shot clock for multi tables. Default 30s; 0 disables.
        BLACKJACK_SHOT_CLOCK_SECONDS("BLACKJACK_SHOT_CLOCK_SECONDS"),
        // "true" = dealer hits soft 17 (H17, slightly worse for player).
        // Anything else = stands on all 17 (S17, default).
        BLACKJACK_DEALER_HITS_SOFT_17("BLACKJACK_DEALER_HITS_SOFT_17"),
        // Natural-blackjack payout numerator/denominator. Defaults to
        // 3/2 (i.e. classic 3:2 payout). Set to 6/5 for a stingier room
        // (typical Vegas low-limit table). Total payout multiplier =
        // 1 + (num/den), e.g. 3:2 → 2.5×, 6:5 → 2.2×.
        BLACKJACK_BJ_PAYOUT_NUM("BLACKJACK_BJ_PAYOUT_NUM"),
        BLACKJACK_BJ_PAYOUT_DEN("BLACKJACK_BJ_PAYOUT_DEN"),

        // Whole-number social credits granted to every known user in the
        // guild once per UTC day, regardless of voice activity. 0 (or unset)
        // disables UBI. Bypasses DAILY_CREDIT_CAP — the whole point is to
        // let non-voice users participate in casino/coin features.
        UBI_DAILY_AMOUNT("UBI_DAILY_AMOUNT"),

        // Per-guild override of the social-credit daily cap that applies to
        // voice, command, intro, and UI-trade earnings. Falls back to 90
        // (SocialCreditAwardService.DEFAULT_DAILY_CAP) when unset or invalid.
        DAILY_CREDIT_CAP("DAILY_CREDIT_CAP"),

        // Per-guild override of the daily XP cap. Falls back to 1000
        // (XpAwardService.DEFAULT_DAILY_XP_CAP) when unset or invalid.
        DAILY_XP_CAP("DAILY_XP_CAP"),

        // Whole-number bonus added to DAILY_CREDIT_CAP per level the user
        // has reached. Default 10. Set to 0 to disable the leveling perk
        // for the social-credit daily cap entirely.
        DAILY_CAP_PER_LEVEL_BONUS("DAILY_CAP_PER_LEVEL_BONUS"),

        // Whole-number bonus added to UBI_DAILY_AMOUNT per level the user
        // has reached. Default 5. Set to 0 to disable the leveling perk
        // for UBI entirely.
        UBI_PER_LEVEL_BONUS("UBI_PER_LEVEL_BONUS"),

        // Per-guild UTC hour (0-23) at which UniversalBasicIncomeJob grants
        // the daily UBI. Defaults to 0 (midnight UTC) when unset or invalid.
        // The job runs hourly and only grants for a guild when the current
        // UTC hour matches; the per-user ubi_daily ledger (keyed by UTC date)
        // keeps it once-per-day regardless of hour.
        UBI_DAILY_HOUR("UBI_DAILY_HOUR"),

        // Optional Discord text-channel id where level-up announcements
        // post. When unset (default), announcements post in the channel
        // where the level-up was earned (message/command channel), or fall
        // back to the system channel for voice-triggered level-ups.
        LEVEL_UP_CHANNEL("LEVEL_UP_CHANNEL"),

        // Per-game min/max stake bounds. Defaults come from each game's
        // companion-object MIN_STAKE/MAX_STAKE constants when unset, so
        // guilds that never touch these keys see today's behaviour.
        // No upper ceiling — admins can raise max arbitrarily; jackpot
        // probability scaling is anchored to JACKPOT_STAKE_ANCHOR rather
        // than per-game maxStake so it stays sensible at any cap.
        DICE_MIN_STAKE("DICE_MIN_STAKE"),
        DICE_MAX_STAKE("DICE_MAX_STAKE"),
        COINFLIP_MIN_STAKE("COINFLIP_MIN_STAKE"),
        COINFLIP_MAX_STAKE("COINFLIP_MAX_STAKE"),
        SLOTS_MIN_STAKE("SLOTS_MIN_STAKE"),
        SLOTS_MAX_STAKE("SLOTS_MAX_STAKE"),
        HIGHLOW_MIN_STAKE("HIGHLOW_MIN_STAKE"),
        HIGHLOW_MAX_STAKE("HIGHLOW_MAX_STAKE"),
        BACCARAT_MIN_STAKE("BACCARAT_MIN_STAKE"),
        BACCARAT_MAX_STAKE("BACCARAT_MAX_STAKE"),
        KENO_MIN_STAKE("KENO_MIN_STAKE"),
        KENO_MAX_STAKE("KENO_MAX_STAKE"),
        SCRATCH_MIN_STAKE("SCRATCH_MIN_STAKE"),
        SCRATCH_MAX_STAKE("SCRATCH_MAX_STAKE"),
        ROULETTE_MIN_STAKE("ROULETTE_MIN_STAKE"),
        ROULETTE_MAX_STAKE("ROULETTE_MAX_STAKE"),
        PLINKO_MIN_STAKE("PLINKO_MIN_STAKE"),
        PLINKO_MAX_STAKE("PLINKO_MAX_STAKE"),
        HORSE_RACING_MIN_STAKE("HORSE_RACING_MIN_STAKE"),
        HORSE_RACING_MAX_STAKE("HORSE_RACING_MAX_STAKE"),
        WHEEL_OF_FORTUNE_MIN_STAKE("WHEEL_OF_FORTUNE_MIN_STAKE"),
        WHEEL_OF_FORTUNE_MAX_STAKE("WHEEL_OF_FORTUNE_MAX_STAKE"),
        // Solo blackjack reuses the existing BLACKJACK_MIN_ANTE /
        // BLACKJACK_MAX_ANTE keys — solo and multi share a single
        // configurable stake range.
        HOLDEM_MIN_STAKE("HOLDEM_MIN_STAKE"),
        HOLDEM_MAX_STAKE("HOLDEM_MAX_STAKE"),
        DUEL_MIN_STAKE("DUEL_MIN_STAKE"),
        DUEL_MAX_STAKE("DUEL_MAX_STAKE"),
        // Per-guild stake bounds for `/rps` (Rock-Paper-Scissors).
        // Minimum may be 0 — RPS is the only wager game that supports
        // free play out of the box, so admins can leave it accessible
        // to members with zero credit. Defaults to 0-500.
        RPS_MIN_STAKE("RPS_MIN_STAKE"),
        RPS_MAX_STAKE("RPS_MAX_STAKE"),
        // Per-guild stake bounds for `/tictactoe`. Same shape as RPS —
        // 0 minimum is allowed (free-play matches still grant XP).
        // Defaults to 0-500.
        TICTACTOE_MIN_STAKE("TICTACTOE_MIN_STAKE"),
        TICTACTOE_MAX_STAKE("TICTACTOE_MAX_STAKE"),
        // Per-guild stake bounds for `/connect4`. Same shape as the
        // other two PvP mini-games. Defaults to 0-500.
        CONNECT4_MIN_STAKE("CONNECT4_MIN_STAKE"),
        CONNECT4_MAX_STAKE("CONNECT4_MAX_STAKE"),

        // Reference stake size for jackpot probability scaling. Bets at
        // or above this anchor roll at the full JACKPOT_WIN_PCT base
        // probability; smaller bets scale linearly as stake/anchor.
        // Decoupled from per-game max stake so admins can raise max
        // freely without shrinking jackpot odds. Default 500.
        JACKPOT_STAKE_ANCHOR("JACKPOT_STAKE_ANCHOR"),

        // CSV defining the per-guild jackpot payout wheel —
        // "weight:pct,weight:pct,...". Weights are relative positive
        // integers (frequency of the segment being landed on), payout
        // pcts are whole-number percent of the pool (1-100) paid when
        // the segment is picked. Default `80:1,10:5,5:10,4:20,1:50`
        // gives 80% of jackpot wins a 1% slice and 1% a 50% slice —
        // EV ~3.1% per win. Setting a single segment (e.g. `1:30`)
        // expresses the historic "flat fixed-pct" payout.
        JACKPOT_WHEEL_SEGMENTS("JACKPOT_WHEEL_SEGMENTS"),

        // Whole-number days a prior jackpot winner is ineligible for
        // another payout. 0 (default) disables the cooldown; recommended
        // value 14. Applies to both casino-roll wins and lottery draw
        // wins so the same player can't sweep both within the window.
        JACKPOT_WINNER_COOLDOWN_DAYS("JACKPOT_WINNER_COOLDOWN_DAYS"),

        // Whole-number trailing-day window over which the jackpot
        // eligibility check counts the user's distinct activity days.
        // 0 (default) disables the gate (every user is eligible);
        // recommended 7. Activity is sourced from voice_credit_daily —
        // any day with credit-cap-eligible earnings counts.
        JACKPOT_ACTIVITY_WINDOW_DAYS("JACKPOT_ACTIVITY_WINDOW_DAYS"),

        // Whole-number minimum count of distinct activity days within
        // JACKPOT_ACTIVITY_WINDOW_DAYS required for the user to be
        // jackpot-eligible. Defaults to 1; recommended 3 paired with a
        // 7-day window. Ignored when the window is 0.
        JACKPOT_ACTIVITY_MIN_DAYS("JACKPOT_ACTIVITY_MIN_DAYS"),

        // Whole-number ceiling (0-100) on a game's canonical RTP for it
        // to roll for the jackpot. 0 (default) disables the gate so every
        // game stays eligible (pre-PR behaviour). Recommended 95: blocks
        // Coinflip (1.0), Blackjack (~0.99), Baccarat (~0.99), Roulette
        // (0.973) — games that already pay back ~all stake on their own
        // — while keeping Slots, Scratch, Dice, Keno, and HighLow
        // eligible. The intent is "high-RTP games don't *also* need a
        // jackpot sweetener; jackpots compensate for house edge." A
        // failed gate looks identical to a missed roll: no payout, pool
        // keeps growing, no exception surfaced.
        JACKPOT_RTP_MAX_PCT("JACKPOT_RTP_MAX_PCT"),

        // Whole-number percentage (0-50) — ceiling on the dynamic house
        // edge applied to web casino bets that match an autoclicker
        // signature (same screen pixel ± 2px clicked repeatedly with no
        // intervening mouse motion). Each consecutive bot-like click
        // adds ~2.5 pp to the edge; the cap saturates near streak 12 at
        // the default 30. Set to 0 to disable the gate for that game.
        // Discord call paths are unaffected — the gate only applies
        // when the frontend supplies click coords.
        //
        // Per game so admins can tune sensitivity differently across
        // games with different baseline RTPs.
        COINFLIP_BOT_EDGE_MAX_PCT("COINFLIP_BOT_EDGE_MAX_PCT"),
        DICE_BOT_EDGE_MAX_PCT("DICE_BOT_EDGE_MAX_PCT"),
        SLOTS_BOT_EDGE_MAX_PCT("SLOTS_BOT_EDGE_MAX_PCT"),
        PLINKO_BOT_EDGE_MAX_PCT("PLINKO_BOT_EDGE_MAX_PCT"),
        WHEEL_OF_FORTUNE_BOT_EDGE_MAX_PCT("WHEEL_OF_FORTUNE_BOT_EDGE_MAX_PCT"),

        // Per-guild text-channel ID where anti-autoclicker session embeds
        // are posted: one message per suspicion session, edited in place
        // as forced-loss substitutions accumulate, finalised when the
        // streak resets. Stored as a stringified Long. Falls back to the
        // guild's system channel when unset, unparseable, or the bot has
        // no permission on the configured channel.
        CASINO_MODLOG_CHANNEL_ID("CASINO_MODLOG_CHANNEL_ID"),

        // Daily match-numbers lottery (Pick 5 of 1-49) auto-draw toggle.
        // Boolean ("true"/"false"); defaults to "false" so guilds opt in.
        // When enabled, LotteryDailyJob runs at 00:00 UTC: closes the
        // previous day's draw if any, opens a fresh one seeded from the
        // jackpot pool. Doubles as a credit sink — a slice of every
        // ticket sale routes back to the jackpot.
        LOTTERY_DAILY_ENABLED("LOTTERY_DAILY_ENABLED"),

        // Per-guild UTC hour (0-23) at which LotteryDailyJob rolls the daily
        // cycle (closes the previous draw, opens a fresh one). Defaults to 0
        // (midnight UTC) when unset or invalid. The job runs hourly and only
        // rolls for a guild when the current UTC hour matches; the per-guild
        // lottery_daily ledger (keyed by UTC date) keeps it once-per-day. A
        // later hour simply delays the daily open/close to that hour.
        LOTTERY_DAILY_HOUR("LOTTERY_DAILY_HOUR"),

        // Whole-number credits charged per match-numbers ticket. Default
        // 50. Range 1-1_000_000. Tickets debit `count × ticket_price`
        // from the buyer at submission time.
        LOTTERY_DAILY_TICKET_PRICE("LOTTERY_DAILY_TICKET_PRICE"),

        // Whole-number percentage (1-100) of the live jackpot pool that
        // seeds each day's prize pool at open. Default 5. Lower = slower
        // drain; higher = aggressive drain. Combined with ticket
        // revenue, this is the prize budget for that day's draw.
        LOTTERY_DAILY_SEED_PCT("LOTTERY_DAILY_SEED_PCT"),

        // Whole-number percentage (0-100) of every match-numbers ticket
        // sale routed to the per-guild jackpot pool; the remainder feeds
        // the day's prize pool. Default 30. The 30/70 split makes the
        // daily lottery a credit sink while keeping engagement-driven
        // prize growth healthy.
        LOTTERY_DAILY_REVENUE_JACKPOT_PCT("LOTTERY_DAILY_REVENUE_JACKPOT_PCT"),

        // Which game mode the daily auto-draw uses. Two values:
        //   "NUMBER_MATCH" — Pick 5 of 1-49 lotto-style. Best for
        //                    high-engagement servers (≥30 tickets/day);
        //                    relies on tier hit-rates to drain the pool.
        //   "WEIGHTED"     — Top-3 weighted draw (50/30/20). Best for
        //                    low-engagement servers (<30 tickets/day);
        //                    every draw guarantees a winner, predictable
        //                    drain regardless of ticket volume.
        // Defaults to "NUMBER_MATCH" so existing guilds aren't disrupted.
        LOTTERY_DAILY_MODE("LOTTERY_DAILY_MODE"),

        // Whole-number minimum *distinct* buyers required for the daily
        // draw to actually pay out. Below this count, the draw cancels:
        // every buyer is refunded and the seed returns to the jackpot
        // pool. Default 2 — prevents a single user sweeping the seeded
        // pool when they're the only one who engaged. Range [1, 50];
        // 1 disables the safeguard (matches pre-PR behaviour).
        LOTTERY_DAILY_MIN_BUYERS("LOTTERY_DAILY_MIN_BUYERS"),

        // Discord text-channel id where the daily lottery announcer
        // posts the close+open summary (and pings winners). Optional —
        // when blank/unset the announcer falls back to LEADERBOARD_CHANNEL,
        // then the guild's system channel. Resolution mirrors the
        // monthly leaderboard job's pattern.
        LOTTERY_CHANNEL("LOTTERY_CHANNEL"),

        // Wide-ping mode for the daily lottery announcement. One of
        // "OFF" (no wide ping — winners still pinged), "HERE" (@here —
        // online members only), or "EVERYONE" (@everyone — all members).
        // Defaults to "EVERYONE" so a fresh-install guild gets the most
        // visible nudge to buy tickets; admins can dial it down per-server.
        LOTTERY_PING_MODE("LOTTERY_PING_MODE"),

        // Bulk-buy bonus tiers for TICKET_WEIGHTED lotteries. Each tier
        // is a (buy threshold, bonus tickets) pair: a single
        // /lottery buy N call that hits the highest matching `BUY`
        // grants `BONUS` free tickets credited to the user's
        // bonus_tickets total. Splitting the same N across multiple
        // smaller buys earns nothing — that's the anti-strategy hook.
        // All zero by default → feature disabled. A tier with BUY=0 is
        // ignored. Configurable per-guild via the web moderation page.
        LOTTERY_BULK_TIER1_BUY("LOTTERY_BULK_TIER1_BUY"),
        LOTTERY_BULK_TIER1_BONUS("LOTTERY_BULK_TIER1_BONUS"),
        LOTTERY_BULK_TIER2_BUY("LOTTERY_BULK_TIER2_BUY"),
        LOTTERY_BULK_TIER2_BONUS("LOTTERY_BULK_TIER2_BONUS"),
        LOTTERY_BULK_TIER3_BUY("LOTTERY_BULK_TIER3_BUY"),
        LOTTERY_BULK_TIER3_BONUS("LOTTERY_BULK_TIER3_BONUS"),

        // Volume-multiplier tiers for TICKET_WEIGHTED lotteries. Each
        // tier is a (total-tickets threshold, multiplier in basis
        // points) pair: at draw time, a user holding >= `TOTAL` tickets
        // has every one of their tickets weighted by `BP/10000`
        // (10000 = 1×, 12500 = 1.25×, etc). Bonus tickets and
        // multiplier stack. All zero by default. BP is clamped to
        // [10000, 50000] (1× to 5×) so a typo can't catastrophise.
        LOTTERY_MULT_TIER1_TOTAL("LOTTERY_MULT_TIER1_TOTAL"),
        LOTTERY_MULT_TIER1_BP("LOTTERY_MULT_TIER1_BP"),
        LOTTERY_MULT_TIER2_TOTAL("LOTTERY_MULT_TIER2_TOTAL"),
        LOTTERY_MULT_TIER2_BP("LOTTERY_MULT_TIER2_BP"),
        LOTTERY_MULT_TIER3_TOTAL("LOTTERY_MULT_TIER3_TOTAL"),
        LOTTERY_MULT_TIER3_BP("LOTTERY_MULT_TIER3_BP"),

        // Pool-growth milestone tiers for TICKET_WEIGHTED lotteries.
        // Each tier is a (guild-wide ticket-count threshold, % of the
        // current jackpot pool to absorb) pair. When the lottery's
        // running ticket count crosses a threshold for the first time
        // (recorded in milestones_fired), that % of the jackpot is
        // pulled into the lottery pool. Builds shared FOMO. All zero
        // by default. PCT is clamped to [0, 50] so a single milestone
        // can never drain more than half the jackpot in one buy.
        LOTTERY_MILESTONE1_TICKETS("LOTTERY_MILESTONE1_TICKETS"),
        LOTTERY_MILESTONE1_PCT("LOTTERY_MILESTONE1_PCT"),
        LOTTERY_MILESTONE2_TICKETS("LOTTERY_MILESTONE2_TICKETS"),
        LOTTERY_MILESTONE2_PCT("LOTTERY_MILESTONE2_PCT"),
        LOTTERY_MILESTONE3_TICKETS("LOTTERY_MILESTONE3_TICKETS"),
        LOTTERY_MILESTONE3_PCT("LOTTERY_MILESTONE3_PCT"),

        // Rollover pot for the daily lottery. Boolean ("true"/"false");
        // defaults to "false". When enabled, a daily draw that cancels
        // (below LOTTERY_DAILY_MIN_BUYERS / no tickets) or a
        // NUMBER_MATCH draw whose tiers all go un-won parks the
        // undistributed pool on the closed lottery row instead of
        // returning it to the jackpot; the next daily open claims it
        // into the fresh prize pool. Built for low-engagement guilds:
        // a quiet day grows tomorrow's pot instead of reading as a dud.
        LOTTERY_DAILY_ROLLOVER_ENABLED("LOTTERY_DAILY_ROLLOVER_ENABLED"),

        // NUMBER_MATCH draw shape. PICK_COUNT is how many numbers each
        // player picks (and the draw produces); NUMBER_MAX is the top of
        // the 1..N range they pick from. Defaults 5 / 49 (Lotto-style).
        // PICK_COUNT range [2, 6]; NUMBER_MAX range [10, 99] and always
        // coerced to at least 2× the pick count at open. Small guilds
        // should shrink both (e.g. pick 3 of 15) so match tiers actually
        // fire with a handful of tickets — at 5-of-49 with 3 tickets,
        // ~60% of draws pay nothing. Changes apply from the next open;
        // the open draw keeps the shape it was opened with.
        LOTTERY_DAILY_PICK_COUNT("LOTTERY_DAILY_PICK_COUNT"),
        LOTTERY_DAILY_NUMBER_MAX("LOTTERY_DAILY_NUMBER_MAX"),

        // Lottery participation streak. When a user buys a ticket
        // (either mode) on N consecutive UTC days where N >=
        // LOTTERY_STREAK_DAYS, each further participation day pays
        // LOTTERY_STREAK_BONUS credits, drained from the jackpot pool
        // (so the bonus never mints credits; an empty jackpot pays 0
        // while still tracking the streak). DAYS=0 or BONUS=0 disables
        // the payout (streaks are still tracked). Retention lever for
        // small guilds where the same 2-3 players are the whole game.
        LOTTERY_STREAK_DAYS("LOTTERY_STREAK_DAYS"),
        LOTTERY_STREAK_BONUS("LOTTERY_STREAK_BONUS"),

        // Daily streak XP reward shape. Computed as
        // `min(base + per_day_bonus * (streak - 1), max)` inside
        // DefaultLoginStreakService. Streak rewards bypass DAILY_XP_CAP.
        // Default 50 base, +5 per day, capped at 300.
        STREAK_BASE_REWARD_XP("STREAK_BASE_REWARD_XP"),
        STREAK_PER_DAY_BONUS_XP("STREAK_PER_DAY_BONUS_XP"),
        STREAK_MAX_REWARD_XP("STREAK_MAX_REWARD_XP"),

        // Daily streak social-credit reward shape. Same formula as the
        // XP variant. Bypasses DAILY_CREDIT_CAP. Default 25 base, +5
        // per day, capped at 200.
        STREAK_BASE_REWARD_CREDIT("STREAK_BASE_REWARD_CREDIT"),
        STREAK_PER_DAY_BONUS_CREDIT("STREAK_PER_DAY_BONUS_CREDIT"),
        STREAK_MAX_REWARD_CREDIT("STREAK_MAX_REWARD_CREDIT"),

        // Per-guild UTC hour (0-23) at which StreakReminderJob DMs/pushes the
        // "don't lose your streak" nudge to at-risk users. Defaults to 18
        // (18:00 UTC) when unset or invalid. The job runs hourly and only
        // reminds a guild when the current UTC hour matches. Streaks still
        // reset at midnight UTC, so values above ~22 leave little time to act.
        STREAK_REMINDER_HOUR("STREAK_REMINDER_HOUR"),

        // Optional Discord text-channel id where achievement-unlock
        // shoutouts post in addition to the unlocker's DM. When unset,
        // unlocks are DM-only. Stored as a stringified Long.
        ACHIEVEMENT_ANNOUNCE_CHANNEL("ACHIEVEMENT_ANNOUNCE_CHANNEL"),

        // Optional Discord text-channel id where a broken intro is reported
        // in public, in addition to its owner's DM. When unset, nothing is
        // posted — an intro failing is the owner's business by default, and
        // only a server that wants the room to know opts in. Stored as a
        // stringified Long.
        INTRO_ISSUE_CHANNEL("INTRO_ISSUE_CHANNEL"),

        // Install-wizard sentinel. One of "express" or "custom". Presence
        // (regardless of value) suppresses the auto-welcome on subsequent
        // GuildJoinEvent fires when the bot is re-invited.
        INSTALL_MODE("INSTALL_MODE"),
        // Epoch-millis string recording when the install wizard was completed.
        INSTALLED_AT("INSTALLED_AT"),

        // Per-member welcome announcement on GuildMemberJoin. Three keys:
        //   WELCOME_ENABLED  — "true"/"false". Default "false" so a fresh
        //                      install doesn't announce until an admin opts in.
        //   WELCOME_CHANNEL  — Discord text-channel id (stringified Long)
        //                      where the announcement posts. Falls back to
        //                      the guild's system channel when blank or
        //                      pointing at a non-postable channel.
        //   WELCOME_MESSAGE  — Free-form announcement text with placeholders
        //                      `{user}` (mention), `{user.name}` (display
        //                      name), `{server}`, `{membercount}`. Blank
        //                      falls back to a built-in default template.
        // The corresponding GOODBYE_* trio fires on GuildMemberRemove with
        // the same shape — separate keys so admins can run one without the
        // other.
        WELCOME_ENABLED("WELCOME_ENABLED"),
        WELCOME_CHANNEL("WELCOME_CHANNEL"),
        WELCOME_MESSAGE("WELCOME_MESSAGE"),
        GOODBYE_ENABLED("GOODBYE_ENABLED"),
        GOODBYE_CHANNEL("GOODBYE_CHANNEL"),
        GOODBYE_MESSAGE("GOODBYE_MESSAGE");
    }

    override fun toString(): String {
        return "ConfigDto{name='$name', value=$value, guildId=$guildId}"
    }
}
