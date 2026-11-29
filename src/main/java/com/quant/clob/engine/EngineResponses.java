package com.quant.clob.engine;

/**
 * Replies the engine produces for a client. The engine thread calls these; the implementation
 * delivers them to the client's session (step 9). Values are FIX 4.4 codes so the implementation
 * can write them straight into the reply.
 *
 * Called on the engine thread: an implementation must copy what it needs and must not block.
 */
public interface EngineResponses {

  // 39 OrdStatus on an Order Cancel Reject
  byte ORD_STATUS_NEW = '0';
  byte ORD_STATUS_PARTIALLY_FILLED = '1';
  byte ORD_STATUS_REJECTED = '8';

  // 37 OrderID when the cancel names no live order (written as 37=NONE)
  int NO_ORDER_ID = -1;

  // stub until the outbound path exists (step 9): every reply is dropped
  EngineResponses DISCARD = new EngineResponses() {
    @Override
    public void rejectNewOrder(int clientIndex, int msgSeqNum, NewOrderRejectReason reason) {
    }

    @Override
    public void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, int orderId, byte ordStatus, CancelRejectReason reason) {
    }
  };

  // why a NewOrderSingle got a session Reject (373=99) from the engine
  enum NewOrderRejectReason {
    CL_ORD_ID_NOT_INCREASING, // 58: ClOrdID must be greater than the previous one
    ORDER_BOOK_FULL // 58: Order book full
  }

  // why an Order Cancel Request got an Order Cancel Reject, with its 102 CxlRejReason
  enum CancelRejectReason {
    UNKNOWN_ORDER(1),
    DUPLICATE_CL_ORD_ID(6),
    DOES_NOT_MATCH_ORDER(99); // 54, 55 or 38 differ from the original order

    public final int fixCode;

    CancelRejectReason(int fixCode) {
      this.fixCode = fixCode;
    }
  }

  // called before the engine handles each inbound event, with the session it arrived on, so a reply
  // can be routed back to that session without the engine knowing about sessions
  default void onEventStart(long sessionId) {
  }

  // called after the last event of a Disruptor batch, so replies can be sent on in one go
  default void endOfBatch() {
  }

  // session Reject for a NewOrderSingle: 45 = msgSeqNum, 373 = 99
  void rejectNewOrder(int clientIndex, int msgSeqNum, NewOrderRejectReason reason);

  // Order Cancel Reject: 11 = clOrdId, 41 = origClOrdId, 37 = orderId (or NO_ORDER_ID), 39 = ordStatus, 102 = reason.fixCode
  void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, int orderId, byte ordStatus, CancelRejectReason reason);
}
