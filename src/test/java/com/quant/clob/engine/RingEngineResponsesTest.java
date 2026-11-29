package com.quant.clob.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.quant.clob.disruptor.InboundEvent;
import com.quant.clob.disruptor.OutboundEvent;
import com.quant.clob.disruptor.OutboundRing;

// the real engine making the decisions, its replies landing in a real outbound ring
final class RingEngineResponsesTest {

  private OutboundRing ring;
  private AtomicInteger wakeUps;
  private MatchingEngine engine;
  private EngineEventHandler handler;
  private long sequence;

  @BeforeEach
  void setup() {
    setup(16, 100, 50);
  }

  private void setup(int ringSize, int maxOrders, int maxPriceLevels) {
    ring = new OutboundRing(ringSize);
    wakeUps = new AtomicInteger();
    ring.setWakeUp(wakeUps::incrementAndGet);
    engine = new MatchingEngine(new RingEngineResponses(ring), maxOrders, maxPriceLevels);
    handler = new EngineEventHandler(engine);
    sequence = 0;
  }

  // test helpers

  private static InboundEvent newOrder(long sessionId, int client, int msgSeqNum, long clOrdId) {
    InboundEvent event = new InboundEvent();
    event.type = InboundEvent.NEW_ORDER;
    event.sessionId = sessionId;
    event.clientIndex = client;
    event.msgSeqNum = msgSeqNum;
    event.clOrdId = clOrdId;
    event.origClOrdId = InboundEvent.NOT_SET;
    event.isBuy = true;
    event.quantity = 10;
    event.priceTicks = 1000;
    return event;
  }

  private static InboundEvent cancel(long sessionId, int client, int msgSeqNum, long clOrdId, long origClOrdId, int quantity) {
    InboundEvent event = new InboundEvent();
    event.type = InboundEvent.CANCEL;
    event.sessionId = sessionId;
    event.clientIndex = client;
    event.msgSeqNum = msgSeqNum;
    event.clOrdId = clOrdId;
    event.origClOrdId = origClOrdId;
    event.isBuy = true;
    event.quantity = quantity;
    event.priceTicks = InboundEvent.NOT_SET;
    return event;
  }

  // handles the events as one Disruptor batch: endOfBatch only on the last
  private void batch(InboundEvent... events) {
    for (int i = 0; i < events.length; i++) {
      handler.onEvent(events[i], sequence++, i == events.length - 1);
    }
  }

  // copies of everything in the ring, since slots are reused
  private List<String> drain() {
    List<String> events = new ArrayList<>();
    ring.poll((event, seq, endOfBatch) -> {
      events.add(event.toString());
      return true;
    });
    return events;
  }

  private static String sessionReject(int client, long session, int refSeqNum, byte reason) {
    OutboundEvent expected = new OutboundEvent();
    expected.type = OutboundEvent.SESSION_REJECT;
    expected.clientIndex = client;
    expected.sessionId = session;
    expected.refSeqNum = refSeqNum;
    expected.rejectReason = reason;
    expected.clOrdId = OutboundEvent.NOT_SET;
    expected.origClOrdId = OutboundEvent.NOT_SET;
    expected.orderId = OutboundEvent.NOT_SET;
    expected.cxlRejReason = OutboundEvent.NOT_SET;
    return expected.toString();
  }

  private static String cancelReject(int client, long session, long clOrdId, long origClOrdId, int orderId, byte ordStatus, int reason) {
    OutboundEvent expected = new OutboundEvent();
    expected.type = OutboundEvent.ORDER_CANCEL_REJECT;
    expected.clientIndex = client;
    expected.sessionId = session;
    expected.refSeqNum = OutboundEvent.NOT_SET;
    expected.clOrdId = clOrdId;
    expected.origClOrdId = origClOrdId;
    expected.orderId = orderId;
    expected.ordStatus = ordStatus;
    expected.cxlRejReason = reason;
    return expected.toString();
  }

  // tests

  @Test
  void clOrdIdNotIncreasing_SessionRejectWithItsSessionAndSeqNum() {
    batch(newOrder(7, 1, 2, 5), newOrder(7, 1, 3, 5));
    assertEquals(List.of(sessionReject(1, 7, 3, OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING)), drain());
  }

  @Test
  void orderBookFull_SessionReject() {
    setup(16, 1, 50);
    batch(newOrder(7, 1, 2, 1), newOrder(7, 1, 3, 2));
    assertEquals(List.of(sessionReject(1, 7, 3, OutboundEvent.REJECT_ORDER_BOOK_FULL)), drain());
  }

