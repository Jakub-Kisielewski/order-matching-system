package com.quant.clob.ingress;

/**
 * Where the session handler sends valid application messages (D and F).
 *
 * Called on the connection's Netty thread. The FixMessage is reused for the next frame, so an
 * implementation must copy what it needs before returning (e.g. into a Disruptor event) and must
 * not block.
 */
interface OrderSink {

  void onNewOrderSingle(int clientIndex, FixMessage message);

  void onOrderCancelRequest(int clientIndex, FixMessage message);
}
