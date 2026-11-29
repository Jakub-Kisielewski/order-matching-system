package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

final class FixParserTest {

  private static final String HEADER = "49=CLIENT1|56=EXCH|34=2|52=20261128-09:30:01.000|";
  private static final String LOGON = "35=A|" + HEADER + "98=0|108=30|141=Y|";
  private static final String HEARTBEAT = "35=0|" + HEADER;
  private static final String TEST_REQUEST = "35=1|" + HEADER + "112=TEST1|";
  private static final String REJECT = "35=3|" + HEADER + "45=5|371=44|373=6|58=bad price|";
  private static final String LOGOUT = "35=5|" + HEADER + "58=bye|";
  private static final String LIMIT_ORDER = "35=D|" + HEADER + "11=1001|55=AAPL|54=1|60=20261128-09:30:01.250|38=100|40=2|44=10.50|59=0|";
  private static final String MARKET_ORDER = "35=D|" + HEADER + "11=1002|55=AAPL|54=2|60=20261128-09:30:01.250|38=50|40=1|";
  private static final String CANCEL = "35=F|" + HEADER + "41=1001|11=1003|55=AAPL|54=1|60=20261128-09:30:01.250|38=100|";

  private FixParser parser;
  private FixMessage message;

  @BeforeEach
  void setup() {
    parser = new FixParser();
    message = new FixMessage();
  }

  // test helpers

  // ISO_8859_1 maps each char to one byte, so tests can send non-ASCII bytes such as 0xE9 ("é")
  private static byte[] fix(String message) {
    return message.replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
  }

  // wraps a body in a header and trailer with a correct BodyLength and CheckSum, like a frame from FixFrameDecoder
  private static String frame(String body) {
    String header = "8=FIX.4.4|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : fix(header + body)) {
      checksum += b & 0xFF;
    }
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  private void parse(String body) {
    ByteBuf buffer = Unpooled.wrappedBuffer(fix(frame(body)));
    parser.parse(buffer, message);
    buffer.release();
  }

  private static String without(String body, int tag) {
    StringBuilder output = new StringBuilder();
    for (String field : body.split("\\|")) {
      if (!field.startsWith(tag + "=")) {
        output.append(field).append('|');
      }
    }
    return output.toString();
  }

  private static String replace(String body, int tag, String value) {
    StringBuilder output = new StringBuilder();
    for (String field : body.split("\\|")) {
      output.append(field.startsWith(tag + "=") ? tag + "=" + value : field).append('|');
    }
    return output.toString();
  }

  private static List<Integer> tags(String body) {
    List<Integer> tags = new ArrayList<>();
    for (String field : body.split("\\|")) {
      tags.add(Integer.parseInt(field.substring(0, field.indexOf('='))));
    }
    return tags;
  }

  private static String ascii(byte[] bytes, int length) {
    return new String(bytes, 0, length, StandardCharsets.US_ASCII);
  }

  private static long epochMillis(String isoInstant) {
    return Instant.parse(isoInstant).toEpochMilli();
  }

  private void assertValid() {
    assertEquals(FixMessage.NONE, message.rejectReason, message.toString());
  }

  private void assertRejected(int reason, int tag) {
    assertEquals(reason, message.rejectReason, message.toString());
    assertEquals(tag, message.rejectTag, message.toString());
  }

  private void assertRejected(String body, int reason, int tag) {
    parse(body);
    assertRejected(reason, tag);
  }

  // valid messages

  @Test
  void parse_Logon_Success() {
    parse(LOGON);
    assertValid();
    assertEquals(FixMessage.MSG_TYPE_LOGON, message.msgType);
    assertEquals(2, message.msgSeqNum);
    assertEquals(1, message.senderClientIndex);
    assertEquals(true, message.targetCompIdPresent);
    assertEquals(true, message.targetIsExchange);
    assertEquals(epochMillis("2026-11-28T09:30:01.000Z"), message.sendingTime);
    assertEquals(0, message.encryptMethod);
    assertEquals(30, message.heartBtInt);
    assertEquals(true, message.resetSeqNumFlag);
  }

  @Test
  void parse_Heartbeat_Success() {
    parse(HEARTBEAT);
    assertValid();
    assertEquals(FixMessage.MSG_TYPE_HEARTBEAT, message.msgType);
    assertEquals(0, message.testReqIdLength);
  }

