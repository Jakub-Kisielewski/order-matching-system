package com.quant.clob.ingress;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import io.netty.buffer.ByteBuf;

/**
 * Parses one framed FIX 4.4 message into a FixMessage and validates it against
 * docs/RULES_OF_ENGAGEMENT.md.
 *
 * Input must be a frame emitted by FixFrameDecoder: it starts with "8=FIX.4.4|9=<n>|", its first
 * body field is 35 and it ends with "10=nnn|". Tags 8, 9 and 10 are not parsed again.
 *
 * Stateless validation only: anything that needs the session (sequence numbers, the logged on
 * CompID, duplicate logons) or the order book (duplicate ClOrdIDs, cancel checks) is left to the
 * session handler and the engine.
 *
 * Never throws for bad content and never allocates: problems are recorded with
 * FixMessage.reject(), which keeps only the first one. Checks run in this order:
 *   1. each field from left to right (form, empty value, duplicate, value format and range)
 *   2. required tags, the first missing one in the order the RoE lists them
 *   3. conditional tags (44 against 40)
 * Parsing always continues to the end so header fields that come after an error are still filled in.
 *
 * Keeps scratch state between calls, so one instance per connection, like FixFrameDecoder.
 */
final class FixParser {

  private static final byte SOH = 0x01;
  private static final int TRAILER_LENGTH = 7; // "10=nnn|"
  private static final int MAX_TAG_DIGITS = 9; // keeps the tag inside an int

  // results from number parsing, valid results are always >= 0
  private static final long INCORRECT_FORMAT = -1;
  private static final long OUT_OF_RANGE = -2;
  private static final long INVALID_TIMESTAMP = Long.MIN_VALUE;

  // one bit per tracked tag. Lower bits are reported first when several required tags are missing,
  // so the order follows the order tags are listed in the RoE
  private static final int[] TAG_FOR_BIT = {
    49, 56, 34, 52, // header
    98, 108, 141, // logon
    112, // heartbeat, test request
    45, 371, 373, 58, // reject, logout
    41, 11, 55, 54, 60, 38, 40, 44, 59, // new order single, order cancel request
    8, 9, 10, 35 // framing, validated by the framer
  };

  // tag number → bit position, -1 for untracked tags. Built once so bit() is a single array read
  private static final byte[] BIT_FOR_TAG = buildBitForTag();

  private static final long HEADER_TAGS = bits(49, 56, 34, 52);
  private static final long FRAMING_TAGS = bits(8, 9, 10, 35);
  private static final long ALREADY_SEEN_TAGS = bits(8, 9, 10); // a second 8, 9 or 10 inside the body is a duplicate

  private static final long LOGON_TAGS = bits(98, 108, 141);
  private static final long HEARTBEAT_TAGS = bits(112);
  private static final long TEST_REQUEST_TAGS = bits(112);
  private static final long REJECT_TAGS = bits(45, 371, 373, 58);
  private static final long LOGOUT_TAGS = bits(58);
  private static final long NEW_ORDER_SINGLE_TAGS = bits(11, 55, 54, 60, 38, 40, 44, 59);
  private static final long ORDER_CANCEL_REQUEST_TAGS = bits(41, 11, 55, 54, 60, 38);

  private static final long LOGON_REQUIRED = bits(98, 108, 141);
  private static final long TEST_REQUEST_REQUIRED = bits(112);
  private static final long REJECT_REQUIRED = bits(45);
  private static final long NEW_ORDER_SINGLE_REQUIRED = bits(11, 55, 54, 60, 38, 40);
  private static final long ORDER_CANCEL_REQUEST_REQUIRED = bits(41, 11, 55, 54, 60, 38);

  private static final byte[] CLIENT_PREFIX = ascii("CLIENT");
  private static final byte[] EXCHANGE_COMP_ID = ascii("EXCH");
  private static final byte[] SYMBOL_AAPL = ascii("AAPL");
  private static final int MAX_CLIENT_INDEX = 100;

