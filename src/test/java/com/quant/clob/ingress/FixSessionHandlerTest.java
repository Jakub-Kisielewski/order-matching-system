package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

import com.quant.clob.disruptor.OutboundEvent;

final class FixSessionHandlerTest {

  private static final long WALL_TIME = Instant.parse("2026-11-28T09:30:00.123Z").toEpochMilli();
  private static final String WALL_TIME_TEXT = "20261128-09:30:00.123";

  private SessionRegistry registry;
  private SessionDirectory directory;
  private RecordingOrderSink orderSink;
  private EmbeddedChannel channel;

  @BeforeEach
  void setup() {
    registry = new SessionRegistry();
    directory = new SessionDirectory();
    orderSink = new RecordingOrderSink();
    channel = newChannel();
  }

  // test helpers

  // frozen fake clock: time only moves when a test calls advance()
  private EmbeddedChannel newChannel() {
    EmbeddedChannel newChannel = new EmbeddedChannel();
    newChannel.freezeTime();
    FixSessionHandler.configurePipeline(newChannel.pipeline(), registry, directory, orderSink, () -> WALL_TIME);
    return newChannel;
  }

  private static byte[] fix(String message) {
    return message.replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
  }

  private static String build(String beginString, String body) {
    String header = "8=" + beginString + "|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : fix(header + body)) {
      checksum += b & 0xFF;
    }
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  private static String header(String senderCompId, int seq) {
    return "49=" + senderCompId + "|56=EXCH|34=" + seq + "|52=20261128-09:30:00.000|";
  }

  private static String header(int seq) {
    return header("CLIENT1", seq);
  }

  private static String logon(String senderCompId, int seq) {
    return "35=A|" + header(senderCompId, seq) + "98=0|108=30|141=Y|";
  }

  private static String heartbeat(int seq) {
    return "35=0|" + header(seq);
  }

  private static String limitOrder(int seq) {
    return "35=D|" + header(seq) + "11=1001|55=AAPL|54=1|60=20261128-09:30:00.000|38=100|40=2|44=10.50|";
  }

  private static void send(EmbeddedChannel target, String body) {
    target.writeInbound(Unpooled.wrappedBuffer(fix(build("FIX.4.4", body))));
  }

  private void send(String body) {
    send(channel, body);
  }

  // next message the exchange sent, as tag → value, or null if it sent nothing. checks BodyLength and CheckSum too
  private static Map<Integer, String> nextOutbound(EmbeddedChannel source) {
    ByteBuf buffer = source.readOutbound();
    if (buffer == null) return null;
    String message = buffer.toString(StandardCharsets.ISO_8859_1).replace('\u0001', '|');
    buffer.release();

    String body = message.substring(message.indexOf('|', message.indexOf("|9=") + 1) + 1, message.lastIndexOf("10="));
    assertEquals(build("FIX.4.4", body), message, "BodyLength or CheckSum wrong");

    Map<Integer, String> fields = new LinkedHashMap<>();
    for (String field : message.split("\\|")) {
      int equals = field.indexOf('=');
      fields.putIfAbsent(Integer.parseInt(field.substring(0, equals)), field.substring(equals + 1));
    }
    return fields;
  }

  private Map<Integer, String> nextOutbound() {
    return nextOutbound(channel);
  }

  private void assertNothingSent() {
    assertEquals(null, nextOutbound());
  }

  private void assertNextOutbound(String msgType, int seq) {
    Map<Integer, String> fields = nextOutbound();
    assertEquals(msgType, fields == null ? null : fields.get(35), "MsgType of " + fields);
    assertEquals(String.valueOf(seq), fields.get(34), "MsgSeqNum of " + fields);
  }

  private void assertLogout(int seq, byte[] text) {
    Map<Integer, String> fields = nextOutbound();
    assertEquals("5", fields == null ? null : fields.get(35), "expected a Logout, got " + fields);
    assertEquals(String.valueOf(seq), fields.get(34));
    assertEquals(new String(text, StandardCharsets.US_ASCII), fields.get(58));
  }

  private void assertClosed() {
    assertEquals(false, channel.isOpen(), "channel should be closed");
  }

  private void assertOpen() {
    assertEquals(true, channel.isOpen(), "channel should be open");
  }

