package com.quant.clob.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class OrderBookTest {

  private OrderBook orderBook;
  private PriceLevelPool priceLevelPool;
  private List<Order> filledOrders; // resting orders the book reported as fully filled

  @BeforeEach
  void setup() {
    filledOrders = new ArrayList<>();
    priceLevelPool = new PriceLevelPool(50);
    orderBook = new OrderBook(new HashMap<>(), new HashMap<>(), priceLevelPool, filledOrders::add);
  }

  @Test
  void addOrderToBuyTree_Success() {
    Order order = new Order();
    order.price = 10;
    order.isBuy = true;
    PriceLevel addedToPriceLevel = orderBook.addOrderToBuyTree(order);
    assertEquals(order.price, addedToPriceLevel.priceLevel);
    assertEquals(1, orderBook.buyTree.size());
    assertEquals(1, addedToPriceLevel.size);
  }
  
  @Test
  void addOrderToBuyTree_MultiOrder_Success() {
    Order order = new Order();
    order.price = 10;
    order.isBuy = true;
    Order order2 = new Order();
    order2.price = 10;
    order2.isBuy = true;
    orderBook.addOrderToBuyTree(order);
    PriceLevel addedToPriceLevel = orderBook.addOrderToBuyTree(order2);
    assertEquals(order2.price, addedToPriceLevel.priceLevel);
    assertEquals(1, orderBook.buyTree.size());
    assertEquals(2, addedToPriceLevel.size);
  }

  @Test
  void addOrderToSellTree_Success() {
    Order order = new Order();
    order.price = 10;
    order.isBuy = false;
    PriceLevel addedToPriceLevel = orderBook.addOrderToSellTree(order);
    assertEquals(order.price, addedToPriceLevel.priceLevel);
    assertEquals(1, orderBook.sellTree.size());
    assertEquals(1, addedToPriceLevel.size);
  }

  @Test
  void addOrderToSellTree_MultiOrder_Success() {
    Order order = new Order();
    order.price = 10;
    order.isBuy = false;
    Order order2 = new Order();
    order2.price = 10;
    order2.isBuy = false;
    orderBook.addOrderToSellTree(order);
    PriceLevel addedToPriceLevel = orderBook.addOrderToSellTree(order2);
    assertEquals(order2.price, addedToPriceLevel.priceLevel);
    assertEquals(1, orderBook.sellTree.size());
    assertEquals(2, addedToPriceLevel.size);
  }

  @Test 
  void executeMarketOrder_Success() {
    Order order = new Order();
    order.price = 10;
    order.isBuy = false;
    order.shares = 10;
    orderBook.addOrderToSellTree(order);
    Order orderToFill = new Order();
    orderToFill.price = 10;
    orderToFill.isBuy = true;
    orderToFill.shares = 10;
    orderToFill.isMarketOrder = true;
    orderBook.executeOrder(orderToFill);
    assertEquals(0, orderBook.sellTree.size());
    assertEquals(0, orderToFill.shares);
  }

  @Test 
  void executeLimitOrder_Success() {
    Order order = new Order();
    order.price = 10;
    order.isBuy = false;
    order.shares = 10;
    orderBook.addOrderToSellTree(order);
    Order orderToFill = new Order();
    orderToFill.price = 10;
    orderToFill.isBuy = true;
    orderToFill.shares = 10;
    orderToFill.isMarketOrder = false;
    orderBook.executeOrder(orderToFill);
    assertEquals(0, orderBook.sellTree.size());
    assertEquals(0, orderToFill.shares);
  }

  @Test 
  void executeLimitOrder_Failure() {
    Order order = new Order();
    order.price = 10;
    order.isBuy = false;
    order.shares = 10;
    orderBook.addOrderToSellTree(order);
    Order orderToFill = new Order();
    orderToFill.price = 5;
    orderToFill.isBuy = true;
    orderToFill.shares = 10;
    orderToFill.isMarketOrder = false;
    orderBook.executeOrder(orderToFill);
    assertEquals(1, orderBook.sellTree.size());
    assertEquals(1, orderBook.buyTree.size());
    assertEquals(10, orderToFill.shares);
  }

  @Test
  void executeLimitOrder_SweepMultiplePriceLevels_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = false;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 11;
    order2.isBuy = false;
    order2.shares = 5;
    Order order3 = new Order();
    order3.idNumber = 3;
    order3.price = 12;
    order3.isBuy = false;
    order3.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    orderBook.executeOrder(order3);
    Order orderToFill = new Order();
    orderToFill.idNumber = 4;
    orderToFill.price = 11;
    orderToFill.isBuy = true;
    orderToFill.shares = 15;
    orderToFill.isMarketOrder = false;
    orderBook.executeOrder(orderToFill);
    assertEquals(1, orderBook.sellTree.size());
    assertEquals(order3, orderBook.sellTree.get(12).headOrder);
    assertEquals(1, orderBook.buyTree.size());
    assertEquals(orderToFill, orderBook.buyTree.get(11).headOrder);
    assertEquals(5, orderToFill.shares);
    assertEquals(5, orderBook.buyTree.get(11).totalVolume);
    assertEquals(2, orderBook.restingOrderCount());
    assertEquals(true, order3.parentPriceLevel != null);
    assertEquals(true, orderToFill.parentPriceLevel != null);
    assertEquals(List.of(order1, order2), filledOrders);
    assertEquals(null, order1.parentPriceLevel);
    assertEquals(null, order2.parentPriceLevel);
  }

  @Test
  void cancelOrder_Success() {
    Order order = new Order();
    order.idNumber = 1;
    order.price = 10;
    order.isBuy = true;
    order.shares = 10;
    orderBook.executeOrder(order);
    orderBook.cancelOrder(order);
    assertEquals(0, orderBook.buyTree.size());
    assertEquals(0, orderBook.restingOrderCount());
    assertEquals(null, order.parentPriceLevel);
    assertEquals(0, filledOrders.size()); // a cancel is not a fill
  }

  @Test
  void cancelOrder_CancelHeadOrder_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = false;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 10;
    order2.isBuy = false;
    order2.shares = 5;
    Order order3 = new Order();
    order3.idNumber = 3;
    order3.price = 10;
    order3.isBuy = false;
    order3.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    orderBook.executeOrder(order3);
    orderBook.cancelOrder(order1);
    PriceLevel priceLevel = orderBook.sellTree.get(10);
    assertEquals(2, priceLevel.size);
    assertEquals(order2, priceLevel.headOrder);
    assertEquals(order3, priceLevel.tailOrder);
    assertEquals(10, priceLevel.totalVolume);
    assertEquals(2, orderBook.restingOrderCount());
    assertEquals(null, order1.parentPriceLevel);
    assertEquals(null, order1.nextOrder);
    assertEquals(null, order2.prevOrder);
  }

  @Test
  void cancelOrder_CancelMiddleOrder_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = false;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 10;
    order2.isBuy = false;
    order2.shares = 5;
    Order order3 = new Order();
    order3.idNumber = 3;
    order3.price = 10;
    order3.isBuy = false;
    order3.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    orderBook.executeOrder(order3);
    orderBook.cancelOrder(order2);
    PriceLevel priceLevel = orderBook.sellTree.get(10);
    assertEquals(2, priceLevel.size);
    assertEquals(order1, priceLevel.headOrder);
    assertEquals(order3, priceLevel.tailOrder);
    assertEquals(order3, order1.nextOrder);
    assertEquals(order1, order3.prevOrder);
    assertEquals(10, priceLevel.totalVolume);
    assertEquals(2, orderBook.restingOrderCount());
    assertEquals(null, order2.parentPriceLevel);
    assertEquals(null, order2.nextOrder);
    assertEquals(null, order2.prevOrder);
  }

  @Test
  void cancelOrder_CancelTailOrder_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = false;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 10;
    order2.isBuy = false;
    order2.shares = 5;
    Order order3 = new Order();
    order3.idNumber = 3;
    order3.price = 10;
    order3.isBuy = false;
    order3.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    orderBook.executeOrder(order3);
    orderBook.cancelOrder(order3);
    PriceLevel priceLevel = orderBook.sellTree.get(10);
    assertEquals(2, priceLevel.size);
    assertEquals(order1, priceLevel.headOrder);
    assertEquals(order2, priceLevel.tailOrder);
    assertEquals(null, order2.nextOrder);
    assertEquals(10, priceLevel.totalVolume);
    assertEquals(2, orderBook.restingOrderCount());
    assertEquals(null, order3.parentPriceLevel);
    assertEquals(null, order3.prevOrder);
  }

  // the book reports every resting order it fills and returns every emptied level to the pool
  @Test
  void executeOrder_FilledOrdersReportedAndLevelsRecycled_Success() {
    int idNumber = 1;
    for (int i = 0; i < 5000; i++) {
      List<Order> resting = new ArrayList<>();
      for (int j = 0; j < 3; j++) {
        Order restingOrder = new Order();
        restingOrder.idNumber = idNumber++;
        restingOrder.price = 10 + (i % 7);
        restingOrder.isBuy = false;
        restingOrder.shares = 5;
        assertEquals(true, orderBook.executeOrder(restingOrder));
        resting.add(restingOrder);
      }
      Order orderToFill = new Order();
      orderToFill.idNumber = idNumber++;
      orderToFill.price = 10 + (i % 7);
      orderToFill.isBuy = true;
      orderToFill.shares = 15;
      assertEquals(false, orderBook.executeOrder(orderToFill));
      assertEquals(resting, filledOrders);
      filledOrders.clear();
    }
    assertEquals(0, orderBook.sellTree.size());
    assertEquals(0, orderBook.buyTree.size());
    assertEquals(0, orderBook.restingOrderCount());
    assertEquals(priceLevelPool.capacity(), priceLevelPool.freeCount());
  }

  @Test
  void executeOrder_ReturnsWhetherOrderRested() {
    Order sell = new Order();
    sell.price = 10;
    sell.shares = 10;
    assertEquals(true, orderBook.executeOrder(sell));

    Order partialBuy = new Order();
    partialBuy.price = 10;
    partialBuy.isBuy = true;
    partialBuy.shares = 4;
    assertEquals(false, orderBook.executeOrder(partialBuy)); // filled in full against the resting sell

    Order marketBuy = new Order();
    marketBuy.isBuy = true;
    marketBuy.isMarketOrder = true;
    marketBuy.shares = 100; // more than the book holds: the remainder is discarded, never rested
    assertEquals(false, orderBook.executeOrder(marketBuy));
    assertEquals(94, marketBuy.shares);
    assertEquals(0, orderBook.restingOrderCount());

    Order limitBuy = new Order();
    limitBuy.price = 9;
    limitBuy.isBuy = true;
    limitBuy.shares = 1;
    assertEquals(true, orderBook.executeOrder(limitBuy));
    assertEquals(1, orderBook.restingOrderCount());
  }

  @Test
  void hasRoomToRest_PriceLevelPoolEmpty_OnlyExistingLevelsHaveRoom() {
    OrderBook smallBook = new OrderBook(new HashMap<>(), new HashMap<>(), new PriceLevelPool(2), filledOrders::add);
    Order buy = new Order();
    buy.isBuy = true;
    buy.price = 10;
    buy.shares = 1;
    smallBook.executeOrder(buy);
    Order sell = new Order();
    sell.price = 20;
    sell.shares = 1;
    smallBook.executeOrder(sell);

    assertEquals(true, smallBook.hasRoomToRest(true, 10)); // existing buy level
    assertEquals(true, smallBook.hasRoomToRest(false, 20)); // existing sell level
    assertEquals(false, smallBook.hasRoomToRest(true, 11)); // would need a new level
    assertEquals(false, smallBook.hasRoomToRest(false, 10)); // 10 exists, but only on the buy side
  }

  @Test
  void cancelOrder_NotResting_Throws() {
    Order order = new Order();
    order.price = 10;
    order.shares = 10;
    assertThrows(IllegalStateException.class, () -> orderBook.cancelOrder(order));
  }

  @Test
  void cancelOrder_LastOrderAtLevel_LevelReturnedToPool() {
    Order order = new Order();
    order.price = 10;
    order.shares = 10;
    orderBook.executeOrder(order);
    assertEquals(priceLevelPool.capacity() - 1, priceLevelPool.freeCount());
    orderBook.cancelOrder(order);
    assertEquals(priceLevelPool.capacity(), priceLevelPool.freeCount());
  }

  @Test
  void getBestBid_OutOfOrderInserts_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = true;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 12;
    order2.isBuy = true;
    order2.shares = 5;
    Order order3 = new Order();
    order3.idNumber = 3;
    order3.price = 11;
    order3.isBuy = true;
    order3.shares = 5;
    orderBook.executeOrder(order1);
    assertEquals(10, orderBook.getBestBid().priceLevel);
    orderBook.executeOrder(order2);
    assertEquals(12, orderBook.getBestBid().priceLevel);
    orderBook.executeOrder(order3);
    assertEquals(12, orderBook.getBestBid().priceLevel);
    assertEquals(null, orderBook.getBestAsk());
  }

  @Test
  void getBestAsk_OutOfOrderInserts_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 12;
    order1.isBuy = false;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 10;
    order2.isBuy = false;
    order2.shares = 5;
    Order order3 = new Order();
    order3.idNumber = 3;
    order3.price = 11;
    order3.isBuy = false;
    order3.shares = 5;
    orderBook.executeOrder(order1);
    assertEquals(12, orderBook.getBestAsk().priceLevel);
    orderBook.executeOrder(order2);
    assertEquals(10, orderBook.getBestAsk().priceLevel);
    orderBook.executeOrder(order3);
    assertEquals(10, orderBook.getBestAsk().priceLevel);
    assertEquals(null, orderBook.getBestBid());
  }

  @Test
  void getBestAsk_BestLevelFilled_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = false;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 11;
    order2.isBuy = false;
    order2.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    Order orderToFill = new Order();
    orderToFill.idNumber = 3;
    orderToFill.isBuy = true;
    orderToFill.shares = 5;
    orderToFill.isMarketOrder = true;
    orderBook.executeOrder(orderToFill);
    assertEquals(11, orderBook.getBestAsk().priceLevel);
    assertEquals(null, orderBook.getBestAsk().betterLevel);
  }

  @Test
  void getBestBid_BestLevelFilled_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 11;
    order1.isBuy = true;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 10;
    order2.isBuy = true;
    order2.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    Order orderToFill = new Order();
    orderToFill.idNumber = 3;
    orderToFill.price = 11;
    orderToFill.isBuy = false;
    orderToFill.shares = 5;
    orderToFill.isMarketOrder = false;
    orderBook.executeOrder(orderToFill);
    assertEquals(10, orderBook.getBestBid().priceLevel);
    assertEquals(null, orderBook.getBestBid().betterLevel);
    assertEquals(null, orderBook.getBestAsk());
  }

  @Test
  void getBestAsk_AllLevelsSwept_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = false;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 11;
    order2.isBuy = false;
    order2.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    Order orderToFill = new Order();
    orderToFill.idNumber = 3;
    orderToFill.price = 12;
    orderToFill.isBuy = true;
    orderToFill.shares = 15;
    orderToFill.isMarketOrder = false;
    orderBook.executeOrder(orderToFill);
    assertEquals(null, orderBook.getBestAsk());
    assertEquals(12, orderBook.getBestBid().priceLevel);
  }

  @Test
  void getBestBid_CancelBestLevel_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 12;
    order1.isBuy = true;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 11;
    order2.isBuy = true;
    order2.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    orderBook.cancelOrder(order1);
    assertEquals(11, orderBook.getBestBid().priceLevel);
    assertEquals(null, orderBook.getBestBid().betterLevel);
    orderBook.cancelOrder(order2);
    assertEquals(null, orderBook.getBestBid());
  }

  @Test
  void getBestBid_CancelMiddleLevel_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 12;
    order1.isBuy = true;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 11;
    order2.isBuy = true;
    order2.shares = 5;
    Order order3 = new Order();
    order3.idNumber = 3;
    order3.price = 10;
    order3.isBuy = true;
    order3.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    orderBook.executeOrder(order3);
    orderBook.cancelOrder(order2);
    PriceLevel bestBid = orderBook.getBestBid();
    assertEquals(12, bestBid.priceLevel);
    assertEquals(10, bestBid.worseLevel.priceLevel);
    assertEquals(bestBid, bestBid.worseLevel.betterLevel);
  }

  @Test
  void getBestBid_CancelWorstLevel_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 12;
    order1.isBuy = true;
    order1.shares = 5;
    Order order2 = new Order();
    order2.idNumber = 2;
    order2.price = 11;
    order2.isBuy = true;
    order2.shares = 5;
    orderBook.executeOrder(order1);
    orderBook.executeOrder(order2);
    orderBook.cancelOrder(order2);
    assertEquals(12, orderBook.getBestBid().priceLevel);
    assertEquals(null, orderBook.getBestBid().worseLevel);
  }

  @Test
  void getBestBid_PartialFillKeepsBestLevel_Success() {
    Order order1 = new Order();
    order1.idNumber = 1;
    order1.price = 10;
    order1.isBuy = true;
    order1.shares = 10;
    orderBook.executeOrder(order1);
    PriceLevel bestBidBefore = orderBook.getBestBid();
    Order orderToFill = new Order();
    orderToFill.idNumber = 2;
    orderToFill.isBuy = false;
    orderToFill.shares = 4;
    orderToFill.isMarketOrder = true;
    orderBook.executeOrder(orderToFill);
    assertEquals(bestBidBefore, orderBook.getBestBid());
    assertEquals(6, orderBook.getBestBid().totalVolume);
  }

  // random mix of limit orders, market orders and cancels.
  // after every operation the best pointers and level links must agree with the trees.
  @Test
  void bestPointers_RandomOperations_Success() {
    Random random = new Random(42);
    int idNumber = 1;
    List<Order> maybeResting = new ArrayList<>(); // orders that rested; some have since been filled
    for (int i = 0; i < 20000; i++) {
      int action = random.nextInt(10);
      Order toCancel = action < 2 ? pickRestingOrder(maybeResting, random) : null;
      if (toCancel != null) {
        orderBook.cancelOrder(toCancel);
      } else {
        Order order = new Order();
        order.idNumber = idNumber++;
        order.isBuy = random.nextBoolean();
        order.shares = 1 + random.nextInt(10);
        order.isMarketOrder = action == 2;
        order.price = order.isMarketOrder ? 0 : 1 + random.nextInt(20);
        if (orderBook.executeOrder(order)) {
          maybeResting.add(order);
        }
      }
      assertBestPointersMatchTrees();
      assertEquals(countRestingOrders(), orderBook.restingOrderCount());
    }
  }

  // a random order still in the book, dropping ones that have filled. null if none are left
  private static Order pickRestingOrder(List<Order> maybeResting, Random random) {
    while (!maybeResting.isEmpty()) {
      int index = random.nextInt(maybeResting.size());
      Order candidate = maybeResting.get(index);
      if (candidate.parentPriceLevel != null) {
        maybeResting.set(index, maybeResting.get(maybeResting.size() - 1));
        maybeResting.remove(maybeResting.size() - 1);
        return candidate;
      }
      maybeResting.set(index, maybeResting.get(maybeResting.size() - 1));
      maybeResting.remove(maybeResting.size() - 1);
    }
    return null;
  }

  private int countRestingOrders() {
    int count = 0;
    for (PriceLevel level : orderBook.buyTree.values()) count += level.size;
    for (PriceLevel level : orderBook.sellTree.values()) count += level.size;
    return count;
  }

  private void assertBestPointersMatchTrees() {
    assertEquals(orderBook.buyTree.isEmpty() ? null : orderBook.buyTree.firstEntry().getValue(), orderBook.getBestBid());
    assertEquals(orderBook.sellTree.isEmpty() ? null : orderBook.sellTree.firstEntry().getValue(), orderBook.getBestAsk());
    assertLevelLinksMatchTree(orderBook.buyTree, orderBook.getBestBid());
    assertLevelLinksMatchTree(orderBook.sellTree, orderBook.getBestAsk());
    if (orderBook.getBestBid() != null && orderBook.getBestAsk() != null) {
      assertEquals(true, orderBook.getBestBid().priceLevel < orderBook.getBestAsk().priceLevel);
    }
  }

  private void assertLevelLinksMatchTree(Map<Integer, PriceLevel> tree, PriceLevel bestLevel) {
    PriceLevel expectedBetterLevel = null;
    PriceLevel currentLevel = bestLevel;
    for (PriceLevel treeLevel : tree.values()) {
      assertEquals(treeLevel, currentLevel);
      assertEquals(expectedBetterLevel, currentLevel.betterLevel);
      expectedBetterLevel = currentLevel;
      currentLevel = currentLevel.worseLevel;
    }
    assertEquals(null, currentLevel);
  }

}