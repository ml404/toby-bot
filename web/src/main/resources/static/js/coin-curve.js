// Toby Coin price curve, mirrored from TobyCoinEngine.kt so the market
// page preview and the casino "sell TOBY" button quote what the server
// will actually charge. The server still has the final say.
//
// Each coin bought multiplies the price by e^k and each coin sold divides
// it by e^k (k = the coin's trade impact). An order is charged the exact
// area under that curve, so splitting an order changes nothing and a buy
// followed by a sell of the same size is break-even before fees.

(function (root) {
    'use strict';

    const PRICE_FLOOR = 1.0;

    function priceAfterBuy(price, coins, impact) {
        return Math.max(PRICE_FLOOR, price * Math.exp(impact * coins));
    }

    function priceAfterSell(price, coins, impact) {
        return Math.max(PRICE_FLOOR, price * Math.exp(-impact * coins));
    }

    // Credits (before fees) to buy `coins` from `price`.
    function buyGross(price, coins, impact) {
        if (!(coins > 0) || !(price > 0)) return 0;
        return price * Math.expm1(impact * coins) / impact;
    }

    // Credits (before fees) for selling `coins` from `price`. Coins sold
    // past the point where the price hits the floor are paid the floor.
    function sellGross(price, coins, impact) {
        if (!(coins > 0) || !(price > 0)) return 0;
        if (price <= PRICE_FLOOR) return coins * PRICE_FLOOR;
        const coinsToFloor = Math.log(price / PRICE_FLOOR) / impact;
        if (coins <= coinsToFloor) return price * -Math.expm1(-impact * coins) / impact;
        return (price - PRICE_FLOOR) / impact + (coins - coinsToFloor) * PRICE_FLOOR;
    }

    const api = {
        PRICE_FLOOR: PRICE_FLOOR,
        priceAfterBuy: priceAfterBuy,
        priceAfterSell: priceAfterSell,
        buyGross: buyGross,
        sellGross: sellGross,
    };

    if (root) root.TobyCoinCurve = api;
    if (typeof module !== 'undefined' && module.exports) {
        module.exports = api;
    }
})(typeof window !== 'undefined' ? window : null);
