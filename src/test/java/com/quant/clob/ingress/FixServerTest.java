package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.netty.channel.Channel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.socket.SocketChannel;

// real TCP on the loopback interface. port 0 lets the OS pick a free port, so tests never clash
final class FixServerTest {

  private static final long WALL_TIME = 1_795_858_200_123L; // 2026-11-28T09:30:00.123Z
  private static final int TIMEOUT_MILLIS = 5_000;

  private RecordingOrderSink orderSink;
  private FixServer server;
  private final List<TestClient> clients = new CopyOnWriteArrayList<>();

  @BeforeEach
  void setup() throws InterruptedException {
    orderSink = new RecordingOrderSink();
    server = startServer(true);
  }

  @AfterEach
  void tearDown() {
    for (TestClient client : clients) {
      client.close();
    }
    server.stop(Duration.ZERO);
  }

  // test helpers

  private FixServer startServer(boolean preferEpoll) throws InterruptedException {
    FixServer newServer = new FixServer(new FixServer.Config("127.0.0.1", 0, preferEpoll), orderSink, () -> WALL_TIME);
    newServer.start();
    return newServer;
  }

  private TestClient connect() throws IOException {
    return connect(server);
  }

  private TestClient connect(FixServer target) throws IOException {
    TestClient client = new TestClient(target.port());
    clients.add(client);
    return client;
  }

  private static byte[] fix(String message) {
    return message.replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
  }

  private static String build(String body) {
    String header = "8=FIX.4.4|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : fix(header + body)) {
      checksum += b & 0xFF;
    }
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  private static String header(String senderCompId, int seq) {
    return "49=" + senderCompId + "|56=EXCH|34=" + seq + "|52=20261128-09:30:00.000|";
  }

  private static String logon(String senderCompId) {
    return "35=A|" + header(senderCompId, 1) + "98=0|108=30|141=Y|";
  }

  private static String limitOrder(String senderCompId, int seq, String clOrdId) {
    return "35=D|" + header(senderCompId, seq) + "11=" + clOrdId + "|55=AAPL|54=1|60=20261128-09:30:00.000|38=100|40=2|44=10.50|";
  }

  private static String field(String message, int tag) {
    for (String field : message.split("\\|")) {
      if (field.startsWith(tag + "=")) return field.substring(field.indexOf('=') + 1);
    }
    return null;
  }

