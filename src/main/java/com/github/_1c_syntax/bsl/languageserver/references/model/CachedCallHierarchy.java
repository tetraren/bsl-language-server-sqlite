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

import com.github._1c_syntax.bsl.languageserver.references.ReferenceIndex;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedDeclarations.HierarchySymbol;
import com.github._1c_syntax.bsl.languageserver.utils.Ranges;
import com.github._1c_syntax.bsl.types.ModuleType;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/** Reconstructs a call hierarchy from the declarations and occurrences of the referenced modules. */
final class CachedCallHierarchy {

  private record ModuleKey(String mdoRef, ModuleType type) {
    ModuleKey(Symbol symbol) {
      this(symbol.mdoRef(), symbol.moduleType());
    }
  }

  private CachedCallHierarchy() {
  }

  static Optional<ReferenceDatabase.CallHierarchy> read(ReferenceDatabase index, Connection db, URI uri,
                                                        Position cursor, boolean bsl,
                                                        Predicate<URI> owns) throws SQLException {
    var navigation = index.resolve(uri, cursor);
    if (navigation.isEmpty()) {
      return noSourceTarget(index, uri, cursor, bsl)
        ? Optional.of(new ReferenceDatabase.CallHierarchy(null, List.of(), List.of())) : Optional.empty();
    }
    var target = navigation.get().target();
    if (!isUniqueMethod(db, target) || !owns.test(target.uri())) {
      return Optional.empty();
    }
    var targetDeclarations = CachedDeclarations.hierarchySymbols(db, target.uri());
    var item = targetDeclarations.get(target.sequence()).item();

    // The live MCP round resolves the prepared item's position again in the requesting document.
    var selection = item.getSelectionRange().getStart();
    var second = index.resolve(uri, selection);
    if (second.isEmpty()) {
      return noSourceTarget(index, uri, selection, bsl)
        ? Optional.of(new ReferenceDatabase.CallHierarchy(item, List.of(), List.of())) : Optional.empty();
    }
    var root = second.get().target();
    if (!target.equals(root) && (!isUniqueMethod(db, root) || !owns.test(root.uri()))) {
      return Optional.empty();
    }
    var source = new ContainingSymbols(target.uri().equals(root.uri()) ? targetDeclarations
      : CachedDeclarations.hierarchySymbols(db, root.uri()));
    var incoming = incoming(index, db, root, source, owns);
    if (incoming.isEmpty()) {
      return Optional.empty();
    }
    return outgoing(index, db, root, source).map(calls -> new ReferenceDatabase.CallHierarchy(item, incoming.get(), calls));
  }

  private static boolean isUniqueMethod(Connection db, CachedDeclarations.Target target) throws SQLException {
    return target.key().symbolKind() == SymbolKind.Method && target.key().scopeName().isEmpty()
      && CachedDeclarations.resolve(db, target.key(), target.uri()).filter(target::equals).isPresent();
  }

  private static boolean noSourceTarget(ReferenceDatabase index, URI uri, Position position, boolean bsl) {
    // After a declaration miss, only source occurrences can produce a source-defined symbol in BSL.
    // An unresolved occurrence may need the live resolver. OneScript also has source annotations.
    return bsl && index.at(uri, position).isEmpty();
  }

  private static Optional<List<CallHierarchyIncomingCall>> incoming(
    ReferenceDatabase index, Connection db, CachedDeclarations.Target target, ContainingSymbols source,
    Predicate<URI> owns
  ) throws SQLException {
    Map<CallHierarchyItem, List<Range>> calls = new HashMap<>();
    var lastUri = target.uri();
    var callers = source;
    // `to` orders by URI and range. Keep only the current caller module's tree besides the target's.
    for (var occurrence : index.to(target.key())) {
      var uri = occurrence.uri();
      if (!target.exported() && !target.uri().equals(uri)) {
        continue;
      }
      if (!lastUri.equals(uri)) {
        if (!owns.test(uri)) {
          return Optional.empty();
        }
        callers = target.uri().equals(uri) ? source
          : new ContainingSymbols(CachedDeclarations.hierarchySymbols(db, uri));
        lastUri = uri;
      }
      var caller = callers.at(occurrence.startPosition());
      if (caller == null) {
        return Optional.empty();
      }
      calls.computeIfAbsent(caller.item(), unused -> new ArrayList<>()).add(occurrence.range());
    }
    return ordered(calls).map(entries -> entries.stream()
      .map(entry -> new CallHierarchyIncomingCall(entry.getKey(), entry.getValue())).toList());
  }

