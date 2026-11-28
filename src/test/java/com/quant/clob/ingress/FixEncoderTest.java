package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

final class FixEncoderTest {

  private static final long TIME = epochMillis("2026-11-28T09:30:01.250Z");
  private static final String TIME_TEXT = "20261128-09:30:01.250";
  private static final String HEADER = "49=EXCH|56=CLIENT7|34=12|52=" + TIME_TEXT + "|";
  private static final int CLIENT = 7;
  private static final int SEQ = 12;

  private FixEncoder encoder;
  private ByteBuf out;

  @BeforeEach
  void setup() {
    encoder = new FixEncoder();
    // fixed maximum capacity: the test fails if the encoder ever needs more than MAX_ENCODED_LENGTH
    out = Unpooled.buffer(FixEncoder.MAX_ENCODED_LENGTH, FixEncoder.MAX_ENCODED_LENGTH);
  }

  // test helpers

  private static byte[] fix(String message) {
    return message.replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }

  // independent reference: wraps a body with a correct BodyLength and CheckSum
  private static String build(String body) {
    String header = "8=FIX.4.4|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : fix(header + body)) {
      checksum += b & 0xFF;
    }
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  private static long epochMillis(String isoInstant) {
    return Instant.parse(isoInstant).toEpochMilli();
  }

  // the encoded message with SOH shown as |, read without moving readerIndex
  private String encoded() {
    return out.toString(StandardCharsets.ISO_8859_1).replace('\u0001', '|');
  }

  private void assertEncoded(String body) {
    assertEquals(build(body), encoded());
  }

  // feeds the encoded bytes through FixFrameDecoder: proves BodyLength and CheckSum are right
  private String frameEncoded() {
    FixFrameDecoder decoder = new FixFrameDecoder();
    EmbeddedChannel channel = new EmbeddedChannel(decoder);
    channel.writeInbound(out.retainedDuplicate());
    ByteBuf frame = channel.readInbound();
    assertEquals(0, decoder.resyncCount(), "framer dropped the encoded message: " + encoded());
    String framed = frame.toString(StandardCharsets.ISO_8859_1).replace('\u0001', '|');
    frame.release();
    Object next = channel.readInbound();
    assertEquals(null, next);
    return framed;
  }

  // feeds the encoded bytes through FixParser
  private FixMessage parseEncoded() {
    FixMessage message = new FixMessage();
    new FixParser().parse(out, message);
    return message;
  }

  private static String ascii(byte[] bytes, int length) {
    return new String(bytes, 0, length, StandardCharsets.US_ASCII);
  }

  // the reference helper must agree with a hand checked exchange message, otherwise the tests below prove nothing
  @Test
  void build_MatchesKnownMessage_Success() {
    assertEquals(
      "8=FIX.4.4|9=138|35=8|49=EXCH|56=CLIENT1|34=2|52=20261128-09:30:01.002|37=1001|11=ORD1|17=E1|150=0|39=0|55=ACME|54=1|38=100|40=2|44=10.50|151=100|14=0|6=0|10=083|",
      build("35=8|49=EXCH|56=CLIENT1|34=2|52=20261128-09:30:01.002|37=1001|11=ORD1|17=E1|150=0|39=0|55=ACME|54=1|38=100|40=2|44=10.50|151=100|14=0|6=0|"));
  }

  // exact output for each message type

  @Test
  void encodeLogon_Success() {
    encoder.encodeLogon(out, CLIENT, SEQ, TIME);
    assertEncoded("35=A|" + HEADER + "98=0|108=30|141=Y|");
  }

  @Test
  void encodeHeartbeat_Success() {
    encoder.encodeHeartbeat(out, CLIENT, SEQ, TIME, null, 0);
    assertEncoded("35=0|" + HEADER);
  }

  @Test
  void encodeHeartbeat_AnsweringTestRequest_Success() {
    byte[] testReqId = new byte[FixMessage.MAX_ID_LENGTH];
    System.arraycopy(bytes("TEST1"), 0, testReqId, 0, 5);
    encoder.encodeHeartbeat(out, CLIENT, SEQ, TIME, testReqId, 5);
    assertEncoded("35=0|" + HEADER + "112=TEST1|");
  }

