package com.quant.clob.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class PriceLevelPoolTest {

  @Test
  void acquire_UntilEmpty_ThenNull() {
    PriceLevelPool pool = new PriceLevelPool(2);
    PriceLevel first = pool.acquire();
    PriceLevel second = pool.acquire();
    assertEquals(false, first == second);
    assertEquals(0, pool.freeCount());
    assertEquals(null, pool.acquire());
  }

  @Test
  void release_LevelAvailableAgainAndReset() {
    PriceLevelPool pool = new PriceLevelPool(1);
    PriceLevel level = pool.acquire();
    level.priceLevel = 1050;
    level.size = 3;
    level.totalVolume = 30;
    level.headOrder = new Order();
    pool.release(level);

    PriceLevel again = pool.acquire();
    assertEquals(level, again);
    assertEquals(0, again.priceLevel);
    assertEquals(0, again.size);
    assertEquals(0, again.totalVolume);
    assertEquals(null, again.headOrder);
  }

  @Test
  void release_TwiceOrForeign_Throws() {
    PriceLevelPool pool = new PriceLevelPool(2);
    PriceLevel level = pool.acquire();
    pool.release(level);
    assertThrows(IllegalStateException.class, () -> pool.release(level));
    assertThrows(IllegalStateException.class, () -> pool.release(new PriceLevel()));
  }
}
