package com.quant.clob.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.quant.clob.disruptor.OutboundEvent;

final class SessionDirectoryTest {

  private SessionDirectory directory;

  @BeforeEach
  void setup() {
    directory = new SessionDirectory();
  }

  // a session object for the directory to hold. it is never attached to a channel here
  private FixSessionHandler session() {
    return new FixSessionHandler(new SessionRegistry(), directory, null, () -> 0);
  }

  @Test
  void register_SessionIdsStartAt1AndIncrease() {
    assertEquals(1, directory.register(1, session()));
    assertEquals(2, directory.register(2, session()));
    assertEquals(3, directory.register(1, session())); // same client logging on again: a new ID
  }

  @Test
  void find_MatchingSessionId_ReturnsSession() {
    FixSessionHandler session = session();
    long sessionId = directory.register(7, session);
    assertEquals(session, directory.find(7, sessionId));
  }

  // a reply for an earlier session of the same client must not reach the new session
  @Test
  void find_StaleSessionId_ReturnsNull() {
    long first = directory.register(7, session());
    FixSessionHandler second = session();
    long secondId = directory.register(7, second);
    assertEquals(null, directory.find(7, first));
    assertEquals(second, directory.find(7, secondId));
  }

  // NO_SESSION means "the client's current session", for ExecutionReports when they are added
  @Test
  void find_NoSession_ReturnsCurrentSession() {
    directory.register(7, session());
    FixSessionHandler current = session();
    directory.register(7, current);
    assertEquals(current, directory.find(7, OutboundEvent.NO_SESSION));
  }

  @Test
  void find_UnknownOrOutOfRangeClient_ReturnsNull() {
    long sessionId = directory.register(7, session());
    assertEquals(null, directory.find(8, sessionId));
    assertEquals(null, directory.find(0, sessionId));
    assertEquals(null, directory.find(101, sessionId));
    assertEquals(null, directory.find(-1, OutboundEvent.NO_SESSION));
  }

  @Test
  void unregister_RemovesSession() {
    FixSessionHandler session = session();
    long sessionId = directory.register(7, session);
    directory.unregister(7, session);
    assertEquals(null, directory.find(7, sessionId));
    assertEquals(null, directory.find(7, OutboundEvent.NO_SESSION));
  }

  // an old session closing late must not remove the client's new session
  @Test
  void unregister_OtherSession_KeepsCurrent() {
    FixSessionHandler old = session();
    directory.register(7, old);
    FixSessionHandler current = session();
    long currentId = directory.register(7, current);
    directory.unregister(7, old);
    assertEquals(current, directory.find(7, currentId));
  }

  @Test
  void sessionIds_NeverReused() {
    FixSessionHandler session = session();
    long first = directory.register(7, session);
    directory.unregister(7, session);
    long second = directory.register(7, session);
    assertEquals(true, second > first);
    assertEquals(null, directory.find(7, first));
  }
}
