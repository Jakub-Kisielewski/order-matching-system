package com.quant.clob.engine;

/**
 * (client, ClOrdID) → resting Order, so a cancel can find the order it names. Only orders that
 * are resting in the book are in the index.
 *
 * Open addressing with linear probing over three parallel arrays, sized once at startup to at
 * least twice maxSize so it is never more than half full. No boxing and no allocation after
 * construction. Removal uses backward-shift deletion: entries after the removed one are moved back
 * so every probe chain stays unbroken, without tombstones that would slow lookups down over a day.
 *
 * clients[i] == EMPTY marks a free slot. Client indexes start at 1, so 0 is never a real key.
 */
final class LiveOrderIndex {
  private static final int EMPTY = 0;

  private final long[] clOrdIds;
  private final int[] clients;
  private final Order[] orders;
  private final int mask;
  private final int maxSize;
  private int size;

  LiveOrderIndex(int maxSize) {
    if (maxSize <= 0) throw new IllegalArgumentException("LiveOrderIndex size must be positive: " + maxSize);
    int capacity = 2;
    while (capacity < maxSize * 2L) {
      capacity <<= 1;
    }
    clOrdIds = new long[capacity];
    clients = new int[capacity];
    orders = new Order[capacity];
    mask = capacity - 1;
    this.maxSize = maxSize;
  }

  Order get(int clientIndex, long clOrdId) {
    int slot = find(clientIndex, clOrdId);
    return slot < 0 ? null : orders[slot];
  }

  // adding a key that is already present, or more than maxSize entries, is a bug and throws
  void put(int clientIndex, long clOrdId, Order order) {
    if (clientIndex == EMPTY) throw new IllegalArgumentException("client index 0 is reserved");
    if (size == maxSize) throw new IllegalStateException("LiveOrderIndex is full: " + maxSize);
    int slot = home(clientIndex, clOrdId);
    while (clients[slot] != EMPTY) {
      if (clients[slot] == clientIndex && clOrdIds[slot] == clOrdId) {
        throw new IllegalStateException("Already indexed: client " + clientIndex + " ClOrdID " + clOrdId);
      }
      slot = (slot + 1) & mask;
    }
    clients[slot] = clientIndex;
    clOrdIds[slot] = clOrdId;
    orders[slot] = order;
    size++;
  }

  // the removed order, or null if the key wasn't present
  Order remove(int clientIndex, long clOrdId) {
    int slot = find(clientIndex, clOrdId);
    if (slot < 0) return null;
    Order removed = orders[slot];
    deleteAt(slot);
    size--;
    return removed;
  }

  int size() {
    return size;
  }

  private int find(int clientIndex, long clOrdId) {
    int slot = home(clientIndex, clOrdId);
    while (clients[slot] != EMPTY) {
      if (clients[slot] == clientIndex && clOrdIds[slot] == clOrdId) return slot;
      slot = (slot + 1) & mask;
    }
    return -1;
  }

  // empties the hole, then walks the rest of the probe chain moving back any entry that would
  // otherwise become unreachable (its home slot is not between the hole and its current slot)
  private void deleteAt(int hole) {
    clients[hole] = EMPTY;
    orders[hole] = null;
    int slot = hole;
    while (true) {
      slot = (slot + 1) & mask;
      if (clients[slot] == EMPTY) return;
      int home = home(clients[slot], clOrdIds[slot]);
      if (!inCyclicRange(home, hole, slot)) {
        clients[hole] = clients[slot];
        clOrdIds[hole] = clOrdIds[slot];
        orders[hole] = orders[slot];
        clients[slot] = EMPTY;
        orders[slot] = null;
        hole = slot;
      }
    }
  }

  // true if position is in (from, to], wrapping around the end of the table
  private static boolean inCyclicRange(int position, int from, int to) {
    return from <= to ? (position > from && position <= to) : (position > from || position <= to);
  }

  // MurmurHash3's 64-bit finaliser, so sequential ClOrdIDs spread across the table
  private int home(int clientIndex, long clOrdId) {
    long h = clOrdId * 31 + clientIndex;
    h ^= h >>> 33;
    h *= 0xff51afd7ed558ccdL;
    h ^= h >>> 33;
    h *= 0xc4ceb9fe1a85ec53L;
    h ^= h >>> 33;
    return (int) h & mask;
  }
}