  @Test
  void parse_HeartbeatAnsweringTestRequest_Success() {
    parse(HEARTBEAT + "112=TEST1|");
    assertValid();
    assertEquals("TEST1", ascii(message.testReqId, message.testReqIdLength));
  }

  @Test
  void parse_TestRequest_Success() {
    parse(TEST_REQUEST);
    assertValid();
    assertEquals(FixMessage.MSG_TYPE_TEST_REQUEST, message.msgType);
    assertEquals("TEST1", ascii(message.testReqId, message.testReqIdLength));
  }

  @Test
  void parse_Reject_Success() {
    parse(REJECT);
    assertValid();
    assertEquals(FixMessage.MSG_TYPE_REJECT, message.msgType);
    assertEquals(5, message.refSeqNum);
    assertEquals(44, message.refTagId);
    assertEquals(6, message.sessionRejectReason);
    assertEquals("bad price", ascii(message.text, message.textLength));
  }

  @Test
  void parse_RejectOnlyRequiredTags_Success() {
    parse("35=3|" + HEADER + "45=5|");
    assertValid();
    assertEquals(FixMessage.NOT_SET, message.refTagId);
    assertEquals(FixMessage.NOT_SET, message.sessionRejectReason);
    assertEquals(0, message.textLength);
  }

  @Test
  void parse_Logout_Success() {
    parse(LOGOUT);
    assertValid();
    assertEquals(FixMessage.MSG_TYPE_LOGOUT, message.msgType);
    assertEquals("bye", ascii(message.text, message.textLength));
  }

  @Test
  void parse_LogoutLongText_Truncated() {
    String text = "x".repeat(200);
    parse(replace(LOGOUT, 58, text));
    assertValid();
    assertEquals(text.substring(0, FixMessage.MAX_TEXT_LENGTH), ascii(message.text, message.textLength));
  }

  @Test
  void parse_LimitOrder_Success() {
    parse(LIMIT_ORDER);
    assertValid();
    assertEquals(FixMessage.MSG_TYPE_NEW_ORDER_SINGLE, message.msgType);
    assertEquals(1001L, message.clOrdId);
    assertEquals(FixMessage.SYMBOL_AAPL, message.symbolId);
    assertEquals(true, message.isBuy);
    assertEquals(epochMillis("2026-11-28T09:30:01.250Z"), message.transactTime);
    assertEquals(100, message.quantity);
    assertEquals(false, message.isMarketOrder);
    assertEquals(1050, message.priceTicks);
    assertEquals(FixMessage.TIME_IN_FORCE_DAY, message.timeInForce);
  }

  @Test
  void parse_MarketOrder_Success() {
    parse(MARKET_ORDER);
    assertValid();
    assertEquals(false, message.isBuy);
    assertEquals(50, message.quantity);
    assertEquals(true, message.isMarketOrder);
    assertEquals(FixMessage.NOT_SET, message.priceTicks);
  }

  @Test
  void parse_OrderWithoutTimeInForce_DefaultsToDay() {
    parse(without(LIMIT_ORDER, 59));
    assertValid();
    assertEquals(FixMessage.TIME_IN_FORCE_DAY, message.timeInForce);
  }

  @Test
  void parse_OrderCancelRequest_Success() {
    parse(CANCEL);
    assertValid();
    assertEquals(FixMessage.MSG_TYPE_ORDER_CANCEL_REQUEST, message.msgType);
    assertEquals(1001L, message.origClOrdId);
    assertEquals(1003L, message.clOrdId);
    assertEquals(FixMessage.SYMBOL_AAPL, message.symbolId);
    assertEquals(true, message.isBuy);
    assertEquals(100, message.quantity);
  }

  @Test
  void parse_FieldsInAnyOrder_Success() {
    parse("35=D|38=100|44=10.50|11=1001|34=2|55=AAPL|52=20261128-09:30:01.000|54=1|49=CLIENT1|40=2|60=20261128-09:30:01.250|56=EXCH|");
    assertValid();
    assertEquals(2, message.msgSeqNum);
    assertEquals(1050, message.priceTicks);
  }

