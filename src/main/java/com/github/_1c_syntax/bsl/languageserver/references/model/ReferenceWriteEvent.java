/*
 * This file is a part of BSL Language Server.
 * Copyright (c) 2018-2026 Alexey Sosnoviy, Nikita Fedkin and contributors
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.references.model;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

@Name("bsl.ReferenceWrite")
@Label("SQLite document replacement")
@Category("BSL Language Server")
@StackTrace(false)
final class ReferenceWriteEvent extends Event {
  @Label("Input occurrences")
  int occurrences;
  @Label("Estimated detached data")
  @DataAmount(DataAmount.BYTES)
  long preparedBytes;
  @Label("Prepare detached document values")
  @Timespan(Timespan.NANOSECONDS)
  long preparation;
  @Label("Wait for SQLite writer")
  @Timespan(Timespan.NANOSECONDS)
  long writerWait;
  @Label("Write document including declarations")
  @Timespan(Timespan.NANOSECONDS)
  long transaction;
  @Label("Bind declaration parameters")
  @Timespan(Timespan.NANOSECONDS)
  long declarationBinding;
  @Label("Insert declaration batch")
  @Timespan(Timespan.NANOSECONDS)
  long declarationInsert;
  @Label("SQLite commit")
  @Timespan(Timespan.NANOSECONDS)
  long commitTime;
}
