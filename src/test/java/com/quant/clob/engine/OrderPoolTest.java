package com.quant.clob.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

final class OrderPoolTest {

  @Test
  void acquire_AllOrdersDistinct_ThenNull() {
    OrderPool pool = new OrderPool(3);
    Set<Order> acquired = new HashSet<>();
    for (int i = 0; i < 3; i++) {
      Order order = pool.acquire();
      assertEquals(true, order.acquired);
      acquired.add(order);
    }
    assertEquals(3, acquired.size());
    assertEquals(0, pool.freeCount());
    assertEquals(null, pool.acquire());
  }

  // the old pool used price == 0 to mean free, so a market order (price 0) could be handed out twice
  @Test
  void acquire_OrderWithPriceZero_NotHandedOutTwice() {
    OrderPool pool = new OrderPool(2);
    Order marketOrder = pool.acquire();
    marketOrder.isMarketOrder = true;
    marketOrder.price = 0;
    Order next = pool.acquire();
    assertEquals(false, marketOrder == next);
  }

  @Test
  void release_OrderAvailableAgainAndReset() {
    OrderPool pool = new OrderPool(1);
    Order order = pool.acquire();
    order.idNumber = 7;
    order.clientIndex = 3;
    order.clOrdId = 1001;
    order.shares = 10;
    order.originalShares = 10;
    order.price = 1050;
    pool.release(order);

    assertEquals(1, pool.freeCount());
    assertEquals(false, order.acquired);
    Order again = pool.acquire();
    assertEquals(order, again);
    assertEquals(0, again.idNumber);
    assertEquals(0, again.clientIndex);
    assertEquals(0, again.clOrdId);
    assertEquals(0, again.shares);
    assertEquals(0, again.originalShares);
    assertEquals(0, again.price);
  }

  @Test
  void release_Twice_Throws() {
    OrderPool pool = new OrderPool(2);
    Order order = pool.acquire();
    pool.release(order);
    assertThrows(IllegalStateException.class, () -> pool.release(order));
    assertEquals(2, pool.freeCount());
  }

  @Test
  void release_OrderNotFromThisPool_Throws() {
    OrderPool pool = new OrderPool(2);
    OrderPool otherPool = new OrderPool(2);
    assertThrows(IllegalStateException.class, () -> pool.release(new Order()));
    assertThrows(IllegalStateException.class, () -> pool.release(otherPool.acquire()));
  }

  @Test
  void acquireAndRelease_ManyCycles_FreeCountStaysExact() {
    OrderPool pool = new OrderPool(10);
    Order[] held = new Order[10];
    for (int round = 0; round < 1000; round++) {
      int count = 1 + round % 10;
      for (int i = 0; i < count; i++) held[i] = pool.acquire();
      assertEquals(10 - count, pool.freeCount());
      for (int i = 0; i < count; i++) pool.release(held[i]);
      assertEquals(10, pool.freeCount());
    }
  }

  @Test
  void constructor_NonPositiveCapacity_Throws() {
    assertThrows(IllegalArgumentException.class, () -> new OrderPool(0));
  }
}