  @Test
  void parse_ReusedMessage_PreviousFieldsCleared() {
    parse(LIMIT_ORDER);
    parse(HEARTBEAT);
    assertValid();
    assertEquals(FixMessage.NOT_SET, message.clOrdId);
    assertEquals(FixMessage.NOT_SET, message.quantity);
    assertEquals(FixMessage.NOT_SET, message.priceTicks);
    assertRejected(replace(LIMIT_ORDER, 44, "0.00"), FixMessage.REJECT_VALUE_INCORRECT, 44);
    parse(LIMIT_ORDER);
    assertValid();
  }

  // header

  @Test
  void parse_ClientCompIds_Success() {
    String[][] cases = {{"CLIENT1", "1"}, {"CLIENT42", "42"}, {"CLIENT100", "100"}};
    for (String[] testCase : cases) {
      parse(replace(HEARTBEAT, 49, testCase[0]));
      assertValid();
      assertEquals(Integer.parseInt(testCase[1]), message.senderClientIndex, testCase[0]);
    }
  }

  // unknown CompIDs are not a parse error: the session handler sends Logout
  @Test
  void parse_UnknownClientCompIds_NotRejected() {
    String[] unknown = {"CLIENT0", "CLIENT101", "CLIENT01", "CLIENT", "CLIENT1000", "client1", "EXCH", "CLIENTX"};
    for (String compId : unknown) {
      parse(replace(HEARTBEAT, 49, compId));
      assertValid();
      assertEquals(FixMessage.COMP_ID_UNKNOWN, message.senderClientIndex, compId);
    }
  }

  @Test
  void parse_TargetNotExchange_NotRejected() {
    parse(replace(HEARTBEAT, 56, "OTHER"));
    assertValid();
    assertEquals(true, message.targetCompIdPresent);
    assertEquals(false, message.targetIsExchange);
  }

  @Test
  void parse_MissingSenderCompId_Rejected() {
    assertRejected(without(HEARTBEAT, 49), FixMessage.REJECT_REQUIRED_TAG_MISSING, 49);
    assertEquals(FixMessage.COMP_ID_ABSENT, message.senderClientIndex);
  }

  @Test
  void parse_MissingTargetCompId_Rejected() {
    assertRejected(without(HEARTBEAT, 56), FixMessage.REJECT_REQUIRED_TAG_MISSING, 56);
    assertEquals(false, message.targetCompIdPresent);
  }

  // the session handler sees msgSeqNum NOT_SET and sends Logout instead of a Reject
  @Test
  void parse_MissingMsgSeqNum_NotSet() {
    assertRejected(without(HEARTBEAT, 34), FixMessage.REJECT_REQUIRED_TAG_MISSING, 34);
    assertEquals(FixMessage.NOT_SET, message.msgSeqNum);
  }

  @Test
  void parse_BadMsgSeqNum_NotSet() {
    assertRejected(replace(HEARTBEAT, 34, "0"), FixMessage.REJECT_VALUE_INCORRECT, 34);
    assertEquals(FixMessage.NOT_SET, message.msgSeqNum);
    assertRejected(replace(HEARTBEAT, 34, "2a"), FixMessage.REJECT_INCORRECT_DATA_FORMAT, 34);
    assertEquals(FixMessage.NOT_SET, message.msgSeqNum);
  }

  @Test
  void parse_MissingSendingTime_Rejected() {
    assertRejected(without(HEARTBEAT, 52), FixMessage.REJECT_REQUIRED_TAG_MISSING, 52);
  }

  // message types

  @Test
  void parse_UnsupportedMsgType_Rejected() {
    String[] unsupported = {"Z", "8", "9", "G", "AB"};
    for (String msgType : unsupported) {
      assertRejected(replace(HEARTBEAT, 35, msgType), FixMessage.REJECT_INVALID_MSG_TYPE, 35);
      assertEquals(FixMessage.MSG_TYPE_UNSUPPORTED, message.msgType);
      assertEquals(2, message.msgSeqNum); // header still parsed so the Reject can be built
    }
  }

  @Test
  void parse_DuplicateMsgType_Rejected() {
    assertRejected(HEARTBEAT + "35=0|", FixMessage.REJECT_TAG_APPEARS_MORE_THAN_ONCE, 35);
  }

  // required tags

