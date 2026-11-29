package com.quant;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import com.lmax.disruptor.RingBuffer;
import com.quant.clob.disruptor.InboundEvent;
import com.quant.clob.disruptor.InboundRing;
import com.quant.clob.engine.EngineEventHandler;
import com.quant.clob.engine.EngineResponses;
import com.quant.clob.engine.MatchingEngine;
import com.quant.clob.ingress.IngressGateway;

/**
 * The whole exchange: matching engine → inbound ring (engine thread) ← FIX gateway (Netty threads).
 *
 * Start up order: the ring and engine first, so they are ready before the first order can arrive,
 * then the gateway. Shut down order is the reverse: the gateway logs every client out and stops
 * reading, then the ring processes whatever is already queued and stops the engine thread.
 *
 * Engine replies are discarded until the outbound path exists (step 9).
 *
 * If the engine halts (an exception on the engine thread), onHalt runs on a new thread named
 * "halt", because the engine thread must not block on shutting the gateway down.
 */
public final class Exchange {

    static final String HALT_THREAD_NAME = "halt";

    private final MatchingEngine engine;
    private final InboundRing ring;
    private final IngressGateway gateway;
    private final AtomicBoolean stopped = new AtomicBoolean();

    public Exchange(String host, int port, Runnable onHalt) {
        engine = new MatchingEngine(EngineResponses.DISCARD);
        ring = new InboundRing(new EngineEventHandler(engine), IngressGateway.PRODUCER_TYPE,
                () -> new Thread(onHalt, HALT_THREAD_NAME).start());
        gateway = new IngressGateway(host, port, ring.ringBuffer(), ring::isHalted);
    }

    // returns once clients can connect. if the gateway can't start (e.g. the port is in use),
    // the engine thread is stopped again before the exception is rethrown
    public void start() throws InterruptedException {
        ring.start();
        try {
            gateway.start();
        } catch (InterruptedException | RuntimeException e) {
            ring.stop();
            throw e;
        }
    }

    // logs clients out (waiting up to the RoE's 30 s for their replies), then stops the engine.
    // safe to call more than once and from any thread, e.g. a shutdown hook
    public void stop() {
        stop(null);
    }

    public void stop(Duration logoutWait) {
        if (!stopped.compareAndSet(false, true)) return;
        if (logoutWait == null) {
            gateway.stop();
        } else {
            gateway.stop(logoutWait);
        }
        ring.stop();
    }

    public int port() {
        return gateway.port();
    }

    public boolean isHalted() {
        return ring.isHalted();
    }

    MatchingEngine engine() {
        return engine;
    }

    // for tests that need to put an event on the ring directly
    RingBuffer<InboundEvent> ringBuffer() {
        return ring.ringBuffer();
    }
}