  // logs CLIENT1 on and consumes the exchange's Logon reply
  private void logOn() {
    send(logon("CLIENT1", 1));
    assertNextOutbound("A", 1);
  }

  // moves the fake clock forward one timer tick at a time, so every tick runs as it would in real time
  private static void advance(EmbeddedChannel target, long millis) {
    for (long remaining = millis; remaining > 0; remaining -= FixSessionHandler.TIMER_TICK_MILLIS) {
      target.advanceTimeBy(Math.min(remaining, FixSessionHandler.TIMER_TICK_MILLIS), TimeUnit.MILLISECONDS);
      target.runScheduledPendingTasks();
    }
  }

  private void advance(long millis) {
    advance(channel, millis);
  }

  private FixSessionHandler handler() {
    return channel.pipeline().get(FixSessionHandler.class);
  }

  // records accepted messages. set busy to make it refuse them, as a full ring buffer would
  private static final class RecordingOrderSink implements OrderSink {
    final List<String> received = new ArrayList<>();
    final List<Long> sessionIds = new ArrayList<>();
    boolean busy;

    @Override
    public boolean onNewOrderSingle(int clientIndex, long sessionId, FixMessage message) {
      if (busy) return false;
      sessionIds.add(sessionId);
      received.add("D client=" + clientIndex + " clOrdId=" + message.clOrdId
          + " buy=" + message.isBuy + " qty=" + message.quantity + " priceTicks=" + message.priceTicks);
      return true;
    }

    @Override
    public boolean onOrderCancelRequest(int clientIndex, long sessionId, FixMessage message) {
      if (busy) return false;
      sessionIds.add(sessionId);
      received.add("F client=" + clientIndex + " clOrdId=" + message.clOrdId
          + " origClOrdId=" + message.origClOrdId + " qty=" + message.quantity);
      return true;
    }
  }

  // logon

  @Test
  void logon_Valid_RepliesWithLogon() {
    send(logon("CLIENT1", 1));
    Map<Integer, String> fields = nextOutbound();
    assertEquals("A", fields.get(35));
    assertEquals("EXCH", fields.get(49));
    assertEquals("CLIENT1", fields.get(56));
    assertEquals("1", fields.get(34));
    assertEquals(WALL_TIME_TEXT, fields.get(52));
    assertEquals("0", fields.get(98));
    assertEquals("30", fields.get(108));
    assertEquals("Y", fields.get(141));
    assertNothingSent();
    assertOpen();
    assertEquals(FixSessionHandler.State.ACTIVE, handler().state());
    assertEquals(true, registry.isLoggedOn(1));
  }

  @Test
  void logon_RepliesToTheClientThatLoggedOn() {
    send(logon("CLIENT42", 1));
    assertEquals("CLIENT42", nextOutbound().get(56));
    assertEquals(true, registry.isLoggedOn(42));
  }

  @Test
  void logon_FirstMessageNotLogon_ClosedSilently() {
    send(heartbeat(1));
    assertNothingSent();
    assertClosed();
  }

  @Test
  void logon_FirstMessageUnsupportedType_ClosedSilently() {
    send("35=Z|" + header(1));
    assertNothingSent();
    assertClosed();
  }

  @Test
  void logon_UnknownCompId_ClosedSilently() {
    send(logon("CLIENT101", 1));
    assertNothingSent();
    assertClosed();
    assertEquals(false, registry.isLoggedOn(1));
  }

  @Test
  void logon_MissingSenderCompId_ClosedSilently() {
    send("35=A|56=EXCH|34=1|52=20261128-09:30:00.000|98=0|108=30|141=Y|");
    assertNothingSent();
    assertClosed();
  }

  @Test
  void logon_InvalidFields_LogoutAndClose() {
    String[][] cases = {
      {"98=0|108=30|141=Y|", "98=1|108=30|141=Y|", "EncryptMethod must be 0"},
      {"98=0|108=30|141=Y|", "98=0|108=60|141=Y|", "HeartBtInt must be 30"},
      {"98=0|108=30|141=Y|", "98=0|108=30|141=N|", "ResetSeqNumFlag must be Y"},
      {"98=0|108=30|141=Y|", "98=0|108=30|", "Required tag missing"}
    };
    for (String[] testCase : cases) {
      setup();
      send(logon("CLIENT1", 1).replace(testCase[0], testCase[1]));
      Map<Integer, String> fields = nextOutbound();
      assertEquals("5", fields.get(35), testCase[1]);
      assertEquals("1", fields.get(34), testCase[1]);
      assertEquals("CLIENT1", fields.get(56), testCase[1]);
      assertEquals(testCase[2], fields.get(58), testCase[1]);
      assertClosed();
      assertEquals(false, registry.isLoggedOn(1), testCase[1]);
    }
  }

