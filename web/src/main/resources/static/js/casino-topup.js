// Shared "Bet (sell TOBY)" button wiring for the casino minigame
// pages. Each game's IIFE-style page JS calls TobyTopUp.init() once
// to bind the second submit button to the same shortfall-recompute
// logic, so /slots, /coinflip, /dice, /highlow, /scratch all behave
// identically when a player has TOBY but not enough credits to cover
// their stake.
//
// Mirrors `EconomyTradeService.sell` math (the coin-curve.js price curve
// + the guild's sell fee → jackpot pool) so the displayed "sell N TOBY"
// amount on the button matches the actual coins debited server-side.

(function (root) {
    'use strict';

    const Curve = (root && root.TobyCoinCurve) || require('./coin-curve');

    // Fallbacks matching TobyCoinEngine.kt (TOBY's trade impact and the
    // default fee) for when the page doesn't supply its own values.
    const TRADE_IMPACT = 0.0001;
    const TRADE_FEE = 0.01;

    // Net credits for selling `coins` at `price`. `impact` defaults to
    // TOBY's and `feeRate` to the default fee; callers pass the coin's
    // own impact and the guild's sell fee so the quote matches the server.
    function proceedsForSell(price, coins, impact, feeRate) {
        if (coins <= 0 || price <= 0) return 0;
        const imp = (typeof impact === 'number' && impact > 0) ? impact : TRADE_IMPACT;
        const rate = (typeof feeRate === 'number' && feeRate >= 0) ? feeRate : TRADE_FEE;
        const gross = Math.floor(Curve.sellGross(price, coins, imp));
        const fee = Math.floor(gross * rate);
        return gross - fee;
    }

    function coinsNeededForShortfall(shortfall, price, maxCoins, feeRate) {
        if (shortfall <= 0 || price <= 0) return 0;
        let n = Math.max(1, Math.ceil(shortfall / price));
        for (let i = 0; i < 16; i++) {
            if (n > maxCoins) return maxCoins + 1;
            if (proceedsForSell(price, n, TRADE_IMPACT, feeRate) >= shortfall) return n;
            n += 1;
        }
        return n;
    }

    // Non-TOBY holdings from the JSON island the convert panel also reads.
    // Empty off a game page / under tests, so the multi-coin branch stays
    // dormant and TOBY-only behaviour is byte-for-byte unchanged.
    function readNonTobyHoldings() {
        if (typeof document === 'undefined') return [];
        const el = document.getElementById('casino-coin-holdings');
        if (!el) return [];
        try {
            const parsed = JSON.parse(el.textContent || '[]');
            if (!Array.isArray(parsed)) return [];
            return parsed.filter(function (h) {
                return h && h.symbol !== 'TOBY' && typeof h.amount === 'number' && h.amount > 0;
            });
        } catch (e) { return []; }
    }

    // The guild's sell fee, set on the holdings island by the page. Falls
    // back to the default fee off a game page / under tests.
    function readSellFeeRate() {
        if (typeof document === 'undefined') return TRADE_FEE;
        const el = document.getElementById('casino-coin-holdings');
        const rate = el ? parseFloat(el.dataset.sellFeeRate) : NaN;
        return (isFinite(rate) && rate >= 0) ? rate : TRADE_FEE;
    }

    /**
     * Wire the second "Bet (sell TOBY)" submit button. Recomputes the
     * required coin count whenever the stake input changes, hides the
     * button when the player has enough credits to cover the wager.
     *
     * Caller supplies `onSubmit(autoTopUp)` to actually trigger the
     * wager request — the helper is concerned only with shortfall
     * math + button state, not with networking.
     *
     * Options:
     *   form           — the bet form
     *   stakeInput     — number input
     *   primaryBtn     — main submit button
     *   tobyBtn        — secondary submit button (the one this helper drives)
     *   balanceEl      — element whose textContent is the live credit balance
     *   tobyCoins      — initial TOBY count (refreshed by setTobyCoins)
     *   marketPrice    — pre-pressure market price for sell quoting
     *   onSubmit(autoTopUp) — handler invoked when either button is clicked
     */
    function init(opts) {
        const form = opts.form;
        const stakeInput = opts.stakeInput;
        const primaryBtn = opts.primaryBtn;
        const tobyBtn = opts.tobyBtn;
        const balanceEl = opts.balanceEl;
        const onSubmit = opts.onSubmit;
        let tobyCoins = Number(opts.tobyCoins) || 0;
        let marketPrice = Number(opts.marketPrice) || 0;

        if (!form || !stakeInput || !tobyBtn) return null;

        // The other coins the player holds, and the original structured
        // button label so we can flip between "sell N TOBY" and a generic
        // "sell coins" label without per-game template changes.
        const nonTobyHoldings = readNonTobyHoldings();
        const sellFeeRate = readSellFeeRate();
        const originalBtnHtml = tobyBtn.innerHTML;
        const verb = ((tobyBtn.textContent || '').split('(')[0].trim()) || 'Bet';
        let genericMode = false;

        function liveBalance() {
            if (!balanceEl) return 0;
            const parsed = parseInt(balanceEl.textContent, 10);
            return isNaN(parsed) ? 0 : parsed;
        }

        function nonTobyCapacity() {
            return nonTobyHoldings.reduce(function (sum, h) {
                return sum + proceedsForSell(h.price, h.amount, h.impact, sellFeeRate);
            }, 0);
        }

        // TOBY can cover on its own → restore/keep the exact "sell N TOBY"
        // label (identical to the original single-coin behaviour).
        function showTobyLabel(coinsNeeded) {
            if (genericMode) { tobyBtn.innerHTML = originalBtnHtml; genericMode = false; }
            const lbl = tobyBtn.querySelector('.casino-bet-toby-coins');
            if (lbl) lbl.textContent = String(coinsNeeded);
            tobyBtn.hidden = false;
        }

        // TOBY can't cover but the wider portfolio can → generic label; the
        // server's sellToCover decides which coins to liquidate.
        function showGenericLabel() {
            if (!genericMode) { tobyBtn.textContent = verb + ' (sell coins)'; genericMode = true; }
            tobyBtn.hidden = false;
        }

        function refresh() {
            const stake = parseInt(stakeInput.value, 10);
            const balance = liveBalance();
            if (!stake || stake <= 0 || balance >= stake) {
                // Either no stake yet or credits already cover it — only
                // the primary button is relevant.
                tobyBtn.hidden = true;
                return;
            }
            const shortfall = stake - balance;
            const tobyCoinsNeeded = coinsNeededForShortfall(shortfall, marketPrice, tobyCoins, sellFeeRate);
            if (marketPrice > 0 && tobyCoinsNeeded <= tobyCoins) {
                showTobyLabel(tobyCoinsNeeded);
                return;
            }
            // TOBY alone can't cover. If the player also holds other coins
            // and selling everything would clear the shortfall, offer it.
            const capacity = proceedsForSell(marketPrice, tobyCoins, TRADE_IMPACT, sellFeeRate) + nonTobyCapacity();
            if (nonTobyHoldings.length > 0 && capacity >= shortfall) {
                showGenericLabel();
                return;
            }
            tobyBtn.hidden = true;
        }

        function setTobyCoins(n) {
            tobyCoins = Number(n) || 0;
            refresh();
        }

        function setMarketPrice(p) {
            marketPrice = Number(p) || 0;
            refresh();
        }

        // Track which button initiated the submit so the form handler
        // can pass autoTopUp through to the caller.
        let lastClickedToby = false;
        if (primaryBtn) {
            primaryBtn.addEventListener('click', function () { lastClickedToby = false; });
        }
        tobyBtn.addEventListener('click', function () { lastClickedToby = true; });

        form.addEventListener('submit', function (e) {
            e.preventDefault();
            if (typeof onSubmit === 'function') onSubmit(lastClickedToby);
            lastClickedToby = false;
        });

        stakeInput.addEventListener('input', refresh);
        refresh();

        return {
            refresh: refresh,
            setTobyCoins: setTobyCoins,
            setMarketPrice: setMarketPrice,
        };
    }

    /** Tiny formatter for the "Sold N TOBY @ price" prefix on result lines. */
    function soldPrefixHtml(soldTobyCoins, newPrice) {
        if (!soldTobyCoins || soldTobyCoins <= 0) return '';
        const priceText = (typeof newPrice === 'number') ? ' @ ' + newPrice.toFixed(2) : '';
        return '<small class="casino-bet-toby-sold">Sold ' + soldTobyCoins +
            ' TOBY' + priceText + '</small><br>';
    }

    const api = {
        init: init,
        proceedsForSell: proceedsForSell,
        coinsNeededForShortfall: coinsNeededForShortfall,
        readSellFeeRate: readSellFeeRate,
        soldPrefixHtml: soldPrefixHtml,
    };

    if (root) root.TobyTopUp = api;
    if (typeof module !== 'undefined' && module.exports) {
        module.exports = api;
    }
})(typeof window !== 'undefined' ? window : null);
