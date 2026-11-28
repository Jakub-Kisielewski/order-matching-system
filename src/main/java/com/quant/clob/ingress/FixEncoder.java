package com.quant.clob.ingress;

import java.nio.charset.StandardCharsets;

import io.netty.buffer.ByteBuf;
import io.netty.util.ByteProcessor;

/**
 * Writes outbound FIX 4.4 messages from the exchange (49=EXCH) to a client, as specified in
 * docs/RULES_OF_ENGAGEMENT.md.
 *
 * A plain class rather than a Netty handler: the session handler calls one encode method per
 * message, then passes the buffer to ctx.write(). The encoder decides nothing: the caller supplies
 * the message type's field values and the outbound MsgSeqNum, which the session owns.
 *
 * How BodyLength is written without copying: the header "8=FIX.4.4|9=<n>|" is at most
 * MAX_HEADER_LENGTH bytes, so that much space is reserved first and the body is written after it.
 * Once the body length is known the header is written so it ends exactly where the body starts,
 * and readerIndex is moved to the start of the header. The unused reserved bytes before it are
 * never sent.
 *
 * Buffers: every encode method needs an empty buffer (readerIndex == writerIndex) and writes at
 * most MAX_ENCODED_LENGTH bytes, so a buffer of that capacity never has to grow.
 *
 * Never allocates: numbers and timestamps are written digit by digit, fixed text comes from
 * constants, and the date part of SendingTime is cached until the day changes.
 *
 * Keeps scratch state, so one instance per connection (or per thread), like FixParser.
 */
final class FixEncoder {

  static final int MAX_ENCODED_LENGTH = 512;

  static final byte MSG_TYPE_ORDER_CANCEL_REJECT = '9';

  // 39 OrdStatus values used on an Order Cancel Reject
  static final byte ORD_STATUS_NEW = '0';
  static final byte ORD_STATUS_PARTIALLY_FILLED = '1';
  static final byte ORD_STATUS_REJECTED = '8';

  // 102 CxlRejReason values used by the exchange
  static final int CXL_REJ_REASON_TOO_LATE_TO_CANCEL = 0;
  static final int CXL_REJ_REASON_UNKNOWN_ORDER = 1;
  static final int CXL_REJ_REASON_DUPLICATE_CL_ORD_ID = 6;
  static final int CXL_REJ_REASON_OTHER = 99;

  private static final byte SOH = 0x01;
  private static final byte[] BEGIN_STRING_AND_BODY_LENGTH_TAG = ascii("8=FIX.4.4\u00019=");
  private static final int MAX_BODY_LENGTH_DIGITS = 4;
  private static final int MAX_HEADER_LENGTH = BEGIN_STRING_AND_BODY_LENGTH_TAG.length + MAX_BODY_LENGTH_DIGITS + 1;
  private static final int MAX_BODY_LENGTH = 9999;

  private static final byte[] EXCHANGE_COMP_ID = ascii("EXCH");
  private static final byte[] CLIENT_PREFIX = ascii("CLIENT");
  private static final byte[] NONE = ascii("NONE");

  private static final byte[] TAG_MSG_TYPE = tag(35);
  private static final byte[] TAG_SENDER_COMP_ID = tag(49);
  private static final byte[] TAG_TARGET_COMP_ID = tag(56);
  private static final byte[] TAG_MSG_SEQ_NUM = tag(34);
  private static final byte[] TAG_SENDING_TIME = tag(52);
  private static final byte[] TAG_ENCRYPT_METHOD = tag(98);
  private static final byte[] TAG_HEART_BT_INT = tag(108);
  private static final byte[] TAG_RESET_SEQ_NUM_FLAG = tag(141);
  private static final byte[] TAG_TEST_REQ_ID = tag(112);
  private static final byte[] TAG_REF_SEQ_NUM = tag(45);
  private static final byte[] TAG_REF_TAG_ID = tag(371);
  private static final byte[] TAG_SESSION_REJECT_REASON = tag(373);
  private static final byte[] TAG_TEXT = tag(58);
  private static final byte[] TAG_ORDER_ID = tag(37);
  private static final byte[] TAG_CL_ORD_ID = tag(11);
  private static final byte[] TAG_ORIG_CL_ORD_ID = tag(41);
  private static final byte[] TAG_ORD_STATUS = tag(39);
  private static final byte[] TAG_CXL_REJ_RESPONSE_TO = tag(434);
  private static final byte[] TAG_CXL_REJ_REASON = tag(102);
  private static final byte[] TAG_CHECKSUM = tag(10);