  @Test
  void logon_WrongTargetCompId_LogoutAndClose() {
    send(logon("CLIENT1", 1).replace("56=EXCH", "56=OTHER"));
    assertLogout(1, FixSessionHandler.TEXT_TARGET_COMP_ID);
    assertClosed();
  }

  @Test
  void logon_SeqNumNotOne_LogoutAndClose() {
    send(logon("CLIENT1", 5));
    assertLogout(1, FixSessionHandler.TEXT_LOGON_SEQ_NUM);
    assertClosed();
  }

  @Test
  void logon_Timeout_ClosedSilently() {
    advance(9_900);
    assertOpen();
    advance(100);
    assertNothingSent();
    assertClosed();
  }

  @Test
  void logon_BeforeTimeout_StaysOpen() {
    advance(9_900);
    logOn();
    advance(5_000);
    assertOpen();
  }

  @Test
  void logon_DuplicateCompId_NewConnectionRefused() {
    logOn();
    EmbeddedChannel second = newChannel();
    send(second, logon("CLIENT1", 1));
    Map<Integer, String> fields = nextOutbound(second);
    assertEquals("5", fields.get(35));
    assertEquals(new String(FixSessionHandler.TEXT_ALREADY_LOGGED_ON, StandardCharsets.US_ASCII), fields.get(58));
    assertEquals(false, second.isOpen());

    // the first session is unaffected and still owns the CompID
    assertEquals(true, registry.isLoggedOn(1));
    send("35=1|" + header(2) + "112=STILL_HERE|");
    assertEquals("STILL_HERE", nextOutbound().get(112));
    assertOpen();
  }

  @Test
  void logon_CompIdFreeAgainAfterDisconnect_Success() {
    logOn();
    channel.close();
    assertEquals(false, registry.isLoggedOn(1));
    EmbeddedChannel second = newChannel();
    send(second, logon("CLIENT1", 1));
    assertEquals("A", nextOutbound(second).get(35));
    assertEquals(true, registry.isLoggedOn(1));
  }

  @Test
  void logon_DifferentClients_BothActive() {
    logOn();
    EmbeddedChannel second = newChannel();
    send(second, logon("CLIENT2", 1));
    assertEquals("A", nextOutbound(second).get(35));
    assertEquals(true, registry.isLoggedOn(1));
    assertEquals(true, registry.isLoggedOn(2));
  }

  @Test
  void logon_SecondLogonOnActiveSession_LogoutAndClose() {
    logOn();
    send(logon("CLIENT1", 2));
    assertLogout(2, FixSessionHandler.TEXT_SECOND_LOGON);
    assertClosed();
    assertEquals(false, registry.isLoggedOn(1));
  }

  // sequence numbers

  @Test
  void sequence_InOrder_Accepted() {
    logOn();
    send(heartbeat(2));
    send(heartbeat(3));
    send(heartbeat(4));
    assertNothingSent();
    assertOpen();
  }

  @Test
  void sequence_Gap_LogoutAndClose() {
    logOn();
    send(heartbeat(3));
    assertLogout(2, FixSessionHandler.TEXT_SEQ_NUM_TOO_HIGH);
    assertClosed();
  }

  @Test
  void sequence_TooLow_LogoutAndClose() {
    logOn();
    send(heartbeat(2));
    send(heartbeat(2));
    assertLogout(2, FixSessionHandler.TEXT_SEQ_NUM_TOO_LOW);
    assertClosed();
  }

  @Test
  void sequence_RejectedMessageStillCounts() {
    logOn();
    send(limitOrder(2).replace("44=10.50", "44=10.5"));
    assertNextOutbound("3", 2);
    send(heartbeat(3));
    assertNothingSent();
    assertOpen();
    send(heartbeat(3));
    assertLogout(3, FixSessionHandler.TEXT_SEQ_NUM_TOO_LOW);
  }

