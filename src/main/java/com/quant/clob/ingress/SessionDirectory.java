package com.quant.clob.ingress;

import com.quant.clob.disruptor.OutboundEvent;

/**
 * Client index → the client's current FIX session, so a reply from the engine can be delivered.
 *
 * Every logon gets a new session ID (1, 2, 3, ...; never reused while the process runs). Inbound
 * events carry it, and the engine's replies carry it back, so a reply for a session that has since
 * gone is recognised and dropped rather than delivered to a later session of the same client.
 *
 * Only the Netty worker thread uses this: sessions register on it and the outbound dispatcher reads
 * it there. That is why plain arrays are enough. It relies on FixServer having exactly one worker
 * thread, like the single producer inbound ring does.
 */
final class SessionDirectory {

  private final FixSessionHandler[] sessions = new FixSessionHandler[SessionRegistry.MAX_CLIENT_INDEX + 1];
  private final long[] sessionIds = new long[SessionRegistry.MAX_CLIENT_INDEX + 1];
  private long lastSessionId = OutboundEvent.NO_SESSION;

  // makes the session the client's current one and returns its new session ID
  long register(int clientIndex, FixSessionHandler session) {
    long sessionId = ++lastSessionId;
    sessions[clientIndex] = session;
    sessionIds[clientIndex] = sessionId;
    return sessionId;
  }

  // only removes the entry if it still belongs to this session
  void unregister(int clientIndex, FixSessionHandler session) {
    if (sessions[clientIndex] == session) {
      sessions[clientIndex] = null;
      sessionIds[clientIndex] = OutboundEvent.NO_SESSION;
    }
  }

  // the session a reply should go to, or null if it has gone. NO_SESSION means the client's current session
  FixSessionHandler find(int clientIndex, long sessionId) {
    if (clientIndex < 1 || clientIndex > SessionRegistry.MAX_CLIENT_INDEX) return null;
    FixSessionHandler session = sessions[clientIndex];
    if (session == null) return null;
    if (sessionId != OutboundEvent.NO_SESSION && sessionId != sessionIds[clientIndex]) return null;
    return session;
  }

  // flushes everything written to any session since the last flush
  void flushAll() {
    for (int clientIndex = 1; clientIndex <= SessionRegistry.MAX_CLIENT_INDEX; clientIndex++) {
      FixSessionHandler session = sessions[clientIndex];
      if (session != null) session.flushEngineReplies();
    }
  }
}