  @Test
  void cancelUnknown_CancelRejectWithNoOrderId() {
    batch(cancel(9, 2, 4, 11, 10, 10));
    assertEquals(List.of(cancelReject(2, 9, 11, 10, OutboundEvent.NOT_SET, EngineResponses.ORD_STATUS_REJECTED, 1)), drain());
  }

  @Test
  void cancelDoesNotMatch_CancelRejectWithOrderIdAndStatus() {
    batch(newOrder(9, 2, 2, 10), cancel(9, 2, 3, 11, 10, 99));
    assertEquals(List.of(cancelReject(2, 9, 11, 10, 1, EngineResponses.ORD_STATUS_NEW, 99)), drain());
  }

  @Test
  void cancelDuplicateClOrdId_CancelReject() {
    batch(newOrder(9, 2, 2, 10), cancel(9, 2, 3, 10, 10, 10));
    assertEquals(List.of(cancelReject(2, 9, 10, 10, 1, EngineResponses.ORD_STATUS_NEW, 6)), drain());
  }

  // each reply carries the session of the event that caused it, even within one batch
  @Test
  void repliesInOneBatch_EachCarriesItsOwnSession() {
    batch(newOrder(3, 1, 2, 5), newOrder(3, 1, 3, 5), newOrder(4, 2, 2, 5), newOrder(4, 2, 3, 5), newOrder(5, 1, 4, 1));
    assertEquals(List.of(
        sessionReject(1, 3, 3, OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING),
        sessionReject(2, 4, 3, OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING),
        sessionReject(1, 5, 4, OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING)), drain());
  }

  // accepted orders produce no reply (until ExecutionReports exist), and no wake-up
  @Test
  void acceptedOrders_NoReplyNoWakeUp() {
    batch(newOrder(1, 1, 2, 1), newOrder(1, 1, 3, 2), newOrder(1, 1, 4, 3));
    assertEquals(0, drain().size());
    assertEquals(0, wakeUps.get());
  }

  // the consumer is woken once per batch, not once per reply
  @Test
  void wakeUp_OncePerBatch() {
    batch(newOrder(1, 1, 2, 5), newOrder(1, 1, 3, 5), newOrder(1, 1, 4, 5), newOrder(1, 1, 5, 5));
    assertEquals(1, wakeUps.get());
    assertEquals(3, drain().size());
    batch(newOrder(1, 1, 6, 5));
    assertEquals(2, wakeUps.get());
  }

  // no wake-up before the batch ends: replies are sent on together
  @Test
  void wakeUp_NotBeforeEndOfBatch() {
    handler.onEvent(newOrder(1, 1, 2, 5), sequence++, false);
    handler.onEvent(newOrder(1, 1, 3, 5), sequence++, false);
    assertEquals(0, wakeUps.get());
    handler.onEvent(newOrder(1, 1, 4, 1), sequence++, true);
    assertEquals(1, wakeUps.get());
  }

  // once the gateway has gone, replies are discarded instead of waiting for a consumer that will never read
  @Test
  void closedRing_RepliesDiscarded() {
    setup(4, 100, 50);
    ring.close();
    for (int i = 0; i < 100; i++) {
      batch(newOrder(1, 1, i + 2, 1)); // all but the first are rejected, and nothing blocks
    }
    assertEquals(0, drain().size());
  }

  @Test
  void publishReplies_DoNotAllocate() {
    setup(1024, 100, 50);
    InboundEvent duplicate = newOrder(1, 1, 3, 1);
    InboundEvent unknownCancel = cancel(1, 1, 4, 1, 999, 10);
    batch(newOrder(1, 1, 2, Long.MAX_VALUE - 1)); // from now on every ClOrdID below this is a duplicate
    ring.poll((event, seq, endOfBatch) -> true);
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    for (int i = 0; i < 200_000; i++) cycle(duplicate, unknownCancel);
    long threadId = Thread.currentThread().threadId();
    long before = threads.getThreadAllocatedBytes(threadId);
    for (int i = 0; i < 100_000; i++) cycle(duplicate, unknownCancel);
    assertEquals(0, threads.getThreadAllocatedBytes(threadId) - before);
  }

  private void cycle(InboundEvent duplicate, InboundEvent unknownCancel) {
    handler.onEvent(duplicate, sequence++, false);
    handler.onEvent(unknownCancel, sequence++, true);
    ring.poll(NO_OP);
  }

  private static final com.lmax.disruptor.EventPoller.Handler<OutboundEvent> NO_OP = (event, seq, endOfBatch) -> true;
}
