package com.quant.clob.engine;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

final class OrderBook implements MatchListener {
    final TreeMap<Integer, PriceLevel> buyTree; // descending for highest bid
    final TreeMap<Integer, PriceLevel> sellTree; // ascending for lowest ask 
    private final Map<Integer, PriceLevel> buyPriceLevels;
    private final Map<Integer, PriceLevel> sellPriceLevels;
    private final Map<Integer, Order> orders;

    private final PriceLevelPool priceLevelPool;

    private PriceLevel bestBid; // highest buy price level, null when no bids
    private PriceLevel bestAsk; // lowest sell price level, null when no asks

    public OrderBook(Map<Integer, PriceLevel> buyPriceLevels, Map<Integer, PriceLevel> sellPriceLevels, Map<Integer, Order> orders, PriceLevelPool priceLevelPool) {
        buyTree = new TreeMap<>(Collections.reverseOrder());
        sellTree = new TreeMap<>();
        this.buyPriceLevels = buyPriceLevels;
        this.sellPriceLevels = sellPriceLevels;
        this.orders = orders;
        this.priceLevelPool = priceLevelPool;
    } 
    
    void executeOrder(Order order) {
        PriceLevel priceLevelOrderAddedTo;
        if (order.isMarketOrder) {
            priceLevelOrderAddedTo = executeMarketOrder(order);
        } else {
            priceLevelOrderAddedTo = executeLimitOrder(order);
        }

        if (priceLevelOrderAddedTo == null) {
            freeOrderObject(order);
            return;
        }

        orders.put(order.idNumber, order);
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

    void cancelOrder(Order order) {
        if (!orders.containsKey(order.idNumber)) {
            throw new NullPointerException("Cancel attempt failed with order id " + order.idNumber);
        }

        PriceLevel priceLevel;
        if (order.isBuy) {
            priceLevel = buyPriceLevels.get(order.price);
            priceLevel.removeOrder(order);
            if (priceLevel.isEmpty()) {
                removeBuyPriceLevel(priceLevel);
            }
        } else {
            priceLevel = sellPriceLevels.get(order.price);
            priceLevel.removeOrder(order);
            if (priceLevel.isEmpty()) {
                removeSellPriceLevel(priceLevel);
            }
        }

        freeOrderObject(order);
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
        return priceLevel;
    }

    private PriceLevel createPriceLevel(TreeMap<Integer, PriceLevel> tree, Map<Integer, PriceLevel> priceLevels, int price) {
        PriceLevel newPriceLevel = priceLevelPool.getNewPriceLevel();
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
        PriceLevel.freePriceLevelObject(priceLevel);
    }

    private void removeSellPriceLevel(PriceLevel priceLevel) {
        if (priceLevel == bestAsk) {
            bestAsk = priceLevel.worseLevel;
        }
        unlinkPriceLevel(priceLevel);
        sellTree.remove(priceLevel.priceLevel);
        sellPriceLevels.remove(priceLevel.priceLevel);
        PriceLevel.freePriceLevelObject(priceLevel);
    }

    private static void unlinkPriceLevel(PriceLevel priceLevel) {
        if (priceLevel.betterLevel != null) {
            priceLevel.betterLevel.worseLevel = priceLevel.worseLevel;
        }
        if (priceLevel.worseLevel != null) {
            priceLevel.worseLevel.betterLevel = priceLevel.betterLevel;
        }
    }

    static void freeOrderBookObject(OrderBook orderBook) {
        orderBook.buyTree.clear();
        orderBook.sellTree.clear();
        orderBook.buyPriceLevels.clear();
        orderBook.sellPriceLevels.clear();
        orderBook.orders.clear();
        orderBook.bestBid = null;
        orderBook.bestAsk = null;
    }

    private final void freeOrderObject(Order order) {
        orders.remove(order.idNumber);
        Order.freeOrderObject(order);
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

    @Override
    public void onOrderFilled(Order resting) {
        freeOrderObject(resting);
    }

}
