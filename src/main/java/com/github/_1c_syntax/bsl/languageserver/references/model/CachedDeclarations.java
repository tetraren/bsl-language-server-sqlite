/*
 * This file is a part of BSL Language Server.
 * Copyright (c) 2018-2026 Alexey Sosnoviy, Nikita Fedkin and contributors
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.references.model;

import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.context.symbol.ConstructorSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.Exportable;
import com.github._1c_syntax.bsl.languageserver.context.symbol.MethodSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.ModuleSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SourceDefinedSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.VariableSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.variable.VariableKind;
import com.github._1c_syntax.bsl.languageserver.providers.DocumentSymbolProvider;
import com.github._1c_syntax.bsl.languageserver.utils.Ranges;
import com.github._1c_syntax.bsl.languageserver.types.index.Entry;
import com.github._1c_syntax.bsl.mdo.MD;
import com.github._1c_syntax.bsl.types.ModuleType;
import com.github._1c_syntax.bsl.types.ScriptVariant;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.SymbolTag;
import org.eclipse.lsp4j.jsonrpc.CancelChecker;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Строковое представление полного дерева объявлений одного документа. */
public final class CachedDeclarations {
  private static final int DECLARATION_BATCH_SIZE = 256;

  public record Target(Symbol key, URI uri, Range range, Range selection, boolean exported, int sequence) {
  }

  record HierarchySymbol(int sequence, int parent, boolean exported, CallHierarchyItem item) {
  }

  private CachedDeclarations() {
  }

  public static void create(Statement sql) throws SQLException {
    sql.execute("""
      CREATE TABLE IF NOT EXISTS declarations (
        doc INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
        seq INTEGER NOT NULL, parent INTEGER NOT NULL,
        name TEXT NOT NULL, scope TEXT NOT NULL, canonical TEXT NOT NULL, resolution_scope TEXT NOT NULL,
        kind INTEGER NOT NULL, lookup_kind INTEGER NOT NULL,
        exported INTEGER NOT NULL, visible INTEGER NOT NULL,
        sl INTEGER NOT NULL, sc INTEGER NOT NULL, el INTEGER NOT NULL, ec INTEGER NOT NULL,
        ssl INTEGER NOT NULL, ssc INTEGER NOT NULL, sel INTEGER NOT NULL, sec INTEGER NOT NULL,
        supported INTEGER NOT NULL, tags TEXT NOT NULL, detail TEXT,
        workspace_supported INTEGER NOT NULL, comment_first INTEGER, comment_last INTEGER,
        PRIMARY KEY (doc, seq)
      ) WITHOUT ROWID
      """);
    sql.execute("CREATE INDEX IF NOT EXISTS declarations_resolve ON declarations(doc, canonical, lookup_kind, resolution_scope)");
    sql.execute("CREATE INDEX IF NOT EXISTS declarations_selection ON declarations(doc, ssl, ssc)");
  }

  static String containerName(DocumentContext context) {
    var variant = context.getScriptVariantLanguage() == Language.EN ? ScriptVariant.ENGLISH : ScriptVariant.RUSSIAN;
    return context.getMdObject().map(MD::getMdoReference)
      .map(reference -> reference.getMdoRef(variant)).orElse("");
  }

  record Declaration(
    int parent, String name, String scope, String canonical, String resolutionScope,
    int kind, int lookupKind, boolean exported, boolean visible,
    int sl, int sc, int el, int ec, int ssl, int ssc, int sel, int sec,
    boolean supported, String tags, @Nullable String detail, boolean workspaceSupported,
    boolean hasCommentsColumn, int commentFirst, int commentLast
  ) {
    long payloadBytes() {
      return 96 + ReferenceDatabase.textBytes(name) + ReferenceDatabase.textBytes(scope)
        + ReferenceDatabase.textBytes(canonical) + ReferenceDatabase.textBytes(resolutionScope)
        + ReferenceDatabase.textBytes(tags) + ReferenceDatabase.textBytes(detail);
    }
  }

