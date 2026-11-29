package com.quant.clob.disruptor;

/**
 * One slot of the outbound ring: a reply the engine wants sent to a client, on its way from the
 * engine thread to the client's FIX session (Netty thread). The engine only describes the reply;
 * the session encodes it, because the session owns the outbound sequence number.
 *
 * Routing: sessionId names the session the reply belongs to. A Reject refers to a sequence number
 * of that session, so if the session has gone (disconnected, or the client logged on again) the
 * reply is dropped. NO_SESSION means "the client's current session, whichever it is", which is
 * what ExecutionReports for resting orders will need when they are added.
 *
 * Public fields, overwritten in full on every publish, like InboundEvent.
 */
public final class OutboundEvent {

  // type. ExecutionReports will be added here later
  public static final byte SESSION_REJECT = 1; // 35=3 for a NewOrderSingle the engine refused
  public static final byte ORDER_CANCEL_REJECT = 2; // 35=9

  // rejectReason on a SESSION_REJECT. the session turns these into 58 texts
  public static final byte REJECT_CL_ORD_ID_NOT_INCREASING = 1;
  public static final byte REJECT_ORDER_BOOK_FULL = 2;

  public static final long NO_SESSION = 0; // session IDs start at 1
  public static final int NOT_SET = -1;

  public byte type;
  public int clientIndex; // 1..100
  public long sessionId; // the session the reply belongs to, or NO_SESSION for the client's current session

  // SESSION_REJECT
  public int refSeqNum; // 45: MsgSeqNum of the rejected message
  public byte rejectReason;

  // ORDER_CANCEL_REJECT
  public long clOrdId; // 11 of the cancel request
  public long origClOrdId; // 41
  public int orderId; // 37, NOT_SET writes 37=NONE
  public byte ordStatus; // 39
  public int cxlRejReason; // 102

  // for debugging and test failure messages only: allocates
  @Override
  public String toString() {
    return "OutboundEvent{type=" + type + ", client=" + clientIndex + ", session=" + sessionId + ", refSeqNum=" + refSeqNum
        + ", rejectReason=" + rejectReason + ", clOrdId=" + clOrdId + ", origClOrdId=" + origClOrdId + ", orderId=" + orderId
        + ", ordStatus=" + (char) ordStatus + ", cxlRejReason=" + cxlRejReason + "}";
  }
}
