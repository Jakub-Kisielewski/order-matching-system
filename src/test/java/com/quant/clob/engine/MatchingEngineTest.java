package com.quant.clob.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class MatchingEngineTest {

  private static final int AAPL = 0;
  private static final int MAX_ORDERS = 100;
  private static final int MAX_PRICE_LEVELS = 50;

  private RecordingResponses responses;
  private MatchingEngine engine;
  private int msgSeqNum;

  @BeforeEach
  void setup() {
    setup(MAX_ORDERS, MAX_PRICE_LEVELS);
  }

  private void setup(int maxOrders, int maxPriceLevels) {
    responses = new RecordingResponses();
    engine = new MatchingEngine(responses, maxOrders, maxPriceLevels);
    msgSeqNum = 1;
  }

  // test helpers

  private void buy(int client, long clOrdId, int quantity, int price) {
    engine.newOrder(client, ++msgSeqNum, clOrdId, AAPL, true, false, quantity, price);
  }

  private void sell(int client, long clOrdId, int quantity, int price) {
    engine.newOrder(client, ++msgSeqNum, clOrdId, AAPL, false, false, quantity, price);
  }

  private void market(int client, long clOrdId, boolean isBuy, int quantity) {
    engine.newOrder(client, ++msgSeqNum, clOrdId, AAPL, isBuy, true, quantity, 0);
  }

  private void cancel(int client, long clOrdId, long origClOrdId, boolean isBuy, int quantity) {
    engine.cancelOrder(client, clOrdId, origClOrdId, AAPL, isBuy, quantity);
  }

  // every order is either resting (in the book and the index) or back in the pool
  private void assertPoolsConsistent() {
    assertEquals(engine.liveOrderCount(), engine.orderBook().restingOrderCount());
    assertEquals(MAX_ORDERS, engine.freeOrderCount() + engine.liveOrderCount());
    int levels = engine.orderBook().buyTree.size() + engine.orderBook().sellTree.size();
    assertEquals(MAX_PRICE_LEVELS, engine.freePriceLevelCount() + levels);
  }

  private static final class RecordingResponses implements EngineResponses {
    final List<String> received = new ArrayList<>();

    @Override
    public void rejectNewOrder(int clientIndex, int msgSeqNum, NewOrderRejectReason reason) {
      received.add("rejectNewOrder client=" + clientIndex + " seq=" + msgSeqNum + " " + reason);
    }

    @Override
    public void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, int orderId, byte ordStatus, CancelRejectReason reason) {
      received.add("rejectCancel client=" + clientIndex + " clOrdId=" + clOrdId + " orig=" + origClOrdId
          + " orderId=" + orderId + " status=" + (char) ordStatus + " " + reason + "(" + reason.fixCode + ")");
    }
  }

  // new orders

  @Test
  void newOrder_LimitRests_IdAssignedAndIndexed() {
    buy(1, 1, 100, 1050);
    Order order = engine.liveOrder(1, 1);
    assertEquals(1, order.idNumber);
    assertEquals(1, order.clientIndex);
    assertEquals(1, order.clOrdId);
    assertEquals(100, order.shares);
    assertEquals(100, order.originalShares);
    assertEquals(1050, order.price);
    assertEquals(true, order.parentPriceLevel != null);
    assertEquals(MAX_ORDERS - 1, engine.freeOrderCount());
    assertEquals(0, responses.received.size());
    assertPoolsConsistent();
  }

  @Test
  void newOrder_OrderIdsIncreaseAcrossClients() {
    buy(1, 1, 10, 100);
    buy(2, 1, 10, 101);
    sell(1, 2, 10, 200);
    assertEquals(1, engine.liveOrder(1, 1).idNumber);
    assertEquals(2, engine.liveOrder(2, 1).idNumber);
    assertEquals(3, engine.liveOrder(1, 2).idNumber);
  }

  @Test
  void newOrder_FullMatch_BothOrdersBackInPool() {
    sell(1, 1, 10, 100);
    buy(2, 1, 10, 100);
    assertEquals(null, engine.liveOrder(1, 1));
    assertEquals(null, engine.liveOrder(2, 1));
    assertEquals(MAX_ORDERS, engine.freeOrderCount());
    assertEquals(0, engine.orderBook().restingOrderCount());
    assertPoolsConsistent();
  }

  @Test
  void newOrder_PartialFill_RestingOrderKeepsOriginalShares() {
    sell(1, 1, 10, 100);
    buy(2, 1, 4, 100);
    Order resting = engine.liveOrder(1, 1);
    assertEquals(6, resting.shares);
    assertEquals(10, resting.originalShares);
    assertEquals(null, engine.liveOrder(2, 1));
    assertPoolsConsistent();
  }

  // MatchingEngine.executeOrder used to throw for price <= 0, which rejected every market order
  @Test
  void newOrder_MarketOrder_Executes() {
    sell(1, 1, 5, 100);
    sell(1, 2, 5, 101);
    market(2, 1, true, 7);
    assertEquals(null, engine.liveOrder(1, 1));
    assertEquals(3, engine.liveOrder(1, 2).shares);
    assertEquals(null, engine.liveOrder(2, 1));
    assertEquals(0, responses.received.size());
    assertPoolsConsistent();
  }

  @Test
  void newOrder_MarketOrderRemainderDiscarded() {
    sell(1, 1, 5, 100);
    market(2, 1, true, 20);
    assertEquals(0, engine.orderBook().restingOrderCount());
    assertEquals(MAX_ORDERS, engine.freeOrderCount());
    market(2, 2, false, 20); // nothing to match at all
    assertEquals(MAX_ORDERS, engine.freeOrderCount());
    assertPoolsConsistent();
  }

  // ClOrdIDs (RoE: Order identifiers, option C)

  @Test
  void clOrdId_EqualOrLower_Rejected() {
    buy(1, 5, 10, 100);
    buy(1, 5, 10, 100);
    buy(1, 3, 10, 100);
    buy(1, 6, 10, 100);
    assertEquals(List.of(
        "rejectNewOrder client=1 seq=3 CL_ORD_ID_NOT_INCREASING",
        "rejectNewOrder client=1 seq=4 CL_ORD_ID_NOT_INCREASING"), responses.received);
    assertEquals(2, engine.liveOrderCount());
  }

  @Test
  void clOrdId_NamespacedPerClient() {
    buy(1, 5, 10, 100);
    buy(2, 5, 10, 100);
    buy(2, 1, 10, 100); // client 2 already used 5
    assertEquals(List.of("rejectNewOrder client=2 seq=4 CL_ORD_ID_NOT_INCREASING"), responses.received);
    assertEquals(2, engine.liveOrderCount());
  }

  @Test
  void clOrdId_GapsAllowed() {
    buy(1, 1, 1, 100);
    buy(1, 2, 1, 100);
    buy(1, 5, 1, 100);
    buy(1, 9, 1, 100);
    assertEquals(0, responses.received.size());
    assertEquals(4, engine.liveOrderCount());
  }

  @Test
  void clOrdId_StaysUsedAfterOrderFills() {
    sell(1, 10, 5, 100);
    buy(2, 1, 5, 100);
    sell(1, 10, 5, 100); // the order that used 10 is gone, but 10 is still used up
    assertEquals(List.of("rejectNewOrder client=1 seq=4 CL_ORD_ID_NOT_INCREASING"), responses.received);
  }

  // new orders and cancels share one sequence, and a rejected cancel still uses its ClOrdID up
  @Test
  void clOrdId_UsedUpByRejectedCancel() {
    cancel(1, 5, 99, true, 10); // unknown order
    buy(1, 5, 10, 100);
    buy(1, 4, 10, 100);
    buy(1, 6, 10, 100);
    assertEquals(List.of(
        "rejectCancel client=1 clOrdId=5 orig=99 orderId=-1 status=8 UNKNOWN_ORDER(1)",
        "rejectNewOrder client=1 seq=2 CL_ORD_ID_NOT_INCREASING",
        "rejectNewOrder client=1 seq=3 CL_ORD_ID_NOT_INCREASING"), responses.received);
    assertEquals(1, engine.liveOrderCount());
  }

  @Test
  void clOrdId_UsedUpWhenBookFull() {
    setup(1, MAX_PRICE_LEVELS);
    buy(1, 1, 10, 100);
    buy(1, 2, 10, 100); // book full
    cancel(1, 3, 1, true, 10);
    buy(1, 2, 10, 100); // 2 was used up by the rejected order
    assertEquals(List.of(
        "rejectNewOrder client=1 seq=3 ORDER_BOOK_FULL",
        "rejectNewOrder client=1 seq=4 CL_ORD_ID_NOT_INCREASING"), responses.received);
  }

  // capacity limits (RoE: Capacity limits)

  @Test
  void capacity_NoFreeOrder_RejectedBeforeMatching() {
    setup(3, MAX_PRICE_LEVELS);
    sell(1, 1, 10, 100);
    sell(1, 2, 10, 101);
    sell(1, 3, 10, 102);
    buy(2, 1, 10, 100); // would match in full, but there is no order slot for it
    market(2, 2, true, 5);
    assertEquals(List.of(
        "rejectNewOrder client=2 seq=5 ORDER_BOOK_FULL",
        "rejectNewOrder client=2 seq=6 ORDER_BOOK_FULL"), responses.received);
    assertEquals(10, engine.liveOrder(1, 1).shares); // nothing traded

    cancel(1, 4, 3, false, 10);
    buy(2, 3, 10, 100);
    assertEquals(null, engine.liveOrder(1, 1)); // accepted and matched once there was room
  }

  @Test
  void capacity_NoFreePriceLevel_OnlyExistingLevelsAccepted() {
    setup(MAX_ORDERS, 2);
    buy(1, 1, 10, 100);
    sell(1, 2, 10, 200);
    buy(2, 1, 10, 101); // new buy level, none free
    buy(2, 2, 10, 100); // existing buy level
    sell(2, 3, 5, 100); // would match the bid in full, but the sell side has no level at 100
    market(2, 4, false, 5); // market orders never rest, so they need no level
    assertEquals(List.of(
        "rejectNewOrder client=2 seq=4 ORDER_BOOK_FULL",
        "rejectNewOrder client=2 seq=6 ORDER_BOOK_FULL"), responses.received);
    assertEquals(5, engine.liveOrder(1, 1).shares); // the market sell traded against the first bid
    assertEquals(10, engine.liveOrder(2, 2).shares);
  }

  @Test
  void capacity_CancelsNeverRejectedForCapacity() {
    setup(1, 1);
    buy(1, 1, 10, 100);
    cancel(1, 2, 1, true, 10);
    assertEquals(0, responses.received.size());
    assertEquals(0, engine.liveOrderCount());
  }

  // cancels

  @Test
  void cancel_RestingOrder_Removed() {
    buy(1, 1, 10, 100);
    cancel(1, 2, 1, true, 10);
    assertEquals(null, engine.liveOrder(1, 1));
    assertEquals(0, engine.orderBook().buyTree.size());
    assertEquals(MAX_ORDERS, engine.freeOrderCount());
    assertEquals(0, responses.received.size());
    assertPoolsConsistent();
  }

  @Test
  void cancel_Twice_SecondUnknown() {
    buy(1, 1, 10, 100);
    cancel(1, 2, 1, true, 10);
    cancel(1, 3, 1, true, 10);
    assertEquals(List.of("rejectCancel client=1 clOrdId=3 orig=1 orderId=-1 status=8 UNKNOWN_ORDER(1)"), responses.received);
  }

  @Test
  void cancel_FilledOrder_Unknown() {
    sell(1, 1, 10, 100);
    buy(2, 1, 10, 100);
    cancel(1, 2, 1, false, 10);
    assertEquals(List.of("rejectCancel client=1 clOrdId=2 orig=1 orderId=-1 status=8 UNKNOWN_ORDER(1)"), responses.received);
  }

  // another client's order is reported as unknown, so its existence isn't revealed
  @Test
  void cancel_OtherClientsOrder_Unknown() {
    buy(1, 1, 10, 100);
    cancel(2, 1, 1, true, 10);
    assertEquals(List.of("rejectCancel client=2 clOrdId=1 orig=1 orderId=-1 status=8 UNKNOWN_ORDER(1)"), responses.received);
    assertEquals(true, engine.liveOrder(1, 1) != null);
  }

  @Test
  void cancel_DoesNotMatchOrder_Rejected() {
    buy(1, 1, 10, 100);
    cancel(1, 2, 1, false, 10); // wrong side
    cancel(1, 3, 1, true, 9); // wrong quantity
    engine.cancelOrder(1, 4, 1, AAPL + 1, true, 10); // wrong symbol
    assertEquals(List.of(
        "rejectCancel client=1 clOrdId=2 orig=1 orderId=1 status=0 DOES_NOT_MATCH_ORDER(99)",
        "rejectCancel client=1 clOrdId=3 orig=1 orderId=1 status=0 DOES_NOT_MATCH_ORDER(99)",
        "rejectCancel client=1 clOrdId=4 orig=1 orderId=1 status=0 DOES_NOT_MATCH_ORDER(99)"), responses.received);
    assertEquals(true, engine.liveOrder(1, 1) != null);
  }

  // a cancel's 38 must match the quantity originally ordered, not what is left
  @Test
  void cancel_PartiallyFilled_OriginalQuantityRequired() {
    sell(1, 1, 10, 100);
    buy(2, 1, 4, 100);
    cancel(1, 2, 1, false, 6);
    assertEquals(List.of("rejectCancel client=1 clOrdId=2 orig=1 orderId=1 status=1 DOES_NOT_MATCH_ORDER(99)"), responses.received);
    cancel(1, 3, 1, false, 10);
    assertEquals(1, responses.received.size());
    assertEquals(null, engine.liveOrder(1, 1));
    assertPoolsConsistent();
  }

  @Test
  void cancel_DuplicateClOrdId_Rejected() {
    buy(1, 5, 10, 100);
    cancel(1, 5, 5, true, 10); // the cancel's own 11 equals the last ClOrdID
    cancel(1, 2, 99, true, 10); // lower, and naming no live order
    assertEquals(List.of(
        "rejectCancel client=1 clOrdId=5 orig=5 orderId=1 status=0 DUPLICATE_CL_ORD_ID(6)",
        "rejectCancel client=1 clOrdId=2 orig=99 orderId=-1 status=8 DUPLICATE_CL_ORD_ID(6)"), responses.received);
    assertEquals(true, engine.liveOrder(1, 5) != null);
  }

  // invalid input means a bug upstream: the parser never produces these values

  @Test
  void invalidInput_Throws() {
    assertThrows(IllegalArgumentException.class, () -> buy(0, 1, 10, 100));
    assertThrows(IllegalArgumentException.class, () -> buy(101, 1, 10, 100));
    assertThrows(IllegalArgumentException.class, () -> buy(1, 0, 10, 100));
    assertThrows(IllegalArgumentException.class, () -> buy(1, 1, 0, 100));
    assertThrows(IllegalArgumentException.class, () -> buy(1, 1, 10, 0));
    assertThrows(IllegalArgumentException.class, () -> cancel(0, 1, 1, true, 10));
    assertThrows(IllegalArgumentException.class, () -> cancel(1, 0, 1, true, 10));
    assertEquals(MAX_ORDERS, engine.freeOrderCount());
  }

  // pools

  // the filled-order leak from earlier: resting orders filled by an incoming order must all go back
  @Test
  void pools_FilledOrdersReturned_NoLeak() {
    long clOrdId = 1;
    for (int i = 0; i < 5000; i++) {
      sell(1, clOrdId++, 5, 100);
      sell(1, clOrdId++, 5, 100);
      sell(1, clOrdId++, 5, 100);
      buy(2, clOrdId++, 15, 100);
    }
    assertEquals(0, responses.received.size());
    assertEquals(MAX_ORDERS, engine.freeOrderCount());
    assertEquals(MAX_PRICE_LEVELS, engine.freePriceLevelCount());
    assertPoolsConsistent();
  }

  // random new orders, market orders and cancels from several clients. pools must never leak and every
  // reply must be one the situation allows
  @Test
  void randomOperations_PoolsStayConsistent() {
    Random random = new Random(11);
    long[] nextClOrdId = new long[6];
    List<long[]> placed = new ArrayList<>(); // {client, clOrdId, isBuy, quantity}
    for (int i = 0; i < 100_000; i++) {
      int client = 1 + random.nextInt(5);
      long clOrdId = ++nextClOrdId[client];
      int action = random.nextInt(10);
      if (action < 3 && !placed.isEmpty()) {
        long[] target = placed.get(random.nextInt(placed.size()));
        cancel((int) target[0], ++nextClOrdId[(int) target[0]], target[1], target[2] == 1, (int) target[3]);
      } else {
        boolean isBuy = random.nextBoolean();
        int quantity = 1 + random.nextInt(20);
        if (action == 3) {
          market(client, clOrdId, isBuy, quantity);
        } else {
          engine.newOrder(client, ++msgSeqNum, clOrdId, AAPL, isBuy, false, quantity, 90 + random.nextInt(21));
          placed.add(new long[] {client, clOrdId, isBuy ? 1 : 0, quantity});
          if (placed.size() > 500) placed.remove(0);
        }
      }
      assertPoolsConsistent();
    }
    for (String response : responses.received) {
      // ClOrdIDs always increase here and a placed order is cancelled with its own side and quantity,
      // so the only possible replies are a full book or an order that has already gone
      boolean allowed = response.endsWith("ORDER_BOOK_FULL") || response.contains("UNKNOWN_ORDER");
      assertEquals(true, allowed, response);
    }
  }
}