  @Test
  void encodeTestRequest_Success() {
    encoder.encodeTestRequest(out, CLIENT, SEQ, TIME, 4567);
    assertEncoded("35=1|" + HEADER + "112=4567|");
  }

  @Test
  void encodeReject_Success() {
    encoder.encodeReject(out, CLIENT, SEQ, TIME, 5, 44, FixMessage.REJECT_INCORRECT_DATA_FORMAT, FixParser.TEXT_INCORRECT_FORMAT);
    assertEncoded("35=3|" + HEADER + "45=5|371=44|373=6|58=Incorrect data format for value|");
  }

  @Test
  void encodeReject_WithoutRefTagIdAndText_Success() {
    encoder.encodeReject(out, CLIENT, SEQ, TIME, 5, FixMessage.NOT_SET, FixMessage.REJECT_INVALID_TAG_NUMBER, null);
    assertEncoded("35=3|" + HEADER + "45=5|373=0|");
  }

  @Test
  void encodeLogout_Success() {
    encoder.encodeLogout(out, CLIENT, SEQ, TIME, bytes("Sequence number gap"));
    assertEncoded("35=5|" + HEADER + "58=Sequence number gap|");
  }

  @Test
  void encodeLogout_WithoutText_Success() {
    encoder.encodeLogout(out, CLIENT, SEQ, TIME, null);
    assertEncoded("35=5|" + HEADER);
  }

  @Test
  void encodeOrderCancelReject_Success() {
    encoder.encodeOrderCancelReject(out, CLIENT, SEQ, TIME, 1001, bytes("ORD3"), 4, bytes("ORD1"), 4,
      FixEncoder.ORD_STATUS_PARTIALLY_FILLED, FixEncoder.CXL_REJ_REASON_OTHER, bytes("Side does not match"));
    assertEncoded("35=9|" + HEADER + "37=1001|11=ORD3|41=ORD1|39=1|434=1|102=99|58=Side does not match|");
  }

  @Test
  void encodeOrderCancelReject_UnknownOrder_Success() {
    encoder.encodeOrderCancelReject(out, CLIENT, SEQ, TIME, FixMessage.NOT_SET, bytes("ORD3"), 4, bytes("ORD9"), 4,
      FixEncoder.ORD_STATUS_REJECTED, FixEncoder.CXL_REJ_REASON_UNKNOWN_ORDER, null);
    assertEncoded("35=9|" + HEADER + "37=NONE|11=ORD3|41=ORD9|39=8|434=1|102=1|");
  }

  // only the given length of an id slot is written, not the whole array
  @Test
  void encodeOrderCancelReject_IdSlotsLongerThanId_Success() {
    byte[] clOrdId = new byte[FixMessage.MAX_ID_LENGTH];
    byte[] origClOrdId = new byte[FixMessage.MAX_ID_LENGTH];
    System.arraycopy(bytes("ORD3"), 0, clOrdId, 0, 4);
    System.arraycopy(bytes("ORD1"), 0, origClOrdId, 0, 4);
    encoder.encodeOrderCancelReject(out, CLIENT, SEQ, TIME, 1001, clOrdId, 4, origClOrdId, 4,
      FixEncoder.ORD_STATUS_NEW, FixEncoder.CXL_REJ_REASON_TOO_LATE_TO_CANCEL, null);
    assertEncoded("35=9|" + HEADER + "37=1001|11=ORD3|41=ORD1|39=0|434=1|102=0|");
  }

  // header

  @Test
  void encode_TargetClientIndexes_Success() {
    int[] clients = {1, 9, 10, 99, 100};
    for (int client : clients) {
      out.clear();
      encoder.encodeHeartbeat(out, client, SEQ, TIME, null, 0);
      assertEquals(build("35=0|49=EXCH|56=CLIENT" + client + "|34=12|52=" + TIME_TEXT + "|"), encoded());
    }
  }

  @Test
  void encode_LargestSequenceNumber_Success() {
    encoder.encodeHeartbeat(out, CLIENT, Integer.MAX_VALUE, TIME, null, 0);
    assertEncoded("35=0|49=EXCH|56=CLIENT7|34=2147483647|52=" + TIME_TEXT + "|");
  }

