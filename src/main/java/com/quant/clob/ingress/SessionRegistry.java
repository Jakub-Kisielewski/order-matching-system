package com.quant.clob.ingress;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Which client CompIDs currently have a live session. Shared by every connection, and
 * connections run on different Netty worker threads, so every operation is atomic.
 * No locks and no allocation.
 */
final class SessionRegistry {

  static final int MAX_CLIENT_INDEX = 100; // CLIENT1..CLIENT100

  private static final int FREE = 0;
  private static final int TAKEN = 1;

  // index 0 is never used so CLIENT<n> maps straight to slot n
  private final AtomicIntegerArray slots = new AtomicIntegerArray(MAX_CLIENT_INDEX + 1);

  // true if the caller now owns the slot, false if another session already has it
  boolean tryAcquire(int clientIndex) {
    return slots.compareAndSet(clientIndex, FREE, TAKEN);
  }

  // only the session that acquired the slot may release it
  void release(int clientIndex) {
    slots.set(clientIndex, FREE);
  }

  boolean isLoggedOn(int clientIndex) {
    return slots.get(clientIndex) == TAKEN;
  }
}