  // 58 texts, constants so rejecting never allocates
  static final byte[] TEXT_MALFORMED_FIELD = ascii("Malformed field, expected <tag>=<value>");
  static final byte[] TEXT_TAG_WITHOUT_VALUE = ascii("Tag specified without a value");
  static final byte[] TEXT_DUPLICATE_TAG = ascii("Tag appears more than once");
  static final byte[] TEXT_INVALID_MSG_TYPE = ascii("Unsupported MsgType");
  static final byte[] TEXT_REQUIRED_TAG_MISSING = ascii("Required tag missing");
  static final byte[] TEXT_INCORRECT_FORMAT = ascii("Incorrect data format for value");
  static final byte[] TEXT_VALUE_OUT_OF_RANGE = ascii("Value is out of range");
  static final byte[] TEXT_INVALID_TIMESTAMP = ascii("Invalid UTCTimestamp");
  static final byte[] TEXT_INVALID_IDENTIFIER = ascii("Identifier must be 1 to 20 printable ASCII characters");
  static final byte[] TEXT_INVALID_CL_ORD_ID = ascii("ClOrdID must be a positive number of 1 to 18 digits");
  static final byte[] TEXT_UNSUPPORTED_SYMBOL = ascii("Unsupported symbol");
  static final byte[] TEXT_UNSUPPORTED_SIDE = ascii("Side must be 1 or 2");
  static final byte[] TEXT_UNSUPPORTED_ORD_TYPE = ascii("OrdType must be 1 or 2");
  static final byte[] TEXT_UNSUPPORTED_TIME_IN_FORCE = ascii("Only Day orders are supported");
  static final byte[] TEXT_QUANTITY_NOT_POSITIVE = ascii("OrderQty must be greater than 0");
  static final byte[] TEXT_PRICE_NOT_POSITIVE = ascii("Price must be greater than 0");
  static final byte[] TEXT_PRICE_ON_MARKET_ORDER = ascii("Price not allowed on a market order");
  static final byte[] TEXT_PRICE_MISSING_ON_LIMIT_ORDER = ascii("Price required on a limit order");
  static final byte[] TEXT_SEQ_NUM_NOT_POSITIVE = ascii("Sequence number must be greater than 0");
  static final byte[] TEXT_ENCRYPT_METHOD = ascii("EncryptMethod must be 0");
  static final byte[] TEXT_HEARTBEAT_INTERVAL = ascii("HeartBtInt must be 30");
  static final byte[] TEXT_RESET_SEQ_NUM_FLAG = ascii("ResetSeqNumFlag must be Y");

  private long seenTags;
  private long allowedTags;

  void parse(ByteBuf frame, FixMessage message) {
    message.reset();
    seenTags = ALREADY_SEEN_TAGS;
    allowedTags = HEADER_TAGS | FRAMING_TAGS; // body tags are added once 35 is known

    int end = frame.writerIndex();
    int beginStringEnd = frame.indexOf(frame.readerIndex(), end, SOH);
    int bodyStart = frame.indexOf(beginStringEnd + 1, end, SOH) + 1;
    int bodyEnd = end - TRAILER_LENGTH;

    int position = bodyStart;
    while (position < bodyEnd) {
      int fieldEnd = frame.indexOf(position, bodyEnd, SOH); // the body always ends with SOH
      parseField(frame, position, fieldEnd, message);
      position = fieldEnd + 1;
    }

    checkRequiredTags(message);
    checkConditionalTags(message);
  }