  private static final int ENCRYPT_METHOD_NONE = 0;
  private static final int HEARTBEAT_INTERVAL_SECONDS = 30;
  private static final byte CXL_REJ_RESPONSE_TO_ORDER_CANCEL_REQUEST = '1';

  private static final long MILLIS_PER_DAY = 86_400_000L;

  private final ChecksumProcessor checksumProcessor = new ChecksumProcessor();
  private final byte[] digits = new byte[20]; // scratch for writing numbers right to left
  private final byte[] cachedDate = new byte[9]; // "YYYYMMDD-" for cachedEpochDay
  private long cachedEpochDay = Long.MIN_VALUE;

  // A - Logon, the exchange's reply to a valid client Logon
  void encodeLogon(ByteBuf out, int targetClientIndex, int msgSeqNum, long sendingTime) {
    int bodyStart = beginMessage(out, FixMessage.MSG_TYPE_LOGON, targetClientIndex, msgSeqNum, sendingTime);
    writeIntField(out, TAG_ENCRYPT_METHOD, ENCRYPT_METHOD_NONE);
    writeIntField(out, TAG_HEART_BT_INT, HEARTBEAT_INTERVAL_SECONDS);
    writeCharField(out, TAG_RESET_SEQ_NUM_FLAG, (byte) 'Y');
    endMessage(out, bodyStart);
  }

  // 0 - Heartbeat. testReqIdLength 0 means a plain heartbeat, otherwise it answers a Test Request
  void encodeHeartbeat(ByteBuf out, int targetClientIndex, int msgSeqNum, long sendingTime, byte[] testReqId, int testReqIdLength) {
    int bodyStart = beginMessage(out, FixMessage.MSG_TYPE_HEARTBEAT, targetClientIndex, msgSeqNum, sendingTime);
    if (testReqIdLength > 0) writeBytesField(out, TAG_TEST_REQ_ID, testReqId, testReqIdLength);
    endMessage(out, bodyStart);
  }

  // 1 - Test Request. the exchange generates TestReqIDs as numbers, written as digits
  void encodeTestRequest(ByteBuf out, int targetClientIndex, int msgSeqNum, long sendingTime, long testReqId) {
    int bodyStart = beginMessage(out, FixMessage.MSG_TYPE_TEST_REQUEST, targetClientIndex, msgSeqNum, sendingTime);
    writeIntField(out, TAG_TEST_REQ_ID, testReqId);
    endMessage(out, bodyStart);
  }

  // 3 - Reject. refTagId NOT_SET leaves out 371, text null leaves out 58
  void encodeReject(ByteBuf out, int targetClientIndex, int msgSeqNum, long sendingTime, int refSeqNum, int refTagId, int sessionRejectReason, byte[] text) {
    int bodyStart = beginMessage(out, FixMessage.MSG_TYPE_REJECT, targetClientIndex, msgSeqNum, sendingTime);
    writeIntField(out, TAG_REF_SEQ_NUM, refSeqNum);
    if (refTagId != FixMessage.NOT_SET) writeIntField(out, TAG_REF_TAG_ID, refTagId);
    writeIntField(out, TAG_SESSION_REJECT_REASON, sessionRejectReason);
    if (text != null) writeTextField(out, text);
    endMessage(out, bodyStart);
  }

  // 5 - Logout. text null leaves out 58
  void encodeLogout(ByteBuf out, int targetClientIndex, int msgSeqNum, long sendingTime, byte[] text) {
    int bodyStart = beginMessage(out, FixMessage.MSG_TYPE_LOGOUT, targetClientIndex, msgSeqNum, sendingTime);
    if (text != null) writeTextField(out, text);
    endMessage(out, bodyStart);
  }

