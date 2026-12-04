/*
 * This file is a part of BSL Language Server.
 *
 * Copyright (c) 2018-2026
 * Alexey Sosnoviy <labotamy@gmail.com>, Nikita Fedkin <nixel2007@gmail.com> and contributors
 *
 * SPDX-License-Identifier: LGPL-3.0-or-later
 *
 * BSL Language Server is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3.0 of the License, or (at your option) any later version.
 *
 * BSL Language Server is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with BSL Language Server.
 */
package com.github._1c_syntax.bsl.languageserver.context;

import com.github._1c_syntax.bsl.reader.MDReader;
import com.github._1c_syntax.bsl.reader.common.context.AbstractReaderContext;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MetadataReaderCacheTest {

  @Test
  void accumulatesListsAndScalarsInReadOrder() {
    var context = new ReaderContext();
    context.setValue("Items", null);
    assertThat(context.getFromCache("items", "default")).isEqualTo("default");

    context.setValue("Items", 1);
    context.setValue("ITEMS", 1);
    assertThat(context.<Integer>getFromCache("items")).isEqualTo(1);

    context.setValue("items", 2);
    context.setValue("Items", List.of(3, 4));
    context.setValue("Items", 4);
    assertThat(context.<List<Integer>>getFromCache("items")).containsExactly(1, 2, 3, 4, 4);
  }

  @Test
  void keepsAnEarlierReadStableWhenMoreItemsArrive() {
    var context = new ReaderContext();
    context.setValue("Items", List.of(1));
    context.setValue("Items", List.of(2, 3));
    var initial = context.<List<Integer>>getFromCache("ITEMS");

    context.setValue("Items", 4);

    assertThat(initial).containsExactly(1, 2, 3);
    assertThat(context.<List<Integer>>getFromCache("items")).containsExactly(1, 2, 3, 4);
  }

  @Test
  void updatesTheLiveCacheAndKeepsPreviouslyExposedListsStable() {
    var context = new ReaderContext();
    context.setValue("Items", List.of(1));
    var cache = context.getCache();
    var first = cache.get("items");

    context.setValue("Items", 2);
    var second = cache.get("items");
    context.setValue("Items", 3);

    assertThat(first).isEqualTo(List.of(1));
    assertThat(second).isEqualTo(List.of(1, 2));
    assertThat(cache.get("items")).isEqualTo(List.of(1, 2, 3));
  }

  private static final class ReaderContext extends AbstractReaderContext {

    private ReaderContext() {
      super(Path.of("test.xml"), mock(MDReader.class));
    }
  }
}