  @Test
  void sequence_MissingMsgSeqNum_LogoutAndClose() {
    logOn();
    send("35=0|49=CLIENT1|56=EXCH|52=20261128-09:30:00.000|");
    assertLogout(2, FixSessionHandler.TEXT_MSG_SEQ_NUM_INVALID);
    assertClosed();
  }

  @Test
  void sequence_BadlyFormattedMsgSeqNum_LogoutAndClose() {
    String[] invalid = {"0", "2a", "-2"};
    for (String seq : invalid) {
      setup();
      logOn();
      send(heartbeat(2).replace("34=2", "34=" + seq));
      assertLogout(2, FixSessionHandler.TEXT_MSG_SEQ_NUM_INVALID);
      assertClosed();
    }
  }

  // outbound sequence numbers go up by one for every message, whatever its type
  @Test
  void sequence_OutboundIncrementsForEveryMessage() {
    logOn();
    send("35=1|" + header(2) + "112=A|");
    assertNextOutbound("0", 2);
    send(limitOrder(3).replace("55=AAPL", "55=MSFT"));
    assertNextOutbound("3", 3);
    advance(30_000);
    assertNextOutbound("0", 4);
  }

  // CompIDs

  @Test
  void compId_WrongSender_LogoutAndClose() {
    String[] wrong = {"CLIENT2", "CLIENT500", "EXCH"};
    for (String compId : wrong) {
      setup();
      logOn();
      send("35=0|" + header(compId, 2));
      assertLogout(2, FixSessionHandler.TEXT_WRONG_SENDER_COMP_ID);
      assertClosed();
    }
  }

  @Test
  void compId_MissingSender_Rejected() {
    logOn();
    send("35=0|56=EXCH|34=2|52=20261128-09:30:00.000|");
    Map<Integer, String> fields = nextOutbound();
    assertEquals("3", fields.get(35));
    assertEquals("2", fields.get(45));
    assertEquals("1", fields.get(373));
    assertEquals("49", fields.get(371));
    assertOpen();
  }

  @Test
  void compId_WrongTarget_LogoutAndClose() {
    logOn();
    send(heartbeat(2).replace("56=EXCH", "56=OTHER"));
    assertLogout(2, FixSessionHandler.TEXT_TARGET_COMP_ID);
    assertClosed();
  }

  @Test
  void compId_MissingTarget_Rejected() {
    logOn();
    send("35=0|49=CLIENT1|34=2|52=20261128-09:30:00.000|");
    Map<Integer, String> fields = nextOutbound();
    assertEquals("3", fields.get(35));
    assertEquals("56", fields.get(371));
    assertOpen();
  }

  // rejects

  @Test
  void reject_InvalidOrder_RejectedAndNotForwarded() {
    logOn();
    send(limitOrder(2).replace("38=100", "38=0"));
    Map<Integer, String> fields = nextOutbound();
    assertEquals("3", fields.get(35));
    assertEquals("2", fields.get(34));
    assertEquals("2", fields.get(45));
    assertEquals("38", fields.get(371));
    assertEquals("5", fields.get(373));
    assertEquals("OrderQty must be greater than 0", fields.get(58));
    assertEquals(0, orderSink.received.size());
    assertOpen();
  }

  @Test
  void reject_UnsupportedMsgType_Rejected() {
    logOn();
    send("35=Z|" + header(2));
    Map<Integer, String> fields = nextOutbound();
    assertEquals("3", fields.get(35));
    assertEquals("11", fields.get(373));
    assertEquals("35", fields.get(371));
    assertOpen();
  }

  @Test
  void reject_FromClient_NoReply() {
    logOn();
    send("35=3|" + header(2) + "45=1|58=bad logon|");
    assertNothingSent();
    assertOpen();
  }

  // orders

  @Test
  void orders_NewOrderSingle_Forwarded() {
    logOn();
    send(limitOrder(2));
    assertNothingSent();
    assertEquals(List.of("D client=1 clOrdId=1001 buy=true qty=100 priceTicks=1050"), orderSink.received);
  }

  @Test
  void orders_OrderCancelRequest_Forwarded() {
    logOn();
    send("35=F|" + header(2) + "41=1001|11=1002|55=AAPL|54=1|60=20261128-09:30:00.000|38=100|");
    assertNothingSent();
    assertEquals(List.of("F client=1 clOrdId=1002 origClOrdId=1001 qty=100"), orderSink.received);
  }

