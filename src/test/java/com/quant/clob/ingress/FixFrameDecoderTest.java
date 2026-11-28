package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;

final class FixFrameDecoderTest {

  // messages from the FIX 4.4 examples, | is replaced with SOH before sending
  private static final String LOGON = "8=FIX.4.4|9=66|35=A|49=CLIENT1|56=EXCH|34=1|52=20261128-09:30:00.000|98=0|108=30|10=012|";
  private static final String NEW_ORDER = "8=FIX.4.4|9=126|35=D|49=CLIENT1|56=EXCH|34=2|52=20261128-09:30:01.000|11=ORD1|55=ACME|54=1|60=20261128-09:30:01.000|38=100|40=2|44=10.50|59=0|10=187|";
  private static final String CANCEL = "8=FIX.4.4|9=115|35=F|49=CLIENT1|56=EXCH|34=3|52=20261128-09:30:06.000|41=ORD1|11=ORD2|55=ACME|54=1|60=20261128-09:30:06.000|38=100|10=054|";
  private static final String HEARTBEAT = "8=FIX.4.4|9=54|35=0|49=CLIENT1|56=EXCH|34=4|52=20261128-09:30:30.000|10=229|";
  private static final String EXECUTION_REPORT_NEW = "8=FIX.4.4|9=138|35=8|49=EXCH|56=CLIENT1|34=2|52=20261128-09:30:01.002|37=1001|11=ORD1|17=E1|150=0|39=0|55=ACME|54=1|38=100|40=2|44=10.50|151=100|14=0|6=0|10=083|";
  private static final String EXECUTION_REPORT_FILL = "8=FIX.4.4|9=143|35=8|49=EXCH|56=CLIENT1|34=3|52=20261128-09:30:05.000|37=1001|11=ORD1|17=E2|150=F|39=1|55=ACME|54=1|38=100|32=40|31=10.50|151=60|14=40|6=10.50|10=102|";
  private static final String EXECUTION_REPORT_CANCEL = "8=FIX.4.4|9=135|35=8|49=EXCH|56=CLIENT1|34=4|52=20261128-09:30:06.001|37=1001|11=ORD2|41=ORD1|17=E3|150=4|39=4|55=ACME|54=1|38=100|151=0|14=40|6=10.50|10=067|";

  private FixFrameDecoder decoder;
  private EventRecorder eventRecorder;
  private EmbeddedChannel channel;

  @BeforeEach
  void setup() {
    decoder = new FixFrameDecoder();
    eventRecorder = new EventRecorder();
    channel = new EmbeddedChannel(decoder, eventRecorder);
  }

  // test helpers

  private static byte[] fix(String message) {
    return message.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
  }

  // builds a message with a correct BodyLength and CheckSum around the given body
  private static String build(String beginString, String body) {
    String header = "8=" + beginString + "|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : fix(header + body)) {
      checksum += b & 0xFF;
    }
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  private void write(byte[] bytes) {
    channel.writeInbound(Unpooled.wrappedBuffer(bytes));
  }

  private void write(String message) {
    write(fix(message));
  }

  // reads one frame, checks it, then releases it
  private void assertNextFrame(String expected) {
    ByteBuf frame = channel.readInbound();
    assertEquals(new String(fix(expected), StandardCharsets.US_ASCII), frame == null ? null : frame.toString(StandardCharsets.US_ASCII));
    frame.release();
  }

  private void assertNoFrame() {
    Object frame = channel.readInbound();
    assertEquals(null, frame);
  }

