
(function () {
    "use strict";

    let engine = null;
    let currentCoin = "BTC";
    let stopped = false;

    function sendToAndroid(method, data) {
        try {
            const bridge = window.BTCMonitorBridge;

            if (bridge && typeof bridge[method] === "function") {
                bridge[method](JSON.stringify(data));
            }
        } catch (error) {
            console.error("BTC Monitor bridge:", error);
        }
    }

    function stopLiquidityMapper() {
        stopped = true;

        if (engine) {
            try {
                engine.stop();
            } catch (error) {
                console.error("LiquidityMapper stop:", error);
            }
        }

        engine = null;
    }

    function startLiquidityMapper(coin) {
        stopLiquidityMapper();

        currentCoin = String(coin || "BTC").toUpperCase();

        const library = window.LiquidityMapperFast;

        if (!library || typeof library.Engine !== "function") {
            sendToAndroid("onLiquidityError", {
                message: "Original LiquidityMapperFast library is not loaded"
            });
            return;
        }

        if (currentCoin !== "BTC") {
            sendToAndroid("onLiquidityError", {
                message: "The original coin catalogue has not been connected yet",
                coin: currentCoin
            });
            return;
        }

        stopped = false;

        try {
            engine = new library.Engine({
                coin: library.BTC
            });

            engine.onLevels = function (books, asOf) {
                if (stopped || !books) return;

                const result = books.map(function (book) {
                    return {
                        instrumentId: book.instrumentId,
                        venue: book.venue,
                        timestamp: book.timestamp,
                        coarse: book.coarse,
                        step: book.step || null,

                        bids: {
                            lo: Array.from(book.bids.lo),
                            hi: Array.from(book.bids.hi),
                            usd: Array.from(book.bids.usd)
                        },

                        asks: {
                            lo: Array.from(book.asks.lo),
                            hi: Array.from(book.asks.hi),
                            usd: Array.from(book.asks.usd)
                        }
                    };
                });

                sendToAndroid("onLiquidityLevels", {
                    coin: currentCoin,
                    asOf: asOf,
                    books: result
                });
            };

            engine.onStatus = function (venues) {
                if (stopped) return;

                sendToAndroid("onLiquidityStatus", {
                    coin: currentCoin,
                    venues: venues
                });
            };

            const selected = engine.venueStatus()
                .filter(function (venue) {
                    return venue.listed && venue.recommended;
                })
                .map(function (venue) {
                    return venue.id;
                });

            engine.select(selected);
            engine.start(250);

            sendToAndroid("onLiquidityStarted", {
                coin: currentCoin,
                venues: selected
            });

        } catch (error) {
            stopLiquidityMapper();

            sendToAndroid("onLiquidityError", {
                message: String(error)
            });
        }
    }

    window.startLiquidityMapper = startLiquidityMapper;
    window.stopLiquidityMapper = stopLiquidityMapper;

})();