  private static Optional<List<CallHierarchyOutgoingCall>> outgoing(
    ReferenceDatabase index, Connection db, CachedDeclarations.Target target, ContainingSymbols source
  ) throws SQLException {
    Map<ModuleKey, Map<String, HierarchySymbol>> methodsByModule = new HashMap<>();
    Map<CallHierarchyItem, List<Range>> calls = new HashMap<>();
    var sourceModule = new ModuleKey(target.key());
    for (var occurrence : index.from(target.uri())) {
      var key = occurrence.symbol();
      if (key.symbolKind() != SymbolKind.Method || ReferenceIndex.SELF_MEMBER_SCOPE.equals(key.scopeName())
          || !Ranges.containsPosition(target.range(), occurrence.startPosition())) {
        continue;
      }
      var caller = source.at(occurrence.startPosition());
      if (caller == null || caller.sequence() != target.sequence()) {
        continue;
      }
      var module = new ModuleKey(key);
      var methods = methodsByModule.get(module);
      if (methods == null) {
        var saved = CachedDeclarations.hierarchyMethods(db, key);
        if (saved.isEmpty()) {
          return Optional.empty();
        }
        methods = saved.get();
        methodsByModule.put(module, methods);
      }
      var called = methods.get(key.symbolName());
      if (called != null && (module.equals(sourceModule) || called.exported())) {
        calls.computeIfAbsent(called.item(), unused -> new ArrayList<>()).add(occurrence.range());
      }
    }
    return ordered(calls).map(entries -> entries.stream()
      .map(entry -> new CallHierarchyOutgoingCall(entry.getKey(), entry.getValue())).toList());
  }

  private static Optional<List<Map.Entry<CallHierarchyItem, List<Range>>>> ordered(
    Map<CallHierarchyItem, List<Range>> calls
  ) {
    var order = ReferenceDatabase.CallHierarchy.ITEM_ORDER;
    var entries = calls.entrySet().stream().sorted(Map.Entry.comparingByKey(order)).toList();
    for (var i = 1; i < entries.size(); i++) {
      if (order.compare(entries.get(i - 1).getKey(), entries.get(i).getKey()) == 0) {
        // The live provider's tie order depends on its source-defined symbol keys.
        return Optional.empty();
      }
    }
    return Optional.of(entries);
  }

  private static final class ContainingSymbols {
    private final Map<Integer, List<HierarchySymbol>> byParent = new HashMap<>();

    ContainingSymbols(List<HierarchySymbol> declarations) {
      for (var symbol : declarations) {
        byParent.computeIfAbsent(symbol.parent(), unused -> new ArrayList<>()).add(symbol);
      }
    }

    @Nullable HierarchySymbol at(Position position) {
      var root = byParent.get(-1);
      return root == null ? null : at(root.getFirst(), position);
    }

    // As in SymbolTree, enter the first containing child in tree order, skipping bare regions.
    private HierarchySymbol at(HierarchySymbol parent, Position position) {
      for (var child : byParent.getOrDefault(parent.sequence(), List.of())) {
        if (Ranges.containsPosition(child.item().getRange(), position)) {
          var nested = at(child, position);
          if (nested.item().getKind() != SymbolKind.Namespace) {
            return nested;
          }
        }
      }
      return parent;
    }
  }
}
