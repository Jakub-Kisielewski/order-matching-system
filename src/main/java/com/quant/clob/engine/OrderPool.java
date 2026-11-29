package com.quant.clob.engine;

/**
 * Every Order the engine will ever use, created once at startup.
 *
 * Free-list: freeIndexes is a stack of the pool positions not in use, so acquire and release are
 * both O(1) and never allocate. Whether an order is free is tracked by the pool, not by any of
 * the order's fields, so an order is never handed out twice.
 */
final class OrderPool {
  private final Order[] orders;
  private final int[] freeIndexes;
  private int freeCount;

  OrderPool(int capacity) {
    if (capacity <= 0) throw new IllegalArgumentException("OrderPool capacity must be positive: " + capacity);
    orders = new Order[capacity];
    freeIndexes = new int[capacity];
    for (int i = 0; i < capacity; i++) {
      orders[i] = new Order(i);
      freeIndexes[i] = capacity - 1 - i; // so the first acquire returns position 0
    }
    freeCount = capacity;
  }

  // a cleared order, or null if every order is in use
  Order acquire() {
    if (freeCount == 0) return null;
    Order order = orders[freeIndexes[--freeCount]];
    order.acquired = true;
    return order;
  }

  // resets the order and makes it available again. releasing an order that isn't from this pool,
  // or releasing it twice, is a bug and throws
  void release(Order order) {
    if (order.poolIndex < 0 || order.poolIndex >= orders.length || orders[order.poolIndex] != order || !order.acquired) {
      throw new IllegalStateException("Releasing an order that is not acquired from this pool: " + order);
    }
    Order.freeOrderObject(order);
    order.acquired = false;
    freeIndexes[freeCount++] = order.poolIndex;
  }

  int freeCount() {
    return freeCount;
  }

  int capacity() {
    return orders.length;
  }
}
