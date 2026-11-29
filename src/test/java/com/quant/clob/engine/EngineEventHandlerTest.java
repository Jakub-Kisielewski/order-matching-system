package com.quant.clob.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.quant.clob.disruptor.InboundEvent;

final class EngineEventHandlerTest {

  private final List<String> responses = new ArrayList<>();
  private MatchingEngine engine;
  private EngineEventHandler handler;
  private long sequence;

  @BeforeEach
  void setup() {
    engine = new MatchingEngine(new EngineResponses() {
      @Override
      public void rejectNewOrder(int clientIndex, int msgSeqNum, NewOrderRejectReason reason) {
        responses.add("rejectNewOrder client=" + clientIndex + " seq=" + msgSeqNum + " " + reason);
      }

      @Override
      public void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, int orderId, byte ordStatus, CancelRejectReason reason) {
        responses.add("rejectCancel client=" + clientIndex + " clOrdId=" + clOrdId + " orig=" + origClOrdId
            + " orderId=" + orderId + " status=" + (char) ordStatus + " " + reason);
      }
    }, 100, 50);
    handler = new EngineEventHandler(engine);
  }

  private InboundEvent newOrder(int client, int msgSeqNum, long clOrdId, boolean isBuy, boolean isMarket, int quantity, int priceTicks) {
    InboundEvent event = new InboundEvent();
    event.type = InboundEvent.NEW_ORDER;
    event.clientIndex = client;
    event.msgSeqNum = msgSeqNum;
    event.clOrdId = clOrdId;
    event.origClOrdId = InboundEvent.NOT_SET;
    event.symbolId = 0;
    event.isBuy = isBuy;
    event.isMarketOrder = isMarket;
    event.quantity = quantity;
    event.priceTicks = priceTicks;
    return event;
  }

  private InboundEvent cancel(int client, int msgSeqNum, long clOrdId, long origClOrdId, boolean isBuy, int quantity) {
    InboundEvent event = new InboundEvent();
    event.type = InboundEvent.CANCEL;
    event.clientIndex = client;
    event.msgSeqNum = msgSeqNum;
    event.clOrdId = clOrdId;
    event.origClOrdId = origClOrdId;
    event.symbolId = 0;
    event.isBuy = isBuy;
    event.quantity = quantity;
    event.priceTicks = InboundEvent.NOT_SET;
    return event;
  }

  private void handle(InboundEvent event) {
    handler.onEvent(event, sequence++, true);
  }

  @Test
  void newOrderEvent_RestsInBook() {
    handle(newOrder(3, 2, 1001, true, false, 100, 1050));
    Order order = engine.liveOrder(3, 1001);
    assertEquals(100, order.originalShares);
    assertEquals(1050, order.price);
    assertEquals(true, order.isBuy);
    assertEquals(0, responses.size());
  }

  @Test
  void marketOrderEvent_Matches() {
    handle(newOrder(1, 2, 1, false, false, 10, 1050));
    handle(newOrder(2, 2, 1, true, true, 4, InboundEvent.NOT_SET));
    assertEquals(6, engine.liveOrder(1, 1).shares);
    assertEquals(null, engine.liveOrder(2, 1));
  }

  // the msgSeqNum carried in the event is what the engine's Reject refers to
  @Test
  void newOrderEvent_EngineRejectCarriesMsgSeqNum() {
    handle(newOrder(1, 2, 1001, true, false, 100, 1050));
    handle(newOrder(1, 9, 1001, true, false, 100, 1050));
    assertEquals(List.of("rejectNewOrder client=1 seq=9 CL_ORD_ID_NOT_INCREASING"), responses);
  }

  @Test
  void cancelEvent_RemovesOrder() {
    handle(newOrder(1, 2, 1001, true, false, 100, 1050));
    handle(cancel(1, 3, 1002, 1001, true, 100));
    assertEquals(null, engine.liveOrder(1, 1001));
    assertEquals(0, responses.size());
  }

  @Test
  void cancelEvent_UnknownOrderRejected() {
    handle(cancel(1, 3, 1002, 1001, true, 100));
    assertEquals(List.of("rejectCancel client=1 clOrdId=1002 orig=1001 orderId=-1 status=8 UNKNOWN_ORDER"), responses);
  }

  @Test
  void unknownEventType_Throws() {
    InboundEvent event = newOrder(1, 2, 1001, true, false, 100, 1050);
    event.type = 'X';
    assertThrows(IllegalStateException.class, () -> handle(event));
  }

  // the responses learn each event's session before the engine handles it, and the end of each batch
  @Test
  void responses_ToldSessionBeforeEachEventAndEndOfBatch() {
    List<String> calls = new ArrayList<>();
    MatchingEngine tracked = new MatchingEngine(new EngineResponses() {
      @Override
      public void onEventStart(long sessionId) {
        calls.add("start session=" + sessionId);
      }

      @Override
      public void endOfBatch() {
        calls.add("endOfBatch");
      }

      @Override
      public void rejectNewOrder(int clientIndex, int msgSeqNum, NewOrderRejectReason reason) {
        calls.add("reject seq=" + msgSeqNum);
      }

      @Override
      public void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, int orderId, byte ordStatus, CancelRejectReason reason) {
        calls.add("rejectCancel clOrdId=" + clOrdId);
      }
    }, 100, 50);
    EngineEventHandler trackedHandler = new EngineEventHandler(tracked);

    InboundEvent first = newOrder(1, 2, 5, true, false, 10, 100);
    first.sessionId = 11;
    InboundEvent duplicate = newOrder(1, 3, 5, true, false, 10, 100);
    duplicate.sessionId = 11;
    InboundEvent unknownCancel = cancel(2, 2, 1, 99, true, 10);
    unknownCancel.sessionId = 12;
    trackedHandler.onEvent(first, 0, false);
    trackedHandler.onEvent(duplicate, 1, false);
    trackedHandler.onEvent(unknownCancel, 2, true);

    assertEquals(List.of(
        "start session=11",
        "start session=11", "reject seq=3",
        "start session=12", "rejectCancel clOrdId=1",
        "endOfBatch"), calls);
  }

  // engines replying to responses that ignore the batch hooks (e.g. DISCARD) still work
  @Test
  void responsesWithoutHooks_StillWork() {
    MatchingEngine discarding = new MatchingEngine(EngineResponses.DISCARD, 100, 50);
    EngineEventHandler discardingHandler = new EngineEventHandler(discarding);
    discardingHandler.onEvent(newOrder(1, 2, 5, true, false, 10, 100), 0, true);
    discardingHandler.onEvent(newOrder(1, 3, 5, true, false, 10, 100), 1, true);
    assertEquals(1, discarding.liveOrderCount());
  }
}
