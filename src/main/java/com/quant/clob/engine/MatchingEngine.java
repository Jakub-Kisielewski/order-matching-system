package com.quant.clob.engine;

import java.util.HashMap;

/**
 * The engine: one order book plus everything around it the RoE requires.
 *   - internal order IDs (37)
 *   - ClOrdIDs that must increase per client for the day (option C), across new orders and cancels
 *   - capacity limits, checked before any matching
 *   - the (client, ClOrdID) → resting order index that cancels use
 *   - cancel validation
 *   - replies through EngineResponses
 *
 * Every Order and PriceLevel comes from a pool sized at construction; finished orders always go
 * back to their pool. Single threaded: everything here runs on the engine thread.
 *
 * Inputs have already been validated by the FIX parser. A value the parser can't produce (e.g.
 * quantity 0) means a bug upstream, so it throws IllegalArgumentException rather than replying.
 */
public final class MatchingEngine implements OrderBookListener {

  public static final int DEFAULT_MAX_ORDERS = 1_000_000;
  public static final int DEFAULT_MAX_PRICE_LEVELS = 100_000;
  public static final int MAX_CLIENT_INDEX = 100;

  private final EngineResponses responses;
  private final OrderPool orderPool;
  private final PriceLevelPool priceLevelPool;
  private final LiveOrderIndex liveOrders;
  private final OrderBook orderBook;
  private final long[] lastClOrdIds = new long[MAX_CLIENT_INDEX + 1]; // highest ClOrdID each client has used today

  private int nextOrderId = 1;

  public MatchingEngine(EngineResponses responses) {
    this(responses, DEFAULT_MAX_ORDERS, DEFAULT_MAX_PRICE_LEVELS);
  }

  // smaller limits than the RoE's, for tests
  public MatchingEngine(EngineResponses responses, int maxOrders, int maxPriceLevels) {
    this.responses = responses;
    this.orderPool = new OrderPool(maxOrders);
    this.priceLevelPool = new PriceLevelPool(maxPriceLevels);
    this.liveOrders = new LiveOrderIndex(maxOrders);
    // sized up front so the maps never resize (and allocate) while the exchange runs
    int mapCapacity = (int) Math.min(Integer.MAX_VALUE, maxPriceLevels / 0.75 + 1);
    this.orderBook = new OrderBook(new HashMap<>(mapCapacity), new HashMap<>(mapCapacity), priceLevelPool, this);
  }

  // D - NewOrderSingle. priceTicks is ignored for market orders
  public void newOrder(int clientIndex, int msgSeqNum, long clOrdId, int symbolId,
      boolean isBuy, boolean isMarketOrder, int quantity, int priceTicks) {
    checkClientIndex(clientIndex);
    if (clOrdId <= 0) throw new IllegalArgumentException("ClOrdID must be positive: " + clOrdId);
    if (quantity <= 0) throw new IllegalArgumentException("quantity must be positive: " + quantity);
    if (!isMarketOrder && priceTicks <= 0) throw new IllegalArgumentException("limit price must be positive: " + priceTicks);

    if (clOrdId <= lastClOrdIds[clientIndex]) {
      responses.rejectNewOrder(clientIndex, msgSeqNum, EngineResponses.NewOrderRejectReason.CL_ORD_ID_NOT_INCREASING);
      return;
    }
    lastClOrdIds[clientIndex] = clOrdId; // used up from here on, even if the book is full

    if (!isMarketOrder && !orderBook.hasRoomToRest(isBuy, priceTicks)) {
      responses.rejectNewOrder(clientIndex, msgSeqNum, EngineResponses.NewOrderRejectReason.ORDER_BOOK_FULL);
      return;
    }
    Order order = orderPool.acquire();
    if (order == null) {
      responses.rejectNewOrder(clientIndex, msgSeqNum, EngineResponses.NewOrderRejectReason.ORDER_BOOK_FULL);
      return;
    }

    order.idNumber = nextOrderId++;
    order.clientIndex = clientIndex;
    order.clOrdId = clOrdId;
    order.symbolId = symbolId;
    order.isBuy = isBuy;
    order.isMarketOrder = isMarketOrder;
    order.shares = quantity;
    order.originalShares = quantity;
    order.price = isMarketOrder ? 0 : priceTicks;

    if (orderBook.executeOrder(order)) {
      liveOrders.put(clientIndex, clOrdId, order);
    } else {
      orderPool.release(order); // filled completely, or a market order's remainder was discarded
    }
  }

  // F - Order Cancel Request. symbolId, isBuy and quantity must match the original order
  public void cancelOrder(int clientIndex, long clOrdId, long origClOrdId, int symbolId, boolean isBuy, int quantity) {
    checkClientIndex(clientIndex);
    if (clOrdId <= 0) throw new IllegalArgumentException("ClOrdID must be positive: " + clOrdId);

    Order order = liveOrders.get(clientIndex, origClOrdId); // another client's orders are never found

    if (clOrdId <= lastClOrdIds[clientIndex]) {
      rejectCancel(clientIndex, clOrdId, origClOrdId, order, EngineResponses.CancelRejectReason.DUPLICATE_CL_ORD_ID);
      return;
    }
    lastClOrdIds[clientIndex] = clOrdId; // used up whether or not the cancel succeeds

    if (order == null) {
      rejectCancel(clientIndex, clOrdId, origClOrdId, null, EngineResponses.CancelRejectReason.UNKNOWN_ORDER);
      return;
    }
    if (order.isBuy != isBuy || order.symbolId != symbolId || order.originalShares != quantity) {
      rejectCancel(clientIndex, clOrdId, origClOrdId, order, EngineResponses.CancelRejectReason.DOES_NOT_MATCH_ORDER);
      return;
    }

    orderBook.cancelOrder(order);
    liveOrders.remove(clientIndex, origClOrdId);
    orderPool.release(order);
  }

  // a resting order traded away completely: it's no longer live, so it leaves the index and goes back to the pool
  @Override
  public void onRestingOrderFilled(Order order) {
    Order removed = liveOrders.remove(order.clientIndex, order.clOrdId);
    if (removed != order) {
      throw new IllegalStateException("Filled order was not in the live order index: " + order);
    }
    orderPool.release(order);
  }

  private void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, Order order, EngineResponses.CancelRejectReason reason) {
    if (order == null) {
      responses.rejectCancel(clientIndex, clOrdId, origClOrdId, EngineResponses.NO_ORDER_ID, EngineResponses.ORD_STATUS_REJECTED, reason);
    } else {
      byte ordStatus = order.shares == order.originalShares ? EngineResponses.ORD_STATUS_NEW : EngineResponses.ORD_STATUS_PARTIALLY_FILLED;
      responses.rejectCancel(clientIndex, clOrdId, origClOrdId, order.idNumber, ordStatus, reason);
    }
  }

  private static void checkClientIndex(int clientIndex) {
    if (clientIndex < 1 || clientIndex > MAX_CLIENT_INDEX) {
      throw new IllegalArgumentException("client index must be 1.." + MAX_CLIENT_INDEX + ": " + clientIndex);
    }
  }

  EngineResponses responses() {
    return responses;
  }

  // for tests and monitoring

  OrderBook orderBook() {
    return orderBook;
  }

  int freeOrderCount() {
    return orderPool.freeCount();
  }

  int freePriceLevelCount() {
    return priceLevelPool.freeCount();
  }

  // orders resting in the book. public for monitoring
  public int liveOrderCount() {
    return liveOrders.size();
  }

  Order liveOrder(int clientIndex, long clOrdId) {
    return liveOrders.get(clientIndex, clOrdId);
  }
}
