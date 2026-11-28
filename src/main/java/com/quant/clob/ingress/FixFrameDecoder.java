package com.quant.clob.ingress;

import java.nio.charset.StandardCharsets;
import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.ByteProcessor;

/**
 * Splits the inbound TCP byte stream into whole FIX 4.4 messages.
 *
 * Only looks at tags 8, 9, 35 (position only) and 10. Each emitted frame is a retained slice
 * covering one complete message from "8=" up to and including the SOH after the checksum.
 * The next handler owns the slice and must release it.
 *
 * Garbled messages are dropped silently and the decoder resyncs on the next "8=FIX.4.4|".
 * A message at a message boundary that starts with "8=" but has a different BeginString fires
 * FrameEvent.BEGIN_STRING_MISMATCH and all further input is discarded, so the session handler can
 * send a Logout and close the connection.
 *
 * Holds per-connection state, so one instance per channel. Not @Sharable.
 */
final class FixFrameDecoder extends ByteToMessageDecoder {

  enum FrameEvent {
    BEGIN_STRING_MISMATCH
  }

  private static final byte SOH = 0x01;
  private static final byte[] PREFIX = "8=FIX.4.4\u0001".getBytes(StandardCharsets.US_ASCII);
  private static final int MAX_BODY_LENGTH = 4096;
  private static final int MAX_BODY_LENGTH_DIGITS = Integer.toString(MAX_BODY_LENGTH).length();
  private static final int MIN_BODY_LENGTH = 5; // smallest possible body is "35=X|"
  private static final int TRAILER_LENGTH = 7; // "10=nnn|"

  // return codes from parseBodyLength, valid body lengths are always >= 0
  private static final int NEED_MORE_BYTES = -1;
  private static final int GARBLED = -2;

  private final ChecksumProcessor checksumProcessor = new ChecksumProcessor();

  // true at the start of the stream and straight after a valid frame, false after a resync
  private boolean atMessageBoundary = true;
  private boolean discardAllInput = false;
  // length of "8=FIX.4.4|9=<digits>|", written by parseBodyLength so no object is needed to return two values
  private int headerLength;
  private long resyncCount;

  @Override
  protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
    if (discardAllInput) {
      in.skipBytes(in.readableBytes());
      return;
    }

    while (true) {
      int start = in.readerIndex();
      if (in.readableBytes() < PREFIX.length) return; // wait

      if (!prefixMatches(in, start, PREFIX.length)) {
        if (atMessageBoundary && in.getByte(start) == '8' && in.getByte(start + 1) == '=') {
          discardAllInput = true;
          in.skipBytes(in.readableBytes());
          ctx.fireUserEventTriggered(FrameEvent.BEGIN_STRING_MISMATCH);
          return;
        }
        dropAndResync(in, start);
        continue;
      }

      int bodyLength = parseBodyLength(in, start);
      if (bodyLength == NEED_MORE_BYTES) return; // wait
      if (bodyLength == GARBLED) {
        dropAndResync(in, start);
        continue;
      }

      int frameLength = headerLength + bodyLength + TRAILER_LENGTH;
      if (in.readableBytes() < frameLength) return; // wait

      int checksumIndex = start + headerLength + bodyLength; // index of the "1" in "10="
      if (!bodyStartsWithMsgType(in, start + headerLength) || !trailerValid(in, start, checksumIndex)) {
        dropAndResync(in, start);
        continue;
      }

      out.add(in.retainedSlice(start, frameLength));
      in.skipBytes(frameLength);
      atMessageBoundary = true;
      return; // ByteToMessageDecoder calls decode again while bytes remain
    }
  }

  // number of times bytes were skipped to resync after a garbled message, for monitoring
  long resyncCount() {
    return resyncCount;
  }

  // parses "9=<digits>|" straight after the prefix
  // returns the body length, NEED_MORE_BYTES or GARBLED, and sets headerLength on success
  private int parseBodyLength(ByteBuf in, int start) {
    int end = in.writerIndex();
    int position = start + PREFIX.length;
    if (end - position < 2) return NEED_MORE_BYTES;
    if (in.getByte(position) != '9' || in.getByte(position + 1) != '=') return GARBLED;
    position += 2;

    int bodyLength = 0;
    int digits = 0;
    while (true) {
      if (position >= end) return NEED_MORE_BYTES;
      byte b = in.getByte(position);
      if (b == SOH) break;
      if (b < '0' || b > '9' || ++digits > MAX_BODY_LENGTH_DIGITS) return GARBLED;
      bodyLength = bodyLength * 10 + (b - '0');
      position++;
    }

    if (digits == 0 || bodyLength < MIN_BODY_LENGTH || bodyLength > MAX_BODY_LENGTH) return GARBLED;
    headerLength = position + 1 - start;
    return bodyLength;
  }

  // the RoE requires 35 to be the third field, i.e. the first field of the body
  private static boolean bodyStartsWithMsgType(ByteBuf in, int bodyStart) {
    return in.getByte(bodyStart) == '3' && in.getByte(bodyStart + 1) == '5' && in.getByte(bodyStart + 2) == '=';
  }

  // checks "|10=nnn|" sits exactly where BodyLength says and that nnn matches the computed checksum
  private boolean trailerValid(ByteBuf in, int start, int checksumIndex) {
    if (in.getByte(checksumIndex - 1) != SOH) return false; // last body field must be terminated
    if (in.getByte(checksumIndex) != '1' || in.getByte(checksumIndex + 1) != '0' || in.getByte(checksumIndex + 2) != '=') return false;

    int expectedChecksum = 0;
    for (int i = checksumIndex + 3; i < checksumIndex + 6; i++) {
      byte b = in.getByte(i);
      if (b < '0' || b > '9') return false;
      expectedChecksum = expectedChecksum * 10 + (b - '0');
    }
    if (in.getByte(checksumIndex + 6) != SOH) return false;

    checksumProcessor.sum = 0;
    in.forEachByte(start, checksumIndex - start, checksumProcessor);
    return (checksumProcessor.sum & 0xFF) == expectedChecksum;
  }

  // drops the garbled bytes and moves readerIndex to the next possible message start.
  // the search starts one byte after the failed start so the decoder always makes progress.
  // a candidate near the end of the buffer only needs to match as many prefix bytes as have arrived,
  // so a prefix split across two reads is kept rather than thrown away.
  private void dropAndResync(ByteBuf in, int start) {
    resyncCount++;
    atMessageBoundary = false;

    int end = in.writerIndex();
    int position = start + 1;
    while (position < end) {
      int candidate = in.indexOf(position, end, PREFIX[0]);
      if (candidate < 0) break;
      if (prefixMatches(in, candidate, Math.min(PREFIX.length, end - candidate))) {
        in.readerIndex(candidate);
        return;
      }
      position = candidate + 1;
    }

    in.readerIndex(end); // nothing left that could start a message
  }

  private static boolean prefixMatches(ByteBuf in, int index, int length) {
    for (int i = 0; i < length; i++) {
      if (in.getByte(index + i) != PREFIX[i]) return false;
    }
    return true;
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
