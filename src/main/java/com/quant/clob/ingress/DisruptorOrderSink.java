package com.quant.clob.ingress;

import java.util.function.BooleanSupplier;

import com.lmax.disruptor.InsufficientCapacityException;
import com.lmax.disruptor.RingBuffer;
import com.quant.clob.disruptor.InboundEvent;

/**
 * The inbound ring's producer: copies each valid D or F out of the reused FixMessage into a ring
 * slot, on the Netty worker thread.
 *
 * Claim, copy, publish, with no lambda: publishEvent(lambda, ...) can allocate when the lambda
 * captures variables. tryNext() never blocks: a full ring returns false, and the session replies
 * "Exchange busy" (RoE: Exchange busy). Its failure is a preallocated exception, so a full ring
 * doesn't allocate either. A claimed slot is always published, in a finally block: a claimed slot
 * that is never published would stop the engine forever.
 *
 * With a single producer ring only one thread may ever publish. The first publishing thread is
 * remembered and any other thread is refused with an exception, so raising FixServer's worker
 * thread count without changing the producer type fails loudly instead of corrupting the ring.
 */
final class DisruptorOrderSink implements OrderSink {

  private final RingBuffer<InboundEvent> ringBuffer;
  private final BooleanSupplier halted;
  private final boolean singleProducer;
  private Thread producerThread;

  DisruptorOrderSink(RingBuffer<InboundEvent> ringBuffer, BooleanSupplier halted, boolean singleProducer) {
    this.ringBuffer = ringBuffer;
    this.halted = halted;
    this.singleProducer = singleProducer;
  }

  @Override
  public boolean onNewOrderSingle(int clientIndex, long sessionId, FixMessage message) {
    return publish(InboundEvent.NEW_ORDER, clientIndex, sessionId, message);
  }

  @Override
  public boolean onOrderCancelRequest(int clientIndex, long sessionId, FixMessage message) {
    return publish(InboundEvent.CANCEL, clientIndex, sessionId, message);
  }

  private boolean publish(byte type, int clientIndex, long sessionId, FixMessage message) {
    if (singleProducer) checkProducerThread();
    if (halted.getAsBoolean()) return false; // the engine has stopped: queueing more would never be processed

    long sequence;
    try {
      sequence = ringBuffer.tryNext();
    } catch (InsufficientCapacityException ringFull) {
      return false;
    }

    try {
      InboundEvent event = ringBuffer.get(sequence);
      event.type = type;
      event.clientIndex = clientIndex;
      event.sessionId = sessionId;
      event.msgSeqNum = message.msgSeqNum;
      event.clOrdId = message.clOrdId;
      event.origClOrdId = type == InboundEvent.CANCEL ? message.origClOrdId : InboundEvent.NOT_SET;
      event.symbolId = message.symbolId;
      event.isBuy = message.isBuy;
      event.isMarketOrder = type == InboundEvent.NEW_ORDER && message.isMarketOrder;
      event.quantity = message.quantity;
      event.priceTicks = type == InboundEvent.NEW_ORDER ? message.priceTicks : FixMessage.NOT_SET;
      event.transactTime = message.transactTime;
      event.publishNanos = System.nanoTime();
    } finally {
      ringBuffer.publish(sequence);
    }
    return true;
  }

  private void checkProducerThread() {
    Thread current = Thread.currentThread();
    if (producerThread == null) {
      producerThread = current;
    } else if (producerThread != current) {
      throw new IllegalStateException("Single producer ring published from " + current.getName()
          + " after " + producerThread.getName() + ": use ProducerType.MULTI for more than one worker thread");
    }
  }
}