  @Test
  void orders_FromTwoClients_ForwardedWithTheirClientIndex() {
    logOn();
    EmbeddedChannel second = newChannel();
    send(second, logon("CLIENT9", 1));
    nextOutbound(second);
    send(limitOrder(2));
    send(second, limitOrder(2).replace("49=CLIENT1", "49=CLIENT9"));
    assertEquals(List.of(
      "D client=1 clOrdId=1001 buy=true qty=100 priceTicks=1050",
      "D client=9 clOrdId=1001 buy=true qty=100 priceTicks=1050"), orderSink.received);
  }

  // RoE Exchange busy: a session Reject with 373=99, no 371, and the session stays up
  @Test
  void orders_ExchangeBusy_NewOrderRejected() {
    logOn();
    orderSink.busy = true;
    send(limitOrder(2));
    Map<Integer, String> fields = nextOutbound();
    assertEquals("3", fields.get(35));
    assertEquals("2", fields.get(34));
    assertEquals("2", fields.get(45));
    assertEquals("99", fields.get(373));
    assertEquals(null, fields.get(371));
    assertEquals("Exchange busy", fields.get(58));
    assertEquals(0, orderSink.received.size());
    assertOpen();

    // the busy message still counted for sequencing, and the same ClOrdID can be sent again
    orderSink.busy = false;
    send(limitOrder(3));
    assertNothingSent();
    assertEquals(List.of("D client=1 clOrdId=1001 buy=true qty=100 priceTicks=1050"), orderSink.received);
  }

  @Test
  void orders_ExchangeBusy_CancelRejected() {
    logOn();
    orderSink.busy = true;
    send("35=F|" + header(2) + "41=1001|11=1002|55=AAPL|54=1|60=20261128-09:30:00.000|38=100|");
    Map<Integer, String> fields = nextOutbound();
    assertEquals("3", fields.get(35));
    assertEquals("2", fields.get(45));
    assertEquals("99", fields.get(373));
    assertEquals("Exchange busy", fields.get(58));
    assertOpen();
  }

  // a message the parser rejects never reaches the sink, so it can't be reported as busy
  @Test
  void orders_ExchangeBusy_InvalidOrderStillGetsItsOwnReject() {
    logOn();
    orderSink.busy = true;
    send(limitOrder(2).replace("11=1001", "11=ORD1"));
    Map<Integer, String> fields = nextOutbound();
    assertEquals("6", fields.get(373));
    assertEquals("11", fields.get(371));
    assertNothingSent();
  }

  // heartbeats and test requests

  @Test
  void heartbeat_TestRequestFromClient_EchoedImmediately() {
    logOn();
    send("35=1|" + header(2) + "112=PING7|");
    Map<Integer, String> fields = nextOutbound();
    assertEquals("0", fields.get(35));
    assertEquals("PING7", fields.get(112));
  }

  @Test
  void heartbeat_NothingSentFor30Seconds_HeartbeatSent() {
    logOn();
    send(heartbeat(2)); // keep the reader side busy so no Test Request is sent
    advance(29_900);
    assertNothingSent();
    advance(100);
    Map<Integer, String> fields = nextOutbound();
    assertEquals("0", fields.get(35));
    assertEquals(null, fields.get(112));
    assertEquals("2", fields.get(34));
  }

  // any exchange message counts as activity, so the heartbeat timer restarts after it
  @Test
  void heartbeat_TimerRestartsAfterOtherMessages() {
    logOn();
    advance(20_000);
    send("35=1|" + header(2) + "112=A|");
    assertNextOutbound("0", 2);
    advance(29_900);
    assertNothingSent();
    advance(100);
    assertNextOutbound("0", 3);
  }

  @Test
  void heartbeat_NothingReceivedFor36Seconds_TestRequestSent() {
    logOn();
    advance(30_000);
    assertNextOutbound("0", 2); // heartbeat at 30 s
    advance(5_900);
    assertNothingSent();
    advance(100);
    Map<Integer, String> fields = nextOutbound();
    assertEquals("1", fields.get(35));
    assertEquals("3", fields.get(34));
    assertEquals("1", fields.get(112));
  }

