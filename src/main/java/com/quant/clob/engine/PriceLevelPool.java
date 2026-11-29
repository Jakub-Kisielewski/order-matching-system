package com.quant.clob.engine;

/**
 * Every PriceLevel the book will ever use, created once at startup. A free-list like OrderPool:
 * O(1) acquire and release, no allocation, and free-ness tracked by the pool.
 */
final class PriceLevelPool {
  private final PriceLevel[] levels;
  private final int[] freeIndexes;
  private int freeCount;

  PriceLevelPool(int capacity) {
    if (capacity <= 0) throw new IllegalArgumentException("PriceLevelPool capacity must be positive: " + capacity);
    levels = new PriceLevel[capacity];
    freeIndexes = new int[capacity];
    for (int i = 0; i < capacity; i++) {
      levels[i] = new PriceLevel(i);
      freeIndexes[i] = capacity - 1 - i;
    }
    freeCount = capacity;
  }

  // a cleared price level, or null if every level is in use
  PriceLevel acquire() {
    if (freeCount == 0) return null;
    PriceLevel level = levels[freeIndexes[--freeCount]];
    level.acquired = true;
    return level;
  }

  void release(PriceLevel level) {
    if (level.poolIndex < 0 || level.poolIndex >= levels.length || levels[level.poolIndex] != level || !level.acquired) {
      throw new IllegalStateException("Releasing a price level that is not acquired from this pool: " + level.priceLevel);
    }
    PriceLevel.freePriceLevelObject(level);
    level.acquired = false;
    freeIndexes[freeCount++] = level.poolIndex;
  }

  int freeCount() {
    return freeCount;
  }

  int capacity() {
    return levels.length;
  }
}