  // SendingTime

  @Test
  void encode_Timestamps_Success() {
    DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    String[] instants = {
      "1970-01-01T00:00:00Z", "2026-11-28T09:30:01.250Z", "2026-11-28T09:30:01.005Z", "2026-11-28T23:59:59.999Z",
      "2026-11-29T00:00:00Z", "2026-12-31T23:59:59.999Z", "2027-01-01T00:00:00Z", "2028-02-29T12:00:00.010Z",
      "2000-02-29T00:00:00Z", "2100-03-01T00:00:00Z", "1999-12-31T23:59:59.900Z", "9999-12-31T23:59:59.999Z"
    };
    for (String instant : instants) {
      long time = epochMillis(instant);
      out.clear();
      encoder.encodeHeartbeat(out, CLIENT, SEQ, time, null, 0);
      String expected = formatter.format(Instant.ofEpochMilli(time));
      assertEquals(build("35=0|49=EXCH|56=CLIENT7|34=12|52=" + expected + "|"), encoded(), instant);
    }
  }

  // the cached date must be replaced when the day changes, including going back to an earlier day
  @Test
  void encode_DateCacheFollowsDayChanges_Success() {
    String[][] cases = {
      {"2026-11-28T23:59:59.999Z", "20261128-23:59:59.999"},
      {"2026-11-29T00:00:00.000Z", "20261129-00:00:00.000"},
      {"2026-11-29T00:00:00.001Z", "20261129-00:00:00.001"},
      {"2026-11-28T12:00:00.000Z", "20261128-12:00:00.000"}
    };
    for (String[] testCase : cases) {
      out.clear();
      encoder.encodeHeartbeat(out, CLIENT, SEQ, epochMillis(testCase[0]), null, 0);
      assertEquals(build("35=0|49=EXCH|56=CLIENT7|34=12|52=" + testCase[1] + "|"), encoded(), testCase[0]);
    }
  }

  // BodyLength and CheckSum

  // text lengths chosen so the body crosses from 2 to 3 BodyLength digits
  @Test
  void encode_BodyLengthDigitBoundary_Success() {
    int bodyWithoutText = ("35=5|" + HEADER + "58=|").length();
    for (int bodyLength = 98; bodyLength <= 101; bodyLength++) {
      String text = "x".repeat(bodyLength - bodyWithoutText);
      out.clear();
      encoder.encodeLogout(out, CLIENT, SEQ, TIME, bytes(text));
      assertEncoded("35=5|" + HEADER + "58=" + text + "|");
      assertEquals(build("35=5|" + HEADER + "58=" + text + "|"), frameEncoded());
    }
  }

  // covers every checksum value, so 1 and 2 digit checksums must be zero padded.
  // three printable characters keep the length fixed while their sum steps through 271 consecutive values,
  // which is more than 256, so every value mod 256 appears. characters stop at '{' because '|' means SOH in these tests
  @Test
  void encode_EveryChecksumValue_Success() {
    Set<Integer> checksums = new HashSet<>();
    for (int total = 3 * '!'; total <= 3 * '{'; total++) {
      int first = Math.min('{', total - 2 * '!');
      int second = Math.min('{', total - first - '!');
      int third = total - first - second;
      String text = "" + (char) first + (char) second + (char) third;
      out.clear();
      encoder.encodeLogout(out, CLIENT, SEQ, TIME, bytes(text));
      String message = encoded();
      assertEquals(build("35=5|" + HEADER + "58=" + text + "|"), message);
      checksums.add(Integer.parseInt(message.substring(message.length() - 4, message.length() - 1)));
    }
    assertEquals(256, checksums.size());
  }

  // limits

  @Test
  void encodeLogout_TextLongerThanMaximum_Truncated() {
    String text = "y".repeat(FixMessage.MAX_TEXT_LENGTH + 50);
    encoder.encodeLogout(out, CLIENT, SEQ, TIME, bytes(text));
    assertEncoded("35=5|" + HEADER + "58=" + text.substring(0, FixMessage.MAX_TEXT_LENGTH) + "|");
  }

