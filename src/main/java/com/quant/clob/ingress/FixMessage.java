package com.quant.clob.ingress;

import java.nio.charset.StandardCharsets;

/**
 * One parsed inbound FIX message.
 *
 * Reused: each connection owns one instance and the parser overwrites it for every frame
 * (calling reset() first), so nothing is allocated per message. Anything that must outlive the
 * current frame (e.g. fields copied into a Disruptor event) has to be copied out before the next
 * frame is parsed.
 *
 * Only the fields belonging to msgType are meaningful. Optional fields that were absent hold
 * NOT_SET (ints and longs) or a length of 0 (byte arrays).
 *
 * Validation result: if rejectReason is not NONE the message failed validation and
 * rejectReason / rejectTag / rejectText describe the first problem found. Header fields are still
 * filled in where possible, so the session handler can run its CompID and sequence number checks
 * first and build the Reject with 45 = msgSeqNum.
 */
final class FixMessage {

    static final int NOT_SET = -1;
    static final int NONE = -1;

    static final int MAX_ID_LENGTH = 20; // tags 11, 41, 112
    static final int MAX_TEXT_LENGTH = 128; // tag 58, longer inbound text is truncated

    // msgType values. 35 values that are unsupported (including ones longer than one character) become MSG_TYPE_UNSUPPORTED
    static final byte MSG_TYPE_UNSUPPORTED = 0;
    static final byte MSG_TYPE_HEARTBEAT = '0';
    static final byte MSG_TYPE_TEST_REQUEST = '1';
    static final byte MSG_TYPE_REJECT = '3';
    static final byte MSG_TYPE_LOGOUT = '5';
    static final byte MSG_TYPE_LOGON = 'A';
    static final byte MSG_TYPE_NEW_ORDER_SINGLE = 'D';
    static final byte MSG_TYPE_ORDER_CANCEL_REQUEST = 'F';

    // senderClientIndex values other than 1..100 (CLIENT1..CLIENT100)
    static final int COMP_ID_ABSENT = NOT_SET;
    static final int COMP_ID_UNKNOWN = 0;

    // symbolId values
    static final int SYMBOL_AAPL = 0;

    // timeInForce values
    static final byte TIME_IN_FORCE_DAY = '0';

    // 373 SessionRejectReason values used by the exchange
    static final int REJECT_INVALID_TAG_NUMBER = 0;
    static final int REJECT_REQUIRED_TAG_MISSING = 1;
    static final int REJECT_TAG_WITHOUT_VALUE = 4;
    static final int REJECT_VALUE_INCORRECT = 5;
    static final int REJECT_INCORRECT_DATA_FORMAT = 6;
    static final int REJECT_INVALID_MSG_TYPE = 11;
    static final int REJECT_TAG_APPEARS_MORE_THAN_ONCE = 13;
    static final int REJECT_OTHER = 99;

    // header
    byte msgType;
    int msgSeqNum; // 34, NOT_SET if absent: session must Logout rather than Reject
    int senderClientIndex; // 49, 1..100 for CLIENT1..CLIENT100, COMP_ID_UNKNOWN if not a client CompID, COMP_ID_ABSENT if missing
    boolean targetCompIdPresent; // 56
    boolean targetIsExchange; // 56 == EXCH
    long sendingTime; // 52, UTC milliseconds since the epoch

    // A - Logon
    int encryptMethod; // 98
    int heartBtInt; // 108
    boolean resetSeqNumFlag; // 141

    // 0 - Heartbeat (optional) and 1 - Test Request (required)
    final byte[] testReqId = new byte[MAX_ID_LENGTH]; // 112
    int testReqIdLength;

    // 3 - Reject (inbound from a client, logged only)
    int refSeqNum; // 45
    int refTagId; // 371
    int sessionRejectReason; // 373

    // 3 - Reject and 5 - Logout
    final byte[] text = new byte[MAX_TEXT_LENGTH]; // 58, truncated to MAX_TEXT_LENGTH
    int textLength;

    // D - NewOrderSingle and F - Order Cancel Request
    final byte[] clOrdId = new byte[MAX_ID_LENGTH]; // 11
    int clOrdIdLength;
    int symbolId; // 55
    boolean isBuy; // 54
    long transactTime; // 60, UTC milliseconds since the epoch
    int quantity; // 38

    // D - NewOrderSingle only
    boolean isMarketOrder; // 40
    int priceTicks; // 44, price * 100, NOT_SET for market orders
    byte timeInForce; // 59, TIME_IN_FORCE_DAY when absent

