/*
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.context;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free progress tracker for long-running workspace indexing builds.
 */
public final class IndexBuildProgress {
  private volatile String stage = "prepare";
  private final AtomicInteger current = new AtomicInteger();
  private final AtomicInteger total = new AtomicInteger();

  public void setStage(String stage) {
    this.stage = stage;
    this.current.set(0);
    this.total.set(0);
  }

  public void beginCounted(String stage, int total) {
    this.stage = stage;
    this.current.set(0);
    this.total.set(Math.max(0, total));
  }

  public void increment() {
    this.current.incrementAndGet();
  }

  public String stage() {
    return stage;
  }

  public int current() {
    return current.get();
  }

  public int total() {
    return total.get();
  }
}