  private static final class EventRecorder extends ChannelInboundHandlerAdapter {
    final List<Object> events = new ArrayList<>();

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
      events.add(event);
    }
  }

  // build helper must agree with the hand checked examples, otherwise the tests below prove nothing
  @Test
  void build_MatchesKnownMessages_Success() {
    assertEquals(LOGON, build("FIX.4.4", "35=A|49=CLIENT1|56=EXCH|34=1|52=20261128-09:30:00.000|98=0|108=30|"));
    assertEquals(HEARTBEAT, build("FIX.4.4", "35=0|49=CLIENT1|56=EXCH|34=4|52=20261128-09:30:30.000|"));
  }

  @Test
  void decode_SingleMessage_Success() {
    write(LOGON);
    assertNextFrame(LOGON);
    assertNoFrame();
  }

  @Test
  void decode_AllExampleMessages_Success() {
    String[] messages = {LOGON, NEW_ORDER, CANCEL, HEARTBEAT, EXECUTION_REPORT_NEW, EXECUTION_REPORT_FILL, EXECUTION_REPORT_CANCEL};
    for (String message : messages) {
      write(message);
      assertNextFrame(message);
    }
    assertNoFrame();
    assertEquals(0, decoder.resyncCount());
  }

  @Test
  void decode_MultipleMessagesInOneWrite_Success() {
    write(LOGON + NEW_ORDER + HEARTBEAT);
    assertNextFrame(LOGON);
    assertNextFrame(NEW_ORDER);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  // splits the message into two writes at every possible position
  @Test
  void decode_SplitAtEveryPosition_Success() {
    byte[] bytes = fix(NEW_ORDER);
    for (int split = 1; split < bytes.length; split++) {
      setup();
      byte[] first = new byte[split];
      byte[] second = new byte[bytes.length - split];
      System.arraycopy(bytes, 0, first, 0, split);
      System.arraycopy(bytes, split, second, 0, second.length);
      write(first);
      assertNoFrame();
      write(second);
      assertNextFrame(NEW_ORDER);
      assertNoFrame();
    }
  }

  @Test
  void decode_OneByteAtATime_Success() {
    byte[] bytes = fix(LOGON + HEARTBEAT);
    int logonLength = fix(LOGON).length;
    for (int i = 0; i < bytes.length; i++) {
      write(new byte[] {bytes[i]});
      if (i == logonLength - 1) {
        assertNextFrame(LOGON);
      } else if (i == bytes.length - 1) {
        assertNextFrame(HEARTBEAT);
      } else {
        assertNoFrame();
      }
    }
  }

  @Test
  void decode_WrongChecksum_Dropped() {
    write(LOGON.replace("10=012", "10=013") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
    assertEquals(1, decoder.resyncCount());
  }

  @Test
  void decode_ChecksumNotThreeDigits_Dropped() {
    write(LOGON.replace("10=012", "10=12") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  @Test
  void decode_BodyLengthTooShort_Dropped() {
    write(LOGON.replace("9=66", "9=60") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  @Test
  void decode_BodyLengthTooLong_Dropped() {
    write(LOGON.replace("9=66", "9=70") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  @Test
  void decode_BodyLengthNotANumber_Dropped() {
    write(LOGON.replace("9=66", "9=6x") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  @Test
  void decode_BodyLengthEmpty_Dropped() {
    write(LOGON.replace("9=66", "9=") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  // a huge BodyLength must be rejected straight away rather than waiting for that many bytes
  @Test
  void decode_BodyLengthAboveMaximum_Dropped() {
    write(LOGON.replace("9=66", "9=99999") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  @Test
  void decode_BodyLengthMissing_Dropped() {
    write(LOGON.replace("9=66|", "") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  // correct BodyLength and CheckSum, but 35 is not the first body field
  @Test
  void decode_MsgTypeNotThirdField_Dropped() {
    write(build("FIX.4.4", "49=CLIENT1|35=0|56=EXCH|34=4|52=20261128-09:30:30.000|") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  @Test
  void decode_GarbageBeforeMessage_Success() {
    write("hello world" + LOGON);
    assertNextFrame(LOGON);
    assertNoFrame();
    assertEquals(0, eventRecorder.events.size());
  }

  @Test
  void decode_GarbageBetweenMessages_Success() {
    write(LOGON + "garbage" + HEARTBEAT);
    assertNextFrame(LOGON);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  // garbage that ends with the first bytes of a real message, the rest arriving in a later read
  @Test
  void decode_PrefixSplitAfterGarbage_Success() {
    byte[] garbage = fix("junk");
    byte[] logon = fix(LOGON);
    byte[] first = new byte[garbage.length + 5];
    System.arraycopy(garbage, 0, first, 0, garbage.length);
    System.arraycopy(logon, 0, first, garbage.length, 5);
    byte[] second = new byte[logon.length - 5];
    System.arraycopy(logon, 5, second, 0, second.length);
    write(first);
    assertNoFrame();
    write(second);
    assertNextFrame(LOGON);
    assertNoFrame();
  }

  // a garbled message whose body contains a valid looking prefix must not hide the next real message
  @Test
  void decode_PrefixInsideGarbledMessage_Success() {
    write("8=FIX.4.4|9=10|8=FIX.4.4|" + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
  }

  @Test
  void decode_BeginStringMismatch_EventFired() {
    write(build("FIX.4.2", "35=A|49=CLIENT1|56=EXCH|34=1|52=20261128-09:30:00.000|98=0|108=30|"));
    assertNoFrame();
    assertEquals(List.of(FixFrameDecoder.FrameEvent.BEGIN_STRING_MISMATCH), eventRecorder.events);
  }

  // once the BeginString is wrong the connection is being closed, so even valid messages are discarded
  @Test
  void decode_BeginStringMismatch_DiscardsLaterInput() {
    write(build("FIX.4.2", "35=0|49=CLIENT1|56=EXCH|34=1|52=20261128-09:30:00.000|"));
    write(LOGON);
    assertNoFrame();
    assertEquals(1, eventRecorder.events.size());
  }

  @Test
  void decode_BeginStringMismatchAfterValidMessage_EventFired() {
    write(LOGON + build("FIX.4.2", "35=0|49=CLIENT1|56=EXCH|34=2|52=20261128-09:30:00.000|"));
    assertNextFrame(LOGON);
    assertNoFrame();
    assertEquals(List.of(FixFrameDecoder.FrameEvent.BEGIN_STRING_MISMATCH), eventRecorder.events);
  }

  // a FIX.4.2 message found while resyncing is not at a message boundary, so it is skipped like other garbage
  @Test
  void decode_BeginStringMismatchAfterGarbage_Skipped() {
    write("junk" + build("FIX.4.2", "35=0|49=CLIENT1|56=EXCH|34=1|52=20261128-09:30:00.000|") + HEARTBEAT);
    assertNextFrame(HEARTBEAT);
    assertNoFrame();
    assertEquals(0, eventRecorder.events.size());
  }

  @Test
  void decode_ReleasesInputAfterFrameReleased_Success() {
    ByteBuf input = Unpooled.wrappedBuffer(fix(LOGON));
    channel.writeInbound(input);
    assertNextFrame(LOGON);
    assertEquals(0, input.refCnt());
  }

  @Test
  void decode_ReleasesDroppedInput_Success() {
    ByteBuf input = Unpooled.wrappedBuffer(fix("garbage that is never a message"));
    channel.writeInbound(input);
    assertNoFrame();
    assertEquals(0, input.refCnt());
  }
}