  @Test
  void heartbeat_TestRequestAnswered_SessionStays() {
    logOn();
    advance(36_000);
    nextOutbound(); // heartbeat
    String testReqId = nextOutbound().get(112);
    send("35=0|" + header(2) + "112=" + testReqId + "|");
    advance(30_000);
    assertOpen();
    assertNextOutbound("0", 4); // a normal heartbeat, not a Logout
  }

  @Test
  void heartbeat_TestRequestNotAnswered_LogoutAndClose() {
    logOn();
    advance(36_000);
    nextOutbound(); // heartbeat
    assertNextOutbound("1", 3);
    advance(29_900);
    assertOpen();
    advance(100);
    assertLogout(4, FixSessionHandler.TEXT_TEST_REQUEST_TIMEOUT);
    assertClosed();
  }

  // only a Heartbeat echoing the right 112 answers the Test Request
  @Test
  void heartbeat_TestRequestWrongAnswer_LogoutAndClose() {
    logOn();
    advance(36_000);
    nextOutbound();
    nextOutbound();
    send("35=0|" + header(2) + "112=999|");
    send("35=0|" + header(3));
    advance(30_000);
    assertLogout(4, FixSessionHandler.TEXT_TEST_REQUEST_TIMEOUT);
    assertClosed();
  }

  @Test
  void heartbeat_ClientActive_NoTestRequest() {
    logOn();
    for (int seq = 2; seq <= 6; seq++) {
      advance(20_000);
      send(heartbeat(seq));
    }
    Map<Integer, String> fields;
    while ((fields = nextOutbound()) != null) {
      assertEquals("0", fields.get(35), "only heartbeats expected, got " + fields);
    }
    assertOpen();
  }

  // a second Test Request uses a new id
  @Test
  void heartbeat_TestRequestIdsIncrease() {
    logOn();
    advance(36_000);
    nextOutbound();
    String first = nextOutbound().get(112);
    send("35=0|" + header(2) + "112=" + first + "|");
    advance(36_000);
    Map<Integer, String> fields;
    String second = null;
    while ((fields = nextOutbound()) != null) {
      if ("1".equals(fields.get(35))) second = fields.get(112);
    }
    assertEquals("1", first);
    assertEquals("2", second);
  }

  // logout

  @Test
  void logout_FromClient_ReplyAndClose() {
    logOn();
    send("35=5|" + header(2) + "58=bye|");
    assertLogout(2, FixSessionHandler.TEXT_LOGOUT_ACKNOWLEDGED);
    assertClosed();
    assertEquals(false, registry.isLoggedOn(1));
  }

  @Test
  void logout_Deliberate_WaitsForClientReply() {
    logOn();
    byte[] text = "Exchange closing".getBytes(StandardCharsets.US_ASCII);
    handler().logout(text);
    assertLogout(2, text);
    assertOpen();
    assertEquals(FixSessionHandler.State.LOGOUT_SENT, handler().state());

    send("35=5|" + header(2));
    assertNothingSent();
    assertClosed();
  }

  @Test
  void logout_Deliberate_MessagesIgnoredWhileWaiting() {
    logOn();
    handler().logout("Exchange closing".getBytes(StandardCharsets.US_ASCII));
    nextOutbound();
    send(limitOrder(2));
    send("35=1|" + header(3) + "112=X|");
    send(heartbeat(99)); // even a sequence gap is ignored now
    assertNothingSent();
    assertEquals(0, orderSink.received.size());
    assertOpen();
  }

  @Test
  void logout_Deliberate_ClosesAfter30SecondsWithoutReply() {
    logOn();
    handler().logout("Exchange closing".getBytes(StandardCharsets.US_ASCII));
    nextOutbound();
    advance(29_900);
    assertOpen();
    advance(100);
    assertNothingSent();
    assertClosed();
  }

  @Test
  void logout_DeliberateBeforeLogon_ClosedSilently() {
    handler().logout("Exchange closing".getBytes(StandardCharsets.US_ASCII));
    assertNothingSent();
    assertClosed();
  }

  // BeginString

  @Test
  void beginString_MismatchAfterLogon_LogoutAndClose() {
    logOn();
    channel.writeInbound(Unpooled.wrappedBuffer(fix(build("FIX.4.2", heartbeat(2)))));
    assertLogout(2, FixSessionHandler.TEXT_BEGIN_STRING);
    assertClosed();
  }

