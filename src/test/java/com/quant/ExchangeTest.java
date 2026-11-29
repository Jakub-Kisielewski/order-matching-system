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
}
