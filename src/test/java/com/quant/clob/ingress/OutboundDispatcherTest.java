package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.quant.clob.disruptor.OutboundEvent;
import com.quant.clob.disruptor.OutboundRing;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.embedded.EmbeddedChannel;

// replies published as the engine would, delivered to real sessions on EmbeddedChannels
final class OutboundDispatcherTest {

  private SessionRegistry registry;
  private SessionDirectory directory;
  private OutboundRing ring;
  private OutboundDispatcher dispatcher;
  private EmbeddedChannel client1;
  private EmbeddedChannel client2;
  private AtomicInteger client1Flushes;
  private AtomicInteger client2Flushes;

  @BeforeEach
  void setup() {
    registry = new SessionRegistry();
    directory = new SessionDirectory();
    ring = new OutboundRing(64);
    dispatcher = new OutboundDispatcher(ring, directory);
    client1Flushes = new AtomicInteger();
    client2Flushes = new AtomicInteger();
    client1 = connect("CLIENT1", client1Flushes);
    client2 = connect("CLIENT2", client2Flushes);
    dispatcher.start(client1.eventLoop()); // drains run when client1's event loop runs its tasks
  }

  // test helpers

  private static final OrderSink ACCEPT_ALL = new OrderSink() {
    @Override
    public boolean onNewOrderSingle(int clientIndex, long sessionId, FixMessage message) {
      return true;
    }

    @Override
    public boolean onOrderCancelRequest(int clientIndex, long sessionId, FixMessage message) {
      return true;
    }
  };