  @Test
  void beginString_MismatchBeforeLogon_ClosedSilently() {
    channel.writeInbound(Unpooled.wrappedBuffer(fix(build("FIX.4.2", logon("CLIENT1", 1)))));
    assertNothingSent();
    assertClosed();
  }

  // cleanup

  @Test
  void cleanup_ClientDisconnects_RegistrySlotFreed() {
    logOn();
    channel.close();
    assertEquals(false, registry.isLoggedOn(1));
  }

  // a refused duplicate must not free the slot the existing session owns
  @Test
  void cleanup_RefusedDuplicateClosing_KeepsExistingSlot() {
    logOn();
    EmbeddedChannel second = newChannel();
    send(second, logon("CLIENT1", 1));
    second.close();
    assertEquals(true, registry.isLoggedOn(1));
  }

  @Test
  void cleanup_TimerStoppedAfterClose() {
    logOn();
    send("35=5|" + header(2));
    nextOutbound();
    advance(120_000);
    assertNothingSent();
  }

  // every inbound frame must be released, whichever path handled it. the last write holds a Logout and a
  // heartbeat after it, so one frame also arrives after the session has closed
  @Test
  void cleanup_InboundBuffersReleased() {
    List<ByteBuf> inputs = new ArrayList<>();
    String[] writes = {
      build("FIX.4.4", logon("CLIENT1", 1)), build("FIX.4.4", heartbeat(2)), build("FIX.4.4", limitOrder(3)),
      build("FIX.4.4", limitOrder(4).replace("38=100", "38=0")), build("FIX.4.4", "35=1|" + header(5) + "112=A|"),
      build("FIX.4.4", "35=5|" + header(6)) + build("FIX.4.4", heartbeat(7))
    };
    for (String write : writes) {
      ByteBuf input = Unpooled.wrappedBuffer(fix(write));
      inputs.add(input);
      channel.writeInbound(input);
    }
    assertClosed();
    for (ByteBuf input : inputs) {
      assertEquals(0, input.refCnt());
    }
    Map<Integer, String> fields;
    while ((fields = nextOutbound()) != null) {
      // drain and release outbound buffers
    }
  }

  // engine replies (step 9)

  @Test
  void sessionId_RegisteredInDirectoryAtLogon() {
    logOn();
    assertEquals(1, handler().sessionId());
    assertEquals(handler(), directory.find(1, handler().sessionId()));
  }

  @Test
  void sessionId_PassedOnWithOrdersAndCancels() {
    logOn();
    send(limitOrder(2));
    send("35=F|" + header(3) + "41=1001|11=1002|55=AAPL|54=1|60=20261128-09:30:00.000|38=100|");
    assertEquals(List.of(handler().sessionId(), handler().sessionId()), orderSink.sessionIds);
  }

  @Test
  void sessionId_DifferentForEachLogon() {
    logOn();
    long first = handler().sessionId();
    channel.close();
    assertEquals(null, directory.find(1, first)); // removed when the connection closed

    channel = newChannel();
    logOn();
    assertEquals(true, handler().sessionId() > first);
    assertEquals(handler(), directory.find(1, handler().sessionId()));
  }

  // a refused duplicate logon never becomes the client's session
  @Test
  void sessionId_RefusedDuplicateNotRegistered() {
    logOn();
    FixSessionHandler first = handler();
    EmbeddedChannel second = newChannel();
    send(second, logon("CLIENT1", 1));
    assertEquals(first, directory.find(1, OutboundEvent.NO_SESSION));
  }

  // engine replies are written, then flushed together by the dispatcher
  @Test
  void engineReject_WrittenThenSentOnFlush() {
    logOn();
    assertEquals(true, handler().sendEngineReject(5, OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING));
    assertNothingSent(); // written, not yet flushed
    handler().flushEngineReplies();
    Map<Integer, String> fields = nextOutbound();
    assertEquals("3", fields.get(35));
    assertEquals("2", fields.get(34));
    assertEquals("5", fields.get(45));
    assertEquals("99", fields.get(373));
    assertEquals(null, fields.get(371));
    assertEquals("ClOrdID must be greater than the previous one", fields.get(58));
    assertEquals("CLIENT1", fields.get(56));
  }

