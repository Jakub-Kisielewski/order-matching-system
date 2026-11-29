package com.quant.clob.engine;

/**
 * How the OrderBook tells its owner that an order has left the book by trading. The book only
 * unlinks orders; the owner (MatchingEngine) returns them to the pool and removes them from the
 * live order index.
 */
interface OrderBookListener {

  // a resting order was filled completely and is no longer in the book
  void onRestingOrderFilled(Order order);
}
