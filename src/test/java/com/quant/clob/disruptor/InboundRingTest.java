package com.quant.clob.disruptor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.ProducerType;

final class InboundRingTest {

  private static final int TIMEOUT_MILLIS = 5_000;

  private InboundRing ring;

  @AfterEach
  void tearDown() {
    if (ring != null) ring.stop();
  }

  // test helpers

  private static void publish(RingBuffer<InboundEvent> ringBuffer, long clOrdId) {
    long sequence = ringBuffer.next();
    try {
      InboundEvent event = ringBuffer.get(sequence);
      event.type = InboundEvent.NEW_ORDER;
      event.clOrdId = clOrdId;
    } finally {
      ringBuffer.publish(sequence);
    }
  }

  private static void awaitTrue(String description, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for: " + description);
      Thread.sleep(1);
    }
  }

  // tests

  @Test
  void defaults_RingSize4096() {
    ring = new InboundRing((event, sequence, endOfBatch) -> { }, ProducerType.SINGLE, () -> { });
    assertEquals(4096, ring.ringBuffer().getBufferSize());
  }

  @Test
  void events_ProcessedInOrderOnEngineThread() throws InterruptedException {
    List<Long> processed = new CopyOnWriteArrayList<>();
    List<String> threads = new CopyOnWriteArrayList<>();
    ring = new InboundRing((event, sequence, endOfBatch) -> {
      processed.add(event.clOrdId);
      threads.add(Thread.currentThread().getName());
    }, ProducerType.SINGLE, () -> { });
    ring.start();

    for (long i = 1; i <= 10_000; i++) {
      publish(ring.ringBuffer(), i); // more than the ring holds, so slots are reused
    }
    awaitTrue("all events processed", () -> processed.size() == 10_000);
    for (int i = 0; i < 10_000; i++) {
      assertEquals(i + 1, processed.get(i));
    }
    assertEquals(List.of(InboundRing.ENGINE_THREAD_NAME), threads.stream().distinct().toList());
    assertEquals(false, ring.isHalted());
  }

  // an exception means the book may be inconsistent: halt instead of carrying on
  @Test
  void handlerThrows_HaltsAndStopsProcessing() throws InterruptedException {
    List<Long> processed = new CopyOnWriteArrayList<>();
    AtomicInteger halts = new AtomicInteger();
    ring = new InboundRing((event, sequence, endOfBatch) -> {
      if (event.clOrdId == 3) throw new IllegalStateException("simulated engine bug");
      processed.add(event.clOrdId);
    }, ProducerType.SINGLE, halts::incrementAndGet);
    ring.start();

    for (long i = 1; i <= 5; i++) {
      publish(ring.ringBuffer(), i);
    }
    awaitTrue("halted", ring::isHalted);
    Thread.sleep(50); // give a wrongly running engine thread time to process events 4 and 5
    assertEquals(List.of(1L, 2L), processed);
    assertEquals(1, halts.get());
  }

  @Test
  void onHaltThrows_StillHalts() throws InterruptedException {
    ring = new InboundRing((event, sequence, endOfBatch) -> {
      throw new IllegalStateException("simulated engine bug");
    }, ProducerType.SINGLE, () -> {
      throw new IllegalStateException("simulated halt failure");
    });
    ring.start();
    publish(ring.ringBuffer(), 1);
    awaitTrue("halted", ring::isHalted);
  }

  // stop() processes everything already published before stopping the engine thread
  @Test
  void stop_DrainsPublishedEvents() {
    AtomicLong processed = new AtomicLong();
    EventHandler<InboundEvent> slowHandler = (event, sequence, endOfBatch) -> {
      if (sequence % 1000 == 0) Thread.sleep(1);
      processed.incrementAndGet();
    };
    ring = new InboundRing(slowHandler, ProducerType.SINGLE, () -> { });
    ring.start();
    for (long i = 1; i <= 20_000; i++) {
      publish(ring.ringBuffer(), i);
    }
    ring.stop();
    assertEquals(20_000, processed.get());
    ring = null;
  }

  // a halted engine can't drain the ring, so stop() must not wait for it
  @Test
  void stop_AfterHalt_ReturnsPromptly() throws InterruptedException {
    ring = new InboundRing((event, sequence, endOfBatch) -> {
      throw new IllegalStateException("simulated engine bug");
    }, ProducerType.SINGLE, () -> { });
    ring.start();
    publish(ring.ringBuffer(), 1);
    publish(ring.ringBuffer(), 2);
    awaitTrue("halted", ring::isHalted);
    long start = System.nanoTime();
    ring.stop();
    assertEquals(true, System.nanoTime() - start < TimeUnit.SECONDS.toNanos(InboundRing.SHUTDOWN_TIMEOUT_SECONDS));
    ring = null;
  }
}
