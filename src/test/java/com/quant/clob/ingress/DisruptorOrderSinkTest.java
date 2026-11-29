package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.Sequence;
import com.quant.clob.disruptor.InboundEvent;

final class DisruptorOrderSinkTest {

  private static final int RING_SIZE = 8;
  private static final long SESSION_ID = 42;

  private RingBuffer<InboundEvent> ringBuffer;
  private Sequence consumer; // a consumer that only moves when a test moves it, so the ring can fill up
  private AtomicBoolean halted;
  private DisruptorOrderSink sink;

  @BeforeEach
  void setup() {
    ringBuffer = RingBuffer.createSingleProducer(InboundEvent::new, RING_SIZE);
    consumer = new Sequence(-1);
    ringBuffer.addGatingSequences(consumer);
    halted = new AtomicBoolean();
    sink = new DisruptorOrderSink(ringBuffer, halted::get, true);
  }

  // test helpers

  private static FixMessage newOrder(long clOrdId) {
    FixMessage message = new FixMessage();
    message.msgType = FixMessage.MSG_TYPE_NEW_ORDER_SINGLE;
    message.msgSeqNum = 7;
    message.clOrdId = clOrdId;
    message.symbolId = FixMessage.SYMBOL_AAPL;
    message.isBuy = true;
    message.isMarketOrder = false;
    message.quantity = 100;
    message.priceTicks = 1050;
    message.transactTime = 1_795_858_200_000L;
    return message;
  }

  private static FixMessage cancel(long clOrdId, long origClOrdId) {
    FixMessage message = new FixMessage();
    message.msgType = FixMessage.MSG_TYPE_ORDER_CANCEL_REQUEST;
    message.msgSeqNum = 8;
    message.clOrdId = clOrdId;
    message.origClOrdId = origClOrdId;
    message.symbolId = FixMessage.SYMBOL_AAPL;
    message.isBuy = false;
    message.quantity = 50;
    message.transactTime = 1_795_858_201_000L;
    return message;
  }

  // tests

  @Test
  void newOrder_CopiedIntoRing() {
    long before = System.nanoTime();
    assertEquals(true, sink.onNewOrderSingle(3, SESSION_ID, newOrder(1001)));
    assertEquals(0, ringBuffer.getCursor());

    InboundEvent event = ringBuffer.get(0);
    assertEquals(InboundEvent.NEW_ORDER, event.type);
    assertEquals(3, event.clientIndex);
    assertEquals(SESSION_ID, event.sessionId);
    assertEquals(7, event.msgSeqNum);
    assertEquals(1001, event.clOrdId);
    assertEquals(InboundEvent.NOT_SET, event.origClOrdId);
    assertEquals(FixMessage.SYMBOL_AAPL, event.symbolId);
    assertEquals(true, event.isBuy);
    assertEquals(false, event.isMarketOrder);
    assertEquals(100, event.quantity);
    assertEquals(1050, event.priceTicks);
    assertEquals(1_795_858_200_000L, event.transactTime);
    assertEquals(true, event.publishNanos >= before && event.publishNanos <= System.nanoTime());
  }

  @Test
  void marketOrder_CopiedIntoRing() {
    FixMessage message = newOrder(1001);
    message.isMarketOrder = true;
    message.priceTicks = FixMessage.NOT_SET;
    sink.onNewOrderSingle(3, SESSION_ID, message);
    assertEquals(true, ringBuffer.get(0).isMarketOrder);
    assertEquals(FixMessage.NOT_SET, ringBuffer.get(0).priceTicks);
  }

  // every field is written on every publish, so nothing from an earlier event in the same slot survives
  @Test
  void cancel_CopiedIntoRingOverwritingEverything() {
    FixMessage marketOrder = newOrder(1001);
    marketOrder.isMarketOrder = true;
    for (int i = 0; i < RING_SIZE; i++) {
      sink.onNewOrderSingle(3, SESSION_ID, marketOrder);
    }
    consumer.set(RING_SIZE - 1);
    assertEquals(true, sink.onOrderCancelRequest(4, SESSION_ID, cancel(1002, 1001))); // reuses slot 0

    InboundEvent event = ringBuffer.get(RING_SIZE);
    assertEquals(InboundEvent.CANCEL, event.type);
    assertEquals(4, event.clientIndex);
    assertEquals(SESSION_ID, event.sessionId);
    assertEquals(8, event.msgSeqNum);
    assertEquals(1002, event.clOrdId);
    assertEquals(1001, event.origClOrdId);
    assertEquals(false, event.isBuy);
    assertEquals(false, event.isMarketOrder);
    assertEquals(50, event.quantity);
    assertEquals(FixMessage.NOT_SET, event.priceTicks);
    assertEquals(1_795_858_201_000L, event.transactTime);
  }