  static List<Declaration> prepare(DocumentContext context) {
    var rows = new ArrayList<Declaration>();
    prepareSymbol(context.getSymbolTree().getModule(), -1, rows);
    return rows;
  }

  static final String INSERT = """
      INSERT INTO declarations
        (doc, seq, parent, name, scope, canonical, resolution_scope, kind, lookup_kind, exported, visible,
         sl, sc, el, ec, ssl, ssc, sel, sec, supported, tags, detail, workspace_supported, comment_first, comment_last)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      """;

  /** Вызывающий передаёт новый id документа после каскадного удаления прежних строк. */
  static void write(PreparedStatement insert, long doc, List<Declaration> rows,
                    @Nullable ReferenceWriteEvent event) throws SQLException {
    long started = event == null ? 0 : System.nanoTime();
    for (int seq = 0; seq < rows.size(); seq++) {
      bindDeclaration(insert, doc, seq, rows.get(seq));
      insert.addBatch();
      if ((seq + 1) % DECLARATION_BATCH_SIZE == 0 || seq + 1 == rows.size()) {
        flushDeclarations(insert, event);
      }
    }
    if (event != null) {
      event.declarationBinding = System.nanoTime() - started - event.declarationInsert;
    }
  }

  private static void flushDeclarations(PreparedStatement insert, @Nullable ReferenceWriteEvent event) throws SQLException {
    long started = event == null ? 0 : System.nanoTime();
    insert.executeLargeBatch();
    if (event != null) {
      event.declarationInsert += System.nanoTime() - started;
    }
  }

  private static void prepareSymbol(SourceDefinedSymbol symbol, int parent, List<Declaration> rows) {
    var seq = rows.size();
    var name = symbol.getName();
    var kind = symbol.getSymbolKind();
    var scope = kind == SymbolKind.Variable
      ? symbol.getRootParent(MethodSymbol.class).map(SourceDefinedSymbol::getName)
        .map(methodName -> methodName.toLowerCase(Locale.ENGLISH)).orElse("")
      : "";
    var lookupKind = kind == SymbolKind.Constructor || kind == SymbolKind.Event || kind == SymbolKind.Function
      ? SymbolKind.Method : kind;
    var exported = symbol instanceof ConstructorSymbol
      || !(symbol instanceof Exportable exportable) || exportable.isExport();
    var visible = symbol instanceof VariableSymbol variable && variable.getKind() == VariableKind.MODULE;
    var range = symbol.getRange();
    var selection = symbol.getSelectionRange();
    var resolutionScope = "";
    if (symbol instanceof VariableSymbol variable) {
      var actualScope = variable.getScope();
      resolutionScope = actualScope instanceof ModuleSymbol ? "" : actualScope instanceof MethodSymbol
        ? actualScope.getName().toLowerCase(Locale.ENGLISH) : "$unknown";
    }
    var tags = symbol.getTags().stream().map(tag -> Integer.toString(tag.getValue())).collect(Collectors.joining(","));
    var detail = symbol instanceof MethodSymbol method ? DocumentSymbolProvider.buildMethodDetail(method) : null;
    var workspaceSupported = symbol instanceof MethodSymbol || symbol instanceof VariableSymbol variable
      && (variable.getKind() == VariableKind.MODULE || variable.getKind() == VariableKind.GLOBAL);
    var topLevel = symbol instanceof MethodSymbol method && method.getRootParent(MethodSymbol.class).isEmpty();
    var comments = topLevel ? ((MethodSymbol) symbol).getDescription().map(d -> d.getRange()).orElse(null) : null;
    rows.add(new Declaration(parent, name, scope, name.toLowerCase(Locale.ENGLISH), resolutionScope,
      kind.getValue(), lookupKind.getValue(), exported, visible,
      range.getStart().getLine(), range.getStart().getCharacter(), range.getEnd().getLine(), range.getEnd().getCharacter(),
      selection.getStart().getLine(), selection.getStart().getCharacter(),
      selection.getEnd().getLine(), selection.getEnd().getCharacter(),
      DocumentSymbolProvider.isSupported(symbol), tags, detail, workspaceSupported && !name.isEmpty(),
      topLevel, comments == null ? -1 : comments.startLine(), comments == null ? -1 : comments.endLine()));
    for (var child : symbol.getChildren()) {
      prepareSymbol(child, seq, rows);
    }
  }

