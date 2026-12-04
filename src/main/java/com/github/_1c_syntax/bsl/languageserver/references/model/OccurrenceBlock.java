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

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/** Компактное представление вхождений одного символа в одном документе. */
public final class OccurrenceBlock {
  private OccurrenceBlock() {
  }

  /** Кодирует координаты и тип каждого вхождения в исходном порядке. URI и символ не записываются. */
  public static byte[] encode(List<SymbolOccurrence> values) {
    var output = new ByteArrayOutputStream();
    for (var occurrence : values) {
      writeVarint(output, occurrence.startLine());
      writeVarint(output, occurrence.startCharacter());
      writeVarint(output, occurrence.endLine());
      writeVarint(output, occurrence.endCharacter());
      writeVarint(output, occurrence.occurrenceType().ordinal());
    }
    return output.toByteArray();
  }

  /** Восстанавливает вхождения с общими URI и символом; повреждённый блок отклоняется. */
  public static List<SymbolOccurrence> decode(byte[] data, URI uri, Symbol symbol) {
    var result = new ArrayList<SymbolOccurrence>();
    var reader = new Reader(data);
    var types = OccurrenceType.values();
    while (reader.hasRemaining()) {
      int startLine = reader.readVarint();
      int startCharacter = reader.readVarint();
      int endLine = reader.readVarint();
      int endCharacter = reader.readVarint();
      int type = reader.readVarint();
      if (type >= types.length) {
        throw new IllegalArgumentException("Invalid occurrence type: " + type);
      }
      result.add(SymbolOccurrence.of(types[type], symbol, uri, startLine, startCharacter, endLine, endCharacter));
    }
    return result;
  }

  private static void writeVarint(ByteArrayOutputStream output, int value) {
    if (value < 0) {
      throw new IllegalArgumentException("Negative coordinate: " + value);
    }
    while (value >= 0x80) {
      output.write((value & 0x7f) | 0x80);
      value >>>= 7;
    }
    output.write(value);
  }

  private static final class Reader {
    private final byte[] data;
    private int offset;

    private Reader(byte[] data) {
      this.data = data;
    }

    private boolean hasRemaining() {
      return offset < data.length;
    }

    private int readVarint() {
      int value = 0;
      for (int shift = 0; shift <= 28; shift += 7) {
        if (!hasRemaining()) {
          throw new IllegalArgumentException("Truncated occurrence block");
        }
        int next = data[offset++] & 0xff;
        if (shift == 28 && (next & 0xf8) != 0) {
          throw new IllegalArgumentException("Varint overflow");
        }
        value |= (next & 0x7f) << shift;
        if ((next & 0x80) == 0) {
          return value;
        }
      }
      throw new IllegalArgumentException("Varint overflow");
    }
  }
}
