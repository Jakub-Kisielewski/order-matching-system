package com.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.lmax.disruptor.RingBuffer;
import com.quant.clob.disruptor.InboundEvent;
import com.quant.clob.disruptor.InboundRing;

// the same Exchange that Main starts, over real TCP on a free port
final class ExchangeTest {

  private static final int TIMEOUT_MILLIS = 5_000;

  private Exchange exchange;
  private Socket socket;

  @AfterEach
  void tearDown() throws IOException {
    if (socket != null) socket.close();
    if (exchange != null) exchange.stop(Duration.ZERO);
  }

  // test helpers

  private static String build(String body) {
    String header = "8=FIX.4.4|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : (header + body).replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII)) {
      checksum += b & 0xFF;
    }
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  private void send(String body) throws IOException {
    socket.getOutputStream().write(build(body).replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII));
    socket.getOutputStream().flush();
  }

  // reads whatever arrives until the server closes the connection, with | in place of SOH
  private String readUntilClosed() throws IOException {
    InputStream in = socket.getInputStream();
    return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace('\u0001', '|');
  }

  // reads one message by its BodyLength
  private String readMessage() throws IOException {
    InputStream in = socket.getInputStream();
    StringBuilder header = new StringBuilder();
    int separators = 0;
    while (separators < 2) {
      int b = in.read();
      if (b == -1) throw new IOException("closed after " + header);
      if (b == 0x01) separators++;
      header.append((char) b);
    }
    String headerText = header.toString().replace('\u0001', '|');
    int bodyLength = Integer.parseInt(headerText.substring(headerText.indexOf("9=") + 2, headerText.length() - 1));
    return headerText + new String(in.readNBytes(bodyLength + 7), StandardCharsets.US_ASCII).replace('\u0001', '|');
  }

  private void connectAndLogOn() throws IOException {
    socket = new Socket("127.0.0.1", exchange.port());
    socket.setSoTimeout(TIMEOUT_MILLIS);
    send("35=A|49=CLIENT1|56=EXCH|34=1|52=20261128-09:30:00.000|98=0|108=30|141=Y|");
    String reply = readMessage();
    assertEquals(true, reply.contains("|35=A|"), reply);
  }

  private static void awaitTrue(String description, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for: " + description);
      Thread.sleep(1);
    }
  }

  private static long liveThreadsNamed(String name) {
    return Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && t.getName().equals(name)).count();
  }

  // tests

  @Test
  void start_ClientLogsOnAndOrderReachesEngine() throws Exception {
    exchange = new Exchange("127.0.0.1", 0, () -> { });
    exchange.start();
    connectAndLogOn();
    send("35=D|49=CLIENT1|56=EXCH|34=2|52=20261128-09:30:00.000|11=1|55=AAPL|54=1|60=20261128-09:30:00.000|38=100|40=2|44=10.50|");
    awaitTrue("order resting", () -> exchange.engine().liveOrderCount() == 1);
  }

  @Test
  void stop_LogsClientsOutAndStopsEngineThread() throws Exception {
    long engineThreadsBefore = liveThreadsNamed(InboundRing.ENGINE_THREAD_NAME);
    exchange = new Exchange("127.0.0.1", 0, () -> { });
    exchange.start();
    connectAndLogOn();
    awaitTrue("engine thread started", () -> liveThreadsNamed(InboundRing.ENGINE_THREAD_NAME) == engineThreadsBefore + 1);

    exchange.stop(Duration.ofMillis(200));
    String received = readUntilClosed();
    assertEquals(true, received.contains("|35=5|") && received.contains("|58=Exchange shutting down|"), received);
    awaitTrue("engine thread stopped", () -> liveThreadsNamed(InboundRing.ENGINE_THREAD_NAME) == engineThreadsBefore);
  }

  @Test
  void stop_CalledTwice_Success() throws Exception {
    exchange = new Exchange("127.0.0.1", 0, () -> { });
    exchange.start();
    exchange.stop(Duration.ZERO);
    exchange.stop(Duration.ZERO);
  }

  // a failed start must not leave the engine thread running
  @Test
  void start_PortInUse_EngineThreadStopped() throws Exception {
    exchange = new Exchange("127.0.0.1", 0, () -> { });
    exchange.start();
    long engineThreadsBefore = liveThreadsNamed(InboundRing.ENGINE_THREAD_NAME);

    Exchange second = new Exchange("127.0.0.1", exchange.port(), () -> { });
    assertThrows(IllegalStateException.class, second::start);
    awaitTrue("second engine thread stopped", () -> liveThreadsNamed(InboundRing.ENGINE_THREAD_NAME) == engineThreadsBefore);
  }

  // onHalt must not run on the engine thread: stopping the gateway can block for up to 30 s
  @Test
  void engineHalt_RunsOnHaltOnItsOwnThread() throws Exception {
    AtomicReference<String> haltThread = new AtomicReference<>();
    exchange = new Exchange("127.0.0.1", 0, () -> haltThread.set(Thread.currentThread().getName()));
    exchange.start();

    RingBuffer<InboundEvent> ringBuffer = exchange.ringBuffer();
    long sequence = ringBuffer.next();
    ringBuffer.get(sequence).type = 'X'; // an event type the engine doesn't know: a producer bug
    ringBuffer.publish(sequence);

    awaitTrue("onHalt ran", () -> haltThread.get() != null);
    assertEquals(Exchange.HALT_THREAD_NAME, haltThread.get());
    assertEquals(true, exchange.isHalted());
  }

  // engine replies over TCP (step 9)

  private static String field(String message, int tag) {
    for (String field : message.split("\\|")) {
      if (field.startsWith(tag + "=")) return field.substring(field.indexOf('=') + 1);
    }
    return null;
  }

  private static String header(int seq) {
    return "49=CLIENT1|56=EXCH|34=" + seq + "|52=20261128-09:30:00.000|";
  }

  private static String limitOrder(int seq, long clOrdId, int quantity) {
    return "35=D|" + header(seq) + "11=" + clOrdId + "|55=AAPL|54=1|60=20261128-09:30:00.000|38=" + quantity + "|40=2|44=10.50|";
  }

  private static String cancel(int seq, long clOrdId, long origClOrdId, int quantity) {
    return "35=F|" + header(seq) + "41=" + origClOrdId + "|11=" + clOrdId + "|55=AAPL|54=1|60=20261128-09:30:00.000|38=" + quantity + "|";
  }

  private void startExchange(int maxOrders) throws Exception {
    exchange = new Exchange("127.0.0.1", 0, () -> { }, maxOrders, 100);
    exchange.start();
    connectAndLogOn();
  }

  @Test
  void engineReply_ClOrdIdNotIncreasing_SessionRejectReachesClient() throws Exception {
    startExchange(100);
    send(limitOrder(2, 5, 100));
    send(limitOrder(3, 5, 100));
    String reject = readMessage();
    assertEquals("3", field(reject, 35));
    assertEquals("2", field(reject, 34));
    assertEquals("3", field(reject, 45));
    assertEquals("99", field(reject, 373));
    assertEquals(null, field(reject, 371));
    assertEquals("ClOrdID must be greater than the previous one", field(reject, 58));
  }

  @Test
  void engineReply_OrderBookFull_SessionRejectReachesClient() throws Exception {
    startExchange(1);
    send(limitOrder(2, 1, 100));
    send(limitOrder(3, 2, 100));
    String reject = readMessage();
    assertEquals("3", field(reject, 35));
    assertEquals("3", field(reject, 45));
    assertEquals("Order book full", field(reject, 58));
  }

  @Test
  void engineReply_UnknownOrder_OrderCancelRejectReachesClient() throws Exception {
    startExchange(100);
    send(cancel(2, 11, 10, 100));
    String reject = readMessage();
    assertEquals("9", field(reject, 35));
    assertEquals("NONE", field(reject, 37));
    assertEquals("11", field(reject, 11));
    assertEquals("10", field(reject, 41));
    assertEquals("8", field(reject, 39));
    assertEquals("1", field(reject, 434));
    assertEquals("1", field(reject, 102));
    assertEquals("Unknown order", field(reject, 58));
  }

  @Test
  void engineReply_CancelDoesNotMatch_OrderCancelRejectWithOrderId() throws Exception {
    startExchange(100);
    send(limitOrder(2, 10, 100));
    send(cancel(3, 11, 10, 50)); // wrong quantity
    String reject = readMessage();
    assertEquals("9", field(reject, 35));
    assertEquals("1", field(reject, 37)); // the engine's first order ID
    assertEquals("0", field(reject, 39)); // nothing has filled
    assertEquals("99", field(reject, 102));
    assertEquals("Side, symbol or quantity does not match the order", field(reject, 58));
    assertEquals(1, exchange.engine().liveOrderCount()); // the order is still there
  }

  // replies arrive in the order the engine made them, numbered consecutively
  @Test
  void engineReplies_ManyInOrder() throws Exception {
    startExchange(100);
    send(limitOrder(2, 1_000_000, 1));
    int count = 3_000;
    StringBuilder burst = new StringBuilder();
    for (int i = 0; i < count; i++) {
      burst.append(build(limitOrder(3 + i, 1, 1))); // every one a duplicate ClOrdID
    }
    socket.getOutputStream().write(burst.toString().replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII));
    socket.getOutputStream().flush();
    for (int i = 0; i < count; i++) {
      String reject = readMessage();
      assertEquals(String.valueOf(2 + i), field(reject, 34));
      assertEquals(String.valueOf(3 + i), field(reject, 45));
    }
  }

  // engine replies and the session's own replies share one sequence of outbound numbers
  @Test
  void engineAndSessionReplies_ShareSequenceNumbers() throws Exception {
    startExchange(100);
    send(limitOrder(2, 5, 100));
    send(limitOrder(3, 5, 100)); // engine reply
    send(limitOrder(4, 6, 0)); // invalid quantity: the session rejects it itself
    String first = readMessage();
    String second = readMessage();
    java.util.Set<String> seqNums = java.util.Set.of(field(first, 34), field(second, 34));
    assertEquals(java.util.Set.of("2", "3"), seqNums);
    java.util.Set<String> refSeqNums = java.util.Set.of(field(first, 45), field(second, 45));
    assertEquals(java.util.Set.of("3", "4"), refSeqNums);
  }
}
