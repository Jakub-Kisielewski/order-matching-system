package com.quant.clob.ingress;

import java.time.Duration;
import java.util.function.BooleanSupplier;

import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.ProducerType;
import com.quant.clob.disruptor.InboundEvent;

/**
 * The public face of the ingress layer: a FIX server whose valid orders and cancels are published
 * into the inbound ring. Everything inside (FixServer, sessions, parser, encoder) stays package-private.
 *
 * PRODUCER_TYPE is what the inbound ring must be built with. It follows FixServer's worker thread
 * count, so the two can't drift apart: one worker thread means one publishing thread.
 */
public final class IngressGateway {

  public static final ProducerType PRODUCER_TYPE = FixServer.WORKER_THREADS == 1 ? ProducerType.SINGLE : ProducerType.MULTI;
  public static final String DEFAULT_HOST = FixServer.Config.DEFAULT_HOST;
  public static final int DEFAULT_PORT = FixServer.Config.DEFAULT_PORT;

  private final FixServer server;

  // halted: true once the engine has stopped, e.g. InboundRing::isHalted. orders are then refused as busy
  public IngressGateway(String host, int port, RingBuffer<InboundEvent> ringBuffer, BooleanSupplier halted) {
    DisruptorOrderSink orderSink = new DisruptorOrderSink(ringBuffer, halted, PRODUCER_TYPE == ProducerType.SINGLE);
    server = new FixServer(new FixServer.Config(host, port, true), orderSink, System::currentTimeMillis);
  }

  public void start() throws InterruptedException {
    server.start();
  }

  // logs every client out, waiting up to the RoE's 30 s for their replies
  public void stop() {
    server.stop();
  }

  public void stop(Duration logoutWait) {
    server.stop(logoutWait);
  }

  public int port() {
    return server.port();
  }
}