  // the biggest message the encoder can produce still fits in MAX_ENCODED_LENGTH
  @Test
  void encodeOrderCancelReject_LargestMessage_FitsInMaximumLength() {
    String id = "A".repeat(FixMessage.MAX_ID_LENGTH);
    String text = "z".repeat(FixMessage.MAX_TEXT_LENGTH);
    encoder.encodeOrderCancelReject(out, 100, Integer.MAX_VALUE, epochMillis("9999-12-31T23:59:59.999Z"),
      Integer.MAX_VALUE, bytes(id), id.length(), bytes(id), id.length(), FixEncoder.ORD_STATUS_REJECTED, Integer.MAX_VALUE, bytes(text));
    assertEncoded("35=9|49=EXCH|56=CLIENT100|34=2147483647|52=99991231-23:59:59.999|37=2147483647|11=" + id + "|41=" + id
      + "|39=8|434=1|102=2147483647|58=" + text + "|");
    assertEquals(FixEncoder.MAX_ENCODED_LENGTH, out.capacity());
  }

  @Test
  void encode_BufferNotEmpty_Throws() {
    out.writeByte('x');
    assertThrows(IllegalArgumentException.class, () -> encoder.encodeHeartbeat(out, CLIENT, SEQ, TIME, null, 0));
  }

  // an empty buffer whose indexes are not at 0 is reset, so a MAX_ENCODED_LENGTH buffer is still enough
  @Test
  void encode_EmptyBufferNotAtStart_Success() {
    out.writeBytes(new byte[400]);
    out.readerIndex(400);
    encoder.encodeHeartbeat(out, CLIENT, SEQ, TIME, null, 0);
    assertEncoded("35=0|" + HEADER);
  }

  // round trips through the framer and parser

  @Test
  void encode_AllMessagesAcceptedByFramer_Success() {
    encoder.encodeLogon(out, CLIENT, SEQ, TIME);
    assertEquals(encoded(), frameEncoded());
    out.clear();
    encoder.encodeHeartbeat(out, CLIENT, SEQ, TIME, bytes("T"), 1);
    assertEquals(encoded(), frameEncoded());
    out.clear();
    encoder.encodeTestRequest(out, CLIENT, SEQ, TIME, 1);
    assertEquals(encoded(), frameEncoded());
    out.clear();
    encoder.encodeReject(out, CLIENT, SEQ, TIME, 3, 38, FixMessage.REJECT_VALUE_INCORRECT, FixParser.TEXT_QUANTITY_NOT_POSITIVE);
    assertEquals(encoded(), frameEncoded());
    out.clear();
    encoder.encodeLogout(out, CLIENT, SEQ, TIME, bytes("bye"));
    assertEquals(encoded(), frameEncoded());
    out.clear();
    encoder.encodeOrderCancelReject(out, CLIENT, SEQ, TIME, 1001, bytes("ORD3"), 4, bytes("ORD1"), 4,
      FixEncoder.ORD_STATUS_NEW, FixEncoder.CXL_REJ_REASON_DUPLICATE_CL_ORD_ID, bytes("Duplicate ClOrdID"));
    assertEquals(encoded(), frameEncoded());
  }

  @Test
  void encodeLogon_ParsedBack_Success() {
    encoder.encodeLogon(out, CLIENT, SEQ, TIME);
    FixMessage message = parseEncoded();
    assertEquals(FixMessage.NONE, message.rejectReason, message.toString());
    assertEquals(FixMessage.MSG_TYPE_LOGON, message.msgType);
    assertEquals(SEQ, message.msgSeqNum);
    assertEquals(TIME, message.sendingTime);
    assertEquals(0, message.encryptMethod);
    assertEquals(30, message.heartBtInt);
    assertEquals(true, message.resetSeqNumFlag);
    // 49=EXCH is not a client CompID: the parser reads exchange messages as if sent by an unknown client
    assertEquals(FixMessage.COMP_ID_UNKNOWN, message.senderClientIndex);
  }

