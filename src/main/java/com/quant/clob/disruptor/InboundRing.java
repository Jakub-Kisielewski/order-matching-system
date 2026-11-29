package com.quant.clob.disruptor;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.ExceptionHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.TimeoutException;
import com.lmax.disruptor.WaitStrategy;
import com.lmax.disruptor.YieldingWaitStrategy;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;

/**
 * The inbound Disruptor: a ring of InboundEvents and the single engine thread that consumes them.
 *
 * Defaults are the step 8 decisions: 4096 slots and YieldingWaitStrategy. The producer type comes
 * from whoever publishes (IngressGateway.PRODUCER_TYPE), since only they know how many threads do.
 *
 * Exceptions: an exception from the handler means the book may be inconsistent, so the exchange
 * halts. The exception is logged, isHalted() becomes true, onHalt runs (on the engine thread, so it
 * must not block for long), and the engine thread stops. Producers check isHalted() and stop
 * publishing.
 *
 * Start up: start() before the FIX server. Shut down: stop() after it.
 */
public final class InboundRing {

  public static final int DEFAULT_SIZE = 4096;
  public static final String ENGINE_THREAD_NAME = "engine";
  static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

  private final Disruptor<InboundEvent> disruptor;
  private final Runnable onHalt;
  private volatile boolean halted; // written by the engine thread, read by producers

  public InboundRing(EventHandler<InboundEvent> handler, ProducerType producerType, Runnable onHalt) {
    this(handler, producerType, DEFAULT_SIZE, new YieldingWaitStrategy(), onHalt);
  }

  public InboundRing(EventHandler<InboundEvent> handler, ProducerType producerType, int size, WaitStrategy waitStrategy, Runnable onHalt) {
    this.onHalt = onHalt;
    ThreadFactory engineThread = runnable -> {
      Thread thread = new Thread(runnable, ENGINE_THREAD_NAME);
      thread.setDaemon(false); // keeps the JVM alive while the exchange runs
      return thread;
    };
    disruptor = new Disruptor<>(InboundEvent::new, size, engineThread, producerType, waitStrategy);
    disruptor.setDefaultExceptionHandler(new HaltingExceptionHandler());
    disruptor.handleEventsWith(handler);
  }

  public RingBuffer<InboundEvent> ringBuffer() {
    return disruptor.getRingBuffer();
  }

  public void start() {
    disruptor.start();
  }

  // processes everything already published, then stops the engine thread. call after the
  // producers have stopped. if the engine has halted it can't catch up, so it is stopped directly
  public void stop() {
    if (halted) {
      disruptor.halt();
      return;
    }
    try {
      disruptor.shutdown(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      System.err.println("Engine did not drain the inbound ring within " + SHUTDOWN_TIMEOUT_SECONDS + " s, halting it");
      disruptor.halt();
    }
  }

  public boolean isHalted() {
    return halted;
  }

  private final class HaltingExceptionHandler implements ExceptionHandler<InboundEvent> {

    @Override
    public void handleEventException(Throwable cause, long sequence, InboundEvent event) {
      System.err.println("Engine failed on event " + sequence + " " + event + ", halting the exchange");
      cause.printStackTrace();
      halted = true;
      try {
        onHalt.run();
      } catch (RuntimeException haltFailure) {
        System.err.println("onHalt failed");
        haltFailure.printStackTrace();
      }
      // rethrowing stops the engine thread instead of carrying on with a book that may be inconsistent
      throw new IllegalStateException("Engine halted after event " + sequence, cause);
    }

    @Override
    public void handleOnStartException(Throwable cause) {
      System.err.println("Engine failed to start");
      cause.printStackTrace();
    }

    @Override
    public void handleOnShutdownException(Throwable cause) {
      System.err.println("Engine failed while shutting down");
      cause.printStackTrace();
    }
  }
}
