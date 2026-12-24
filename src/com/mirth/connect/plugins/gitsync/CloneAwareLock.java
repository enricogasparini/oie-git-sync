/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** The lock of a local clone. Its holder says while it clones, so that others need not wait. */
final class CloneAwareLock extends ReentrantLock {

  private static final long serialVersionUID = 1L;

  /** How often a caller that waits for the lock looks for a clone that started meanwhile. */
  private static final long CLONE_CHECK_MS = 100;

  private volatile boolean cloning;

  CloneAwareLock() {
    super(true);
  }

  void setCloning(boolean cloning) {
    this.cloning = cloning;
  }

  /**
   * Runs the given action while holding the lock, but never waits for a clone. A clone can take the
   * lock at any moment, so a look at the flag before waiting is not enough.
   *
   * @return false if a clone is running, and the action did not run
   */
  boolean runUnlessCloning(Runnable action) throws InterruptedException {
    do {
      if (cloning) {
        return false;
      }
    } while (!tryLock(CLONE_CHECK_MS, TimeUnit.MILLISECONDS));
    try {
      action.run();
      return true;
    } finally {
      unlock();
    }
  }
}
