package com.quant.clob.ingress;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.util.concurrent.ScheduledFuture;

import com.quant.clob.disruptor.OutboundEvent;

/**
 * One FIX session: a per-connection state machine that applies the session rules in
 * docs/RULES_OF_ENGAGEMENT.md and passes valid orders and cancels to an OrderSink.
 *
 * Pipeline: FixFrameDecoder → FixSessionHandler. The handler parses each frame itself (it owns
 * the FixParser, the reused FixMessage and the FixEncoder) and is the only thing that writes to
 * the channel, so it is also the only owner of the outbound sequence number.
 *
 * Engine replies (step 9): at Logon the session registers in the SessionDirectory and gets a session
 * ID, which travels with every order it passes on. The OutboundDispatcher hands the engine's replies
 * back to it on this same thread (sendEngineReject, sendOrderCancelReject), so they are numbered
 * with this session's sequence numbers like every other message. They are written while the
 * connection is open, including after a deliberate Logout, and flushed in one go per batch.
 *
 *   AWAITING_LOGON ── valid Logon ──▶ ACTIVE ── deliberate logout() ──▶ LOGOUT_SENT
 *         │                             │                                   │
 *         └── anything else ──▶ CLOSED ◀┴── client Logout / any error ──────┘
 *
 * Timers: one periodic task (every TIMER_TICK_MILLIS) compares timestamps for all five timeouts
 * (logon, heartbeat, test request, test request answer, logout reply). IdleStateHandler isn't used
 * because it allocates a promise for every write once write idleness is watched.
 *
 * Times come from the event loop's ticker, so tests can drive them with EmbeddedChannel's fake
 * clock. SendingTime (52) comes from the wallClock supplied to the constructor.
 *
 * Not @Sharable: one instance per connection.
 */
final class FixSessionHandler extends ChannelInboundHandlerAdapter {

  enum State {
    AWAITING_LOGON,
    ACTIVE,
    LOGOUT_SENT, // exchange sent a deliberate Logout and is waiting for the client's reply
    CLOSED // closing or closed: inbound messages are ignored
  }