  private static void bindDeclaration(PreparedStatement insert, long doc, int seq, Declaration row) throws SQLException {
    var i = 1;
    insert.setLong(i++, doc);
    insert.setInt(i++, seq);
    insert.setInt(i++, row.parent());
    insert.setString(i++, row.name());
    insert.setString(i++, row.scope());
    insert.setString(i++, row.canonical());
    insert.setString(i++, row.resolutionScope());
    insert.setInt(i++, row.kind());
    insert.setInt(i++, row.lookupKind());
    insert.setBoolean(i++, row.exported());
    insert.setBoolean(i++, row.visible());
    insert.setInt(i++, row.sl());
    insert.setInt(i++, row.sc());
    insert.setInt(i++, row.el());
    insert.setInt(i++, row.ec());
    insert.setInt(i++, row.ssl());
    insert.setInt(i++, row.ssc());
    insert.setInt(i++, row.sel());
    insert.setInt(i++, row.sec());
    insert.setBoolean(i++, row.supported());
    insert.setString(i++, row.tags());
    insert.setString(i++, row.detail());
    insert.setBoolean(i++, row.workspaceSupported());
    if (row.hasCommentsColumn()) {
      insert.setInt(i++, row.commentFirst());
      insert.setInt(i, row.commentLast());
    } else {
      insert.setNull(i++, java.sql.Types.INTEGER);
      insert.setNull(i, java.sql.Types.INTEGER);
    }
  }

