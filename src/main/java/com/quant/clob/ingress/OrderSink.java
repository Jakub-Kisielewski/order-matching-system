package com.quant.clob.ingress;

/**
 * Where the session handler sends valid application messages (D and F).
 *
 * Called on the connection's Netty thread. The FixMessage is reused for the next frame, so an
 * implementation must copy what it needs before returning (e.g. into a Disruptor event) and must
 * not block.
 *
 * Each method returns true if the message was accepted, or false if it couldn't be queued because
 * the exchange is busy. The session then sends the RoE's "Exchange busy" Reject.
 *
 * sessionId identifies the session the message arrived on, so the engine's reply can be routed back
 * to it (see SessionDirectory).
 */
interface OrderSink {

  boolean onNewOrderSingle(int clientIndex, long sessionId, FixMessage message);

  boolean onOrderCancelRequest(int clientIndex, long sessionId, FixMessage message);
}
