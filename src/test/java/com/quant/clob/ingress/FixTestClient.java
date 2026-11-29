package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

// blocking FIX client over a plain socket, for tests that need real TCP. reads use a timeout so a
// broken test fails instead of hanging. messages are written with | in place of SOH
final class FixTestClient implements AutoCloseable {

  static final int TIMEOUT_MILLIS = 5_000;

  private final Socket socket;
  private final InputStream in;
  private final OutputStream out;

  FixTestClient(int port) throws IOException {
    socket = new Socket("127.0.0.1", port);
    socket.setSoTimeout(TIMEOUT_MILLIS);
    socket.setTcpNoDelay(true);
    in = socket.getInputStream();
    out = new BufferedOutputStream(socket.getOutputStream());
  }

  static byte[] fix(String message) {
    return message.replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
  }

  // wraps a body with a correct BodyLength and CheckSum
  static String build(String body) {
    String header = "8=FIX.4.4|9=" + body.length() + "|";
    int checksum = 0;
    for (byte b : fix(header + body)) {
      checksum += b & 0xFF;
    }
    return header + body + String.format("10=%03d|", checksum % 256);
  }

  static String header(String senderCompId, int seq) {
    return "49=" + senderCompId + "|56=EXCH|34=" + seq + "|52=20261128-09:30:00.000|";
  }

  static String logon(String senderCompId) {
    return "35=A|" + header(senderCompId, 1) + "98=0|108=30|141=Y|";
  }

  static String field(String message, int tag) {
    for (String field : message.split("\\|")) {
      if (field.startsWith(tag + "=")) return field.substring(field.indexOf('=') + 1);
    }
    return null;
  }

  void send(String body) throws IOException {
    sendWithoutFlush(body);
    out.flush();
  }

  // for sending many messages in one go: call flush() after the last one
  void sendWithoutFlush(String body) throws IOException {
    out.write(fix(build(body)));
  }

  void flush() throws IOException {
    out.flush();
  }

  void logOn(String senderCompId) throws IOException {
    send(logon(senderCompId));
    String reply = read();
    assertEquals("A", field(reply, 35), "expected a Logon reply, got " + reply);
  }

  // next whole message, or null if the server closed the connection. checks BodyLength and CheckSum
  String read() throws IOException {
    StringBuilder header = new StringBuilder();
    int separators = 0;
    while (separators < 2) { // "8=FIX.4.4|9=<n>|"
      int b = in.read();
      if (b == -1) {
        if (header.length() == 0) return null;
        throw new IOException("connection closed mid message: " + header);
      }
      if (b == 0x01) separators++;
      header.append((char) b);
    }
    String headerText = header.toString().replace('\u0001', '|');
    int bodyLength = Integer.parseInt(headerText.substring(headerText.indexOf("9=") + 2, headerText.length() - 1));
    byte[] rest = in.readNBytes(bodyLength + 7); // body plus "10=nnn|"
    String message = headerText + new String(rest, StandardCharsets.ISO_8859_1).replace('\u0001', '|');
    assertEquals(build(message.substring(headerText.length(), message.lastIndexOf("10="))), message, "BodyLength or CheckSum wrong");
    return message;
  }

  void assertClosedByServer() throws IOException {
    assertEquals(null, read(), "expected the server to close the connection");
  }

  @Override
  public void close() {
    try {
      socket.close();
    } catch (IOException e) {
      // already closed
    }
  }
}
