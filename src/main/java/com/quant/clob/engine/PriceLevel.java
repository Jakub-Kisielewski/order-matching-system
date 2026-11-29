package com.quant.clob.engine;

import java.util.ArrayList;
import java.util.List;

final class PriceLevel {
    final int poolIndex; // position in PriceLevelPool, -1 for levels created outside a pool (tests)
    boolean acquired; // true while taken from the pool, guards against releasing twice

    int priceLevel = 0;
    int size = 0;
    int totalVolume = 0;
    Order headOrder; // oldest order
    Order tailOrder; // newest order
    PriceLevel betterLevel; // neighbouring level closer to the top of the book (higher bid / lower ask)
    PriceLevel worseLevel; // neighbouring level further from the top of the book (lower bid / higher ask)

    PriceLevel() {
        this(-1);
    }

    PriceLevel(int poolIndex) {
        this.poolIndex = poolIndex;
        this.priceLevel = 0;
        this.size = 0;
        this.totalVolume = 0;
        this.headOrder = null;
        this.tailOrder = null;
        this.betterLevel = null;
        this.worseLevel = null;
    }

    // appends to the back of the queue (time priority). headOrder and tailOrder are both the order when it's
    // the only one, and both null when the level is empty
    void addOrder(Order order) {
        order.parentPriceLevel = this;
        order.prevOrder = tailOrder;
        order.nextOrder = null;
        if (tailOrder == null) {
            headOrder = order;
        } else {
            tailOrder.nextOrder = order;
        }
        tailOrder = order;
        size++;
        totalVolume += order.shares;
    }

    // unlinks the order and clears its links and parent, so a pooled order never points into a live level
    void removeOrder(Order order) {
        if (order.prevOrder == null) {
            headOrder = order.nextOrder;
        } else {
            order.prevOrder.nextOrder = order.nextOrder;
        }
        if (order.nextOrder == null) {
            tailOrder = order.prevOrder;
        } else {
            order.nextOrder.prevOrder = order.prevOrder;
        }
        totalVolume -= order.shares;
        size--;
        order.prevOrder = null;
        order.nextOrder = null;
        order.parentPriceLevel = null;
    }

    void fillOrder(Order order, MatchListener matchListener) {
        while (order.shares > 0 && headOrder != null) {
            Order resting = headOrder;
            if (order.shares >= resting.shares) {
                order.shares -= resting.shares;
                removeOrder(resting);
                matchListener.onOrderFilled(resting);
            } else {
                headOrder.shares -= order.shares;
                this.totalVolume -= order.shares;
                order.shares = 0;
                break;
            }
        }
    }

    // resets everything except poolIndex and acquired, which belong to the pool
    static void freePriceLevelObject(PriceLevel priceLevel) {
        priceLevel.priceLevel = 0;
        priceLevel.size = 0;
        priceLevel.totalVolume = 0;
        priceLevel.headOrder = null;
        priceLevel.tailOrder = null;
        priceLevel.betterLevel = null;
        priceLevel.worseLevel = null;
    }

    @Override
    public String toString() {
        StringBuilder output = new StringBuilder();
        List<Integer> ids = new ArrayList<>();
        ids = orderIds(ids, headOrder);
        for (Integer id : ids) {
            output.append("Order id: " + id + " , ");
        }
        return output.toString();
    }
    
    List<Integer> orderIds(List<Integer> output, Order currentOrder) {
        if (currentOrder == null) {
            return output;
        }
        if (currentOrder.nextOrder == null) {
            output.add(currentOrder.idNumber);
            return output;
        } else {
            output.add(currentOrder.idNumber);
            return orderIds(output, currentOrder.nextOrder);
        }
    }

    boolean isEmpty() {
        return this.size == 0;
    }

}