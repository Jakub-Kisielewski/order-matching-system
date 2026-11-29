package com.quant.clob.disruptor;

/**
 * One slot of the inbound ring: a NewOrderSingle or Order Cancel Request on its way from a FIX
 * session (Netty thread) to the matching engine (engine thread).
 *
 * The ring creates every InboundEvent once at startup and reuses them forever. Public fields, the
 * usual flyweight style for Disruptor events: the producer overwrites every field on each publish,
 * so there is nothing to reset.
 *
 * This class is the only thing the ingress and engine packages share.
 */
public final class InboundEvent {

  public static final byte NEW_ORDER = 'D';
  public static final byte CANCEL = 'F';
  public static final int NOT_SET = -1; // widens to long for origClOrdId

  public byte type; // NEW_ORDER or CANCEL
  public int clientIndex; // 1..100 for CLIENT1..CLIENT100
  public long sessionId; // the FIX session the message arrived on, so the engine's reply goes back to that session
  public int msgSeqNum; // inbound 34, for the 45 of any Reject the engine sends back
  public long clOrdId; // 11
  public long origClOrdId; // 41, NOT_SET on a new order
  public int symbolId; // 55
  public boolean isBuy; // 54
  public boolean isMarketOrder; // 40, false on a cancel
  public int quantity; // 38
  public int priceTicks; // 44 * 100, NOT_SET on market orders and cancels
  public long transactTime; // 60, UTC epoch milliseconds
  public long publishNanos; // System.nanoTime() just before publishing, for measuring ring latency

  // for debugging and test failure messages only: allocates
  @Override
  public String toString() {
    return "InboundEvent{type=" + (char) type + ", client=" + clientIndex + ", session=" + sessionId + ", seq=" + msgSeqNum + ", clOrdId=" + clOrdId
        + ", origClOrdId=" + origClOrdId + ", symbol=" + symbolId + ", buy=" + isBuy + ", market=" + isMarketOrder
        + ", qty=" + quantity + ", priceTicks=" + priceTicks + "}";
  }
}