  static final long LOGON_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);
  static final long HEARTBEAT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
  static final long TEST_REQUEST_AFTER_NANOS = TimeUnit.SECONDS.toNanos(36);
  static final long TEST_REQUEST_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
  static final long LOGOUT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
  static final long TIMER_TICK_MILLIS = 100;

  // 58 texts. constants so sending them never allocates
  static final byte[] TEXT_TARGET_COMP_ID = ascii("TargetCompID must be EXCH");
  static final byte[] TEXT_LOGON_SEQ_NUM = ascii("MsgSeqNum must be 1 on Logon");
  static final byte[] TEXT_ALREADY_LOGGED_ON = ascii("CompID already has a live session");
  static final byte[] TEXT_SECOND_LOGON = ascii("Session is already logged on");
  static final byte[] TEXT_MSG_SEQ_NUM_INVALID = ascii("MsgSeqNum missing or invalid");
  static final byte[] TEXT_WRONG_SENDER_COMP_ID = ascii("SenderCompID does not match this session");
  static final byte[] TEXT_SEQ_NUM_TOO_HIGH = ascii("MsgSeqNum higher than expected, resend not supported");
  static final byte[] TEXT_SEQ_NUM_TOO_LOW = ascii("MsgSeqNum lower than expected");
  static final byte[] TEXT_TEST_REQUEST_TIMEOUT = ascii("Test Request not answered");
  static final byte[] TEXT_BEGIN_STRING = ascii("BeginString must be FIX.4.4");
  static final byte[] TEXT_LOGOUT_ACKNOWLEDGED = ascii("Logout acknowledged");
  static final byte[] TEXT_EXCHANGE_BUSY = ascii("Exchange busy");

  // 58 texts for engine replies (RoE: Engine replies)
  static final byte[] TEXT_CL_ORD_ID_NOT_INCREASING = ascii("ClOrdID must be greater than the previous one");
  static final byte[] TEXT_ORDER_BOOK_FULL = ascii("Order book full");
  static final byte[] TEXT_TOO_LATE_TO_CANCEL = ascii("Too late to cancel");
  static final byte[] TEXT_UNKNOWN_ORDER = ascii("Unknown order");
  static final byte[] TEXT_DUPLICATE_CL_ORD_ID = ascii("Duplicate ClOrdID");
  static final byte[] TEXT_DOES_NOT_MATCH_ORDER = ascii("Side, symbol or quantity does not match the order");
  static final byte[] TEXT_OTHER = ascii("Other");

  private final SessionRegistry registry;
  private final SessionDirectory directory;
  private final OrderSink orderSink;
  private final LongSupplier wallClock;

  private final FixParser parser = new FixParser();
  private final FixMessage message = new FixMessage();
  private final FixEncoder encoder = new FixEncoder();
  private final Runnable timerTask = this::onTimerTick; // created once, rescheduled forever

  private ChannelHandlerContext ctx;
  private ScheduledFuture<?> timer;

  private State state = State.AWAITING_LOGON;
  private int clientIndex = FixMessage.COMP_ID_ABSENT;
  private boolean holdsRegistrySlot;
  private long sessionId = FixMessage.NOT_SET; // set at Logon by the SessionDirectory
  private boolean engineRepliesUnflushed;
  private int expectedInboundSeqNum = 1;
  private int nextOutboundSeqNum = 1;

  private long nextTestReqId = 1;
  private long outstandingTestReqId = FixMessage.NOT_SET;

  // ticker nanoTime values
  private long connectedNanos;
  private long lastReceivedNanos;
  private long lastSentNanos;
  private long testRequestSentNanos;
  private long logoutSentNanos;

  FixSessionHandler(SessionRegistry registry, SessionDirectory directory, OrderSink orderSink, LongSupplier wallClock) {
    this.registry = registry;
    this.directory = directory;
    this.orderSink = orderSink;
    this.wallClock = wallClock;
  }

  // the handlers one connection needs, in order. used by the server bootstrap and by tests
  static void configurePipeline(ChannelPipeline pipeline, SessionRegistry registry, SessionDirectory directory,
      OrderSink orderSink, LongSupplier wallClock) {
    pipeline.addLast(new FixFrameDecoder(), new FixSessionHandler(registry, directory, orderSink, wallClock));
  }

  State state() {
    return state;
  }

  long sessionId() {
    return sessionId;
  }

  // engine replies, called by the OutboundDispatcher on this session's thread. written but not
  // flushed: the dispatcher flushes once after a whole batch. false if the connection has closed

  // session Reject (35=3) for a NewOrderSingle the engine refused: 45 = refSeqNum, 373=99, no 371
  boolean sendEngineReject(int refSeqNum, byte rejectReason) {
    if (!isOpenForEngineReplies()) return false;
    byte[] text = switch (rejectReason) {
      case OutboundEvent.REJECT_CL_ORD_ID_NOT_INCREASING -> TEXT_CL_ORD_ID_NOT_INCREASING;
      case OutboundEvent.REJECT_ORDER_BOOK_FULL -> TEXT_ORDER_BOOK_FULL;
      default -> TEXT_OTHER;
    };
    ByteBuf buffer = buffer();
    encoder.encodeReject(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(),
        refSeqNum, FixMessage.NOT_SET, FixMessage.REJECT_OTHER, text);
    write(buffer);
    return true;
  }

  // Order Cancel Reject (35=9). orderId NOT_SET writes 37=NONE
  boolean sendOrderCancelReject(int orderId, long clOrdId, long origClOrdId, byte ordStatus, int cxlRejReason) {
    if (!isOpenForEngineReplies()) return false;
    byte[] text = switch (cxlRejReason) {
      case FixEncoder.CXL_REJ_REASON_TOO_LATE_TO_CANCEL -> TEXT_TOO_LATE_TO_CANCEL;
      case FixEncoder.CXL_REJ_REASON_UNKNOWN_ORDER -> TEXT_UNKNOWN_ORDER;
      case FixEncoder.CXL_REJ_REASON_DUPLICATE_CL_ORD_ID -> TEXT_DUPLICATE_CL_ORD_ID;
      case FixEncoder.CXL_REJ_REASON_OTHER -> TEXT_DOES_NOT_MATCH_ORDER;
      default -> TEXT_OTHER;
    };
    ByteBuf buffer = buffer();
    encoder.encodeOrderCancelReject(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(),
        orderId, clOrdId, origClOrdId, ordStatus, cxlRejReason, text);
    write(buffer);
    return true;
  }

  void flushEngineReplies() {
    if (engineRepliesUnflushed) {
      engineRepliesUnflushed = false;
      ctx.flush();
    }
  }

  // RoE: engine replies are sent while the connection is open, including after a deliberate Logout
  private boolean isOpenForEngineReplies() {
    return (state == State.ACTIVE || state == State.LOGOUT_SENT) && ctx.channel().isActive();
  }

  // deliberate logout, e.g. exchange shutdown. safe to call from any thread
  void logout(byte[] text) {
    if (ctx == null) return;
    if (!ctx.executor().inEventLoop()) {
      ctx.executor().execute(() -> logout(text));
      return;
    }
    if (state == State.ACTIVE) {
      ByteBuf buffer = buffer();
      encoder.encodeLogout(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(), text);
      send(buffer);
      state = State.LOGOUT_SENT;
      logoutSentNanos = now();
    } else if (state == State.AWAITING_LOGON) {
      closeSilently();
    }
  }

  // connection lifecycle

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) {
    this.ctx = ctx;
    if (ctx.channel().isActive()) start();
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) {
    start();
    ctx.fireChannelActive();
  }

  private void start() {
    if (timer != null) return;
    connectedNanos = now();
    timer = ctx.executor().scheduleWithFixedDelay(timerTask, TIMER_TICK_MILLIS, TIMER_TICK_MILLIS, TimeUnit.MILLISECONDS);
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) {
    state = State.CLOSED;
    if (timer != null) timer.cancel(false);
    if (holdsRegistrySlot) {
      registry.release(clientIndex);
      directory.unregister(clientIndex, this);
      holdsRegistrySlot = false;
    }
    ctx.fireChannelInactive();
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    // a bug in one session must not affect the others: drop this connection
    closeSilently();
  }

  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
    if (event == FixFrameDecoder.FrameEvent.BEGIN_STRING_MISMATCH) {
      if (state == State.ACTIVE) {
        logoutAndClose(TEXT_BEGIN_STRING);
      } else {
        closeSilently(); // before Logon the client's CompID isn't known
      }
      return;
    }
    ctx.fireUserEventTriggered(event);
  }

  // inbound messages

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) {
    if (!(msg instanceof ByteBuf frame)) {
      ctx.fireChannelRead(msg);
      return;
    }
    try {
      if (state == State.CLOSED) return;
      parser.parse(frame, message);
      lastReceivedNanos = now();
      switch (state) {
        case AWAITING_LOGON -> onMessageAwaitingLogon();
        case ACTIVE -> onMessageActive();
        case LOGOUT_SENT -> onMessageLogoutSent();
        default -> { }
      }
    } finally {
      frame.release();
    }
  }

  private void onMessageAwaitingLogon() {
    if (message.msgType != FixMessage.MSG_TYPE_LOGON) {
      closeSilently();
      return;
    }
    if (message.senderClientIndex < 1) {
      closeSilently(); // 49 missing or not a client CompID: no one to address a Logout to
      return;
    }

    clientIndex = message.senderClientIndex;
    if (!message.isValid()) {
      logoutAndClose(message.rejectText);
    } else if (!message.targetIsExchange) {
      logoutAndClose(TEXT_TARGET_COMP_ID);
    } else if (message.msgSeqNum != 1) {
      logoutAndClose(TEXT_LOGON_SEQ_NUM);
    } else if (!registry.tryAcquire(clientIndex)) {
      logoutAndClose(TEXT_ALREADY_LOGGED_ON); // the existing session keeps the slot
    } else {
      holdsRegistrySlot = true;
      sessionId = directory.register(clientIndex, this);
      expectedInboundSeqNum = 2;
      ByteBuf buffer = buffer();
      encoder.encodeLogon(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong());
      send(buffer);
      state = State.ACTIVE;
    }
  }

  private void onMessageActive() {
    // 1. sequence number must be usable before anything can be answered
    if (message.msgSeqNum == FixMessage.NOT_SET) {
      logoutAndClose(TEXT_MSG_SEQ_NUM_INVALID);
      return;
    }

    // 2. CompIDs that are present but wrong. absent ones are parse errors and become a Reject below
    if (message.senderClientIndex != FixMessage.COMP_ID_ABSENT && message.senderClientIndex != clientIndex) {
      logoutAndClose(TEXT_WRONG_SENDER_COMP_ID);
      return;
    }
    if (message.targetCompIdPresent && !message.targetIsExchange) {
      logoutAndClose(TEXT_TARGET_COMP_ID);
      return;
    }

    // 3. sequence number. a message that is rejected below still counts
    if (message.msgSeqNum > expectedInboundSeqNum) {
      logoutAndClose(TEXT_SEQ_NUM_TOO_HIGH);
      return;
    }
    if (message.msgSeqNum < expectedInboundSeqNum) {
      logoutAndClose(TEXT_SEQ_NUM_TOO_LOW);
      return;
    }
    expectedInboundSeqNum++;

    // a second Logon is a session error whatever its content
    if (message.msgType == FixMessage.MSG_TYPE_LOGON) {
      logoutAndClose(TEXT_SECOND_LOGON);
      return;
    }

    // 4. content
    if (!message.isValid()) {
      ByteBuf buffer = buffer();
      encoder.encodeReject(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(),
          message.msgSeqNum, message.rejectTag, message.rejectReason, message.rejectText);
      send(buffer);
      return;
    }

    // 5. act on the message
    switch (message.msgType) {
      case FixMessage.MSG_TYPE_HEARTBEAT -> {
        if (answersOutstandingTestRequest()) outstandingTestReqId = FixMessage.NOT_SET;
      }
      case FixMessage.MSG_TYPE_TEST_REQUEST -> {
        ByteBuf buffer = buffer();
        encoder.encodeHeartbeat(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(), message.testReqId, message.testReqIdLength);
        send(buffer);
      }
      case FixMessage.MSG_TYPE_REJECT -> { } // logged only, no reply
      case FixMessage.MSG_TYPE_LOGOUT -> logoutAndClose(TEXT_LOGOUT_ACKNOWLEDGED);
      case FixMessage.MSG_TYPE_NEW_ORDER_SINGLE -> {
        if (!orderSink.onNewOrderSingle(clientIndex, sessionId, message)) rejectExchangeBusy();
      }
      case FixMessage.MSG_TYPE_ORDER_CANCEL_REQUEST -> {
        if (!orderSink.onOrderCancelRequest(clientIndex, sessionId, message)) rejectExchangeBusy();
      }
      default -> { }
    }
  }

  // RoE Exchange busy: 373=99 with no 371. the session stays up, and the message has already counted for sequencing
  private void rejectExchangeBusy() {
    ByteBuf buffer = buffer();
    encoder.encodeReject(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(),
        message.msgSeqNum, FixMessage.NOT_SET, FixMessage.REJECT_OTHER, TEXT_EXCHANGE_BUSY);
    send(buffer);
  }

  // after a deliberate Logout only the client's Logout matters. orders and cancels are not passed on
  private void onMessageLogoutSent() {
    if (message.msgType == FixMessage.MSG_TYPE_LOGOUT) {
      closeSilently();
    }
  }

  // the parser stores the echoed 112 as bytes, the exchange's TestReqIDs are numbers
  private boolean answersOutstandingTestRequest() {
    if (outstandingTestReqId == FixMessage.NOT_SET) return false;
    int length = message.testReqIdLength;
    if (length == 0 || length > 18) return false; // 18 digits always fit in a long
    long value = 0;
    for (int i = 0; i < length; i++) {
      byte b = message.testReqId[i];
      if (b < '0' || b > '9') return false;
      value = value * 10 + (b - '0');
    }
    return value == outstandingTestReqId;
  }

  // timers

  private void onTimerTick() {
    long now = now();
    switch (state) {
      case AWAITING_LOGON -> {
        if (now - connectedNanos >= LOGON_TIMEOUT_NANOS) closeSilently();
      }
      case ACTIVE -> {
        if (outstandingTestReqId != FixMessage.NOT_SET) {
          if (now - testRequestSentNanos >= TEST_REQUEST_TIMEOUT_NANOS) {
            logoutAndClose(TEXT_TEST_REQUEST_TIMEOUT);
            return;
          }
        } else if (now - lastReceivedNanos >= TEST_REQUEST_AFTER_NANOS) {
          outstandingTestReqId = nextTestReqId++;
          testRequestSentNanos = now;
          ByteBuf buffer = buffer();
          encoder.encodeTestRequest(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(), outstandingTestReqId);
          send(buffer);
        }
        if (now - lastSentNanos >= HEARTBEAT_INTERVAL_NANOS) {
          ByteBuf buffer = buffer();
          encoder.encodeHeartbeat(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(), null, 0);
          send(buffer);
        }
      }
      case LOGOUT_SENT -> {
        if (now - logoutSentNanos >= LOGOUT_TIMEOUT_NANOS) closeSilently();
      }
      default -> { }
    }
  }

  // writing and closing

  private ByteBuf buffer() {
    return ctx.alloc().buffer(FixEncoder.MAX_ENCODED_LENGTH);
  }

  // void promise: no promise object is created for writes nobody waits on
  private void send(ByteBuf buffer) {
    lastSentNanos = now();
    ctx.writeAndFlush(buffer, ctx.voidPromise());
  }

  // like send, but left for flushEngineReplies to flush
  private void write(ByteBuf buffer) {
    lastSentNanos = now();
    ctx.write(buffer, ctx.voidPromise());
    engineRepliesUnflushed = true;
  }

  // error Logout: close as soon as it has been sent, without waiting for a reply
  private void logoutAndClose(byte[] text) {
    ByteBuf buffer = buffer();
    encoder.encodeLogout(buffer, clientIndex, nextOutboundSeqNum++, wallClock.getAsLong(), text);
    state = State.CLOSED;
    lastSentNanos = now();
    ctx.writeAndFlush(buffer).addListener(ChannelFutureListener.CLOSE);
  }

  private void closeSilently() {
    state = State.CLOSED;
    ctx.close();
  }

  private long now() {
    return ctx.executor().ticker().nanoTime();
  }

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }
}
