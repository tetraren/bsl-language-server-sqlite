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
package com.github._1c_syntax.bsl.languageserver.types.model;

import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.symbol.Describable;
import com.github._1c_syntax.bsl.languageserver.context.symbol.MethodSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SourceDefinedSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.Symbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SymbolDescription;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SymbolTreeVisitor;
import org.eclipse.lsp4j.SymbolKind;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;

/** Cache a declaration's location and display data without retaining its symbol tree. */
final class MemberSourceLocation extends WeakReference<SourceDefinedSymbol> implements Symbol {
  private final DocumentContext.SourceRevision revision;
  private final String name;
  private final SymbolKind kind;
  private final int line;
  private final int column;
  private final boolean method;
  private final SymbolDescription description;

  MemberSourceLocation(SourceDefinedSymbol symbol, DocumentContext.SourceRevision revision) {
    super(symbol);
    this.revision = revision;
    name = symbol.getName();
    kind = symbol.getSymbolKind();
    var start = symbol.getSelectionRange().getStart();
    line = start.getLine();
    column = start.getCharacter();
    method = symbol instanceof MethodSymbol;
    var sourceDescription = symbol instanceof Describable describable
      ? describable.getSymbolDescription() : SymbolDescription.EMPTY;
    description = SymbolDescription.of(sourceDescription.getPurposeDescription(),
      sourceDescription.isDeprecated(), sourceDescription.getDeprecationInfo());
  }

  @Nullable SourceDefinedSymbol resolve() {
    return revision.resolve(get(), name, kind, line, column);
  }

  boolean method() {
    return method;
  }

  SymbolDescription description() {
    return description;
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public SymbolKind getSymbolKind() {
    return kind;
  }

  @Override
  public boolean isDeprecated() {
    return description.isDeprecated();
  }

  @Override
  public void accept(SymbolTreeVisitor visitor) {
    var symbol = resolve();
    if (symbol != null) {
      symbol.accept(visitor);
    }
  }
}
