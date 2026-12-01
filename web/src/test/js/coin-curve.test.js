// The price curve must match TobyCoinEngine.kt exactly, and its two
// fairness properties (no gain from splitting orders, break-even round
// trips before fees) are what the rest of the economy relies on.

const Curve = require('../../main/resources/static/js/coin-curve');

const K = 0.0001;

describe('buyGross / sellGross', () => {
    test('return 0 for non-positive coins or price', () => {
        expect(Curve.buyGross(100, 0, K)).toBe(0);
        expect(Curve.sellGross(100, -5, K)).toBe(0);
        expect(Curve.buyGross(0, 10, K)).toBe(0);
        expect(Curve.sellGross(0, 10, K)).toBe(0);
    });

    test('match the Kotlin engine reference (P=100, N=1000)', () => {
        expect(Curve.buyGross(100, 1000, K)).toBeCloseTo(105170.918, 3);
        expect(Curve.sellGross(100, 1000, K)).toBeCloseTo(95162.582, 3);
    });

    test('a buy then sell of the same size is break-even and restores the price', () => {
        const after = Curve.priceAfterBuy(100, 5000, K);
        const paid = Curve.buyGross(100, 5000, K);
        const got = Curve.sellGross(after, 5000, K);
        expect(got).toBeCloseTo(paid, 6);
        expect(Curve.priceAfterSell(after, 5000, K)).toBeCloseTo(100, 9);
    });

    test('splitting a buy into chunks costs the same as one order', () => {
        let price = 100;
        let total = 0;
        for (let i = 0; i < 10; i++) {
            total += Curve.buyGross(price, 500, K);
            price = Curve.priceAfterBuy(price, 500, K);
        }
        expect(total).toBeCloseTo(Curve.buyGross(100, 5000, K), 6);
    });

    test('a sell past the floor pays the floor price for the extra coins', () => {
        // From P=2, the price reaches the floor after ln(2)/k ≈ 6931.47 coins.
        const toFloor = Math.log(2) / K;
        const curvePart = (2 - Curve.PRICE_FLOOR) / K;
        expect(Curve.sellGross(2, 20000, K)).toBeCloseTo(curvePart + (20000 - toFloor), 6);
        expect(Curve.priceAfterSell(2, 20000, K)).toBe(Curve.PRICE_FLOOR);
    });
});
