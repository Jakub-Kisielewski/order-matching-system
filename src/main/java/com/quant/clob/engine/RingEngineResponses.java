package com.quant.clob.engine;

import com.quant.clob.disruptor.OutboundEvent;
import com.quant.clob.disruptor.OutboundRing;

/**
 * EngineResponses that publish every reply into the outbound ring, for the client's FIX session to
 * encode and send (step 9). Runs on the engine thread, the ring's only producer.
 *
 * The session a reply belongs to comes from the inbound event being handled (onEventStart), so the
 * engine's API stays free of sessions. The consumer is woken once per engine batch (endOfBatch),
 * not once per reply.
 *
 * Claim, fill every field, publish: no allocation. A full ring waits for the consumer (it is never
 * dropped). Once the ring is closed (the exchange is shutting down and no session can receive
 * anything) replies are discarded.
 */
public final class RingEngineResponses implements EngineResponses {

  private final OutboundRing ring;
  private long currentSessionId = OutboundEvent.NO_SESSION;
  private boolean publishedSinceSignal;

  public RingEngineResponses(OutboundRing ring) {
    this.ring = ring;
  }

  @Override
  public void onEventStart(long sessionId) {
    currentSessionId = sessionId;
  }

  @Override
  public void endOfBatch() {
    if (publishedSinceSignal) {
      publishedSinceSignal = false;
      ring.signal();
    }
  }

  @Override
  public void rejectNewOrder(int clientIndex, int msgSeqNum, NewOrderRejectReason reason) {
    if (ring.isClosed()) return;
    long sequence = ring.claim();
    try {
      OutboundEvent event = ring.get(sequence);
      event.type = OutboundEvent.SESSION_REJECT;
      event.clientIndex = clientIndex;
      event.sessionId = currentSessionId;
      event.refSeqNum = msgSeqNum;
      event.rejectReason = switch (reason) {
        case CL_ORD_ID_NOT_INCREASING -> OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING;
        case ORDER_BOOK_FULL -> OutboundEvent.REJECT_ORDER_BOOK_FULL;
      };
      event.clOrdId = OutboundEvent.NOT_SET;
      event.origClOrdId = OutboundEvent.NOT_SET;
      event.orderId = OutboundEvent.NOT_SET;
      event.ordStatus = 0;
      event.cxlRejReason = OutboundEvent.NOT_SET;
    } finally {
      ring.publish(sequence);
    }
    publishedSinceSignal = true;
  }

  @Override
  public void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, int orderId, byte ordStatus, CancelRejectReason reason) {
    if (ring.isClosed()) return;
    long sequence = ring.claim();
    try {
      OutboundEvent event = ring.get(sequence);
      event.type = OutboundEvent.ORDER_CANCEL_REJECT;
      event.clientIndex = clientIndex;
      event.sessionId = currentSessionId;
      event.refSeqNum = OutboundEvent.NOT_SET;
      event.rejectReason = 0;
      event.clOrdId = clOrdId;
      event.origClOrdId = origClOrdId;
      event.orderId = orderId == NO_ORDER_ID ? OutboundEvent.NOT_SET : orderId;
      event.ordStatus = ordStatus;
      event.cxlRejReason = reason.fixCode;
    } finally {
      ring.publish(sequence);
    }
    publishedSinceSignal = true;
  }
}