  // a logged on session, with a counter of the flushes that reach the channel
  private EmbeddedChannel connect(String compId, AtomicInteger flushes) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    channel.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
      @Override
      public void flush(ChannelHandlerContext ctx) {
        flushes.incrementAndGet();
        ctx.flush();
      }
    });
    FixSessionHandler.configurePipeline(channel.pipeline(), registry, directory, ACCEPT_ALL, () -> 0L);
    channel.writeInbound(Unpooled.wrappedBuffer(fix(build(
        "35=A|49=" + compId + "|56=EXCH|34=1|52=20261128-09:30:00.000|98=0|108=30|141=Y|"))));
    assertEquals("A", nextOutbound(channel).get(35));
    flushes.set(0);
    return channel;
  }

  private static byte[] fix(String message) {
    return message.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
  }

  private static String build(String body) {
    String header = "8=FIX.4.4|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : fix(header + body)) checksum += b & 0xFF;
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  private static Map<Integer, String> nextOutbound(EmbeddedChannel channel) {
    ByteBuf buffer = channel.readOutbound();
    if (buffer == null) return null;
    String message = buffer.toString(StandardCharsets.US_ASCII);
    buffer.release();
    Map<Integer, String> fields = new LinkedHashMap<>();
    for (String field : message.split("\u0001")) {
      int equals = field.indexOf('=');
      fields.putIfAbsent(Integer.parseInt(field.substring(0, equals)), field.substring(equals + 1));
    }
    return fields;
  }

  private static long sessionOf(EmbeddedChannel channel) {
    return channel.pipeline().get(FixSessionHandler.class).sessionId();
  }

  // publishes as the engine thread would. this test thread is the ring's only producer
  private void publishSessionReject(int client, long sessionId, int refSeqNum, byte reason) {
    long sequence = ring.claim();
    OutboundEvent event = ring.get(sequence);
    event.type = OutboundEvent.SESSION_REJECT;
    event.clientIndex = client;
    event.sessionId = sessionId;
    event.refSeqNum = refSeqNum;
    event.rejectReason = reason;
    ring.publish(sequence);
  }

  private void publishCancelReject(int client, long sessionId, long clOrdId, long origClOrdId, int orderId, int reason) {
    long sequence = ring.claim();
    OutboundEvent event = ring.get(sequence);
    event.type = OutboundEvent.ORDER_CANCEL_REJECT;
    event.clientIndex = client;
    event.sessionId = sessionId;
    event.clOrdId = clOrdId;
    event.origClOrdId = origClOrdId;
    event.orderId = orderId;
    event.ordStatus = '0';
    event.cxlRejReason = reason;
    ring.publish(sequence);
  }

  // what the engine does at the end of a batch, then the event loop running the drain it scheduled
  private void signalAndRunEventLoop() {
    ring.signal();
    client1.runPendingTasks();
  }

  // tests

  @Test
  void replies_RoutedToTheirSessions() {
    publishSessionReject(1, sessionOf(client1), 5, OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING);
    publishCancelReject(2, sessionOf(client2), 8, 7, 3, 99);
    signalAndRunEventLoop();

    Map<Integer, String> toClient1 = nextOutbound(client1);
    assertEquals("3", toClient1.get(35));
    assertEquals("CLIENT1", toClient1.get(56));
    assertEquals("5", toClient1.get(45));
    Map<Integer, String> toClient2 = nextOutbound(client2);
    assertEquals("9", toClient2.get(35));
    assertEquals("CLIENT2", toClient2.get(56));
    assertEquals("8", toClient2.get(11));
    assertEquals("7", toClient2.get(41));
    assertEquals("3", toClient2.get(37));
    assertEquals(null, nextOutbound(client1));
    assertEquals(null, nextOutbound(client2));
    assertEquals(2, dispatcher.deliveredCount());
  }

  @Test
  void replies_InOrderWithConsecutiveSeqNums() {
    for (int i = 0; i < 10; i++) {
      publishSessionReject(1, sessionOf(client1), 100 + i, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    }
    signalAndRunEventLoop();
    for (int i = 0; i < 10; i++) {
      Map<Integer, String> fields = nextOutbound(client1);
      assertEquals(String.valueOf(100 + i), fields.get(45));
      assertEquals(String.valueOf(2 + i), fields.get(34)); // the Logon reply was 34=1
    }
  }

  // one engine batch costs one flush per client, however many replies it holds
  @Test
  void drain_OneFlushPerSession() {
    for (int i = 0; i < 5; i++) publishSessionReject(1, sessionOf(client1), 10 + i, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    for (int i = 0; i < 3; i++) publishCancelReject(2, sessionOf(client2), 20 + i, 1, 1, 1);
    signalAndRunEventLoop();
    assertEquals(1, client1Flushes.get());
    assertEquals(1, client2Flushes.get());
  }

  // a session that received nothing in a drain isn't flushed
  @Test
  void drain_UntouchedSessionNotFlushed() {
    publishSessionReject(1, sessionOf(client1), 5, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    signalAndRunEventLoop();
    assertEquals(1, client1Flushes.get());
    assertEquals(0, client2Flushes.get());
  }

  // RoE: a reply for a session that has ended isn't delivered, not even to the client's next session
  @Test
  void staleSession_ReplyDropped() {
    long oldSession = sessionOf(client2);
    client2.close();
    client2 = connect("CLIENT2", client2Flushes);
    publishSessionReject(2, oldSession, 5, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    publishSessionReject(2, sessionOf(client2), 6, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    signalAndRunEventLoop();

    assertEquals("6", nextOutbound(client2).get(45)); // only the reply for the current session
    assertEquals(null, nextOutbound(client2));
    assertEquals(1, dispatcher.droppedCount());
    assertEquals(1, dispatcher.deliveredCount());
  }

  @Test
  void disconnectedClient_ReplyDropped() {
    long session = sessionOf(client2);
    client2.close();
    publishCancelReject(2, session, 8, 7, 3, 1);
    signalAndRunEventLoop();
    assertEquals(1, dispatcher.droppedCount());
  }

  @Test
  void clientNeverLoggedOn_ReplyDropped() {
    publishSessionReject(9, 1, 5, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    signalAndRunEventLoop();
    assertEquals(1, dispatcher.droppedCount());
    assertEquals(null, nextOutbound(client1));
  }

  // NO_SESSION goes to whichever session the client has now: the routing ExecutionReports will use
  @Test
  void noSession_DeliveredToCurrentSession() {
    publishSessionReject(2, OutboundEvent.NO_SESSION, 5, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    signalAndRunEventLoop();
    assertEquals("5", nextOutbound(client2).get(45));
  }

  // a bug delivering one reply (here an unknown type) must not stop the replies after it
  @Test
  void unknownEventType_SkippedAndLaterRepliesDelivered() {
    long sequence = ring.claim();
    ring.get(sequence).type = 99;
    ring.get(sequence).clientIndex = 1;
    ring.get(sequence).sessionId = sessionOf(client1);
    ring.publish(sequence);
    publishSessionReject(1, sessionOf(client1), 5, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    signalAndRunEventLoop();
    assertEquals("5", nextOutbound(client1).get(45));
    assertEquals(1, dispatcher.droppedCount());
    assertEquals(1, dispatcher.deliveredCount());
  }

  // signalling twice before the event loop runs schedules one drain, which delivers everything
  @Test
  void signal_SchedulesOneDrain() {
    publishSessionReject(1, sessionOf(client1), 5, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    ring.signal();
    publishSessionReject(1, sessionOf(client1), 6, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    ring.signal();
    client1.runPendingTasks();
    assertEquals("5", nextOutbound(client1).get(45));
    assertEquals("6", nextOutbound(client1).get(45));
    assertEquals(1, client1Flushes.get());

    publishSessionReject(1, sessionOf(client1), 7, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    signalAndRunEventLoop();
    assertEquals("7", nextOutbound(client1).get(45)); // a later signal schedules a new drain
  }

  @Test
  void noSignal_NothingDelivered() {
    publishSessionReject(1, sessionOf(client1), 5, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    client1.runPendingTasks();
    assertEquals(null, nextOutbound(client1));
  }

  // during shutdown the event loop stops before the engine: a signal then must not throw on the engine thread
  @Test
  void eventLoopShutDown_SignalDoesNotThrow() throws InterruptedException {
    OutboundRing otherRing = new OutboundRing(8);
    DefaultEventLoop eventLoop = new DefaultEventLoop();
    new OutboundDispatcher(otherRing, directory).start(eventLoop);
    eventLoop.shutdownGracefully(0, 0, java.util.concurrent.TimeUnit.SECONDS).sync();
    otherRing.signal();
  }
}
