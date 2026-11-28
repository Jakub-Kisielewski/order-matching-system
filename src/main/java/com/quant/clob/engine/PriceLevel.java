package com.quant.clob.engine;

import java.util.ArrayList;
import java.util.List;

final class PriceLevel {
    int priceLevel = 0;
    int size = 0;
    int totalVolume = 0;
    Order headOrder; // oldest order
    Order tailOrder; // newest order
    PriceLevel betterLevel; // neighbouring level closer to the top of the book (higher bid / lower ask)
    PriceLevel worseLevel; // neighbouring level further from the top of the book (lower bid / higher ask)

    PriceLevel() {
        this.priceLevel = 0;
        this.size = 0;
        this.totalVolume = 0;
        this.headOrder = null;
        this.tailOrder = null;
        this.betterLevel = null;
        this.worseLevel = null;
    }

    void addOrder(Order order) {
        order.parentPriceLevel = this;
        if (this.isEmpty()) {
            this.headOrder = order;
        } else {
            if (this.size == 1) {
                this.tailOrder = order;
                this.tailOrder.prevOrder = headOrder;
                this.headOrder.nextOrder = this.tailOrder;
            } else {
                this.tailOrder.nextOrder = order;
                order.prevOrder = this.tailOrder;
                this.tailOrder = order;
            }
        }
        size++;
        totalVolume += order.shares;
    }

    void removeOrder(Order order) {
        if (order == this.headOrder) {
            this.totalVolume -= headOrder.shares;
            headOrder = headOrder.nextOrder;
            if (headOrder != null) {
                headOrder.prevOrder = null;
            }
        } else if (order == this.tailOrder) {
            this.totalVolume -= tailOrder.shares;
            order.prevOrder.nextOrder = null;
            this.tailOrder = order.prevOrder;
        } else {
            this.totalVolume -= order.shares;
            order.prevOrder.nextOrder = order.nextOrder;
            order.nextOrder.prevOrder = order.prevOrder;
        }
        this.size--;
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