  // 9 - Order Cancel Reject. orderId NOT_SET writes 37=NONE, text null leaves out 58
  void encodeOrderCancelReject(ByteBuf out, int targetClientIndex, int msgSeqNum, long sendingTime,
      int orderId, byte[] clOrdId, int clOrdIdLength, byte[] origClOrdId, int origClOrdIdLength,
      byte ordStatus, int cxlRejReason, byte[] text) {
    int bodyStart = beginMessage(out, MSG_TYPE_ORDER_CANCEL_REJECT, targetClientIndex, msgSeqNum, sendingTime);
    if (orderId == FixMessage.NOT_SET) {
      writeBytesField(out, TAG_ORDER_ID, NONE, NONE.length);
    } else {
      writeIntField(out, TAG_ORDER_ID, orderId);
    }
    writeBytesField(out, TAG_CL_ORD_ID, clOrdId, clOrdIdLength);
    writeBytesField(out, TAG_ORIG_CL_ORD_ID, origClOrdId, origClOrdIdLength);
    writeCharField(out, TAG_ORD_STATUS, ordStatus);
    writeCharField(out, TAG_CXL_REJ_RESPONSE_TO, CXL_REJ_RESPONSE_TO_ORDER_CANCEL_REQUEST);
    writeIntField(out, TAG_CXL_REJ_REASON, cxlRejReason);
    if (text != null) writeTextField(out, text);
    endMessage(out, bodyStart);
  }

  // reserves room for the header, then writes 35 and the rest of the standard header. returns where the body starts
  private int beginMessage(ByteBuf out, byte msgType, int targetClientIndex, int msgSeqNum, long sendingTime) {
    if (out.isReadable()) {
      throw new IllegalArgumentException("FixEncoder needs an empty buffer, found " + out.readableBytes() + " readable bytes");
    }
    out.clear(); // empty anyway, so this only moves the indices back to 0 and a MAX_ENCODED_LENGTH buffer is enough
    out.ensureWritable(MAX_ENCODED_LENGTH);
    int bodyStart = MAX_HEADER_LENGTH;
    out.writerIndex(bodyStart);

    writeCharField(out, TAG_MSG_TYPE, msgType);
    writeBytesField(out, TAG_SENDER_COMP_ID, EXCHANGE_COMP_ID, EXCHANGE_COMP_ID.length);
    out.writeBytes(TAG_TARGET_COMP_ID);
    out.writeBytes(CLIENT_PREFIX);
    writeDigits(out, targetClientIndex);
    out.writeByte(SOH);
    writeIntField(out, TAG_MSG_SEQ_NUM, msgSeqNum);
    out.writeBytes(TAG_SENDING_TIME);
    writeTimestamp(out, sendingTime);
    out.writeByte(SOH);
    return bodyStart;
  }

  // writes the header in front of the body, then the checksum trailer, and moves readerIndex to the header
  private void endMessage(ByteBuf out, int bodyStart) {
    int bodyLength = out.writerIndex() - bodyStart;
    if (bodyLength > MAX_BODY_LENGTH) {
      throw new IllegalStateException("Outbound body of " + bodyLength + " bytes does not fit in " + MAX_BODY_LENGTH_DIGITS + " BodyLength digits");
    }

    int bodyLengthDigits = digitCount(bodyLength);
    int headerStart = bodyStart - BEGIN_STRING_AND_BODY_LENGTH_TAG.length - bodyLengthDigits - 1;
    out.setBytes(headerStart, BEGIN_STRING_AND_BODY_LENGTH_TAG);
    int position = bodyStart - 2; // last digit of BodyLength, just before its SOH
    for (int remaining = bodyLength, i = 0; i < bodyLengthDigits; i++, remaining /= 10) {
      out.setByte(position--, '0' + remaining % 10);
    }
    out.setByte(bodyStart - 1, SOH);

    checksumProcessor.sum = 0;
    out.forEachByte(headerStart, out.writerIndex() - headerStart, checksumProcessor);
    int checksum = checksumProcessor.sum & 0xFF;

    out.writeBytes(TAG_CHECKSUM);
    out.writeByte('0' + checksum / 100);
    out.writeByte('0' + checksum / 10 % 10);
    out.writeByte('0' + checksum % 10);
    out.writeByte(SOH);

    out.readerIndex(headerStart);
  }

