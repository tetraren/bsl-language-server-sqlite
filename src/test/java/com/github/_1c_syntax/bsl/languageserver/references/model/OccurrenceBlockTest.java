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
package com.github._1c_syntax.bsl.languageserver.references.model;

import com.github._1c_syntax.bsl.types.ModuleType;
import org.eclipse.lsp4j.SymbolKind;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class OccurrenceBlockTest {
  private static final URI URI_VALUE = URI.create("file:///doc.bsl");
  private static final Symbol SYMBOL = Symbol.builder()
    .mdoRef("CommonModule.Module")
    .moduleType(ModuleType.CommonModule)
    .scopeName("")
    .symbolKind(SymbolKind.Method)
    .symbolName("method")
    .build();

  @Test
  void roundTripPreservesOrderAndLargeCoordinates() {
    var values = List.of(
      SymbolOccurrence.of(OccurrenceType.DEFINITION, SYMBOL, URI_VALUE, 40000, 40000, 40000, 40001),
      SymbolOccurrence.of(OccurrenceType.REFERENCE, SYMBOL, URI_VALUE, 1, 2, 1, 5),
      SymbolOccurrence.of(OccurrenceType.REFERENCE, SYMBOL, URI_VALUE, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 1)
    );

    assertThat(OccurrenceBlock.decode(OccurrenceBlock.encode(values), URI_VALUE, SYMBOL)).isEqualTo(values);
    assertThat(OccurrenceBlock.decode(OccurrenceBlock.encode(List.of()), URI_VALUE, SYMBOL)).isEmpty();
  }

  @Test
  void rejectsInvalidData() {
    assertThatIllegalArgumentException().isThrownBy(() -> OccurrenceBlock.decode(new byte[]{0}, URI_VALUE, SYMBOL));
    assertThatIllegalArgumentException().isThrownBy(() -> OccurrenceBlock.decode(
      new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 8}, URI_VALUE, SYMBOL));
    assertThatIllegalArgumentException().isThrownBy(() -> OccurrenceBlock.decode(
      new byte[]{0, 0, 0, 0, 2}, URI_VALUE, SYMBOL));
    var negative = SymbolOccurrence.of(OccurrenceType.REFERENCE, SYMBOL, URI_VALUE, -1, 0, 0, 0);
    assertThatIllegalArgumentException().isThrownBy(() -> OccurrenceBlock.encode(List.of(negative)));
  }
}
