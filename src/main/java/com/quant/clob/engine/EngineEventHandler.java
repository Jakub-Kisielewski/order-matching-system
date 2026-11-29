package com.quant.clob.engine;

import com.lmax.disruptor.EventHandler;
import com.quant.clob.disruptor.InboundEvent;

/**
 * The inbound ring's consumer: turns each InboundEvent into a MatchingEngine call, on the engine
 * thread. Every engine decision (ClOrdID order, capacity, cancel checks) happens inside the engine,
 * and replies go out through its EngineResponses.
 *
 * Before each event the responses are told which session it came from (onEventStart), and after
 * the last event of a batch they are told the batch is over (endOfBatch), so all the replies from
 * one batch can be sent on together.
 *
 * An event type it doesn't know means a bug in the producer, so it throws, which halts the exchange.
 */
public final class EngineEventHandler implements EventHandler<InboundEvent> {

  private final MatchingEngine engine;
  private final EngineResponses responses;

  public EngineEventHandler(MatchingEngine engine) {
    this.engine = engine;
    this.responses = engine.responses();
  }

  @Override
  public void onEvent(InboundEvent event, long sequence, boolean endOfBatch) {
    responses.onEventStart(event.sessionId);
    switch (event.type) {
      case InboundEvent.NEW_ORDER -> engine.newOrder(event.clientIndex, event.msgSeqNum, event.clOrdId, event.symbolId,
          event.isBuy, event.isMarketOrder, event.quantity, event.priceTicks);
      case InboundEvent.CANCEL -> engine.cancelOrder(event.clientIndex, event.clOrdId, event.origClOrdId, event.symbolId,
          event.isBuy, event.quantity);
      default -> throw new IllegalStateException("Unknown inbound event type " + event.type + " at sequence " + sequence);
    }
    if (endOfBatch) responses.endOfBatch();
  }
}
