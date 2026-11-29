package com.quant.clob.disruptor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.lmax.disruptor.EventPoller;

final class OutboundRingTest {

  private static final int TIMEOUT_MILLIS = 5_000;

  // test helpers

  private static void publish(OutboundRing ring, int clientIndex) {
    long sequence = ring.claim();
    try {
      ring.get(sequence).clientIndex = clientIndex;
    } finally {
      ring.publish(sequence);
    }
  }

  private static final class Recorder implements EventPoller.Handler<OutboundEvent> {
    final List<Integer> clients = new ArrayList<>();

    @Override
    public boolean onEvent(OutboundEvent event, long sequence, boolean endOfBatch) {
      clients.add(event.clientIndex);
      return true;
    }
  }

  // tests

  @Test
  void defaults_Size65536() {
    assertEquals(65_536, new OutboundRing().size());
  }

  @Test
  void poll_EventsInPublishOrder() {
    OutboundRing ring = new OutboundRing(8);
    Recorder recorder = new Recorder();
    publish(ring, 1);
    publish(ring, 2);
    publish(ring, 3);
    assertEquals(3, ring.poll(recorder));
    assertEquals(List.of(1, 2, 3), recorder.clients);
  }

  @Test
  void poll_EmptyRing_Nothing() {
    OutboundRing ring = new OutboundRing(8);
    Recorder recorder = new Recorder();
    assertEquals(0, ring.poll(recorder));
    publish(ring, 1);
    ring.poll(recorder);
    assertEquals(0, ring.poll(recorder)); // already read
    assertEquals(List.of(1), recorder.clients);
  }

  // slots are reused: many more events than the ring holds, read in between
  @Test
  void poll_ManyMoreEventsThanSlots_AllReadInOrder() {
    OutboundRing ring = new OutboundRing(8);
    Recorder recorder = new Recorder();
    for (int i = 0; i < 1000; i++) {
      publish(ring, i);
      if (i % 5 == 4) ring.poll(recorder);
    }
    ring.poll(recorder);
    assertEquals(1000, recorder.clients.size());
    for (int i = 0; i < 1000; i++) {
      assertEquals(i, recorder.clients.get(i));
    }
  }

  // one wake-up until the consumer has polled, however often the producer signals
  @Test
  void signal_WakesOnceUntilPolled() {
    OutboundRing ring = new OutboundRing(8);
    AtomicInteger wakeUps = new AtomicInteger();
    ring.setWakeUp(wakeUps::incrementAndGet);
    publish(ring, 1);
    ring.signal();
    ring.signal();
    publish(ring, 2);
    ring.signal();
    assertEquals(1, wakeUps.get());

    ring.poll(new Recorder());
    ring.signal();
    assertEquals(2, wakeUps.get());
  }

  // the pending flag is cleared before reading, so an event published during a poll causes another wake-up
  @Test
  void signal_DuringPoll_WakesAgain() {
    OutboundRing ring = new OutboundRing(8);
    AtomicInteger wakeUps = new AtomicInteger();
    ring.setWakeUp(wakeUps::incrementAndGet);
    publish(ring, 1);
    ring.signal();
    ring.poll((event, sequence, endOfBatch) -> {
      ring.signal(); // as if the producer signalled while the consumer was reading
      return true;
    });
    assertEquals(2, wakeUps.get());
  }

  @Test
  void signal_WithoutWakeUpSet_DoesNothing() {
    OutboundRing ring = new OutboundRing(8);
    publish(ring, 1);
    ring.signal();
    assertEquals(1, ring.poll(new Recorder()));
  }

  // a full ring waits for the consumer, and wakes it first so both sides can't end up waiting.
  // a single producer ring may only ever be claimed from one thread (the Disruptor asserts it), so
  // the producer thread does all the publishing
  @Test
  void claim_RingFull_WakesConsumerAndWaits() throws InterruptedException {
    OutboundRing ring = new OutboundRing(4);
    Recorder recorder = new Recorder();
    AtomicInteger wakeUps = new AtomicInteger();
    ring.setWakeUp(wakeUps::incrementAndGet);

    AtomicLong fifthPublished = new AtomicLong(-1);
    Thread producer = new Thread(() -> {
      for (int i = 1; i <= 4; i++) publish(ring, i); // fills the ring without signalling
      publish(ring, 5);
      fifthPublished.set(System.nanoTime());
    });
    producer.start();
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
    while (wakeUps.get() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
    assertEquals(1, wakeUps.get());
    Thread.sleep(50);
    assertEquals(-1, fifthPublished.get()); // still waiting for space

    ring.poll(recorder);
    producer.join(TIMEOUT_MILLIS);
    assertEquals(true, fifthPublished.get() > 0);
    ring.poll(recorder);
    assertEquals(List.of(1, 2, 3, 4, 5), recorder.clients);
  }

  // closing frees a producer waiting on a full ring with no consumer left to read it
  @Test
  void close_ReleasesWaitingProducer() throws InterruptedException {
    OutboundRing ring = new OutboundRing(4);
    Thread producer = new Thread(() -> {
      for (int i = 1; i <= 5; i++) publish(ring, i); // the fifth waits for space
    });
    producer.start();
    Thread.sleep(50);
    assertEquals(true, producer.isAlive());

    ring.close();
    producer.join(TIMEOUT_MILLIS);
    assertEquals(false, producer.isAlive());
    assertEquals(true, ring.isClosed());
  }

  @Test
  void close_StopsWakeUps() {
    OutboundRing ring = new OutboundRing(8);
    AtomicInteger wakeUps = new AtomicInteger();
    ring.setWakeUp(wakeUps::incrementAndGet);
    ring.close();
    publish(ring, 1);
    ring.signal();
    assertEquals(0, wakeUps.get());
  }

  @Test
  void publishAndPoll_DoNotAllocate() {
    OutboundRing ring = new OutboundRing(1024);
    EventPoller.Handler<OutboundEvent> handler = (event, sequence, endOfBatch) -> true;
    Runnable wakeUp = () -> { };
    ring.setWakeUp(wakeUp);
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    for (int i = 0; i < 200_000; i++) cycle(ring, handler, i);
    long threadId = Thread.currentThread().threadId();
    long before = threads.getThreadAllocatedBytes(threadId);
    for (int i = 0; i < 100_000; i++) cycle(ring, handler, i);
    assertEquals(0, threads.getThreadAllocatedBytes(threadId) - before);
  }

  private static void cycle(OutboundRing ring, EventPoller.Handler<OutboundEvent> handler, int i) {
    publish(ring, i);
    publish(ring, i);
    ring.signal();
    ring.poll(handler);
  }
}