  static Optional<ReferenceDatabase.ModuleDeclaration> moduleDeclaration(
    Connection db, URI uri, java.util.function.Supplier<DocumentContext> owner) throws SQLException {
    try (var query = db.prepareStatement("""
      SELECT d.name,d.sl,d.sc,d.el,d.ec,d.ssl,d.ssc,d.sel,d.sec,os.iterable
      FROM documents doc JOIN declarations d ON d.doc=doc.id AND d.seq=0
      LEFT JOIN oscript_modules os ON os.doc=doc.id WHERE doc.uri=?
      """)) {
      query.setString(1, uri.toString());
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return Optional.empty();
        }
        var module = ModuleSymbol.builder().deferredOwner(owner).name(row.getString("name"))
          .range(range(row, "sl", "sc", "el", "ec")).selectionRange(range(row, "ssl", "ssc", "sel", "sec"))
          .children(List.of()).build();
        return Optional.of(new ReferenceDatabase.ModuleDeclaration(module, row.getBoolean("iterable")));
      }
    }
  }

  static List<HierarchySymbol> hierarchySymbols(Connection db, URI uri) throws SQLException {
    try (var query = db.prepareStatement("""
      SELECT d.*,doc.uri,doc.mdo FROM documents doc JOIN declarations d ON d.doc=doc.id
      WHERE doc.uri=? ORDER BY d.seq
      """)) {
      query.setString(1, uri.toString());
      try (var rows = query.executeQuery()) {
        var symbols = new ArrayList<HierarchySymbol>();
        while (rows.next()) {
          symbols.add(hierarchySymbol(rows));
        }
        return symbols;
      }
    }
  }

  /** A missing module has no methods. Multiple documents for one module key need live resolution. */
  static Optional<Map<String, HierarchySymbol>> hierarchyMethods(Connection db, Symbol key) throws SQLException {
    try (var query = db.prepareStatement("""
      SELECT d.*,doc.uri,doc.mdo FROM
        (SELECT id,uri,mdo FROM documents WHERE mdo=? AND module=? LIMIT 2) doc
      LEFT JOIN declarations d ON d.doc=doc.id AND d.lookup_kind=? ORDER BY doc.id,d.seq
      """)) {
      query.setString(1, key.mdoRef());
      query.setString(2, key.moduleType().name());
      query.setInt(3, SymbolKind.Method.getValue());
      try (var rows = query.executeQuery()) {
        // SymbolTree chooses the first declaration in tree order with a case-insensitive name.
        Map<String, HierarchySymbol> methods = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String uri = null;
        while (rows.next()) {
          var owner = rows.getString("uri");
          if (uri != null && !uri.equals(owner)) {
            return Optional.empty();
          }
          uri = owner;
          var name = rows.getString("name");
          if (name != null) {
            methods.putIfAbsent(name, hierarchySymbol(rows));
          }
        }
        return Optional.of(methods);
      }
    }
  }

  private static HierarchySymbol hierarchySymbol(ResultSet row) throws SQLException {
    var item = new CallHierarchyItem(row.getString("name"), SymbolKind.forValue(row.getInt("kind")),
      row.getString("uri"), range(row, "sl", "sc", "el", "ec"), range(row, "ssl", "ssc", "sel", "sec"));
    item.setDetail(row.getString("mdo"));
    item.setTags(symbolTags(row.getString("tags")));
    return new HierarchySymbol(row.getInt("seq"), row.getInt("parent"), row.getInt("exported") != 0, item);
  }

  public static List<DocumentSymbol> outline(Connection db, long doc) throws SQLException {
    List<DocumentSymbol> roots = new ArrayList<>();
    Map<Integer, DocumentSymbol> included = new HashMap<>();
    try (var query = db.prepareStatement("SELECT * FROM declarations WHERE doc = ? ORDER BY seq")) {
      query.setLong(1, doc);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          var seq = rows.getInt("seq");
          var parent = rows.getInt("parent");
          // Символ модуля — корень дерева, но не часть outline.
          if (seq == 0 || rows.getInt("supported") == 0 || (parent != 0 && !included.containsKey(parent))) {
            continue;
          }
          var symbol = new DocumentSymbol(rows.getString("name"), SymbolKind.forValue(rows.getInt("kind")),
            range(rows, "sl", "sc", "el", "ec"), range(rows, "ssl", "ssc", "sel", "sec"));
          symbol.setTags(symbolTags(rows.getString("tags")));
          symbol.setDetail(rows.getString("detail"));
          symbol.setChildren(new ArrayList<>());
          included.put(seq, symbol);
          if (parent == 0) {
            roots.add(symbol);
          } else {
            included.get(parent).getChildren().add(symbol);
          }
        }
      }
    }
    return roots;
  }

  /** Lightweight workspace/symbol entries without loading document syntax trees. */
  public static List<Entry> workspaceSymbols(Connection db, String first, String fragment, CancelChecker cancel)
    throws SQLException {
    List<Entry> result = new ArrayList<>();
    try (var sql = db.prepareStatement("""
      SELECT d.*, doc.uri, doc.container FROM declarations d JOIN documents doc ON doc.id=d.doc
      WHERE d.workspace_supported=1 AND (?='' OR instr(d.canonical,?)>0 OR instr(d.canonical,?)>0)
      ORDER BY d.doc, d.seq
      """)) {
      sql.setString(1, first);
      sql.setString(2, first);
      sql.setString(3, fragment);
      cancel.checkCanceled();
      try (var rows = sql.executeQuery()) {
        while (rows.next()) {
          if ((result.size() & 1023) == 0) {
            cancel.checkCanceled();
          }
          var tags = new ArrayList<SymbolTag>();
          var encoded = rows.getString("tags");
          if (!encoded.isEmpty()) {
            for (var tag : encoded.split(",")) {
              tags.add(SymbolTag.forValue(Integer.parseInt(tag)));
            }
          }
          result.add(new Entry(URI.create(rows.getString("uri")), rows.getString("name"),
            rows.getString("canonical"), SymbolKind.forValue(rows.getInt("kind")),
            range(rows, "sl", "sc", "el", "ec"), List.copyOf(tags), rows.getString("container")));
        }
      }
    }
    return result;
  }

  /** Resolve only when the cached document and declaration are unambiguous. */
  public static Optional<Target> resolve(Connection db, Symbol key, URI from) throws SQLException {
    long doc;
    try (var query = db.prepareStatement("SELECT id FROM documents WHERE mdo=? AND module=?")) {
      query.setString(1, key.mdoRef());
      query.setString(2, key.moduleType().name());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        doc = rows.getLong(1);
        if (rows.next()) {
          return Optional.empty();
        }
      }
    }
    Optional<Target> target;
    if (key.symbolKind() == SymbolKind.Module) {
      target = one(db, doc, "", "d.seq=0", List.of());
    } else if (key.symbolKind() == SymbolKind.Variable) {
      var scope = key.scopeName();
      if (!scope.isEmpty()) {
        // Duplicate methods cannot be assigned safely to a name-only scope.
        var methods = count(db, doc, "d.lookup_kind=? AND d.canonical=?",
          List.of(SymbolKind.Method.getValue(), scope));
        if (methods > 1) {
          return Optional.empty();
        }
        if (methods == 1) {
          var localCount = count(db, doc, "d.lookup_kind=? AND d.resolution_scope=? AND d.canonical=?",
            List.of(SymbolKind.Variable.getValue(), scope, key.symbolName()));
          if (localCount > 1) {
            return Optional.empty();
          }
          if (localCount == 1) {
            target = oneNamed(db, doc, "d.lookup_kind=? AND d.resolution_scope=? AND d.canonical=?",
              List.of(SymbolKind.Variable.getValue(), scope, key.symbolName()));
          } else {
            // Check uniqueness before visibility: the ordinary tree selects the first module variable.
            target = moduleVariable(db, doc, key.symbolName(), true);
          }
        } else {
          target = moduleVariable(db, doc, key.symbolName(), false);
        }
      } else {
        target = moduleVariable(db, doc, key.symbolName(), false);
      }
    } else if (key.symbolKind() == SymbolKind.Method) {
      target = oneNamed(db, doc, "d.lookup_kind=? AND d.canonical=?",
        List.of(SymbolKind.Method.getValue(), key.symbolName()));
    } else {
      return Optional.empty();
    }
    return target.filter(value -> value.uri().equals(from) || value.exported());
  }

  static List<URI> exportingModuleCandidates(Connection db, String name) throws SQLException {
    // The declaration index starts with doc. Seek the name within each eligible module.
    try (var sql = db.prepareStatement("""
      SELECT doc.uri FROM documents doc INDEXED BY document_module
      WHERE doc.module IN (?,?,?,?) AND EXISTS (
        SELECT 1 FROM declarations d INDEXED BY declarations_resolve
        WHERE d.doc=doc.id AND d.canonical=? AND d.lookup_kind=? AND d.exported=1
      )
      ORDER BY doc.uri
      """)) {
      sql.setString(1, ModuleType.CommonModule.name());
      sql.setString(2, ModuleType.OrdinaryApplicationModule.name());
      sql.setString(3, ModuleType.ManagedApplicationModule.name());
      sql.setString(4, ModuleType.ExternalConnectionModule.name());
      sql.setString(5, name.toLowerCase(Locale.ENGLISH));
      sql.setInt(6, SymbolKind.Method.getValue());
      try (var rows = sql.executeQuery()) {
        var result = new ArrayList<URI>();
        while (rows.next()) {
          result.add(URI.create(rows.getString(1)));
        }
        return result;
      }
    }
  }

  /** Finds the first tree-order selection on the cursor's starting line. */
  public static Optional<Target> selection(Connection db, URI from, Position cursor) throws SQLException {
    try (var query = db.prepareStatement("""
      SELECT d.*, doc.uri, doc.mdo, doc.module FROM declarations d
      JOIN documents doc ON doc.id=d.doc
      WHERE doc.uri=? AND d.seq<>0 AND d.ssl<=? AND d.sel>=? ORDER BY d.seq
      """)) {
      query.setString(1, from.toString());
      query.setInt(2, cursor.getLine());
      query.setInt(3, cursor.getLine());
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          if (Ranges.containsPosition(range(rows, "ssl", "ssc", "sel", "sec"), cursor)) {
            return Optional.of(target(rows));
          }
        }
      }
    }
    return Optional.empty();
  }

  private static Optional<Target> moduleVariable(Connection db, long doc, String name, boolean mustBeVisible)
    throws SQLException {
    var values = List.of(SymbolKind.Variable.getValue(), "", name);
    var condition = "d.lookup_kind=? AND d.resolution_scope=? AND d.canonical=?";
    if (count(db, doc, condition, values) != 1) {
      return Optional.empty();
    }
    return oneNamed(db, doc, condition + (mustBeVisible ? " AND d.visible=1" : ""), values);
  }

  private static int count(Connection db, long doc, String condition, List<?> values) throws SQLException {
    try (var query = db.prepareStatement("SELECT count(*) FROM declarations d WHERE d.doc=? AND " + condition)) {
      bind(query, doc, values);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Optional<Target> oneNamed(Connection db, long doc, String condition, List<?> values) throws SQLException {
    // Without statistics SQLite may scan every declaration in the document to retrieve full rows.
    return one(db, doc, "INDEXED BY declarations_resolve", condition, values);
  }

  private static Optional<Target> one(Connection db, long doc, String index, String condition, List<?> values)
    throws SQLException {
    try (var query = db.prepareStatement("SELECT d.*, doc.uri, doc.mdo, doc.module FROM declarations d " + index + " "
      + "JOIN documents doc ON doc.id=d.doc WHERE d.doc=? AND " + condition + " LIMIT 2")) {
      bind(query, doc, values);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        var result = target(rows);
        return rows.next() ? Optional.empty() : Optional.of(result);
      }
    }
  }

  private static void bind(PreparedStatement query, long doc, List<?> values) throws SQLException {
    query.setLong(1, doc);
    for (var i = 0; i < values.size(); i++) {
      query.setObject(i + 2, values.get(i));
    }
  }

  private static Target target(ResultSet rows) throws SQLException {
    var key = new Symbol(rows.getString("mdo"), ModuleType.valueOf(rows.getString("module")),
      rows.getString("scope"), SymbolKind.forValue(rows.getInt("lookup_kind")), rows.getString("canonical"));
    return new Target(key, URI.create(rows.getString("uri")), range(rows, "sl", "sc", "el", "ec"),
      range(rows, "ssl", "ssc", "sel", "sec"), rows.getInt("exported") != 0, rows.getInt("seq"));
  }

  private static List<SymbolTag> symbolTags(String encodedTags) {
    if (encodedTags.isEmpty()) {
      return List.of();
    }
    var tags = new ArrayList<SymbolTag>();
    for (var tag : encodedTags.split(",")) {
      tags.add(SymbolTag.forValue(Integer.parseInt(tag)));
    }
    return tags;
  }

  private static Range range(ResultSet rows, String sl, String sc, String el, String ec) throws SQLException {
    return new Range(new Position(rows.getInt(sl), rows.getInt(sc)), new Position(rows.getInt(el), rows.getInt(ec)));
  }
}
