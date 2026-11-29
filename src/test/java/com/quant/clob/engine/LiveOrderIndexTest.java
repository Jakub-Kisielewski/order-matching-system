package com.quant.clob.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

final class LiveOrderIndexTest {

  private static Order order(int id) {
    Order order = new Order();
    order.idNumber = id;
    return order;
  }

  @Test
  void putGetRemove_Success() {
    LiveOrderIndex index = new LiveOrderIndex(10);
    Order order = order(1);
    index.put(3, 1001, order);
    assertEquals(order, index.get(3, 1001));
    assertEquals(1, index.size());
    assertEquals(order, index.remove(3, 1001));
    assertEquals(null, index.get(3, 1001));
    assertEquals(0, index.size());
  }

  // ClOrdIDs are namespaced per client
  @Test
  void sameClOrdIdDifferentClients_Separate() {
    LiveOrderIndex index = new LiveOrderIndex(10);
    Order first = order(1);
    Order second = order(2);
    index.put(1, 500, first);
    index.put(2, 500, second);
    assertEquals(first, index.get(1, 500));
    assertEquals(second, index.get(2, 500));
    index.remove(1, 500);
    assertEquals(null, index.get(1, 500));
    assertEquals(second, index.get(2, 500));
  }

  @Test
  void missingKeys_ReturnNull() {
    LiveOrderIndex index = new LiveOrderIndex(10);
    index.put(1, 1, order(1));
    assertEquals(null, index.get(1, 2));
    assertEquals(null, index.get(2, 1));
    assertEquals(null, index.remove(1, 2));
    assertEquals(1, index.size());
  }

  @Test
  void put_DuplicateKey_Throws() {
    LiveOrderIndex index = new LiveOrderIndex(10);
    index.put(1, 7, order(1));
    assertThrows(IllegalStateException.class, () -> index.put(1, 7, order(2)));
  }

  @Test
  void put_BeyondMaxSize_Throws() {
    LiveOrderIndex index = new LiveOrderIndex(2);
    index.put(1, 1, order(1));
    index.put(1, 2, order(2));
    assertThrows(IllegalStateException.class, () -> index.put(1, 3, order(3)));
  }

  @Test
  void put_ClientZero_Throws() {
    LiveOrderIndex index = new LiveOrderIndex(2);
    assertThrows(IllegalArgumentException.class, () -> index.put(0, 1, order(1)));
  }

  // full to maxSize, every key still found, then emptied in a different order
  @Test
  void fillAndEmpty_AllKeysFound() {
    int size = 1000;
    LiveOrderIndex index = new LiveOrderIndex(size);
    Order[] orders = new Order[size];
    for (int i = 0; i < size; i++) {
      orders[i] = order(i);
      index.put(1 + i % 100, i, orders[i]);
    }
    for (int i = 0; i < size; i++) {
      assertEquals(orders[i], index.get(1 + i % 100, i), "key " + i);
    }
    for (int i = size - 1; i >= 0; i -= 2) {
      assertEquals(orders[i], index.remove(1 + i % 100, i));
    }
    for (int i = 0; i < size; i++) {
      assertEquals(i % 2 == 0 ? orders[i] : null, index.get(1 + i % 100, i), "key " + i);
    }
  }

  // random puts and removes compared against a HashMap. a small table makes probe chains long and
  // wrap around the end of the table, which is where backward-shift deletion can go wrong
  @Test
  void randomOperations_MatchHashMap() {
    Random random = new Random(7);
    int maxSize = 64;
    LiveOrderIndex index = new LiveOrderIndex(maxSize);
    Map<Long, Order> reference = new HashMap<>();
    List<Long> keys = new ArrayList<>();
    for (int i = 0; i < 200_000; i++) {
      boolean remove = !keys.isEmpty() && (reference.size() == maxSize || random.nextInt(3) == 0);
      if (remove) {
        long key = keys.remove(random.nextInt(keys.size()));
        assertEquals(reference.remove(key), index.remove(client(key), clOrdId(key)));
      } else {
        long key = ((long) (1 + random.nextInt(5)) << 32) | random.nextInt(1_000);
        if (reference.containsKey(key)) continue;
        Order order = order(i);
        reference.put(key, order);
        keys.add(key);
        index.put(client(key), clOrdId(key), order);
      }
      assertEquals(reference.size(), index.size());
      if (i % 1000 == 0) {
        for (Map.Entry<Long, Order> entry : reference.entrySet()) {
          assertEquals(entry.getValue(), index.get(client(entry.getKey()), clOrdId(entry.getKey())));
        }
      }
    }
  }

  @Test
  void operations_DoNotAllocate() {
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    LiveOrderIndex index = new LiveOrderIndex(1024);
    Order order = order(1);
    for (int i = 0; i < 200_000; i++) cycle(index, order, i);

    long threadId = Thread.currentThread().threadId();
    long before = threads.getThreadAllocatedBytes(threadId);
    for (int i = 0; i < 100_000; i++) cycle(index, order, i);
    assertEquals(0, threads.getThreadAllocatedBytes(threadId) - before);
  }

  private static void cycle(LiveOrderIndex index, Order order, int i) {
    index.put(1 + i % 100, i, order);
    index.get(1 + i % 100, i);
    index.remove(1 + i % 100, i);
  }

  private static int client(long key) {
    return (int) (key >>> 32);
  }

  private static long clOrdId(long key) {
    return key & 0xFFFF_FFFFL;
  }
}
