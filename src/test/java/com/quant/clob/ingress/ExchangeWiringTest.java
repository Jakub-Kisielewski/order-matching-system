package com.quant.clob.ingress;

import static com.quant.clob.ingress.FixTestClient.field;
import static com.quant.clob.ingress.FixTestClient.header;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.lmax.disruptor.EventHandler;
import com.quant.clob.disruptor.InboundEvent;
import com.quant.clob.disruptor.InboundRing;
import com.quant.clob.disruptor.OutboundRing;
import com.quant.clob.engine.EngineEventHandler;
import com.quant.clob.engine.EngineResponses;
import com.quant.clob.engine.MatchingEngine;

// the whole inbound path over real TCP: client → FIX session → ring → engine thread → matching engine
final class ExchangeWiringTest {

  private final RecordingResponses responses = new RecordingResponses();
  private final AtomicInteger halts = new AtomicInteger();
  private final List<FixTestClient> clients = new ArrayList<>();
  private MatchingEngine engine;
  private InboundRing ring;
  private IngressGateway gateway;

  // the same wiring Main will use, in the same start up order: engine and ring first, then the gateway
  private void start(EventHandler<InboundEvent> handler) throws InterruptedException {
    ring = new InboundRing(handler, IngressGateway.PRODUCER_TYPE, halts::incrementAndGet);
    ring.start();
    // the engine here replies to RecordingResponses, so this outbound ring stays empty
    gateway = new IngressGateway("127.0.0.1", 0, ring.ringBuffer(), ring::isHalted, new OutboundRing());
    gateway.start();
  }

  private void start() throws InterruptedException {
    engine = new MatchingEngine(responses, 10_000, 100);
    start(new EngineEventHandler(engine));
  }

  // and the reverse order to shut down
  @AfterEach
  void tearDown() {
    for (FixTestClient client : clients) client.close();
    if (gateway != null) gateway.stop(Duration.ZERO);
    if (ring != null) ring.stop();
  }

  private FixTestClient connect(String compId) throws IOException {
    FixTestClient client = new FixTestClient(gateway.port());
    clients.add(client);
    client.logOn(compId);
    return client;
  }

  private static String limitOrder(String compId, int seq, long clOrdId, int side, int quantity, String price) {
    return "35=D|" + header(compId, seq) + "11=" + clOrdId + "|55=AAPL|54=" + side + "|60=20261128-09:30:00.000|38=" + quantity
        + "|40=2|44=" + price + "|";
  }

  private static String marketOrder(String compId, int seq, long clOrdId, int side, int quantity) {
    return "35=D|" + header(compId, seq) + "11=" + clOrdId + "|55=AAPL|54=" + side + "|60=20261128-09:30:00.000|38=" + quantity + "|40=1|";
  }

  private static String cancel(String compId, int seq, long clOrdId, long origClOrdId, int side, int quantity) {
    return "35=F|" + header(compId, seq) + "41=" + origClOrdId + "|11=" + clOrdId + "|55=AAPL|54=" + side
        + "|60=20261128-09:30:00.000|38=" + quantity + "|";
  }