  private void writeIntField(ByteBuf out, byte[] tag, long value) {
    out.writeBytes(tag);
    writeDigits(out, value);
    out.writeByte(SOH);
  }

  private static void writeCharField(ByteBuf out, byte[] tag, byte value) {
    out.writeBytes(tag);
    out.writeByte(value);
    out.writeByte(SOH);
  }

  private static void writeBytesField(ByteBuf out, byte[] tag, byte[] value, int length) {
    out.writeBytes(tag);
    out.writeBytes(value, 0, length);
    out.writeByte(SOH);
  }

  // 58 is truncated to MAX_TEXT_LENGTH so MAX_ENCODED_LENGTH always holds
  private static void writeTextField(ByteBuf out, byte[] text) {
    writeBytesField(out, TAG_TEXT, text, Math.min(text.length, FixMessage.MAX_TEXT_LENGTH));
  }

  // non-negative number, digits only. written right to left into scratch, then copied in one go
  private void writeDigits(ByteBuf out, long value) {
    int position = digits.length;
    do {
      digits[--position] = (byte) ('0' + value % 10);
      value /= 10;
    } while (value > 0);
    out.writeBytes(digits, position, digits.length - position);
  }

  // "YYYYMMDD-HH:MM:SS.sss" in UTC. the date part only changes once a day, so it is cached
  private void writeTimestamp(ByteBuf out, long epochMillis) {
    long epochDay = Math.floorDiv(epochMillis, MILLIS_PER_DAY);
    if (epochDay != cachedEpochDay) {
      cacheDate(epochDay);
    }
    out.writeBytes(cachedDate);

    int millisOfDay = (int) Math.floorMod(epochMillis, MILLIS_PER_DAY);
    int hour = millisOfDay / 3_600_000;
    int minute = millisOfDay / 60_000 % 60;
    int second = millisOfDay / 1000 % 60;
    int millis = millisOfDay % 1000;
    writeTwoDigits(out, hour);
    out.writeByte(':');
    writeTwoDigits(out, minute);
    out.writeByte(':');
    writeTwoDigits(out, second);
    out.writeByte('.');
    out.writeByte('0' + millis / 100);
    writeTwoDigits(out, millis % 100);
  }

  // inverse of FixParser.daysFromCivil: Howard Hinnant's civil_from_days algorithm
  private void cacheDate(long epochDay) {
    long z = epochDay + 719468;
    long era = (z >= 0 ? z : z - 146096) / 146097;
    long dayOfEra = z - era * 146097;
    long yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365;
    long dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
    long monthIndex = (5 * dayOfYear + 2) / 153;
    int day = (int) (dayOfYear - (153 * monthIndex + 2) / 5 + 1);
    int month = (int) (monthIndex < 10 ? monthIndex + 3 : monthIndex - 9);
    int year = (int) (yearOfEra + era * 400 + (month <= 2 ? 1 : 0));

    cachedDate[0] = (byte) ('0' + year / 1000 % 10);
    cachedDate[1] = (byte) ('0' + year / 100 % 10);
    cachedDate[2] = (byte) ('0' + year / 10 % 10);
    cachedDate[3] = (byte) ('0' + year % 10);
    cachedDate[4] = (byte) ('0' + month / 10);
    cachedDate[5] = (byte) ('0' + month % 10);
    cachedDate[6] = (byte) ('0' + day / 10);
    cachedDate[7] = (byte) ('0' + day % 10);
    cachedDate[8] = '-';
    cachedEpochDay = epochDay;
  }

  private static void writeTwoDigits(ByteBuf out, int value) {
    out.writeByte('0' + value / 10);
    out.writeByte('0' + value % 10);
  }

  private static int digitCount(int value) {
    int count = 1;
    while (value >= 10) {
      value /= 10;
      count++;
    }
    return count;
  }

  private static byte[] tag(int tag) {
    return ascii(tag + "=");
  }

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }

  // reused for every message so computing the checksum allocates nothing
  private static final class ChecksumProcessor implements ByteProcessor {
    int sum;

    @Override
    public boolean process(byte value) {
      sum += value & 0xFF;
      return true;
    }
  }
}