  // polls until the condition holds, failing after TIMEOUT_MILLIS. the server works on its own threads
  private static void awaitTrue(String description, java.util.function.BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for: " + description);
      Thread.sleep(5);
    }
  }

  // blocking FIX client over a plain socket. reads use a timeout so a broken test fails instead of hanging
  private static final class TestClient implements AutoCloseable {
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    TestClient(int port) throws IOException {
      socket = new Socket("127.0.0.1", port);
      socket.setSoTimeout(TIMEOUT_MILLIS);
      socket.setTcpNoDelay(true);
      in = socket.getInputStream();
      out = socket.getOutputStream();
    }

    void send(String body) throws IOException {
      out.write(fix(build(body)));
      out.flush();
    }

    void logOn(String senderCompId) throws IOException {
      send(logon(senderCompId));
      String reply = read();
      assertEquals("A", field(reply, 35), "expected a Logon reply, got " + reply);
    }

    // next whole message with SOH shown as |, or null if the server closed the connection
    String read() throws IOException {
      StringBuilder header = new StringBuilder();
      int separators = 0;
      while (separators < 2) { // "8=FIX.4.4|9=<n>|"
        int b = in.read();
        if (b == -1) {
          if (header.length() == 0) return null;
          throw new IOException("connection closed mid message: " + header);
        }
        if (b == 0x01) separators++;
        header.append((char) b);
      }
      String headerText = header.toString().replace('\u0001', '|');
      int bodyLength = Integer.parseInt(headerText.substring(headerText.indexOf("9=") + 2, headerText.length() - 1));
      byte[] rest = in.readNBytes(bodyLength + 7); // body plus "10=nnn|"
      String message = headerText + new String(rest, StandardCharsets.ISO_8859_1).replace('\u0001', '|');
      assertEquals(build(message.substring(headerText.length(), message.lastIndexOf("10="))), message, "BodyLength or CheckSum wrong");
      return message;
    }

    void assertClosedByServer() throws IOException {
      assertEquals(null, read(), "expected the server to close the connection");
    }

    @Override
    public void close() {
      try {
        socket.close();
      } catch (IOException e) {
        // already closed
      }
    }
  }

  // called on the server's worker thread, read on the test thread
  private static final class RecordingOrderSink implements OrderSink {
    final List<String> received = new CopyOnWriteArrayList<>();

    @Override
    public void onNewOrderSingle(int clientIndex, FixMessage message) {
      received.add("D client=" + clientIndex + " clOrdId=" + new String(message.clOrdId, 0, message.clOrdIdLength, StandardCharsets.US_ASCII)
          + " thread=" + Thread.currentThread().getName());
    }

    @Override
    public void onOrderCancelRequest(int clientIndex, FixMessage message) {
      received.add("F client=" + clientIndex);
    }
  }

  // start up

  @Test
  void start_BindsToFreePort() {
    assertEquals(true, server.port() > 0);
  }

  @Test
  void start_UsesEpollWhenAvailable() {
    assertEquals(Epoll.isAvailable(), server.usesEpoll());
  }

  @Test
  void start_PortInUse_Throws() throws InterruptedException {
    FixServer second = new FixServer(new FixServer.Config("127.0.0.1", server.port(), true), orderSink, () -> WALL_TIME);
    IllegalStateException thrown = assertThrows(IllegalStateException.class, second::start);
    // NIO reports java.net.BindException, epoll its own NativeIoException: both are IOExceptions
    assertEquals(true, thrown.getCause() instanceof IOException, String.valueOf(thrown.getCause()));
    assertEquals(true, second.isTerminated(), "a failed start must not leave threads running");
  }

  @Test
  void start_Twice_Throws() {
    assertThrows(IllegalStateException.class, server::start);
  }

  // connections

  @Test
  void logon_OverTcp_LogonReply() throws IOException {
    TestClient client = connect();
    client.send(logon("CLIENT1"));
    String reply = client.read();
    assertEquals("A", field(reply, 35));
    assertEquals("EXCH", field(reply, 49));
    assertEquals("CLIENT1", field(reply, 56));
    assertEquals("1", field(reply, 34));
    assertEquals("20261128-09:30:00.123", field(reply, 52));
    assertEquals(true, server.registry().isLoggedOn(1));
  }

  @Test
  void logon_OverNio_LogonReply() throws IOException, InterruptedException {
    FixServer nioServer = startServer(false);
    try {
      assertEquals(false, nioServer.usesEpoll());
      connect(nioServer).logOn("CLIENT1");
    } finally {
      nioServer.stop(Duration.ZERO);
    }
  }

  @Test
  void connection_TcpNoDelayEnabled() throws IOException, InterruptedException {
    connect().logOn("CLIENT1");
    awaitTrue("one connection", () -> server.connections().size() == 1);
    for (Channel connection : server.connections()) {
      assertEquals(true, ((SocketChannel) connection).config().isTcpNoDelay());
      assertEquals(false, ((SocketChannel) connection).config().isKeepAlive());
    }
  }

  // every connection is served by the single worker thread, so the sink always sees one thread
  @Test
  void orders_TwoClients_ForwardedFromOneThread() throws IOException, InterruptedException {
    TestClient first = connect();
    TestClient second = connect();
    first.logOn("CLIENT1");
    second.logOn("CLIENT2");
    first.send(limitOrder("CLIENT1", 2, "A1"));
    second.send(limitOrder("CLIENT2", 2, "B1"));
    first.send(limitOrder("CLIENT1", 3, "A2"));
    awaitTrue("three orders", () -> orderSink.received.size() == 3);

    List<String> received = orderSink.received;
    assertEquals(true, received.stream().anyMatch(r -> r.startsWith("D client=1 clOrdId=A1 ")), received.toString());
    assertEquals(true, received.stream().anyMatch(r -> r.startsWith("D client=2 clOrdId=B1 ")), received.toString());
    assertEquals(true, received.stream().anyMatch(r -> r.startsWith("D client=1 clOrdId=A2 ")), received.toString());
    assertEquals(1, received.stream().map(r -> r.substring(r.indexOf("thread="))).distinct().count(), received.toString());
  }

  @Test
  void orders_FromOneClient_ForwardedInOrder() throws IOException, InterruptedException {
    TestClient client = connect();
    client.logOn("CLIENT1");
    for (int i = 0; i < 50; i++) {
      client.send(limitOrder("CLIENT1", i + 2, "O" + i));
    }
    awaitTrue("fifty orders", () -> orderSink.received.size() == 50);
    for (int i = 0; i < 50; i++) {
      assertEquals(true, orderSink.received.get(i).startsWith("D client=1 clOrdId=O" + i + " "), orderSink.received.get(i));
    }
  }

  @Test
  void connection_ClientDisconnectsAbruptly_CompIdFreeAgain() throws IOException, InterruptedException {
    TestClient first = connect();
    first.logOn("CLIENT1");
    first.close();
    awaitTrue("registry slot freed", () -> !server.registry().isLoggedOn(1));
    connect().logOn("CLIENT1");
  }

  @Test
  void connection_DuplicateCompIdOverTcp_SecondRefused() throws IOException {
    connect().logOn("CLIENT1");
    TestClient second = connect();
    second.send(logon("CLIENT1"));
    assertEquals("5", field(second.read(), 35));
    second.assertClosedByServer();
  }

  // shut down

  @Test
  void stop_LoggedOnClientReplies_ClosedAndThreadsStopped() throws Exception {
    TestClient client = connect();
    client.logOn("CLIENT1");

    ExecutorService stopper = Executors.newSingleThreadExecutor();
    try {
      Future<?> stopping = stopper.submit(() -> server.stop());
      String logout = client.read();
      assertEquals("5", field(logout, 35));
      assertEquals("Exchange shutting down", field(logout, 58));
      assertEquals("2", field(logout, 34));

      client.send("35=5|" + header("CLIENT1", 2));
      client.assertClosedByServer();
      stopping.get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS); // returns early, without waiting the full 30 s
      assertEquals(true, server.isTerminated());
    } finally {
      stopper.shutdownNow();
    }
  }

  @Test
  void stop_ClientNeverReplies_ClosedAfterWait() throws IOException {
    TestClient client = connect();
    client.logOn("CLIENT1");
    long start = System.nanoTime();
    server.stop(Duration.ofMillis(300));
    assertEquals(true, System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(300));
    assertEquals("5", field(client.read(), 35));
    client.assertClosedByServer();
    assertEquals(true, server.isTerminated());
  }

  @Test
  void stop_ClientNotLoggedOn_ClosedSilently() throws IOException, InterruptedException {
    TestClient client = connect();
    awaitTrue("connection accepted", () -> server.connections().size() == 1);
    server.stop(Duration.ofSeconds(1));
    client.assertClosedByServer();
  }

  @Test
  void stop_NewConnectionsRefused() throws IOException {
    int port = server.port();
    server.stop(Duration.ZERO);
    assertThrows(IOException.class, () -> new Socket("127.0.0.1", port).close());
  }

  @Test
  void stop_CalledTwice_Success() {
    server.stop(Duration.ZERO);
    server.stop(Duration.ZERO);
    assertEquals(true, server.isTerminated());
  }
}
