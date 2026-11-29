package com.quant.clob.ingress;

import java.util.concurrent.RejectedExecutionException;

import com.lmax.disruptor.EventPoller;
import com.quant.clob.disruptor.OutboundEvent;
import com.quant.clob.disruptor.OutboundRing;

import io.netty.channel.EventLoop;

/**
 * Delivers the engine's replies (step 9). Runs on the Netty worker thread, the same thread as every
 * session, so each reply is encoded by its own session with that session's sequence numbers.
 *
 * The engine thread publishes replies into the OutboundRing and signals once per batch. The signal
 * schedules drainTask on the event loop (one Runnable, created once). drain() polls every published
 * reply, routes each one through the SessionDirectory, then flushes every session once, so one
 * engine batch costs one system call per client rather than one per reply.
 *
 * A reply whose session has gone (disconnected, or the client logged on again) is dropped and counted.
 *
 * Adding ExecutionReports later: a new OutboundEvent type, a case in onEvent and a send method on
 * the session. Reports for resting orders would use NO_SESSION so they reach the client's current session.
 */
final class OutboundDispatcher implements EventPoller.Handler<OutboundEvent> {

  private final OutboundRing ring;
  private final SessionDirectory directory;
  private final Runnable drainTask = this::drain;

  private long delivered;
  private long dropped;

  OutboundDispatcher(OutboundRing ring, SessionDirectory directory) {
    this.ring = ring;
    this.directory = directory;
  }

  // from now on the engine's signal schedules a drain on this event loop
  void start(EventLoop eventLoop) {
    ring.setWakeUp(() -> {
      try {
        eventLoop.execute(drainTask);
      } catch (RejectedExecutionException shuttingDown) {
        // the event loop has stopped: nothing can be delivered any more
      }
    });
  }

  void drain() {
    ring.poll(this);
    directory.flushAll();
  }

  @Override
  public boolean onEvent(OutboundEvent event, long sequence, boolean endOfBatch) {
    try {
      FixSessionHandler session = directory.find(event.clientIndex, event.sessionId);
      boolean sent = session != null && switch (event.type) {
        case OutboundEvent.SESSION_REJECT -> session.sendEngineReject(event.refSeqNum, event.rejectReason);
        case OutboundEvent.ORDER_CANCEL_REJECT -> session.sendOrderCancelReject(event.orderId, event.clOrdId,
            event.origClOrdId, event.ordStatus, event.cxlRejReason);
        default -> throw new IllegalStateException("Unknown outbound event type " + event.type);
      };
      if (sent) {
        delivered++;
      } else {
        dropped++;
      }
    } catch (RuntimeException e) {
      // a bug delivering one reply must not stop every later reply: skip it and carry on
      dropped++;
      System.err.println("Failed to deliver outbound event " + sequence + " " + event);
      e.printStackTrace();
    }
    return true;
  }

  long deliveredCount() {
    return delivered;
  }

  long droppedCount() {
    return dropped;
  }
}