  private static void awaitTrue(String description, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FixTestClient.TIMEOUT_MILLIS);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for: " + description);
      Thread.sleep(1);
    }
  }

  // called on the engine thread, read on the test thread
  private static final class RecordingResponses implements EngineResponses {
    final List<String> received = new CopyOnWriteArrayList<>();

    @Override
    public void rejectNewOrder(int clientIndex, int msgSeqNum, NewOrderRejectReason reason) {
      received.add("rejectNewOrder client=" + clientIndex + " seq=" + msgSeqNum + " " + reason);
    }

    @Override
    public void rejectCancel(int clientIndex, long clOrdId, long origClOrdId, int orderId, byte ordStatus, CancelRejectReason reason) {
      received.add("rejectCancel client=" + clientIndex + " clOrdId=" + clOrdId + " orig=" + origClOrdId + " " + reason);
    }
  }

  // tests

  @Test
  void order_ReachesEngine() throws Exception {
    start();
    FixTestClient client = connect("CLIENT1");
    client.send(limitOrder("CLIENT1", 2, 1001, 1, 100, "10.50"));
    awaitTrue("order resting in the book", () -> engine.liveOrderCount() == 1);
  }

  @Test
  void orders_FromTwoClients_Match() throws Exception {
    start();
    FixTestClient seller = connect("CLIENT1");
    FixTestClient buyer = connect("CLIENT2");
    seller.send(limitOrder("CLIENT1", 2, 1001, 2, 100, "10.50"));
    awaitTrue("sell resting", () -> engine.liveOrderCount() == 1);
    buyer.send(limitOrder("CLIENT2", 2, 1, 1, 100, "10.50"));
    awaitTrue("both orders filled", () -> engine.liveOrderCount() == 0);
    assertEquals(0, responses.received.size());
  }

  @Test
  void marketOrder_Matches() throws Exception {
    start();
    FixTestClient seller = connect("CLIENT1");
    FixTestClient buyer = connect("CLIENT2");
    seller.send(limitOrder("CLIENT1", 2, 1, 2, 100, "10.50"));
    seller.send(limitOrder("CLIENT1", 3, 2, 2, 100, "10.51"));
    awaitTrue("two sells resting", () -> engine.liveOrderCount() == 2);
    buyer.send(marketOrder("CLIENT2", 2, 1, 1, 150));
    awaitTrue("first sell filled", () -> engine.liveOrderCount() == 1);
  }

  @Test
  void cancel_RemovesOrder() throws Exception {
    start();
    FixTestClient client = connect("CLIENT1");
    client.send(limitOrder("CLIENT1", 2, 1001, 1, 100, "10.50"));
    awaitTrue("order resting", () -> engine.liveOrderCount() == 1); // the count starts at 0, so wait for 1 first
    client.send(cancel("CLIENT1", 3, 1002, 1001, 1, 100));
    awaitTrue("order cancelled", () -> engine.liveOrderCount() == 0);
    assertEquals(0, responses.received.size());
  }

  // the engine's decisions arrive at EngineResponses with the client and sequence number from the wire
  @Test
  void engineRejects_CarryClientAndMsgSeqNum() throws Exception {
    start();
    FixTestClient client = connect("CLIENT7");
    client.send(limitOrder("CLIENT7", 2, 1001, 1, 100, "10.50"));
    client.send(limitOrder("CLIENT7", 3, 1001, 1, 100, "10.50")); // ClOrdID not increasing
    client.send(cancel("CLIENT7", 4, 1002, 999, 1, 100)); // unknown order
    awaitTrue("two engine replies", () -> responses.received.size() == 2);
    assertEquals(List.of(
        "rejectNewOrder client=7 seq=3 CL_ORD_ID_NOT_INCREASING",
        "rejectCancel client=7 clOrdId=1002 orig=999 UNKNOWN_ORDER"), responses.received);
  }

  // with the engine stalled, the ring fills after 4096 orders and the next one gets "Exchange busy".
  // once the engine catches up, orders are accepted again
  @Test
  void ringFull_ExchangeBusyUntilEngineCatchesUp() throws Exception {
    engine = new MatchingEngine(responses, 10_000, 100);
    EngineEventHandler engineHandler = new EngineEventHandler(engine);
    CountDownLatch release = new CountDownLatch(1);
    start((event, sequence, endOfBatch) -> {
      release.await(); // the engine thread stalls on the first event, holding the ring full
      engineHandler.onEvent(event, sequence, endOfBatch);
    });

    FixTestClient client = connect("CLIENT1");
    int ringSize = InboundRing.DEFAULT_SIZE;
    for (int i = 0; i <= ringSize; i++) { // one more order than the ring holds
      client.sendWithoutFlush(limitOrder("CLIENT1", i + 2, i + 1, 1, 1, "10.00"));
    }
    client.flush();

    String reject = client.read(); // only the order that didn't fit gets a reply
    assertEquals("3", field(reject, 35));
    assertEquals(String.valueOf(ringSize + 2), field(reject, 45));
    assertEquals("99", field(reject, 373));
    assertEquals(null, field(reject, 371));
    assertEquals("Exchange busy", field(reject, 58));

    release.countDown();
    awaitTrue("ring drained", () -> engine.liveOrderCount() == ringSize);
    // its ClOrdID wasn't used up, so the refused order can be sent again under a new MsgSeqNum
    client.send(limitOrder("CLIENT1", ringSize + 3, ringSize + 1, 1, 1, "10.00"));
    awaitTrue("resent order accepted", () -> engine.liveOrderCount() == ringSize + 1);
  }

  // an engine bug halts the exchange: later orders are refused instead of piling up unprocessed
  @Test
  void engineFailure_HaltsAndLaterOrdersRefused() throws Exception {
    engine = new MatchingEngine(responses, 10_000, 100);
    EngineEventHandler engineHandler = new EngineEventHandler(engine);
    start((event, sequence, endOfBatch) -> {
      if (event.clOrdId == 666) throw new IllegalStateException("simulated engine bug");
      engineHandler.onEvent(event, sequence, endOfBatch);
    });

    FixTestClient client = connect("CLIENT1");
    client.send(limitOrder("CLIENT1", 2, 666, 1, 100, "10.50"));
    awaitTrue("halted", ring::isHalted);
    assertEquals(1, halts.get());

    client.send(limitOrder("CLIENT1", 3, 667, 1, 100, "10.50"));
    String reject = client.read();
    assertEquals("3", field(reject, 35));
    assertEquals("3", field(reject, 45));
    assertEquals("Exchange busy", field(reject, 58));
    assertEquals(0, engine.liveOrderCount());
  }
}