  private void parseField(ByteBuf frame, int start, int end, FixMessage message) {
    int equals = frame.indexOf(start, end, (byte) '=');
    if (equals < 0) {
      message.reject(FixMessage.REJECT_INVALID_TAG_NUMBER, FixMessage.NOT_SET, TEXT_MALFORMED_FIELD);
      return;
    }

    int tag = parseTag(frame, start, equals);
    if (tag <= 0) {
      message.reject(FixMessage.REJECT_INVALID_TAG_NUMBER, FixMessage.NOT_SET, TEXT_MALFORMED_FIELD);
      return;
    }

    int valueStart = equals + 1;
    int valueLength = end - valueStart;
    if (valueLength == 0) {
      message.reject(FixMessage.REJECT_TAG_WITHOUT_VALUE, tag, TEXT_TAG_WITHOUT_VALUE);
      return;
    }

    long bit = bit(tag);
    if ((allowedTags & bit) == 0) return; // not supported for this message type: ignored
    if ((seenTags & bit) != 0) {
      message.reject(FixMessage.REJECT_TAG_APPEARS_MORE_THAN_ONCE, tag, TEXT_DUPLICATE_TAG);
      return;
    }
    seenTags |= bit;

    switch (tag) {
      case 35 -> parseMsgType(frame, valueStart, valueLength, message);
      case 34 -> {
        // a bad 34 stays NOT_SET, which the session treats like a missing 34 (Logout)
        long seqNum = parsePositiveInt(frame, valueStart, valueLength, tag, TEXT_SEQ_NUM_NOT_POSITIVE, message);
        if (seqNum > 0) message.msgSeqNum = (int) seqNum;
      }
      case 49 -> message.senderClientIndex = parseClientCompId(frame, valueStart, valueLength);
      case 56 -> {
        message.targetCompIdPresent = true;
        message.targetIsExchange = bytesEqual(frame, valueStart, valueLength, EXCHANGE_COMP_ID);
      }
      case 52 -> message.sendingTime = parseTimestampField(frame, valueStart, valueLength, tag, message);
      case 98 -> {
        long encryptMethod = parseIntField(frame, valueStart, valueLength, tag, message);
        if (encryptMethod < 0) return;
        message.encryptMethod = (int) encryptMethod;
        if (encryptMethod != 0) message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_ENCRYPT_METHOD);
      }
      case 108 -> {
        long heartBtInt = parseIntField(frame, valueStart, valueLength, tag, message);
        if (heartBtInt < 0) return;
        message.heartBtInt = (int) heartBtInt;
        if (heartBtInt != 30) message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_HEARTBEAT_INTERVAL);
      }
      case 141 -> {
        int flag = valueLength == 1 ? frame.getByte(valueStart) : -1;
        if (flag == 'Y') {
          message.resetSeqNumFlag = true;
        } else if (flag == 'N') {
          message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_RESET_SEQ_NUM_FLAG);
        } else {
          message.reject(FixMessage.REJECT_INCORRECT_DATA_FORMAT, tag, TEXT_INCORRECT_FORMAT);
        }
      }
      case 112 -> message.testReqIdLength = parseIdentifier(frame, valueStart, valueLength, message.testReqId, tag, message);
      case 45 -> {
        long refSeqNum = parsePositiveInt(frame, valueStart, valueLength, tag, TEXT_SEQ_NUM_NOT_POSITIVE, message);
        if (refSeqNum > 0) message.refSeqNum = (int) refSeqNum;
      }
      case 371 -> {
        long refTagId = parsePositiveInt(frame, valueStart, valueLength, tag, TEXT_VALUE_OUT_OF_RANGE, message);
        if (refTagId > 0) message.refTagId = (int) refTagId;
      }
      case 373 -> {
        long reason = parseIntField(frame, valueStart, valueLength, tag, message);
        if (reason >= 0) message.sessionRejectReason = (int) reason;
      }
      case 58 -> {
        int length = Math.min(valueLength, FixMessage.MAX_TEXT_LENGTH);
        frame.getBytes(valueStart, message.text, 0, length);
        message.textLength = length;
      }
      case 11 -> message.clOrdId = parseClOrdIdField(frame, valueStart, valueLength, tag, message);
      case 41 -> message.origClOrdId = parseClOrdIdField(frame, valueStart, valueLength, tag, message);
      case 55 -> {
        if (bytesEqual(frame, valueStart, valueLength, SYMBOL_AAPL)) {
          message.symbolId = FixMessage.SYMBOL_AAPL;
        } else {
          message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_UNSUPPORTED_SYMBOL);
        }
      }
      case 54 -> {
        int side = parseCharField(frame, valueStart, valueLength, tag, message);
        if (side == '1') {
          message.isBuy = true;
        } else if (side == '2') {
          message.isBuy = false;
        } else if (side >= 0) {
          message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_UNSUPPORTED_SIDE);
        }
      }
      case 60 -> message.transactTime = parseTimestampField(frame, valueStart, valueLength, tag, message);
      case 38 -> {
        long quantity = parsePositiveInt(frame, valueStart, valueLength, tag, TEXT_QUANTITY_NOT_POSITIVE, message);
        if (quantity > 0) message.quantity = (int) quantity;
      }
      case 40 -> {
        int ordType = parseCharField(frame, valueStart, valueLength, tag, message);
        if (ordType == '1') {
          message.isMarketOrder = true;
        } else if (ordType == '2') {
          message.isMarketOrder = false;
        } else if (ordType >= 0) {
          message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_UNSUPPORTED_ORD_TYPE);
        }
      }
      case 44 -> {
        long priceTicks = parsePrice(frame, valueStart, valueLength);
        if (priceTicks == INCORRECT_FORMAT) {
          message.reject(FixMessage.REJECT_INCORRECT_DATA_FORMAT, tag, TEXT_INCORRECT_FORMAT);
        } else if (priceTicks == OUT_OF_RANGE) {
          message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_VALUE_OUT_OF_RANGE);
        } else if (priceTicks == 0) {
          message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_PRICE_NOT_POSITIVE);
        } else {
          message.priceTicks = (int) priceTicks;
        }
      }
      case 59 -> {
        int timeInForce = parseCharField(frame, valueStart, valueLength, tag, message);
        if (timeInForce == FixMessage.TIME_IN_FORCE_DAY) {
          message.timeInForce = FixMessage.TIME_IN_FORCE_DAY;
        } else if (timeInForce >= 0) {
          message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_UNSUPPORTED_TIME_IN_FORCE);
        }
      }
      default -> { } // tracked framing tags (8, 9, 10) never reach here: they are always already seen
    }
  }

  private void parseMsgType(ByteBuf frame, int start, int length, FixMessage message) {
    byte type = length == 1 ? frame.getByte(start) : 0;
    long bodyTags = switch (type) {
      case FixMessage.MSG_TYPE_LOGON -> LOGON_TAGS;
      case FixMessage.MSG_TYPE_HEARTBEAT -> HEARTBEAT_TAGS;
      case FixMessage.MSG_TYPE_TEST_REQUEST -> TEST_REQUEST_TAGS;
      case FixMessage.MSG_TYPE_REJECT -> REJECT_TAGS;
      case FixMessage.MSG_TYPE_LOGOUT -> LOGOUT_TAGS;
      case FixMessage.MSG_TYPE_NEW_ORDER_SINGLE -> NEW_ORDER_SINGLE_TAGS;
      case FixMessage.MSG_TYPE_ORDER_CANCEL_REQUEST -> ORDER_CANCEL_REQUEST_TAGS;
      default -> -1;
    };

    if (bodyTags == -1) {
      message.reject(FixMessage.REJECT_INVALID_MSG_TYPE, 35, TEXT_INVALID_MSG_TYPE);
      return; // header tags are still parsed so the session can build the Reject
    }

    message.msgType = type;
    allowedTags |= bodyTags;
  }

  private void checkRequiredTags(FixMessage message) {
    long required = HEADER_TAGS | switch (message.msgType) {
      case FixMessage.MSG_TYPE_LOGON -> LOGON_REQUIRED;
      case FixMessage.MSG_TYPE_TEST_REQUEST -> TEST_REQUEST_REQUIRED;
      case FixMessage.MSG_TYPE_REJECT -> REJECT_REQUIRED;
      case FixMessage.MSG_TYPE_NEW_ORDER_SINGLE -> NEW_ORDER_SINGLE_REQUIRED;
      case FixMessage.MSG_TYPE_ORDER_CANCEL_REQUEST -> ORDER_CANCEL_REQUEST_REQUIRED;
      default -> 0L;
    };

    long missing = required & ~seenTags;
    if (missing != 0) {
      int tag = TAG_FOR_BIT[Long.numberOfTrailingZeros(missing)];
      message.reject(FixMessage.REJECT_REQUIRED_TAG_MISSING, tag, TEXT_REQUIRED_TAG_MISSING);
    }
  }

  private void checkConditionalTags(FixMessage message) {
    if (message.msgType != FixMessage.MSG_TYPE_NEW_ORDER_SINGLE || (seenTags & bit(40)) == 0) return;

    boolean hasPrice = (seenTags & bit(44)) != 0;
    if (message.isMarketOrder && hasPrice) {
      message.reject(FixMessage.REJECT_VALUE_INCORRECT, 44, TEXT_PRICE_ON_MARKET_ORDER);
    } else if (!message.isMarketOrder && !hasPrice) {
      message.reject(FixMessage.REJECT_REQUIRED_TAG_MISSING, 44, TEXT_PRICE_MISSING_ON_LIMIT_ORDER);
    }
  }

  // value parsers. each records its own reject and returns a sentinel on failure

  // returns the value, or a negative number if a reject was recorded
  private static long parseIntField(ByteBuf frame, int start, int length, int tag, FixMessage message) {
    long value = parseUnsignedInt(frame, start, length);
    if (value == INCORRECT_FORMAT) {
      message.reject(FixMessage.REJECT_INCORRECT_DATA_FORMAT, tag, TEXT_INCORRECT_FORMAT);
    } else if (value == OUT_OF_RANGE) {
      message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_VALUE_OUT_OF_RANGE);
    }
    return value;
  }

  // returns the value, or 0 or a negative number if a reject was recorded
  private static long parsePositiveInt(ByteBuf frame, int start, int length, int tag, byte[] zeroText, FixMessage message) {
    long value = parseIntField(frame, start, length, tag, message);
    if (value == 0) message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, zeroText);
    return value;
  }

  // returns the character, or -1 if the value isn't exactly one character (reject recorded)
  private static int parseCharField(ByteBuf frame, int start, int length, int tag, FixMessage message) {
    if (length != 1) {
      message.reject(FixMessage.REJECT_INCORRECT_DATA_FORMAT, tag, TEXT_INCORRECT_FORMAT);
      return -1;
    }
    return frame.getByte(start) & 0xFF;
  }

  // returns epoch milliseconds, or NOT_SET if invalid (reject recorded)
  private static long parseTimestampField(ByteBuf frame, int start, int length, int tag, FixMessage message) {
    long timestamp = parseUtcTimestamp(frame, start, length);
    if (timestamp == INVALID_TIMESTAMP) {
      message.reject(FixMessage.REJECT_INCORRECT_DATA_FORMAT, tag, TEXT_INVALID_TIMESTAMP);
      return FixMessage.NOT_SET;
    }
    return timestamp;
  }

  // RoE ClOrdID format: digits only (else 373=6), 1 to 18 of them and not 0 (else 373=5). compared as a number,
  // so leading zeros are allowed but count towards the 18. returns the ClOrdID, or NOT_SET (reject recorded)
  private static long parseClOrdIdField(ByteBuf frame, int start, int length, int tag, FixMessage message) {
    long value = 0;
    for (int i = start; i < start + length; i++) {
      byte b = frame.getByte(i);
      if (b < '0' || b > '9') {
        message.reject(FixMessage.REJECT_INCORRECT_DATA_FORMAT, tag, TEXT_INVALID_CL_ORD_ID);
        return FixMessage.NOT_SET;
      }
      if (length <= FixMessage.MAX_CL_ORD_ID_DIGITS) value = value * 10 + (b - '0'); // can't overflow: 18 digits fit
    }
    if (length > FixMessage.MAX_CL_ORD_ID_DIGITS || value == 0) {
      message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_INVALID_CL_ORD_ID);
      return FixMessage.NOT_SET;
    }
    return value;
  }

  // copies the value into destination and returns its length, or 0 if invalid (reject recorded)
  private static int parseIdentifier(ByteBuf frame, int start, int length, byte[] destination, int tag, FixMessage message) {
    if (length > FixMessage.MAX_ID_LENGTH) {
      message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_INVALID_IDENTIFIER);
      return 0;
    }
    for (int i = start; i < start + length; i++) {
      byte b = frame.getByte(i);
      if (b < 0x20 || b > 0x7E) {
        message.reject(FixMessage.REJECT_VALUE_INCORRECT, tag, TEXT_INVALID_IDENTIFIER);
        return 0;
      }
    }
    frame.getBytes(start, destination, 0, length);
    return length;
  }

  // "CLIENT1".."CLIENT100" → 1..100, anything else → COMP_ID_UNKNOWN. Leading zeros are not accepted
  private static int parseClientCompId(ByteBuf frame, int start, int length) {
    int digitsStart = start + CLIENT_PREFIX.length;
    int digits = length - CLIENT_PREFIX.length;
    if (digits < 1 || digits > 3) return FixMessage.COMP_ID_UNKNOWN;
    if (!bytesEqual(frame, start, CLIENT_PREFIX.length, CLIENT_PREFIX)) return FixMessage.COMP_ID_UNKNOWN;
    if (frame.getByte(digitsStart) == '0') return FixMessage.COMP_ID_UNKNOWN;

    long index = parseUnsignedInt(frame, digitsStart, digits);
    if (index < 1 || index > MAX_CLIENT_INDEX) return FixMessage.COMP_ID_UNKNOWN;
    return (int) index;
  }

  // digits only, no sign. Returns the value, INCORRECT_FORMAT, or OUT_OF_RANGE if above Integer.MAX_VALUE
  static long parseUnsignedInt(ByteBuf frame, int start, int length) {
    long value = 0;
    for (int i = start; i < start + length; i++) {
      byte b = frame.getByte(i);
      if (b < '0' || b > '9') return INCORRECT_FORMAT;
      if (value <= Integer.MAX_VALUE) value = value * 10 + (b - '0'); // stops growing once too big, so long can't overflow
    }
    return value > Integer.MAX_VALUE ? OUT_OF_RANGE : value;
  }

  // "<digits>.<digit><digit>" → ticks (price * 100). Returns ticks, INCORRECT_FORMAT, or OUT_OF_RANGE.
  // never goes through double, so 10.50 is exactly 1050
  static long parsePrice(ByteBuf frame, int start, int length) {
    int dot = start + length - 3;
    if (length < 4 || frame.getByte(dot) != '.') return INCORRECT_FORMAT;

    long whole = parseUnsignedInt(frame, start, dot - start);
    long fraction = parseUnsignedInt(frame, dot + 1, 2);
    if (whole == INCORRECT_FORMAT || fraction == INCORRECT_FORMAT) return INCORRECT_FORMAT;
    if (whole == OUT_OF_RANGE) return OUT_OF_RANGE;

    long ticks = whole * 100 + fraction;
    return ticks > Integer.MAX_VALUE ? OUT_OF_RANGE : ticks;
  }

  // "YYYYMMDD-HH:MM:SS" or "YYYYMMDD-HH:MM:SS.sss" → UTC epoch milliseconds, or INVALID_TIMESTAMP
  static long parseUtcTimestamp(ByteBuf frame, int start, int length) {
    if (length != 17 && length != 21) return INVALID_TIMESTAMP;
    if (frame.getByte(start + 8) != '-' || frame.getByte(start + 11) != ':' || frame.getByte(start + 14) != ':') return INVALID_TIMESTAMP;

    int year = parseDigits(frame, start, 4);
    int month = parseDigits(frame, start + 4, 2);
    int day = parseDigits(frame, start + 6, 2);
    int hour = parseDigits(frame, start + 9, 2);
    int minute = parseDigits(frame, start + 12, 2);
    int second = parseDigits(frame, start + 15, 2);
    int millis = 0;
    if (length == 21) {
      if (frame.getByte(start + 17) != '.') return INVALID_TIMESTAMP;
      millis = parseDigits(frame, start + 18, 3);
    }

    if (year < 0 || month < 1 || month > 12 || day < 1 || day > daysInMonth(year, month)) return INVALID_TIMESTAMP;
    if (hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 60 || millis < 0) return INVALID_TIMESTAMP; // 60 allows a leap second

    long days = daysFromCivil(year, month, day);
    return ((days * 24 + hour) * 60 + minute) * 60_000 + second * 1000L + millis;
  }

  // fixed number of digits → value, or -1 if any byte isn't a digit
  private static int parseDigits(ByteBuf frame, int start, int count) {
    int value = 0;
    for (int i = start; i < start + count; i++) {
      byte b = frame.getByte(i);
      if (b < '0' || b > '9') return -1;
      value = value * 10 + (b - '0');
    }
    return value;
  }

  private static int daysInMonth(int year, int month) {
    return switch (month) {
      case 2 -> (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 ? 29 : 28;
      case 4, 6, 9, 11 -> 30;
      default -> 31;
    };
  }

  // days since 1970-01-01 for a proleptic Gregorian date, without java.time objects.
  // Howard Hinnant's days_from_civil algorithm
  private static long daysFromCivil(int year, int month, int day) {
    int y = month <= 2 ? year - 1 : year;
    int era = (y >= 0 ? y : y - 399) / 400;
    int yearOfEra = y - era * 400;
    int dayOfYear = (153 * (month > 2 ? month - 3 : month + 9) + 2) / 5 + day - 1;
    int dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear;
    return era * 146097L + dayOfEra - 719468;
  }

  // up to 9 digits, no sign → tag number, or -1 if not a valid tag
  private static int parseTag(ByteBuf frame, int start, int end) {
    int length = end - start;
    if (length < 1 || length > MAX_TAG_DIGITS) return -1;
    return (int) parseUnsignedInt(frame, start, length);
  }

  private static boolean bytesEqual(ByteBuf frame, int start, int length, byte[] expected) {
    if (length != expected.length) return false;
    for (int i = 0; i < length; i++) {
      if (frame.getByte(start + i) != expected[i]) return false;
    }
    return true;
  }

  private static long bit(int tag) {
    if (tag >= BIT_FOR_TAG.length) return 0;
    int position = BIT_FOR_TAG[tag];
    return position < 0 ? 0 : 1L << position;
  }

  private static byte[] buildBitForTag() {
    int maxTag = 0;
    for (int tag : TAG_FOR_BIT) {
      maxTag = Math.max(maxTag, tag);
    }
    byte[] bitForTag = new byte[maxTag + 1];
    Arrays.fill(bitForTag, (byte) -1);
    for (int i = 0; i < TAG_FOR_BIT.length; i++) {
      bitForTag[TAG_FOR_BIT[i]] = (byte) i;
    }
    return bitForTag;
  }

  private static long bits(int... tags) {
    long mask = 0;
    for (int tag : tags) {
      mask |= bit(tag);
    }
    return mask;
  }

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }
}
