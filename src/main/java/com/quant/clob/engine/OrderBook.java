package com.quant.clob.engine;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Matching only: price levels, time priority and the best bid/ask pointers.
 *
 * The book owns its price levels (taken from and returned to the PriceLevelPool) but not the
 * orders. It never resets or frees an order: it reports a resting order that has fully filled to
 * its OrderBookListener, and executeOrder says whether the incoming order rested, so the owner
 * decides what happens to each order.
 */
final class OrderBook implements MatchListener {
    final TreeMap<Integer, PriceLevel> buyTree; // descending for highest bid
    final TreeMap<Integer, PriceLevel> sellTree; // ascending for lowest ask 
    private final Map<Integer, PriceLevel> buyPriceLevels;
    private final Map<Integer, PriceLevel> sellPriceLevels;

    private final PriceLevelPool priceLevelPool;
    private final OrderBookListener listener;

    private PriceLevel bestBid; // highest buy price level, null when no bids
    private PriceLevel bestAsk; // lowest sell price level, null when no asks
    private int restingOrderCount;

    OrderBook(Map<Integer, PriceLevel> buyPriceLevels, Map<Integer, PriceLevel> sellPriceLevels, PriceLevelPool priceLevelPool, OrderBookListener listener) {
        buyTree = new TreeMap<>(Collections.reverseOrder());
        sellTree = new TreeMap<>();
        this.buyPriceLevels = buyPriceLevels;
        this.sellPriceLevels = sellPriceLevels;
        this.priceLevelPool = priceLevelPool;
        this.listener = listener;
    } 
    
    // matches the order, then rests whatever a limit order has left. true if the order is now resting.
    // false means it filled completely, or it was a market order whose remainder is discarded:
    // either way the book holds no reference to it
    boolean executeOrder(Order order) {
        PriceLevel priceLevelOrderAddedTo;
        if (order.isMarketOrder) {
            priceLevelOrderAddedTo = executeMarketOrder(order);
        } else {
            priceLevelOrderAddedTo = executeLimitOrder(order);
        }
        return priceLevelOrderAddedTo != null;
    }

    // capacity check before matching (RoE: Capacity limits). a limit order may only be accepted if it
    // could rest: its price already has a level on its own side, or a free level is left
    boolean hasRoomToRest(boolean isBuy, int price) {
        Map<Integer, PriceLevel> priceLevels = isBuy ? buyPriceLevels : sellPriceLevels;
        return priceLevels.containsKey(price) || priceLevelPool.freeCount() > 0;
    }

    int restingOrderCount() {
        return restingOrderCount;
    }

    // returns price level order added to
    // removes unfulfilled market orders 
    private PriceLevel executeMarketOrder(Order order) {
        if (order.isBuy) {
            while (order.shares > 0 && bestAsk != null) {
                PriceLevel currentBestAsk = bestAsk;

                currentBestAsk.fillOrder(order, this);

                if (currentBestAsk.isEmpty()) {
                    removeSellPriceLevel(currentBestAsk);
                }
            }
        } else {
            while (order.shares > 0 && bestBid != null) {
                PriceLevel currentBestBid = bestBid;

                currentBestBid.fillOrder(order, this);

                if (currentBestBid.isEmpty()) {
                    removeBuyPriceLevel(currentBestBid);
                }
            }
        }
        return null;
    }

    private PriceLevel executeLimitOrder(Order order) {
        if (order.isBuy) {
            while (bestAsk != null && order.price >= bestAsk.priceLevel) {
                PriceLevel currentBestAsk = bestAsk;

                currentBestAsk.fillOrder(order, this);

                if (currentBestAsk.isEmpty()) {
                    removeSellPriceLevel(currentBestAsk);
                }

                if (order.shares == 0) {
                    return null;
                }
            }

            return addOrderToBuyTree(order);
        } else {
            while (bestBid != null && order.price <= bestBid.priceLevel) {
                PriceLevel currentBestBid = bestBid;

                currentBestBid.fillOrder(order, this);

                if (currentBestBid.isEmpty()) {
                    removeBuyPriceLevel(currentBestBid);
                }

                if (order.shares == 0) {
                    return null;
                }
            }

            return addOrderToSellTree(order);
        }
    }