  @Test
  void ringFull_ReturnsFalseWithoutOverwriting() {
    for (int i = 1; i <= RING_SIZE; i++) {
      assertEquals(true, sink.onNewOrderSingle(1, SESSION_ID, newOrder(i)));
    }
    assertEquals(false, sink.onNewOrderSingle(1, SESSION_ID, newOrder(99)));
    assertEquals(false, sink.onOrderCancelRequest(1, SESSION_ID, cancel(100, 1)));
    assertEquals(RING_SIZE - 1, ringBuffer.getCursor());
    assertEquals(1, ringBuffer.get(0).clOrdId); // the oldest unconsumed event is untouched

    consumer.set(0); // the engine consumes one event, freeing one slot
    assertEquals(true, sink.onNewOrderSingle(1, SESSION_ID, newOrder(101)));
    assertEquals(false, sink.onNewOrderSingle(1, SESSION_ID, newOrder(102)));
  }

  @Test
  void halted_ReturnsFalseAndPublishesNothing() {
    halted.set(true);
    assertEquals(false, sink.onNewOrderSingle(1, SESSION_ID, newOrder(1)));
    assertEquals(false, sink.onOrderCancelRequest(1, SESSION_ID, cancel(2, 1)));
    assertEquals(-1, ringBuffer.getCursor());
  }

  // a single producer ring corrupts silently if two threads publish, so the sink refuses the second thread
  @Test
  void singleProducer_SecondThreadRefused() throws InterruptedException {
    sink.onNewOrderSingle(1, SESSION_ID, newOrder(1));
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread other = new Thread(() -> {
      try {
        sink.onNewOrderSingle(1, SESSION_ID, newOrder(2));
      } catch (Throwable t) {
        thrown.set(t);
      }
    });
    other.start();
    other.join();
    assertEquals(IllegalStateException.class, thrown.get() == null ? null : thrown.get().getClass());
    assertEquals(0, ringBuffer.getCursor());
  }

  @Test
  void multiProducer_AnyThreadAllowed() throws InterruptedException {
    RingBuffer<InboundEvent> multi = RingBuffer.createMultiProducer(InboundEvent::new, RING_SIZE);
    DisruptorOrderSink multiSink = new DisruptorOrderSink(multi, () -> false, false);
    multiSink.onNewOrderSingle(1, SESSION_ID, newOrder(1));
    Thread other = new Thread(() -> multiSink.onNewOrderSingle(1, SESSION_ID, newOrder(2)));
    other.start();
    other.join();
    assertEquals(1, multi.getCursor());
  }

  @Test
  void singleProducerRequiresSingleWorkerThread() {
    assertEquals(1, FixServer.WORKER_THREADS);
    assertEquals(com.lmax.disruptor.dsl.ProducerType.SINGLE, IngressGateway.PRODUCER_TYPE);
  }

  // claim, copy and publish must not allocate. no consumer here, so the ring just wraps around
  @Test
  void publish_DoesNotAllocate() {
    RingBuffer<InboundEvent> wrapping = RingBuffer.createSingleProducer(InboundEvent::new, 4096);
    DisruptorOrderSink wrappingSink = new DisruptorOrderSink(wrapping, halted::get, true);
    FixMessage order = newOrder(1);
    FixMessage cancelRequest = cancel(2, 1);
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    for (int i = 0; i < 200_000; i++) {
      wrappingSink.onNewOrderSingle(1, SESSION_ID, order);
      wrappingSink.onOrderCancelRequest(1, SESSION_ID, cancelRequest);
    }
    long threadId = Thread.currentThread().threadId();
    long before = threads.getThreadAllocatedBytes(threadId);
    for (int i = 0; i < 100_000; i++) {
      wrappingSink.onNewOrderSingle(1, SESSION_ID, order);
      wrappingSink.onOrderCancelRequest(1, SESSION_ID, cancelRequest);
    }
    assertEquals(0, threads.getThreadAllocatedBytes(threadId) - before);
  }
}
