package com.quant.clob.engine;

final class Order {
	final int poolIndex; // position in OrderPool, -1 for orders created outside a pool (tests)
	boolean acquired; // true while taken from the pool, guards against releasing twice

	int idNumber; // 37 OrderID, assigned by the engine
	int clientIndex; // 1..100 for CLIENT1..CLIENT100
	long clOrdId; // 11 ClOrdID chosen by the client
	int symbolId;
	boolean isBuy;
	boolean isMarketOrder; // market order fills volume completely, limit order fills up to limit and is then added to tree
	int shares; // remaining, goes down as the order fills
	int originalShares; // 38 as ordered, never changes. a cancel's 38 must match this
  int price;
	int entryTime; // time order entered book
	int eventTime; // timestamp for most recent update to order
	Order nextOrder;
	Order prevOrder;
	PriceLevel parentPriceLevel; // non-null exactly while the order rests in the book

	Order() {
		this(-1);
	}

	Order(int poolIndex) {
		this.poolIndex = poolIndex;
	}

	// resets everything except poolIndex and acquired, which belong to the pool
	static void freeOrderObject(Order order) {
		order.idNumber = 0;
		order.clientIndex = 0;
		order.clOrdId = 0;
		order.symbolId = 0;
		order.isBuy = false;
		order.isMarketOrder = false;
		order.shares = 0;
		order.originalShares = 0;
		order.price = 0;
		order.entryTime = 0;
		order.eventTime = 0;
		order.nextOrder = null;
		order.prevOrder = null;
		order.parentPriceLevel = null;
	}

	@Override
	public String toString() {
		return "Order{id=" + idNumber + ", client=" + clientIndex + ", clOrdId=" + clOrdId + ", buy=" + isBuy
				+ ", shares=" + shares + "/" + originalShares + ", price=" + price + ", resting=" + (parentPriceLevel != null) + "}";
	}
}