    // F - Order Cancel Request only
    final byte[] origClOrdId = new byte[MAX_ID_LENGTH]; // 41
    int origClOrdIdLength;

    // validation result
    int rejectReason; // 373 value to send, NONE if the message is valid
    int rejectTag; // 371 value to send, NOT_SET if no single tag is at fault
    byte[] rejectText; // 58 value to send, always a static final constant so nothing is allocated

    FixMessage() {
        reset();
    }

    // called by the parser before every frame. byte arrays are not cleared, their lengths are
    void reset() {
        msgType = MSG_TYPE_UNSUPPORTED;
        msgSeqNum = NOT_SET;
        senderClientIndex = COMP_ID_ABSENT;
        targetCompIdPresent = false;
        targetIsExchange = false;
        sendingTime = NOT_SET;

        encryptMethod = NOT_SET;
        heartBtInt = NOT_SET;
        resetSeqNumFlag = false;

        testReqIdLength = 0;

        refSeqNum = NOT_SET;
        refTagId = NOT_SET;
        sessionRejectReason = NOT_SET;

        textLength = 0;

        clOrdIdLength = 0;
        symbolId = NOT_SET;
        isBuy = false;
        transactTime = NOT_SET;
        quantity = NOT_SET;

        isMarketOrder = false;
        priceTicks = NOT_SET;
        timeInForce = TIME_IN_FORCE_DAY;

        origClOrdIdLength = 0;

        rejectReason = NONE;
        rejectTag = NOT_SET;
        rejectText = null;
    }

    boolean isValid() {
        return rejectReason == NONE;
    }

    // records a validation failure. only the first one is kept, as the RoE requires
    void reject(int reason, int tag, byte[] text) {
        if (rejectReason != NONE) return;
        rejectReason = reason;
        rejectTag = tag;
        rejectText = text;
    }

    // for debugging and test failure messages only: allocates
    @Override
    public String toString() {
        StringBuilder output = new StringBuilder("FixMessage{");
        output.append("msgType=").append(msgType == MSG_TYPE_UNSUPPORTED ? "unsupported" : String.valueOf((char) msgType));
        output.append(", msgSeqNum=").append(msgSeqNum);
        output.append(", senderClientIndex=").append(senderClientIndex);
        output.append(", targetIsExchange=").append(targetIsExchange);
        output.append(", sendingTime=").append(sendingTime);
        switch (msgType) {
            case MSG_TYPE_LOGON -> output.append(", encryptMethod=").append(encryptMethod)
                .append(", heartBtInt=").append(heartBtInt)
                .append(", resetSeqNumFlag=").append(resetSeqNumFlag);
            case MSG_TYPE_HEARTBEAT, MSG_TYPE_TEST_REQUEST -> output.append(", testReqId=").append(ascii(testReqId, testReqIdLength));
            case MSG_TYPE_REJECT -> output.append(", refSeqNum=").append(refSeqNum)
                .append(", refTagId=").append(refTagId)
                .append(", sessionRejectReason=").append(sessionRejectReason)
                .append(", text=").append(ascii(text, textLength));
            case MSG_TYPE_LOGOUT -> output.append(", text=").append(ascii(text, textLength));
            case MSG_TYPE_NEW_ORDER_SINGLE -> output.append(", clOrdId=").append(ascii(clOrdId, clOrdIdLength))
                .append(", symbolId=").append(symbolId)
                .append(", isBuy=").append(isBuy)
                .append(", transactTime=").append(transactTime)
                .append(", quantity=").append(quantity)
                .append(", isMarketOrder=").append(isMarketOrder)
                .append(", priceTicks=").append(priceTicks)
                .append(", timeInForce=").append((char) timeInForce);
            case MSG_TYPE_ORDER_CANCEL_REQUEST -> output.append(", origClOrdId=").append(ascii(origClOrdId, origClOrdIdLength))
                .append(", clOrdId=").append(ascii(clOrdId, clOrdIdLength))
                .append(", symbolId=").append(symbolId)
                .append(", isBuy=").append(isBuy)
                .append(", transactTime=").append(transactTime)
                .append(", quantity=").append(quantity);
            default -> { }
        }
        if (!isValid()) {
            output.append(", rejectReason=").append(rejectReason)
                .append(", rejectTag=").append(rejectTag)
                .append(", rejectText=").append(rejectText == null ? "null" : new String(rejectText, StandardCharsets.US_ASCII));
        }
        return output.append('}').toString();
    }

    private static String ascii(byte[] bytes, int length) {
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
    }
}