  @Test
  void parse_EachRequiredTagMissing_Rejected() {
    String[] bodies = {LOGON, TEST_REQUEST, REJECT, LIMIT_ORDER, MARKET_ORDER, CANCEL, LOGOUT, HEARTBEAT};
    int[][] required = {
      {49, 56, 34, 52, 98, 108, 141},
      {49, 56, 34, 52, 112},
      {49, 56, 34, 52, 45},
      {49, 56, 34, 52, 11, 55, 54, 60, 38, 40},
      {49, 56, 34, 52, 11, 55, 54, 60, 38, 40},
      {49, 56, 34, 52, 41, 11, 55, 54, 60, 38},
      {49, 56, 34, 52},
      {49, 56, 34, 52}
    };
    for (int i = 0; i < bodies.length; i++) {
      for (int tag : required[i]) {
        parse(without(bodies[i], tag));
        assertEquals(FixMessage.REJECT_REQUIRED_TAG_MISSING, message.rejectReason, bodies[i] + " without " + tag);
        assertEquals(tag, message.rejectTag, bodies[i] + " without " + tag);
      }
    }
  }

  @Test
  void parse_SeveralRequiredTagsMissing_FirstInRoEOrderReported() {
    assertRejected(without(without(CANCEL, 38), 41), FixMessage.REJECT_REQUIRED_TAG_MISSING, 41);
  }

  @Test
  void parse_OptionalTagsMissing_Success() {
    parse(without(without(without(REJECT, 371), 373), 58));
    assertValid();
    parse(without(LOGOUT, 58));
    assertValid();
    parse(without(LIMIT_ORDER, 59));
    assertValid();
  }

  // duplicates, unknown tags and malformed fields

  @Test
  void parse_EachSupportedTagDuplicated_Rejected() {
    String[] bodies = {LOGON, TEST_REQUEST, REJECT, LIMIT_ORDER, CANCEL, LOGOUT};
    for (String body : bodies) {
      for (int tag : tags(body)) {
        if (tag == 35) continue; // covered by parse_DuplicateMsgType_Rejected
        String field = body.substring(body.indexOf(tag + "="), body.indexOf('|', body.indexOf(tag + "=")) + 1);
        parse(body + field);
        assertEquals(FixMessage.REJECT_TAG_APPEARS_MORE_THAN_ONCE, message.rejectReason, body + " duplicated " + tag);
        assertEquals(tag, message.rejectTag, body + " duplicated " + tag);
      }
    }
  }

  @Test
  void parse_FramingTagInsideBody_Rejected() {
    assertRejected(HEARTBEAT + "8=FIX.4.4|", FixMessage.REJECT_TAG_APPEARS_MORE_THAN_ONCE, 8);
    assertRejected(HEARTBEAT + "9=5|", FixMessage.REJECT_TAG_APPEARS_MORE_THAN_ONCE, 9);
    assertRejected(HEARTBEAT + "10=000|", FixMessage.REJECT_TAG_APPEARS_MORE_THAN_ONCE, 10);
  }

  @Test
  void parse_UnknownTag_Ignored() {
    parse(LIMIT_ORDER + "9999=abc|1=ACCOUNT|");
    assertValid();
  }

  @Test
  void parse_DuplicateUnknownTag_Ignored() {
    parse(LIMIT_ORDER + "9999=a|9999=b|");
    assertValid();
  }

  // a tag that is supported, but not for this message type, is ignored like an unknown tag
  @Test
  void parse_TagFromAnotherMessageType_Ignored() {
    parse(LOGON + "44=abc|44=def|11=" + "x".repeat(50) + "|");
    assertValid();
    assertEquals(FixMessage.NOT_SET, message.priceTicks);
    assertEquals(FixMessage.NOT_SET, message.clOrdId);
  }

  @Test
  void parse_MalformedFields_Rejected() {
    String[] malformed = {"abc|", "=5|", "4x=5|", "0=5|", "-1=5|", "1234567890=5|", "|"};
    for (String field : malformed) {
      parse(HEARTBEAT + field);
      assertEquals(FixMessage.REJECT_INVALID_TAG_NUMBER, message.rejectReason, field);
      assertEquals(FixMessage.NOT_SET, message.rejectTag, field);
    }
  }

  @Test
  void parse_EmptyValue_Rejected() {
    assertRejected(replace(LIMIT_ORDER, 44, ""), FixMessage.REJECT_TAG_WITHOUT_VALUE, 44);
    assertRejected(HEARTBEAT + "9999=|", FixMessage.REJECT_TAG_WITHOUT_VALUE, 9999);
  }

