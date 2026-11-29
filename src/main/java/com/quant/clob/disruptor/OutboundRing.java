package com.quant.clob.disruptor;

import java.util.concurrent.atomic.AtomicBoolean;

import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.RingBuffer;

/**
 * The outbound ring: replies from the engine thread (the only producer) to the Netty worker thread.
 *
 * There is no consumer thread. The Netty worker reads the ring with an EventPoller when it is woken,
 * so replies are encoded and written on the thread that owns the sessions, with no extra hop.
 *
 * Waking: the producer publishes any number of events, then calls signal(), normally once per
 * engine batch. signal() runs the wake-up action (set by the consumer, e.g. "schedule a drain on
 * the event loop") only if no wake-up is already pending. poll() clears the pending flag before it
 * reads, so an event published while a drain is running always causes another wake-up and is never
 * left behind.
 *
 * Full ring: claim() waits for space (RoE decision: the engine never drops a reply). Before waiting
 * it signals, so a consumer that hasn't been woken yet is woken, otherwise both sides would wait.
 *
 * close(): once the consumer has gone (shutdown) replies can't be delivered. Closing frees any
 * space the producer is waiting for and makes isClosed() true, so the producer stops publishing.
 */
public final class OutboundRing {

  public static final int DEFAULT_SIZE = 65_536;

  private static final Runnable NO_WAKE_UP = () -> { };

  private final RingBuffer<OutboundEvent> ringBuffer;
  private final EventPoller<OutboundEvent> poller;
  private final AtomicBoolean wakeUpPending = new AtomicBoolean();
  private volatile Runnable wakeUp = NO_WAKE_UP;
  private volatile boolean closed;

  public OutboundRing() {
    this(DEFAULT_SIZE);
  }

  public OutboundRing(int size) {
    ringBuffer = RingBuffer.createSingleProducer(OutboundEvent::new, size);
    poller = ringBuffer.newPoller();
    ringBuffer.addGatingSequences(poller.getSequence()); // the producer must never overwrite an unread reply
  }

  // producer side (engine thread)

  // a slot to fill in. waits if the ring is full, after waking the consumer
  public long claim() {
    if (!ringBuffer.hasAvailableCapacity(1)) signal();
    return ringBuffer.next();
  }

  public OutboundEvent get(long sequence) {
    return ringBuffer.get(sequence);
  }

  public void publish(long sequence) {
    ringBuffer.publish(sequence);
  }

  // wakes the consumer unless a wake-up is already pending
  public void signal() {
    if (wakeUpPending.compareAndSet(false, true)) {
      wakeUp.run();
    }
  }

  public boolean isClosed() {
    return closed;
  }

  // consumer side (Netty worker thread)

  // what signal() should do, e.g. schedule a drain on the event loop. set once by the consumer
  public void setWakeUp(Runnable wakeUp) {
    this.wakeUp = wakeUp;
  }

  // hands every published event to the handler, in order. returns the number handled
  public int poll(EventPoller.Handler<OutboundEvent> handler) {
    wakeUpPending.set(false); // before reading: anything published from now on wakes us again
    long before = poller.getSequence().get();
    try {
      while (poller.poll(handler) == EventPoller.PollState.PROCESSING) {
        // keep going while new events arrive
      }
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("Outbound handler failed", e);
    }
    return (int) (poller.getSequence().get() - before);
  }

  // the consumer has gone: stop the producer publishing and free any space it is waiting for
  public void close() {
    closed = true;
    wakeUp = NO_WAKE_UP;
    poller.getSequence().set(ringBuffer.getCursor());
  }

  public int size() {
    return ringBuffer.getBufferSize();
  }
}
