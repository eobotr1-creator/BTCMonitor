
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
                        epoch: book.epoch || null,
                        touch: book.touch ? { lo: book.touch.lo, hi: book.touch.hi } : null,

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

            // Подключаем дополнительные потоки оригинального движка.
            // Данные передаются только по мере появления, без повторного опроса.
            engine.onPrints = function (items) {
                if (!stopped && items && items.length) {
                    sendToAndroid("onLiquidityMarketData", {
                        coin: currentCoin, type: "prints", payload: items
                    });
                }
            };

            engine.onLiquidations = function (items) {
                if (!stopped && items && items.length) {
                    sendToAndroid("onLiquidityMarketData", {
                        coin: currentCoin, type: "liquidations", payload: items
                    });
                }
            };

            engine.onFlow = function (items) {
                if (!stopped && items && items.length) {
                    sendToAndroid("onLiquidityMarketData", {
                        coin: currentCoin, type: "flow", payload: items
                    });
                }
            };

            engine.onAbsorption = function (found) {
                if (!stopped && found) {
                    sendToAndroid("onLiquidityMarketData", {
                        coin: currentCoin, type: "absorption", payload: found
                    });
                }
            };

            engine.onOiLive = function (instrumentId, reading) {
                if (!stopped && reading) {
                    sendToAndroid("onLiquidityMarketData", {
                        coin: currentCoin, type: "oi",
                        payload: { instrumentId: instrumentId, reading: reading }
                    });
                }
            };

            engine.onTape = function (batch) {
                if (stopped || !batch) return;
                sendToAndroid("onLiquidityMarketData", {
                    coin: currentCoin,
                    type: "tape",
                    payload: {
                        seq: batch.seq,
                        dropped: batch.dropped,
                        ids: batch.ids,
                        inst: Array.from(batch.inst || []),
                        t: Array.from(batch.t || []),
                        price: Array.from(batch.price || []),
                        usd: Array.from(batch.usd || []),
                        lo: Array.from(batch.lo || []),
                        hi: Array.from(batch.hi || [])
                    }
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
