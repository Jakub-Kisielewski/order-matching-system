package com.quant.clob.engine;

import com.lmax.disruptor.EventHandler;
import com.quant.clob.disruptor.InboundEvent;

/**
 * The inbound ring's consumer: turns each InboundEvent into a MatchingEngine call, on the engine
 * thread. Every engine decision (ClOrdID order, capacity, cancel checks) happens inside the engine,
 * and replies go out through its EngineResponses.
 *
 * An event type it doesn't know means a bug in the producer, so it throws, which halts the exchange.
 */
public final class EngineEventHandler implements EventHandler<InboundEvent> {

  private final MatchingEngine engine;

  public EngineEventHandler(MatchingEngine engine) {
    this.engine = engine;
  }

  @Override
  public void onEvent(InboundEvent event, long sequence, boolean endOfBatch) {
    switch (event.type) {
      case InboundEvent.NEW_ORDER -> engine.newOrder(event.clientIndex, event.msgSeqNum, event.clOrdId, event.symbolId,
          event.isBuy, event.isMarketOrder, event.quantity, event.priceTicks);
      case InboundEvent.CANCEL -> engine.cancelOrder(event.clientIndex, event.clOrdId, event.origClOrdId, event.symbolId,
          event.isBuy, event.quantity);
      default -> throw new IllegalStateException("Unknown inbound event type " + event.type + " at sequence " + sequence);
    }
  }
}