  @Test
  void encodeHeartbeat_ParsedBack_Success() {
    encoder.encodeHeartbeat(out, CLIENT, SEQ, TIME, bytes("TEST1"), 5);
    FixMessage message = parseEncoded();
    assertEquals(FixMessage.NONE, message.rejectReason, message.toString());
    assertEquals(FixMessage.MSG_TYPE_HEARTBEAT, message.msgType);
    assertEquals("TEST1", ascii(message.testReqId, message.testReqIdLength));
  }

  @Test
  void encodeTestRequest_ParsedBack_Success() {
    encoder.encodeTestRequest(out, CLIENT, SEQ, TIME, 987654321L);
    FixMessage message = parseEncoded();
    assertEquals(FixMessage.NONE, message.rejectReason, message.toString());
    assertEquals(FixMessage.MSG_TYPE_TEST_REQUEST, message.msgType);
    assertEquals("987654321", ascii(message.testReqId, message.testReqIdLength));
  }

  @Test
  void encodeReject_ParsedBack_Success() {
    encoder.encodeReject(out, CLIENT, SEQ, TIME, 5, 44, FixMessage.REJECT_INCORRECT_DATA_FORMAT, FixParser.TEXT_INCORRECT_FORMAT);
    FixMessage message = parseEncoded();
    assertEquals(FixMessage.NONE, message.rejectReason, message.toString());
    assertEquals(FixMessage.MSG_TYPE_REJECT, message.msgType);
    assertEquals(5, message.refSeqNum);
    assertEquals(44, message.refTagId);
    assertEquals(FixMessage.REJECT_INCORRECT_DATA_FORMAT, message.sessionRejectReason);
    assertEquals("Incorrect data format for value", ascii(message.text, message.textLength));
  }

  @Test
  void encodeLogout_ParsedBack_Success() {
    encoder.encodeLogout(out, CLIENT, SEQ, TIME, bytes("bye"));
    FixMessage message = parseEncoded();
    assertEquals(FixMessage.NONE, message.rejectReason, message.toString());
    assertEquals(FixMessage.MSG_TYPE_LOGOUT, message.msgType);
    assertEquals("bye", ascii(message.text, message.textLength));
  }

  // encoding must not move readerIndex past the message, so the same buffer can be written to the channel
  @Test
  void encode_ReaderIndexAtStartOfMessage_Success() {
    encoder.encodeLogon(out, CLIENT, SEQ, TIME);
    assertEquals((byte) '8', out.getByte(out.readerIndex()));
    assertEquals(build("35=A|" + HEADER + "98=0|108=30|141=Y|").length(), out.readableBytes());
  }

  // allocation

  @Test
  void encode_DoesNotAllocate_Success() {
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    byte[] id = bytes("ORD12345");
    byte[] text = bytes("Some reason");
    long[] times = {TIME, TIME + 86_400_000L}; // alternating days also exercises the date cache

    for (int i = 0; i < 200_000; i++) {
      encodeEveryType(id, text, times[i % 2], i); // warm up so the JIT has compiled the encoder
    }

    long threadId = Thread.currentThread().threadId();
    long before = threads.getThreadAllocatedBytes(threadId);
    for (int i = 0; i < 100_000; i++) {
      encodeEveryType(id, text, times[i % 2], i);
    }
    long allocated = threads.getThreadAllocatedBytes(threadId) - before;
    assertEquals(0, allocated, "bytes allocated by 600,000 encodes");
  }

  private void encodeEveryType(byte[] id, byte[] text, long time, int seq) {
    out.clear();
    encoder.encodeLogon(out, CLIENT, seq, time);
    out.clear();
    encoder.encodeHeartbeat(out, CLIENT, seq, time, id, id.length);
    out.clear();
    encoder.encodeTestRequest(out, CLIENT, seq, time, seq);
    out.clear();
    encoder.encodeReject(out, CLIENT, seq, time, seq, 44, FixMessage.REJECT_VALUE_INCORRECT, text);
    out.clear();
    encoder.encodeLogout(out, CLIENT, seq, time, text);
    out.clear();
    encoder.encodeOrderCancelReject(out, CLIENT, seq, time, seq, id, id.length, id, id.length,
      FixEncoder.ORD_STATUS_NEW, FixEncoder.CXL_REJ_REASON_UNKNOWN_ORDER, text);
  }
}