  @Test
  void parse_ValueContainingEquals_Success() {
    parse(replace(LOGOUT, 58, "a=b"));
    assertValid();
    assertEquals("a=b", ascii(message.text, message.textLength));
  }

  // first error wins and header fields after it are still captured
  @Test
  void parse_SeveralErrors_FirstReportedAndHeaderStillParsed() {
    parse("35=D|49=CLIENT7|56=EXCH|44=10.5|38=0|55=MSFT|11=1001|54=1|60=20261128-09:30:01.250|40=2|52=20261128-09:30:01.000|34=9|");
    assertRejected(FixMessage.REJECT_INCORRECT_DATA_FORMAT, 44);
    assertEquals(9, message.msgSeqNum);
    assertEquals(7, message.senderClientIndex);
  }

  @Test
  void parse_FieldErrorBeforeMissingTag_FieldErrorReported() {
    assertRejected(replace(without(LIMIT_ORDER, 11), 38, "0"), FixMessage.REJECT_VALUE_INCORRECT, 38);
  }

  // prices

  @Test
  void parse_ValidPrices_Success() {
    String[][] cases = {{"10.50", "1050"}, {"0.05", "5"}, {"1.00", "100"}, {"00.01", "1"}, {"21474836.47", "2147483647"}};
    for (String[] testCase : cases) {
      parse(replace(LIMIT_ORDER, 44, testCase[0]));
      assertValid();
      assertEquals(Integer.parseInt(testCase[1]), message.priceTicks, testCase[0]);
    }
  }

  @Test
  void parse_PriceIncorrectFormat_Rejected() {
    String[] invalid = {"10.5", "10", "10.500", "-1.00", "+1.00", ".50", "1.0", "1,00", "10.5a", "a0.50", "10..5", "1e2.00"};
    for (String price : invalid) {
      parse(replace(LIMIT_ORDER, 44, price));
      assertEquals(FixMessage.REJECT_INCORRECT_DATA_FORMAT, message.rejectReason, price);
      assertEquals(44, message.rejectTag, price);
    }
  }

  @Test
  void parse_PriceOutOfRange_Rejected() {
    String[] invalid = {"0.00", "21474836.48", "99999999999999999999.99"};
    for (String price : invalid) {
      parse(replace(LIMIT_ORDER, 44, price));
      assertEquals(FixMessage.REJECT_VALUE_INCORRECT, message.rejectReason, price);
      assertEquals(44, message.rejectTag, price);
    }
  }

  @Test
  void parse_MarketOrderWithPrice_Rejected() {
    assertRejected(MARKET_ORDER + "44=10.50|", FixMessage.REJECT_VALUE_INCORRECT, 44);
  }

  @Test
  void parse_LimitOrderWithoutPrice_Rejected() {
    assertRejected(without(LIMIT_ORDER, 44), FixMessage.REJECT_REQUIRED_TAG_MISSING, 44);
  }

  // quantities

  @Test
  void parse_ValidQuantities_Success() {
    String[] valid = {"1", "100", "2147483647", "007"};
    for (String quantity : valid) {
      parse(replace(LIMIT_ORDER, 38, quantity));
      assertValid();
      assertEquals(Integer.parseInt(quantity), message.quantity, quantity);
    }
  }

  @Test
  void parse_InvalidQuantities_Rejected() {
    String[][] cases = {
      {"0", "5"}, {"2147483648", "5"}, {"99999999999999999999", "5"},
      {"1a", "6"}, {"-5", "6"}, {"1.0", "6"}, {"+5", "6"}
    };
    for (String[] testCase : cases) {
      parse(replace(LIMIT_ORDER, 38, testCase[0]));
      assertEquals(Integer.parseInt(testCase[1]), message.rejectReason, testCase[0]);
      assertEquals(38, message.rejectTag, testCase[0]);
    }
  }

  // single character and enumerated fields