    // removes a resting order from the book. the caller has already checked the order is live, so
    // cancelling one that isn't resting is a bug and throws. the order itself is left for the caller to free
    void cancelOrder(Order order) {
        PriceLevel priceLevel = order.parentPriceLevel;
        if (priceLevel == null) {
            throw new IllegalStateException("Cancelling an order that is not resting: " + order);
        }

        priceLevel.removeOrder(order);
        restingOrderCount--;
        if (priceLevel.isEmpty()) {
            if (order.isBuy) {
                removeBuyPriceLevel(priceLevel);
            } else {
                removeSellPriceLevel(priceLevel);
            }
        }
    }

    // helpers
    PriceLevel addOrderToBuyTree(Order order) {
        PriceLevel priceLevel = buyPriceLevels.get(order.price);
        if (priceLevel == null) {
            priceLevel = createPriceLevel(buyTree, buyPriceLevels, order.price);
            if (priceLevel.betterLevel == null) {
                bestBid = priceLevel;
            }
        }

        priceLevel.addOrder(order);
        restingOrderCount++;
        return priceLevel;
    }

    PriceLevel addOrderToSellTree(Order order) {
        PriceLevel priceLevel = sellPriceLevels.get(order.price);
        if (priceLevel == null) {
            priceLevel = createPriceLevel(sellTree, sellPriceLevels, order.price);
            if (priceLevel.betterLevel == null) {
                bestAsk = priceLevel;
            }
        }

        priceLevel.addOrder(order);
        restingOrderCount++;
        return priceLevel;
    }

    private PriceLevel createPriceLevel(TreeMap<Integer, PriceLevel> tree, Map<Integer, PriceLevel> priceLevels, int price) {
        PriceLevel newPriceLevel = priceLevelPool.acquire();
        if (newPriceLevel == null) {
            // hasRoomToRest is checked before matching, so running out here is a bug
            throw new IllegalStateException("No free price level for price " + price);
        }
        newPriceLevel.priceLevel = price;
        tree.put(price, newPriceLevel);
        priceLevels.put(price, newPriceLevel);

        Integer betterPrice = tree.lowerKey(price);
        Integer worsePrice = tree.higherKey(price);
        PriceLevel betterLevel = betterPrice == null ? null : tree.get(betterPrice);
        PriceLevel worseLevel = worsePrice == null ? null : tree.get(worsePrice);

        newPriceLevel.betterLevel = betterLevel;
        newPriceLevel.worseLevel = worseLevel;
        if (betterLevel != null) {
            betterLevel.worseLevel = newPriceLevel;
        }
        if (worseLevel != null) {
            worseLevel.betterLevel = newPriceLevel;
        }

        return newPriceLevel;
    }

    private void removeBuyPriceLevel(PriceLevel priceLevel) {
        if (priceLevel == bestBid) {
            bestBid = priceLevel.worseLevel;
        }
        unlinkPriceLevel(priceLevel);
        buyTree.remove(priceLevel.priceLevel);
        buyPriceLevels.remove(priceLevel.priceLevel);
        priceLevelPool.release(priceLevel);
    }

    private void removeSellPriceLevel(PriceLevel priceLevel) {
        if (priceLevel == bestAsk) {
            bestAsk = priceLevel.worseLevel;
        }
        unlinkPriceLevel(priceLevel);
        sellTree.remove(priceLevel.priceLevel);
        sellPriceLevels.remove(priceLevel.priceLevel);
        priceLevelPool.release(priceLevel);
    }

    private static void unlinkPriceLevel(PriceLevel priceLevel) {
        if (priceLevel.betterLevel != null) {
            priceLevel.betterLevel.worseLevel = priceLevel.worseLevel;
        }
        if (priceLevel.worseLevel != null) {
            priceLevel.worseLevel.betterLevel = priceLevel.betterLevel;
        }
    }

    PriceLevel getBestBid() {
        return bestBid;
    }

    PriceLevel getBestAsk() {
        return bestAsk;
    }

    @Override
    public String toString() {
        StringBuilder output = new StringBuilder();
        output.append("Buy Tree: " + buyTree.toString() + "\n");
        output.append("Sell Tree: " + sellTree.toString() + "\n");
        return output.toString();
    }

    @Override
    public void onTrade(Order resting, Order order, int quantity) {//  reporting eventually
        }

    // called by PriceLevel.fillOrder once the resting order has been unlinked
    @Override
    public void onOrderFilled(Order resting) {
        restingOrderCount--;
        listener.onRestingOrderFilled(resting);
    }

}