  @Test
  void engineReject_OrderBookFullText() {
    logOn();
    handler().sendEngineReject(9, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    handler().flushEngineReplies();
    Map<Integer, String> fields = nextOutbound();
    assertEquals("9", fields.get(45));
    assertEquals("Order book full", fields.get(58));
  }

  @Test
  void orderCancelReject_AllFields() {
    logOn();
    assertEquals(true, handler().sendOrderCancelReject(17, 1002, 1001, (byte) '1', 99));
    handler().flushEngineReplies();
    Map<Integer, String> fields = nextOutbound();
    assertEquals("9", fields.get(35));
    assertEquals("2", fields.get(34));
    assertEquals("17", fields.get(37));
    assertEquals("1002", fields.get(11));
    assertEquals("1001", fields.get(41));
    assertEquals("1", fields.get(39));
    assertEquals("1", fields.get(434));
    assertEquals("99", fields.get(102));
    assertEquals("Side, symbol or quantity does not match the order", fields.get(58));
  }

  // each CxlRejReason gets the RoE's text, and an unknown order is 37=NONE
  @Test
  void orderCancelReject_TextForEachReason() {
    logOn();
    Object[][] cases = {
      {0, "Too late to cancel"}, {1, "Unknown order"}, {6, "Duplicate ClOrdID"},
      {99, "Side, symbol or quantity does not match the order"}, {2, "Other"}
    };
    for (Object[] testCase : cases) {
      handler().sendOrderCancelReject(FixMessage.NOT_SET, 1002, 1001, (byte) '8', (int) testCase[0]);
      handler().flushEngineReplies();
      Map<Integer, String> fields = nextOutbound();
      assertEquals(String.valueOf(testCase[0]), fields.get(102));
      assertEquals(testCase[1], fields.get(58));
      assertEquals("NONE", fields.get(37));
    }
  }

  // engine replies share the session's outbound sequence numbers with everything else it sends
  @Test
  void engineReplies_InterleaveWithSessionSequenceNumbers() {
    logOn();
    send("35=1|" + header(2) + "112=A|");
    assertNextOutbound("0", 2);
    handler().sendEngineReject(3, OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING);
    handler().sendOrderCancelReject(1, 5, 4, (byte) '0', 6);
    handler().flushEngineReplies();
    assertNextOutbound("3", 3);
    assertNextOutbound("9", 4);
    send("35=1|" + header(3) + "112=B|");
    assertNextOutbound("0", 5);
  }

  // RoE: sent while the connection is open, including after a deliberate Logout
  @Test
  void engineReplies_SentDuringDeliberateLogout() {
    logOn();
    handler().logout("Exchange closing".getBytes(StandardCharsets.US_ASCII));
    assertNextOutbound("5", 2);
    assertEquals(true, handler().sendEngineReject(4, OutboundEvent.REJECT_ORDER_BOOK_FULL));
    handler().flushEngineReplies();
    assertNextOutbound("3", 3);
  }

  @Test
  void engineReplies_DroppedOnceClosed() {
    logOn();
    FixSessionHandler session = handler(); // the pipeline drops its handlers once the channel closes
    send("35=5|" + header(2));
    nextOutbound(); // Logout acknowledged
    assertClosed();
    assertEquals(false, session.sendEngineReject(2, OutboundEvent.REJECT_ORDER_BOOK_FULL));
    assertEquals(false, session.sendOrderCancelReject(1, 2, 1, (byte) '0', 1));
    session.flushEngineReplies();
    assertNothingSent();
  }

  // an engine reply counts as sending, so the heartbeat timer restarts after it
  @Test
  void engineReplies_RestartHeartbeatTimer() {
    logOn();
    send(heartbeat(2)); // keep the reader side busy so no Test Request is sent
    advance(20_000);
    handler().sendEngineReject(2, OutboundEvent.REJECT_ORDER_BOOK_FULL);
    handler().flushEngineReplies();
    assertNextOutbound("3", 2);
    send(heartbeat(3));
    advance(29_900);
    assertNothingSent();
    advance(100);
    assertNextOutbound("0", 3);
  }

  @Test
  void flushEngineReplies_NothingWritten_NothingSent() {
    logOn();
    handler().flushEngineReplies();
    assertNothingSent();
    assertOpen();
  }
}