  @Test
  void parse_InvalidEnumeratedValues_Rejected() {
    Object[][] cases = {
      {LIMIT_ORDER, 54, "3", FixMessage.REJECT_VALUE_INCORRECT},
      {LIMIT_ORDER, 54, "12", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {LIMIT_ORDER, 54, "\u0000", FixMessage.REJECT_VALUE_INCORRECT},
      {LIMIT_ORDER, 40, "3", FixMessage.REJECT_VALUE_INCORRECT},
      {LIMIT_ORDER, 40, "22", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {LIMIT_ORDER, 59, "1", FixMessage.REJECT_VALUE_INCORRECT},
      {LIMIT_ORDER, 59, "00", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {LIMIT_ORDER, 55, "MSFT", FixMessage.REJECT_VALUE_INCORRECT},
      {LIMIT_ORDER, 55, "aapl", FixMessage.REJECT_VALUE_INCORRECT},
      {CANCEL, 55, "MSFT", FixMessage.REJECT_VALUE_INCORRECT},
      {CANCEL, 54, "5", FixMessage.REJECT_VALUE_INCORRECT},
      {LOGON, 98, "1", FixMessage.REJECT_VALUE_INCORRECT},
      {LOGON, 98, "a", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {LOGON, 108, "60", FixMessage.REJECT_VALUE_INCORRECT},
      {LOGON, 108, "3O", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {LOGON, 141, "N", FixMessage.REJECT_VALUE_INCORRECT},
      {LOGON, 141, "X", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {LOGON, 141, "YES", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {REJECT, 45, "0", FixMessage.REJECT_VALUE_INCORRECT},
      {REJECT, 371, "abc", FixMessage.REJECT_INCORRECT_DATA_FORMAT},
      {REJECT, 373, "-1", FixMessage.REJECT_INCORRECT_DATA_FORMAT}
    };
    for (Object[] testCase : cases) {
      String label = testCase[1] + "=" + testCase[2];
      parse(replace((String) testCase[0], (int) testCase[1], (String) testCase[2]));
      assertEquals((int) testCase[3], message.rejectReason, label);
      assertEquals((int) testCase[1], message.rejectTag, label);
    }
  }

  // identifiers (112 only)

  @Test
  void parse_IdentifierMaximumLength_Success() {
    String id = "A".repeat(FixMessage.MAX_ID_LENGTH);
    parse(replace(TEST_REQUEST, 112, id));
    assertValid();
    assertEquals(id, ascii(message.testReqId, message.testReqIdLength));
  }

  @Test
  void parse_InvalidIdentifiers_Rejected() {
    String[] invalid = {"A".repeat(FixMessage.MAX_ID_LENGTH + 1), "TEST\u007F", "TEST\u0002", "TESTé"};
    for (String id : invalid) {
      parse(replace(TEST_REQUEST, 112, id));
      assertEquals(FixMessage.REJECT_VALUE_INCORRECT, message.rejectReason, id);
      assertEquals(112, message.rejectTag, id);
    }
  }

  @Test
  void parse_IdentifierWithSpaces_Success() {
    parse(replace(TEST_REQUEST, 112, "TEST 1"));
    assertValid();
    assertEquals("TEST 1", ascii(message.testReqId, message.testReqIdLength));
  }

  // ClOrdIDs (11 and 41): a positive number of 1 to 18 digits

  @Test
  void parse_ValidClOrdIds_Success() {
    String[][] cases = {{"1", "1"}, {"1001", "1001"}, {"007", "7"}, {"999999999999999999", "999999999999999999"}, {"000000000000000001", "1"}};
    for (String[] testCase : cases) {
      long expected = Long.parseLong(testCase[1]);
      parse(replace(LIMIT_ORDER, 11, testCase[0]));
      assertValid();
      assertEquals(expected, message.clOrdId, testCase[0]);
      parse(replace(CANCEL, 41, testCase[0]));
      assertValid();
      assertEquals(expected, message.origClOrdId, testCase[0]);
    }
  }

  @Test
  void parse_ClOrdIdIncorrectFormat_Rejected() {
    String[] invalid = {"ORD1", "1a", "-1", "+1", "1.0", " 1", "1 ", "1e3", "1".repeat(25) + "x"};
    for (String clOrdId : invalid) {
      assertClOrdIdRejected(clOrdId, FixMessage.REJECT_INCORRECT_DATA_FORMAT);
    }
  }

  @Test
  void parse_ClOrdIdOutOfRange_Rejected() {
    String[] invalid = {"0", "000", "1000000000000000000", "0000000000000000001", "9".repeat(25)};
    for (String clOrdId : invalid) {
      assertClOrdIdRejected(clOrdId, FixMessage.REJECT_VALUE_INCORRECT);
    }
  }

  // checks the same value in 11 on a new order, and in 41 and 11 on a cancel
  private void assertClOrdIdRejected(String clOrdId, int expectedReason) {
    Object[][] cases = {{LIMIT_ORDER, 11}, {CANCEL, 41}, {CANCEL, 11}};
    for (Object[] testCase : cases) {
      String label = testCase[1] + "=" + clOrdId;
      parse(replace((String) testCase[0], (int) testCase[1], clOrdId));
      assertEquals(expectedReason, message.rejectReason, label);
      assertEquals((int) testCase[1], message.rejectTag, label);
      assertEquals("ClOrdID must be a positive number of 1 to 18 digits",
          new String(message.rejectText, StandardCharsets.US_ASCII), label);
    }
  }

  // timestamps

  @Test
  void parse_ValidTimestamps_Success() {
    String[][] cases = {
      {"20261128-09:30:01", "2026-11-28T09:30:01Z"},
      {"20261128-09:30:01.999", "2026-11-28T09:30:01.999Z"},
      {"19700101-00:00:00.000", "1970-01-01T00:00:00Z"},
      {"20280229-23:59:59", "2028-02-29T23:59:59Z"},
      {"20000229-12:00:00", "2000-02-29T12:00:00Z"},
      {"20261231-23:59:59.000", "2026-12-31T23:59:59Z"}
    };
    for (String[] testCase : cases) {
      parse(replace(HEARTBEAT, 52, testCase[0]));
      assertValid();
      assertEquals(epochMillis(testCase[1]), message.sendingTime, testCase[0]);
    }
  }

  @Test
  void parse_LeapSecond_Accepted() {
    parse(replace(HEARTBEAT, 52, "20261231-23:59:60"));
    assertValid();
    assertEquals(epochMillis("2027-01-01T00:00:00Z"), message.sendingTime);
  }

  @Test
  void parse_InvalidTimestamps_Rejected() {
    String[] invalid = {
      "20261328-09:30:01", "20261100-09:30:01", "20261132-09:30:01", "20270229-09:30:01", "19000229-09:30:01",
      "20261128-24:00:00", "20261128-09:60:00", "20261128-09:30:61", "20261128 09:30:01", "20261128-09-30-01",
      "20261128-09:30:01:000", "20261128-09:30:01.00", "20261128-09:30", "2026112-09:30:01", "2026112a-09:30:01",
      "20261128-09:30:01.0000"
    };
    for (String timestamp : invalid) {
      parse(replace(HEARTBEAT, 52, timestamp));
      assertEquals(FixMessage.REJECT_INCORRECT_DATA_FORMAT, message.rejectReason, timestamp);
      assertEquals(52, message.rejectTag, timestamp);
      assertEquals(FixMessage.NOT_SET, message.sendingTime, timestamp);
    }
  }

  @Test
  void parse_InvalidTransactTime_Rejected() {
    assertRejected(replace(LIMIT_ORDER, 60, "20261128-09:30"), FixMessage.REJECT_INCORRECT_DATA_FORMAT, 60);
  }

  // allocation

  // the parser must not allocate once warmed up. measured with the JVM's per-thread allocation counter
  @Test
  void parse_DoesNotAllocate_Success() {
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    String[] bodies = {LOGON, HEARTBEAT, TEST_REQUEST, REJECT, LOGOUT, LIMIT_ORDER, MARKET_ORDER, CANCEL, replace(LIMIT_ORDER, 44, "10.5"), "35=Z|" + HEADER};
    ByteBuf[] frames = new ByteBuf[bodies.length];
    for (int i = 0; i < bodies.length; i++) {
      frames[i] = Unpooled.wrappedBuffer(fix(frame(bodies[i])));
    }

    for (int i = 0; i < 200_000; i++) {
      parser.parse(frames[i % frames.length], message); // warm up so the JIT has compiled the parser
    }

    long threadId = Thread.currentThread().threadId();
    long before = threads.getThreadAllocatedBytes(threadId);
    for (int i = 0; i < 100_000; i++) {
      parser.parse(frames[i % frames.length], message);
    }
    long allocated = threads.getThreadAllocatedBytes(threadId) - before;

    for (ByteBuf frame : frames) {
      frame.release();
    }
    assertEquals(0, allocated, "bytes allocated by 100,000 parses");
  }
}
