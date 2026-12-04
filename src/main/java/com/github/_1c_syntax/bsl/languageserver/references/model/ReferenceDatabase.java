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

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.utils.Ranges;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.ModuleType;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SymbolKind;
import org.jspecify.annotations.Nullable;

import com.github._1c_syntax.bsl.languageserver.types.model.TypeKind;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeRef;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeSet;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;
import java.util.function.Predicate;

/** Single connection per workspace. Build readers can resolve rows before the current batch commits. */
public final class ReferenceDatabase implements AutoCloseable {
  public static final int FORMAT = 8;
  private static final int SYMBOL_PAGE_ENTRIES = 128;
  private static final int POSITION_PAGE_ENTRIES = 60;
  private static final int ENTRY_BYTES = Long.BYTES + 2 * Integer.BYTES;
  // Amortize cold-build commits while bounding the payload in each transaction.
  private static final int BUILD_BATCH_DOCUMENTS = 500;
  private static final long BUILD_BATCH_BYTES = 64L * 1024 * 1024;
  private static final int BUILD_CACHE_SIZE_KIB = 32_768;
  private static final int NORMAL_CACHE_SIZE_KIB = 8192;
  private static final int PAGE_INSERT_BATCH = 256;
  private static final String DELETE_DOCUMENT = "DELETE FROM documents WHERE uri=?";
  private static final String BLOCK_SELECT = "SELECT d.uri,m.mdo,m.module,b.scope,b.kind,b.name,b.data "
    + "FROM blocks b JOIN documents d ON d.id=b.doc JOIN target_modules m ON m.id=b.target_module ";
  private final Path path;
  private final CachedDiagnostics diagnostics;
  private final String diagnosticSession = UUID.randomUUID().toString();
  private Connection db;
  private boolean readOnly;
  private volatile boolean verified;
  private boolean managedSources;
  // Editor writes invalidate the sealed snapshot. They do not replace configuration metadata.
  private boolean metadataAvailable;
  private volatile boolean building;
  private boolean editorChangedDuringBuild;
  private boolean buildFailed;
  private @Nullable WriteStatements buildStatements;
  private boolean buildTransaction;
  private int buildBatchDocuments;
  private long buildBatchBytes;
  private boolean freshBuild;
  private boolean bulkBuildPragmas;
  private boolean foreignKeysDisabled;
  private boolean journalDisabled;
  private boolean atomicDelta;
  private @Nullable String atomicBaseIdentity;
  private @Nullable Set<URI> builtDocuments;
  private long generation;
  private volatile @Nullable String diagnosticIdentity;
  private record MethodKey(URI uri, String name) {}
  private final com.github.benmanes.caffeine.cache.Cache<String, List<URI>> exportingModules =
    com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(8192).build();
  private final com.github.benmanes.caffeine.cache.Cache<MethodKey, TypeSet> recentTypes =
    com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(512).build();
  private final ThreadLocal<Set<MethodKey>> activeMethods = ThreadLocal.withInitial(HashSet::new);
  private final CachedDocumentTypes documentTypes = new CachedDocumentTypes();

  private ReferenceDatabase(Path path, Connection db, boolean readOnly) {
    this.path = path;
    this.diagnostics = new CachedDiagnostics(path.resolveSibling(path.getFileName() + ".diagnostics.sqlite"));
    this.db = db;
    this.readOnly = readOnly;
  }

  static ReferenceDatabase open(Path path) throws IOException {
    try {
      return connect(path);
    } catch (SQLException failure) {
      if (failure.getErrorCode() != 11 && failure.getErrorCode() != 26) {
        throw error(failure);
      }
      // Caller holds the exclusive workspace lease. These files belong only to this cache.
      Files.deleteIfExists(path.resolveSibling(path.getFileName() + "-wal"));
      Files.deleteIfExists(path.resolveSibling(path.getFileName() + "-shm"));
      Files.deleteIfExists(path);
      try {
        return new ReferenceDatabase(path, writable(path), false);
      } catch (SQLException retry) {
        retry.addSuppressed(failure);
        throw error(retry);
      }
    }
  }

  private static ReferenceDatabase connect(Path path) throws SQLException, IOException {
    if (Files.isRegularFile(path)) {
      var reader = openReader(path);
      boolean accepted = false;
      try (var sql = reader.createStatement()) {
        try (var row = sql.executeQuery("PRAGMA user_version")) {
          accepted = row.next() && row.getInt(1) == FORMAT;
        }
        if (accepted) {
          if (!sealed(path)) {
            check(sql);
          }
          var database = new ReferenceDatabase(path, reader, true);
          database.verified = true;
          return database;
        }
      } catch (SQLException | RuntimeException | IOException failure) {
        accepted = false;
        throw failure;
      } finally {
        if (!accepted) {
          reader.close();
        }
      }
    }
    return new ReferenceDatabase(path, writable(path), false);
  }

  /** Opens an existing sealed snapshot read-only for metadata and source-digest inspection. */
  public static @Nullable ReferenceDatabase openSealedReadOnly(Path path) throws IOException {
    if (!Files.isRegularFile(path) || !sealed(path)) {
      return null;
    }
    try {
      var reader = openReader(path);
      boolean ok = false;
      try (var sql = reader.createStatement(); var row = sql.executeQuery("PRAGMA user_version")) {
        ok = row.next() && row.getInt(1) == FORMAT;
      } finally {
        if (!ok) {
          reader.close();
        }
      }
      if (!ok) {
        return null;
      }
      var database = new ReferenceDatabase(path, reader, true);
      database.verified = true;
      database.metadataAvailable = true;
      return database;
    } catch (SQLException failure) {
      return null;
    }
  }

  /**
   * Opens a snapshot just committed and checkpointed via an ACID WAL atomic delta
   * and writes its seal file without re-scanning the entire database with quick_check.
   */
  static ReferenceDatabase openJustCommitted(Path path, String identity) throws IOException {
    if (!Files.isRegularFile(path) || !walIsEmpty(path)) {
      throw new IOException("Committed atomic delta snapshot is not cleanly checkpointed: " + path);
    }
    try {
      var reader = openReader(path);
      boolean ok = false;
      try {
        var database = new ReferenceDatabase(path, reader, true);
        if (!database.restore(identity)) {
          throw new IOException("Committed atomic delta identity mismatch");
        }
        database.verified = true;
        database.writeSeal();
        ok = true;
        return database;
      } finally {
        if (!ok) {
          reader.close();
        }
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  private static Connection openReader(Path path) throws SQLException {
    var config = new org.sqlite.SQLiteConfig();
    config.setReadOnly(true);
    config.setCacheSize(-8192);
    return DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath(), config.toProperties());
  }

  private static Path sealFile(Path path) {
    return path.resolveSibling(path.getFileName() + ".verified");
  }

  private static String stamp(Path path) throws IOException {
    return Files.size(path) + "/" + Files.getLastModifiedTime(path);
  }

  static boolean sealed(Path path) throws IOException {
    var seal = sealFile(path);
    return Files.isRegularFile(seal) && Files.size(seal) < 128 && walIsEmpty(path)
      && Files.readString(seal).equals(stamp(path));
  }

  private static boolean walIsEmpty(Path path) throws IOException {
    var wal = path.resolveSibling(path.getFileName() + "-wal");
    return !Files.exists(wal) || Files.size(wal) == 0;
  }

  /** Makes the confirmed managed snapshot usable without its WAL before exposing it to readers. */
  public synchronized void sealManagedSnapshot(String identity) throws IOException {
    if (!identity.equals(confirmedIdentity())) {
      throw new IllegalStateException("Only a confirmed snapshot can be sealed");
    }
    if (sealed(path)) {
      return;
    }
    try {
      if (!readOnly) {
        checkpoint(db);
        db.close();
        db = openReader(path);
        readOnly = true;
      } else if (!walIsEmpty(path)) {
        // A snapshot restored from an older process may still depend on its WAL.
        try (var writer = writable(path)) {
          checkpoint(writer);
        }
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
    if (!walIsEmpty(path)) {
      throw new IOException("Confirmed snapshot WAL is not empty");
    }
    writeSeal();
  }

  private static void checkpoint(Connection writer) throws SQLException {
    try (var sql = writer.createStatement(); var rows = sql.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
      if (!rows.next() || rows.getInt(1) != 0) {
        throw new SQLException("Could not checkpoint confirmed snapshot");
      }
    }
  }

  private void writeSeal() throws IOException {
    var seal = sealFile(path).toAbsolutePath();
    var temporary = Files.createTempFile(seal.getParent(), "snapshot-seal-", ".tmp");
    try {
      Files.writeString(temporary, stamp(path));
      Files.move(temporary, seal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static void check(Statement sql) throws SQLException {
    try (var rows = sql.executeQuery("PRAGMA quick_check")) {
      if (!rows.next() || !"ok".equals(rows.getString(1))) {
        throw new SQLException("SQLite integrity check failed", null, 11);
      }
    }
  }

  private static Connection writable(Path path) throws SQLException {
    var db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
    try (var sql = db.createStatement()) {
      sql.execute("PRAGMA page_size=4096");
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("PRAGMA synchronous=NORMAL");
      sql.execute("PRAGMA cache_size=-8192");
      sql.execute("PRAGMA foreign_keys=ON");
      int version;
      try (var rows = sql.executeQuery("PRAGMA user_version")) {
        version = rows.getInt(1);
      }
      if (version != FORMAT) {
        db.setAutoCommit(false);
        for (var table : List.of("metadata_recorders", "metadata_objects", "metadata_literal_types", "metadata_catalog",
                                 "library_entries", "library_configs", "snapshot", "position_blocks", "blocks", "oscript_modules", "document_types", "declarations", "return_types",
                                 "dependencies", "target_modules", "documents")) {
          sql.execute("DROP TABLE IF EXISTS " + table);
        }
        sql.execute("CREATE TABLE documents(id INTEGER PRIMARY KEY,uri TEXT UNIQUE NOT NULL,mdo TEXT NOT NULL,"
          + "module TEXT NOT NULL,digest BLOB NOT NULL,container TEXT NOT NULL)");
        sql.execute("CREATE INDEX document_module ON documents(mdo,module)");
        sql.execute("CREATE TABLE snapshot(id INTEGER PRIMARY KEY CHECK(id=1),identity TEXT NOT NULL,source_count INTEGER NOT NULL)");
        sql.execute("CREATE TABLE target_modules(id INTEGER PRIMARY KEY,mdo TEXT NOT NULL,module TEXT NOT NULL,"
          + "UNIQUE(mdo,module))");
        sql.execute("CREATE TABLE blocks(doc INTEGER REFERENCES documents ON DELETE CASCADE,slot INTEGER,"
          + "target_module INTEGER NOT NULL REFERENCES target_modules,scope TEXT,kind INTEGER,name TEXT,data BLOB,"
          + "PRIMARY KEY(doc,slot)) WITHOUT ROWID");
        sql.execute("CREATE INDEX target ON blocks(target_module,scope,kind,name)");
        sql.execute("CREATE TABLE position_blocks(doc INTEGER REFERENCES documents ON DELETE CASCADE,start INTEGER,"
          + "seq INTEGER,data BLOB,PRIMARY KEY(doc,start,seq)) WITHOUT ROWID");
        sql.execute("CREATE TABLE library_entries(seq INTEGER PRIMARY KEY,uri TEXT,name TEXT,kind TEXT,origin TEXT,"
          + "implicit INTEGER,winner INTEGER)");
        sql.execute("CREATE TABLE library_configs(path TEXT PRIMARY KEY)");
        CachedDeclarations.create(sql);
        CachedOScriptModule.create(sql);
        CachedDocumentTypes.create(sql);
        CachedMetadataCatalog.create(sql);
        sql.execute("CREATE TABLE return_types(doc INTEGER REFERENCES documents ON DELETE CASCADE,method TEXT,"
          + "kind TEXT,name TEXT,PRIMARY KEY(doc,method,kind,name)) WITHOUT ROWID");
        // Keep the legacy table for tools that inspect the index. Navigation reads occurrences.
        sql.execute("CREATE TABLE dependencies(doc INTEGER REFERENCES documents ON DELETE CASCADE,method TEXT,"
          + "target_module INTEGER NOT NULL REFERENCES target_modules,target_method TEXT,"
          + "PRIMARY KEY(doc,method,target_module,target_method)) WITHOUT ROWID");
        sql.execute("PRAGMA user_version=" + FORMAT);
        db.commit();
        db.setAutoCommit(true);
      }
      return db;
    } catch (SQLException | RuntimeException failure) {
      db.close();
      throw failure;
    }
  }

  public synchronized boolean restore(String identity) {
    try (var sql = db.prepareStatement("SELECT 1 FROM snapshot WHERE identity=?")) {
      sql.setString(1, identity);
      try (var rows = sql.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
      }
      // Reject legacy single-slash file:/... rows written before external-root URI canonicalization.
      try (var check = db.createStatement();
           var malformed = check.executeQuery(
             "SELECT 1 FROM documents WHERE (uri >= 'file:/' AND uri < 'file://') OR (uri >= 'file:/0' AND uri < 'file:0') LIMIT 1")) {
        if (malformed.next()) {
          return false;
        }
      }
      diagnosticIdentity = identity;
      metadataAvailable = true;
      return true;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public @Nullable String confirmedIdentity() {
    return verified && !building ? diagnosticIdentity : null;
  }

  public synchronized Optional<String> storedIdentity() {
    try (var sql = db.createStatement();
         var rows = sql.executeQuery("SELECT identity FROM snapshot WHERE id=1")) {
      return rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
    } catch (SQLException failure) {
      return Optional.empty();
    }
  }

  public CachedDiagnostics diagnostics() {
    return diagnostics;
  }

  /** Live keys are process-local, so a result computed for edited text cannot survive a rebuild. */
  public synchronized @Nullable String diagnosticKey() {
    return building ? null : diagnosticIdentity == null
      ? diagnosticSession + "/" + generation
      : diagnosticIdentity;
  }

  public synchronized void invalidateDiagnosticKey() {
    diagnosticIdentity = null;
    generation++;
  }

  public synchronized void storeDiagnostics(String indexKey, String storageKey, List<CachedDiagnostics.Entry> entries) {
    if (indexKey.equals(diagnosticKey())) {
      diagnostics.write(storageKey, entries);
    }
  }

  public synchronized Optional<byte[]> documentFingerprint(URI uri) {
    try (var query = db.prepareStatement("SELECT digest FROM documents WHERE uri=?")) {
      query.setString(1, uri.toString());
      try (var row = query.executeQuery()) {
        return row.next() ? Optional.of(row.getBytes(1)) : Optional.empty();
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  /** Callers can depend transitively on the changed module. Direct callees can gain or lose uses. */
  public synchronized Set<URI> diagnosticNeighbors(URI uri) {
    var query = """
      WITH RECURSIVE callers(id) AS (
        SELECT id FROM documents WHERE uri=?
        UNION
        SELECT b.doc FROM callers c JOIN documents d ON d.id=c.id
          JOIN target_modules m ON m.mdo=d.mdo AND m.module=d.module JOIN blocks b ON b.target_module=m.id
      )
      SELECT d.uri FROM callers c JOIN documents d ON d.id=c.id
      UNION
      SELECT target.uri FROM documents source JOIN blocks b ON b.doc=source.id
        JOIN target_modules m ON m.id=b.target_module
        JOIN documents target ON target.mdo=m.mdo AND target.module=m.module
        WHERE source.uri=?
      """;
    try (var sql = db.prepareStatement(query)) {
      sql.setString(1, uri.toString());
      sql.setString(2, uri.toString());
      try (var rows = sql.executeQuery()) {
        var result = new LinkedHashSet<URI>();
        while (rows.next()) {
          result.add(URI.create(rows.getString(1)));
        }
        result.remove(uri);
        return result;
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public record Library(com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptLibraryIndex.LibraryEntry entry,
                        boolean winner) {}
  public record Catalog(List<Library> entries, List<Path> configs) {}

  public synchronized void saveCatalog(Catalog catalog) {
    transaction(() -> {
      invalidate();
      try (var sql = db.createStatement()) {
        sql.executeUpdate("DELETE FROM library_entries");
        sql.executeUpdate("DELETE FROM library_configs");
      }
      try (var sql = db.prepareStatement("INSERT INTO library_entries VALUES(NULL,?,?,?,?,?,?)")) {
        for (var item : catalog.entries()) {
          var entry = item.entry();
          sql.setString(1, entry.uri().toString());
          sql.setString(2, entry.qualifiedName());
          sql.setString(3, entry.kind().name());
          sql.setString(4, entry.libOrigin());
          sql.setBoolean(5, entry.implicit());
          sql.setBoolean(6, item.winner());
          sql.addBatch();
        }
        sql.executeBatch();
      }
      try (var sql = db.prepareStatement("INSERT INTO library_configs VALUES(?)")) {
        for (var path : catalog.configs()) {
          sql.setString(1, path.toString());
          sql.addBatch();
        }
        sql.executeBatch();
      }
    });
  }

  public synchronized Catalog catalog() {
    var entries = new ArrayList<Library>();
    var configs = new ArrayList<Path>();
    try (var sql = db.createStatement()) {
      try (var rows = sql.executeQuery("SELECT uri,name,kind,origin,implicit,winner FROM library_entries ORDER BY seq")) {
        while (rows.next()) {
          var kind = com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptLibraryIndex.EntryKind.valueOf(rows.getString(3));
          var entry = new com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptLibraryIndex.LibraryEntry(
            URI.create(rows.getString(1)), rows.getString(2), kind, rows.getString(4), rows.getBoolean(5));
          entries.add(new Library(entry, rows.getBoolean(6)));
        }
      }
      try (var rows = sql.executeQuery("SELECT path FROM library_configs")) {
        while (rows.next()) {
          configs.add(Path.of(rows.getString(1)));
        }
      }
      return new Catalog(entries, configs);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized void beginBuild() {
    finishBuild();
    invalidateDiagnosticKey();
    documentTypes.clear();
    metadataAvailable = false;
    exportingModules.invalidateAll();
    transaction(() -> {
      try (var sql = db.createStatement()) {
        sql.executeUpdate("DELETE FROM snapshot");
        sql.executeUpdate("DELETE FROM documents");
        sql.executeUpdate("DELETE FROM target_modules");
        CachedMetadataCatalog.clear(sql);
      }
    });
    editorChangedDuringBuild = false;
    buildFailed = false;
    freshBuild = true;
    builtDocuments = new HashSet<>();
    building = true;
  }

  public synchronized void enableManagedSources() {
    transaction(() -> {
      try (var sql = db.createStatement()) {
        sql.execute("CREATE TABLE IF NOT EXISTS managed_sources(doc INTEGER PRIMARY KEY REFERENCES documents ON DELETE CASCADE,"
          + "digest BLOB NOT NULL)");
      }
    });
    managedSources = true;
  }

  public synchronized Optional<byte[]> managedSourceDigest(URI uri) {
    if (!hasManagedSources()) {
      return Optional.empty();
    }
    try (var sql = db.prepareStatement("SELECT s.digest FROM managed_sources s JOIN documents d ON d.id=s.doc WHERE d.uri=?")) {
      sql.setString(1, uri.toString());
      try (var row = sql.executeQuery()) {
        return row.next() ? Optional.of(row.getBytes(1)) : Optional.empty();
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized boolean hasManagedSourcesTable() {
    return hasManagedSources();
  }

  public synchronized Map<URI, byte[]> allManagedSourceDigests() {
    if (!hasManagedSources()) {
      return Map.of();
    }
    var result = new HashMap<URI, byte[]>();
    try (var sql = db.createStatement();
         var rows = sql.executeQuery("SELECT d.uri, s.digest FROM managed_sources s JOIN documents d ON d.id=s.doc")) {
      while (rows.next()) {
        result.put(URI.create(rows.getString(1)), rows.getBytes(2));
      }
      return result;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized boolean matchesMetadataCatalog(CachedMetadataCatalog.Input input) {
    try {
      return CachedMetadataCatalog.matches(db, input);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  /**
   * Returns a deterministic fingerprint of all externally visible module facts:
   * MDO identity, exported/visible declarations, method return types, and document type.
   */
  public synchronized Optional<String> externalInterfaceFingerprint(URI uri) {
    try {
      var md = MessageDigest.getInstance("SHA-256");
      long docId;
      try (var sql = db.prepareStatement("SELECT id, mdo, module FROM documents WHERE uri=?")) {
        sql.setString(1, uri.toString());
        try (var row = sql.executeQuery()) {
          if (!row.next()) {
            return Optional.empty();
          }
          docId = row.getLong(1);
          updateHashString(md, row.getString(2));
          updateHashString(md, row.getString(3));
        }
      }
      md.update((byte) 1);
      try (var sql = db.prepareStatement("""
        SELECT canonical, kind, lookup_kind, exported, visible, resolution_scope
        FROM declarations
        WHERE doc=? AND (seq=0 OR exported=1 OR visible=1)
        ORDER BY canonical, kind, lookup_kind, resolution_scope, exported, visible
        """)) {
        sql.setLong(1, docId);
        try (var rows = sql.executeQuery()) {
          while (rows.next()) {
            updateHashString(md, rows.getString(1));
            updateHashInt(md, rows.getInt(2));
            updateHashInt(md, rows.getInt(3));
            updateHashInt(md, rows.getInt(4));
            updateHashInt(md, rows.getInt(5));
            updateHashString(md, rows.getString(6));
          }
        }
      }
      md.update((byte) 2);
      try (var sql = db.prepareStatement(
        "SELECT method, kind, name FROM return_types WHERE doc=? ORDER BY method, kind, name")) {
        sql.setLong(1, docId);
        try (var rows = sql.executeQuery()) {
          while (rows.next()) {
            updateHashString(md, rows.getString(1));
            updateHashString(md, rows.getString(2));
            updateHashString(md, rows.getString(3));
          }
        }
      }
      md.update((byte) 3);
      try (var sql = db.prepareStatement(
        "SELECT name, alias, language, data FROM document_types WHERE doc=?")) {
        sql.setLong(1, docId);
        try (var rows = sql.executeQuery()) {
          while (rows.next()) {
            updateHashString(md, rows.getString(1));
            updateHashString(md, rows.getString(2));
            updateHashString(md, rows.getString(3));
            byte[] data = rows.getBytes(4);
            updateHashInt(md, data == null ? -1 : data.length);
            if (data != null) {
              md.update(data);
            }
          }
        }
      }
      return Optional.of(HexFormat.of().formatHex(md.digest()));
    } catch (SQLException failure) {
      throw error(failure);
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  /**
   * True if this document can be referenced from other modules in the workspace
   * (either defines a document type or exposes exported/visible methods/variables on a real MDO module).
   */
  public synchronized boolean hasExternalExports(URI uri) {
    try {
      long docId;
      String mdo;
      String module;
      try (var sql = db.prepareStatement("SELECT id, mdo, module FROM documents WHERE uri=?")) {
        sql.setString(1, uri.toString());
        try (var row = sql.executeQuery()) {
          if (!row.next()) {
            return false;
          }
          docId = row.getLong(1);
          mdo = row.getString(2);
          module = row.getString(3);
        }
      }
      try (var sql = db.prepareStatement("SELECT 1 FROM document_types WHERE doc=? LIMIT 1")) {
        sql.setLong(1, docId);
        try (var row = sql.executeQuery()) {
          if (row.next()) {
            return true;
          }
        }
      }
      if (mdo == null || mdo.isEmpty() || ModuleType.UNKNOWN.name().equals(module)) {
        return false;
      }
      try (var sql = db.prepareStatement("""
        SELECT 1 FROM declarations
        WHERE doc=? AND seq<>0 AND (visible=1 OR (exported=1 AND kind IN (?,?,?,?,?)))
        LIMIT 1
        """)) {
        sql.setLong(1, docId);
        sql.setInt(2, SymbolKind.Method.getValue());
        sql.setInt(3, SymbolKind.Function.getValue());
        sql.setInt(4, SymbolKind.Constructor.getValue());
        sql.setInt(5, SymbolKind.Event.getValue());
        sql.setInt(6, SymbolKind.Variable.getValue());
        try (var row = sql.executeQuery()) {
          return row.next();
        }
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  private static void updateHashInt(MessageDigest md, int value) {
    md.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
  }

  private static void updateHashString(MessageDigest md, @Nullable String value) {
    if (value == null) {
      updateHashInt(md, -1);
    } else {
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      updateHashInt(md, bytes.length);
      md.update(bytes);
    }
  }

  private boolean hasManagedSources() {
    if (!managedSources) {
      try (var sql = db.createStatement(); var row = sql.executeQuery(
          "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='managed_sources'")) {
        managedSources = row.next();
      } catch (SQLException failure) {
        throw error(failure);
      }
    }
    return managedSources;
  }

  /** Exported symbols and functions can have consumers outside the known occurrence graph. */
  public synchronized boolean supportsPrivateProcedureDelta(URI uri) {
    var query = """
      SELECT 1 FROM declarations a JOIN documents d ON d.id=a.doc
      WHERE d.uri=? AND ((a.visible=1 OR (a.kind=? AND a.workspace_supported=1)) OR a.kind IN (?,?) OR (a.exported=1 AND a.kind IN (?,?,?))) LIMIT 1
      """;
    try (var sql = db.prepareStatement(query)) {
      sql.setString(1, uri.toString());
      sql.setInt(2, SymbolKind.Variable.getValue());
      sql.setInt(3, SymbolKind.Function.getValue());
      sql.setInt(4, SymbolKind.Constructor.getValue());
      sql.setInt(5, SymbolKind.Method.getValue());
      sql.setInt(6, SymbolKind.Event.getValue());
      sql.setInt(7, SymbolKind.Variable.getValue());
      try (var rows = sql.executeQuery()) {
        return !rows.next();
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized List<String> procedureNames(URI uri) {
    var query = """
      SELECT a.name FROM declarations a JOIN documents d ON d.id=a.doc
      WHERE d.uri=? AND a.kind IN (?,?) ORDER BY a.seq
      """;
    try (var sql = db.prepareStatement(query)) {
      sql.setString(1, uri.toString());
      sql.setInt(2, SymbolKind.Method.getValue());
      sql.setInt(3, SymbolKind.Event.getValue());
      try (var rows = sql.executeQuery()) {
        var names = new ArrayList<String>();
        while (rows.next()) {
          names.add(rows.getString(1));
        }
        return names;
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized void beginDelta() {
    finishBuild();
    invalidateDiagnosticKey();
    transaction(() -> {
      try (var sql = db.createStatement()) {
        sql.executeUpdate("DELETE FROM snapshot");
      }
    });
    editorChangedDuringBuild = false;
    buildFailed = false;
    startBuildWrites();
  }

  /**
   * Opens a single ACID WAL transaction on an already-verified snapshot so an in-place delta
   * can commit atomically or roll back without altering the base SQLite file.
   */
  public synchronized void beginAtomicDelta(String baseIdentity) {
    if (!verified || building) {
      throw new IllegalStateException("Atomic delta requires an idle verified snapshot");
    }
    try {
      if (readOnly) {
        var writer = writable(path);
        db.close();
        db = writer;
        readOnly = false;
      }
      try (var sql = db.createStatement()) {
        sql.execute("PRAGMA cache_size=-" + BUILD_CACHE_SIZE_KIB);
      }
      db.setAutoCommit(false);
      buildTransaction = true;
      atomicDelta = true;
      atomicBaseIdentity = baseIdentity;
      editorChangedDuringBuild = false;
      buildFailed = false;
      building = true;
      buildBatchDocuments = 0;
      buildBatchBytes = 0;
      invalidateDiagnosticKey();
      recentTypes.invalidateAll();
      exportingModules.invalidateAll();
      try (var sql = db.createStatement()) {
        sql.executeUpdate("DELETE FROM snapshot");
      }
      buildStatements = new WriteStatements(db);
    } catch (SQLException failure) {
      rollbackAtomicDeltaQuietly(failure);
      throw error(failure);
    }
  }

  /**
   * Commits an in-place ACID WAL delta, checkpoints dirty pages into the main SQLite file,
   * and closes all handles so the caller can atomically move the snapshot directory into place.
   */
  synchronized boolean commitAtomicDeltaAndClose(String identity, Set<URI> expected, int sourceCount)
    throws IOException {
    if (!atomicDelta || editorChangedDuringBuild || buildFailed) {
      rollbackAtomicDelta();
      return false;
    }
    try {
      closeBuildStatements();
      if (!matchesExpectedUris(expected)) {
        rollbackAtomicDelta();
        return false;
      }
      boolean inserted;
      try (var sql = db.prepareStatement("INSERT INTO snapshot SELECT 1,?,? WHERE (SELECT count(*) FROM documents)=?")) {
        sql.setString(1, identity);
        sql.setInt(2, sourceCount);
        sql.setInt(3, expected.size());
        inserted = sql.executeUpdate() == 1;
      }
      if (!inserted) {
        rollbackAtomicDelta();
        return false;
      }
      Files.deleteIfExists(sealFile(path));
      db.commit();
      db.setAutoCommit(true);
      buildTransaction = false;
      atomicDelta = false;
      atomicBaseIdentity = null;
      building = false;
      verified = false;
      diagnosticIdentity = null;
      try (var sql = db.createStatement()) {
        sql.execute("PRAGMA cache_size=-" + NORMAL_CACHE_SIZE_KIB);
      }
      checkpoint(db);
      diagnostics.close();
      db.close();
      if (!walIsEmpty(path)) {
        throw new IOException("Confirmed atomic delta WAL is not empty");
      }
      return true;
    } catch (SQLException failure) {
      if (atomicDelta) {
        rollbackAtomicDeltaQuietly(failure);
      }
      throw error(failure);
    }
  }

  public synchronized void rollbackAtomicDelta() {
    if (!atomicDelta) {
      return;
    }
    String baseIdentity = atomicBaseIdentity;
    try {
      closeBuildStatements();
      if (buildTransaction) {
        try {
          db.rollback();
        } finally {
          db.setAutoCommit(true);
          buildTransaction = false;
        }
      }
      try (var sql = db.createStatement()) {
        sql.execute("PRAGMA cache_size=-" + NORMAL_CACHE_SIZE_KIB);
      }
      checkpoint(db);
      db.close();
      db = openReader(path);
      readOnly = true;
      verified = baseIdentity != null && restore(baseIdentity);
      if (verified && walIsEmpty(path) && !sealed(path)) {
        writeSeal();
      }
    } catch (IOException | SQLException failure) {
      verified = false;
      diagnosticIdentity = null;
      throw failure instanceof SQLException sql ? error(sql) : new java.io.UncheckedIOException((IOException) failure);
    } finally {
      atomicDelta = false;
      atomicBaseIdentity = null;
      building = false;
      buildBatchDocuments = 0;
      buildBatchBytes = 0;
    }
  }

  private void rollbackAtomicDeltaQuietly(Throwable primary) {
    try {
      rollbackAtomicDelta();
    } catch (RuntimeException cleanup) {
      primary.addSuppressed(cleanup);
    }
  }

  /** Enable batching for file population after the workspace services and their catalogs are ready. */
  public synchronized void startBuildWrites() {
    if (buildStatements != null) {
      return;
    }
    try {
      applyBulkBuildPragmas();
    } catch (SQLException failure) {
      throw error(failure);
    }
    buildStatements = new WriteStatements(db);
    buildFailed = false;
    building = true;
  }

  private void applyBulkBuildPragmas() throws SQLException {
    if (bulkBuildPragmas || readOnly) {
      return;
    }
    try (var sql = db.createStatement()) {
      sql.execute("PRAGMA synchronous=OFF");
      sql.execute("PRAGMA cache_size=-" + BUILD_CACHE_SIZE_KIB);
      if (freshBuild) {
        sql.execute("PRAGMA journal_mode=OFF");
        journalDisabled = true;
        sql.execute("PRAGMA foreign_keys=OFF");
        foreignKeysDisabled = true;
      }
    }
    bulkBuildPragmas = true;
  }

  private void ensureForeignKeysEnabled() throws SQLException {
    if (!foreignKeysDisabled && !journalDisabled) {
      return;
    }
    commitBuildBatch(null);
    try (var sql = db.createStatement()) {
      if (journalDisabled) {
        sql.execute("PRAGMA journal_mode=WAL");
        journalDisabled = false;
      }
      if (foreignKeysDisabled) {
        sql.execute("PRAGMA foreign_keys=ON");
        foreignKeysDisabled = false;
      }
    }
    freshBuild = false;
  }

  private void restoreNormalPragmas() throws SQLException {
    if (!bulkBuildPragmas && !foreignKeysDisabled && !journalDisabled) {
      return;
    }
    if (!readOnly) {
      try (var sql = db.createStatement()) {
        if (journalDisabled) {
          sql.execute("PRAGMA journal_mode=WAL");
        }
        sql.execute("PRAGMA cache_size=-" + NORMAL_CACHE_SIZE_KIB);
        sql.execute("PRAGMA synchronous=NORMAL");
        sql.execute("PRAGMA foreign_keys=ON");
      }
    }
    bulkBuildPragmas = false;
    foreignKeysDisabled = false;
    journalDisabled = false;
  }

  public boolean isBuilding() {
    return building;
  }

  public synchronized Optional<CachedDocumentTypes.Lookup> documentTypeDetails(String name, Language configurationLanguage) {
    if (!verified) {
      return Optional.empty();
    }
    try {
      return documentTypes.read(db, name, configurationLanguage);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<CachedMetadataCatalog.Header> metadataCatalogHeader() {
    try {
      return metadataAvailable ? CachedMetadataCatalog.header(db) : Optional.empty();
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<CachedMetadataCatalog.GlobalNames> metadataGlobalNames() {
    if (!metadataAvailable) {
      return Optional.empty();
    }
    try {
      return CachedMetadataCatalog.globalNames(db);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized List<URI> libraryModuleUris() {
    var uris = new ArrayList<URI>();
    try (var sql = db.createStatement();
         var rows = sql.executeQuery("SELECT DISTINCT uri FROM library_entries WHERE kind='MODULE' ORDER BY uri")) {
      while (rows.next()) {
        uris.add(URI.create(rows.getString(1)));
      }
      return uris;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public Optional<CachedMetadataCatalog.MetadataObject> metadataObject(MDOType kind, String name) {
    return lookupMetadataObject(kind, name).map(CachedMetadataCatalog.ObjectLookup::object);
  }

  public synchronized Optional<CachedMetadataCatalog.ObjectLookup> lookupMetadataObject(MDOType kind, String name) {
    if (!metadataAvailable) {
      return Optional.empty();
    }
    try {
      return CachedMetadataCatalog.lookupObject(db, kind, name);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized List<CachedMetadataCatalog.MetadataObject> metadataObjects(MDOType kind) {
    try {
      return metadataAvailable ? CachedMetadataCatalog.objects(db, kind) : List.of();
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized List<URI> exportingModuleCandidates(String name) {
    var canonical = name.toLowerCase(Locale.ENGLISH);
    var cached = exportingModules.getIfPresent(canonical);
    if (cached != null) {
      return cached;
    }
    try {
      var candidates = List.copyOf(CachedDeclarations.exportingModuleCandidates(db, canonical));
      exportingModules.put(canonical, candidates);
      return candidates;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<List<String>> metadataRecorders(String register) {
    if (!metadataAvailable) {
      return Optional.empty();
    }
    try {
      return CachedMetadataCatalog.recorders(db, register);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<CachedDocumentTypes.Lookup> metadataTypeDetails(MDOType kind, String name,
                                                                              Language language) {
    if (!verified) {
      return Optional.empty();
    }
    try {
      return CachedMetadataCatalog.typeDetails(db, kind, name, language);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<CachedDocumentTypes.Lookup> literalTypeDetails(String name, Language language) {
    if (!verified) {
      return Optional.empty();
    }
    try {
      return CachedMetadataCatalog.literalType(db, name, language);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized void rememberMissingDocumentType(String name, Language configurationLanguage) {
    if (verified) {
      documentTypes.rememberMissing(name, configurationLanguage);
    }
  }

  public synchronized int sourceCount() {
    try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT source_count FROM snapshot")) {
      return row.next() ? row.getInt(1) : 0;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public boolean publish(String identity, int expected) {
    return publish(identity, expected, expected);
  }

  public boolean publish(String identity, int expected, int sourceCount) {
    return publish(identity, expected, sourceCount, null);
  }

  public synchronized boolean publish(
    String identity, int expected, int sourceCount, CachedMetadataCatalog.@Nullable Input metadata
  ) {
    return publish(identity, expected, null, sourceCount, metadata);
  }

  public synchronized boolean publish(
    String identity, Set<URI> expected, int sourceCount, CachedMetadataCatalog.@Nullable Input metadata
  ) {
    return publish(identity, expected.size(), expected, sourceCount, metadata);
  }

  private boolean publish(
    String identity, int expectedCount, @Nullable Set<URI> expected, int sourceCount,
    CachedMetadataCatalog.@Nullable Input metadata
  ) {
    if (editorChangedDuringBuild || buildFailed) {
      building = false;
      return false;
    }
    finishBuildWrites();
    boolean[] published = {false};
    transaction(() -> {
      if (expected != null && !matchesExpectedUris(expected)) {
        return;
      }
      if (metadata != null) {
        CachedMetadataCatalog.write(db, metadata);
      }
      try (var sql = db.createStatement()) {
        check(sql);
      }
      try (var sql = db.prepareStatement("INSERT INTO snapshot SELECT 1,?,? WHERE (SELECT count(*) FROM documents)=?")) {
        sql.setString(1, identity);
        sql.setInt(2, sourceCount);
        sql.setInt(3, expectedCount);
        published[0] = sql.executeUpdate() == 1;
      }
    });
    building = false;
    verified = published[0];
    metadataAvailable = published[0];
    diagnosticIdentity = published[0] ? identity : null;
    return published[0];
  }

  private boolean matchesExpectedUris(Set<URI> expected) throws SQLException {
    try (var sql = db.createStatement(); var rows = sql.executeQuery("SELECT uri FROM documents")) {
      int count = 0;
      while (rows.next()) {
        if (!expected.contains(URI.create(rows.getString(1)))) {
          return false;
        }
        count++;
      }
      return count == expected.size();
    }
  }

  public synchronized void finishBuildWrites() {
    try {
      commitBuildBatch(null);
      closeBuildStatements();
      restoreNormalPragmas();
      freshBuild = false;
      builtDocuments = null;
    } catch (SQLException failure) {
      abortBuild(failure);
      throw error(failure);
    }
  }

  public synchronized void finishBuild() {
    if (atomicDelta) {
      rollbackAtomicDelta();
      return;
    }
    try {
      finishBuildWrites();
    } finally {
      building = false;
    }
  }

  public synchronized void abortBuild(Throwable failure) {
    if (atomicDelta) {
      rollbackAtomicDeltaQuietly(failure);
      return;
    }
    rollbackBuildBatch(failure);
    try {
      closeBuildStatements();
      restoreNormalPragmas();
    } catch (SQLException cleanup) {
      failure.addSuppressed(cleanup);
    } finally {
      freshBuild = false;
      builtDocuments = null;
      building = false;
    }
  }

  private void closeBuildStatements() throws SQLException {
    var statements = buildStatements;
    buildStatements = null;
    if (statements != null) {
      statements.close();
    }
  }

  public record Document(URI uri, String mdo, ModuleType module, byte[] digest) {}

  public record ModuleDeclaration(com.github._1c_syntax.bsl.languageserver.context.symbol.ModuleSymbol module,
                                  boolean iterable) {}

  public record NamedMethod(String name, SymbolKind kind, org.eclipse.lsp4j.Range range,
                            int commentFirst, int commentLast) {}

  /** A null method in a completed lookup means the saved document has no declaration with this name. */
  public record NamedMethodLookup(@Nullable NamedMethod method) {}

  /** Returns a unique module-level method or a confirmed absence. Other matches need live resolution. */
  public synchronized Optional<NamedMethodLookup> namedMethod(URI uri, String name) {
    try (var sql = db.prepareStatement("""
      SELECT d.name,d.kind,d.sl,d.sc,d.el,d.ec,d.comment_first,d.comment_last
      FROM declarations d JOIN documents doc ON doc.id=d.doc
      WHERE doc.uri=? AND d.supported=1 AND d.seq<>0
      """)) {
      sql.setString(1, uri.toString());
      NamedMethod found = null;
      try (var rows = sql.executeQuery()) {
        while (rows.next()) {
          // SQLite NOCASE only folds ASCII. Preserve the tool's Java equalsIgnoreCase semantics.
          String candidate = rows.getString(1);
          if (!candidate.equalsIgnoreCase(name)) {
            continue;
          }
          int first = rows.getInt(7);
          if (rows.wasNull() || found != null) {
            return Optional.empty();
          }
          found = new NamedMethod(candidate, SymbolKind.forValue(rows.getInt(2)),
            Ranges.create(rows.getInt(3), rows.getInt(4), rows.getInt(5), rows.getInt(6)), first, rows.getInt(8));
        }
      }
      return found != null || contains(uri) ? Optional.of(new NamedMethodLookup(found)) : Optional.empty();
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<ModuleDeclaration> moduleDeclaration(URI uri, java.util.function.Supplier<DocumentContext> owner) {
    try {
      return CachedDeclarations.moduleDeclaration(db, uri, owner);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized List<Document> documents() {
    try (var sql = db.createStatement(); var rows = sql.executeQuery("SELECT uri,mdo,module,digest FROM documents ORDER BY id")) {
      var result = new ArrayList<Document>();
      while (rows.next()) {
        result.add(new Document(URI.create(rows.getString(1)), rows.getString(2),
          ModuleType.valueOf(rows.getString(3)), rows.getBytes(4)));
      }
      return result;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized void remove(URI uri) {
    editorChangedDuringBuild |= building;
    transaction(() -> {
      invalidate();
      delete(uri);
    });
  }

  /** Removes a deleted file during a managed delta build without marking an editor conflict. */
  public synchronized void removeBuildDocument(URI uri) {
    var writer = buildStatements;
    if (!building || writer == null) {
      throw new IllegalStateException("Managed delta build is not active");
    }
    try {
      if (foreignKeysDisabled) {
        ensureForeignKeysEnabled();
      }
      if (!buildTransaction) {
        db.setAutoCommit(false);
        buildTransaction = true;
      }
      invalidate();
      delete(writer.get(DELETE_DOCUMENT), uri);
      writer.clearParameters();
      buildBatchDocuments++;
      if (!atomicDelta && buildBatchDocuments >= BUILD_BATCH_DOCUMENTS) {
        commitBuildBatch(null);
      }
    } catch (SQLException failure) {
      rollbackBuildBatch(failure);
      throw error(failure);
    } catch (RuntimeException | Error failure) {
      rollbackBuildBatch(failure);
      throw failure;
    }
  }

  private void invalidate() throws SQLException {
    invalidateDiagnosticKey();
    recentTypes.invalidateAll();
    exportingModules.invalidateAll();
    if (!building) {
      documentTypes.clear();
      try (var sql = db.createStatement()) {
        sql.executeUpdate("DELETE FROM snapshot");
        // Persisted returns depend only on literals in their own function body.
        // Deleting the document cascades to those results and any legacy outgoing edges.
      }
    }
  }

  private void delete(URI uri) throws SQLException {
    try (var sql = db.prepareStatement(DELETE_DOCUMENT)) {
      delete(sql, uri);
    }
  }

  private static void delete(PreparedStatement sql, URI uri) throws SQLException {
    sql.setString(1, uri.toString());
    sql.executeUpdate();
  }

  public void replace(DocumentContext context, List<SymbolOccurrence> occurrences) {
    replace(context, occurrences, Map.of());
  }

  public void replace(DocumentContext context, List<SymbolOccurrence> occurrences, Map<String, TypeSet> returns) {
    replace(context, occurrences, returns, null);
  }

  public void replace(DocumentContext context, List<SymbolOccurrence> occurrences, Map<String, TypeSet> returns,
                      CachedDocumentTypes.@Nullable Entry type) {
    replace(prepare(context, occurrences, returns, type));
  }

  /** Prepare detached values under the document lock. */
  public PreparedDocument prepare(DocumentContext context, List<SymbolOccurrence> occurrences,
                                  Map<String, TypeSet> returns, CachedDocumentTypes.@Nullable Entry type) {
    var event = new ReferenceWriteEvent();
    boolean recording = event.isEnabled();
    long started = recording ? System.nanoTime() : 0;
    if (recording) {
      event.begin();
      event.occurrences = occurrences.size();
    }
    var blocks = prepareBlocks(occurrences);
    var uri = context.getUri();
    var mdo = context.getMdoRef();
    var module = context.getModuleType();
    var digest = context.getContentFingerprint();
    var container = CachedDeclarations.containerName(context);
    var declarations = CachedDeclarations.prepare(context);
    var iterable = CachedOScriptModule.prepare(context);
    var owner = context.getServerContext();
    int version = context.getVersion();
    boolean editor = version != 0 || owner != null && owner.isDocumentOpened(context);
    long bytes = 64 + textBytes(uri.toString()) + textBytes(mdo) + textBytes(container)
      + blocks.payloadBytes() + (type == null ? 0 : type.data().length + textBytes(type.name()) + textBytes(type.alias()));
    for (var row : declarations) {
      bytes += row.payloadBytes();
    }
    for (var entry : returns.entrySet()) {
      long methodBytes = textBytes(entry.getKey());
      for (var ref : entry.getValue().refs()) {
        bytes += 32 + methodBytes + textBytes(ref.qualifiedName());
      }
    }
    if (recording) {
      event.preparation = System.nanoTime() - started;
      event.preparedBytes = bytes;
    }
    return new PreparedDocument(uri, mdo, module, digest, context.getManagedSourceDigest(), container, version, editor, blocks, declarations,
      Map.copyOf(returns), type, iterable, bytes, recording ? event : null);
  }

  /** The caller still owns the lock for the revision that supplied these values. */
  public void replace(PreparedDocument document) {
    var event = document.event;
    long prepared = event == null ? 0 : System.nanoTime();
    synchronized (this) {
      long acquired = event == null ? 0 : System.nanoTime();
      var statements = buildStatements;
      if (building && !document.editor && statements != null) {
        writeBuildDocument(document, statements);
      } else {
        editorChangedDuringBuild |= building && document.editor;
        transaction(() -> {
          try (var writer = new WriteStatements(db)) {
            writeDocument(document, writer, false);
          }
        }, event);
      }
      if (event != null) {
        event.writerWait = acquired - prepared;
        event.transaction = System.nanoTime() - acquired;
      }
    }
    if (event != null) {
      event.commit();
    }
  }

  public static final class PreparedDocument {
    private final URI uri;
    private final String mdo;
    private final ModuleType module;
    private final byte[] digest;
    private final byte @Nullable [] managedDigest;
    private final String container;
    private final int version;
    private final boolean editor;
    private final PreparedBlocks blocks;
    private final List<CachedDeclarations.Declaration> declarations;
    private final Map<String, TypeSet> returns;
    private final CachedDocumentTypes.@Nullable Entry type;
    private final @Nullable Boolean iterable;
    private final long bytes;
    private final @Nullable ReferenceWriteEvent event;

    private PreparedDocument(URI uri, String mdo, ModuleType module, byte[] digest,
                             byte @Nullable [] managedDigest, String container, int version,
                             boolean editor, PreparedBlocks blocks,
                             List<CachedDeclarations.Declaration> declarations,
                             Map<String, TypeSet> returns, CachedDocumentTypes.@Nullable Entry type,
                             @Nullable Boolean iterable, long bytes, @Nullable ReferenceWriteEvent event) {
      this.uri = uri;
      this.mdo = mdo;
      this.module = module;
      this.digest = digest;
      this.managedDigest = managedDigest;
      this.container = container;
      this.version = version;
      this.editor = editor;
      this.blocks = blocks;
      this.declarations = declarations;
      this.returns = returns;
      this.type = type;
      this.iterable = iterable;
      this.bytes = bytes;
      this.event = event;
    }

    public boolean matches(DocumentContext document) {
      return uri.equals(document.getUri()) && version == document.getVersion()
        && java.util.Arrays.equals(digest, document.getContentFingerprint());
    }

    public long payloadBytes() {
      return bytes;
    }
  }

  private void writeDocument(PreparedDocument document, WriteStatements writer, boolean skipDelete) throws SQLException {
    invalidate();
    if (!skipDelete) {
      delete(writer.get(DELETE_DOCUMENT), document.uri);
    }
    long doc;
    var sql = writer.get("INSERT INTO documents(uri,mdo,module,digest,container) VALUES(?,?,?,?,?) RETURNING id");
    sql.setString(1, document.uri.toString());
    sql.setString(2, document.mdo);
    sql.setString(3, document.module.name());
    sql.setBytes(4, document.digest);
    sql.setString(5, document.container);
    try (var row = sql.executeQuery()) {
      row.next();
      doc = row.getLong(1);
    }
    if (document.managedDigest != null && hasManagedSources()) {
      var source = writer.get("INSERT INTO managed_sources VALUES(?,?)");
      source.setLong(1, doc);
      source.setBytes(2, document.managedDigest);
      source.executeUpdate();
    }
    if (!document.blocks.symbols().isEmpty()) {
      writeBlocks(doc, document.blocks, writer);
    }
    if (!document.returns.isEmpty()) {
      writeTypes(doc, document.returns, writer.get("INSERT INTO return_types VALUES(?,?,?,?)"));
    }
    CachedDeclarations.write(writer.get(CachedDeclarations.INSERT), doc, document.declarations, document.event);
    CachedOScriptModule.write(db, doc, document.iterable);
    if (document.type != null) {
      CachedDocumentTypes.write(db, doc, document.type);
    }
  }

  private void writeBuildDocument(PreparedDocument document, WriteStatements writer) {
    if (buildFailed) {
      throw new IllegalStateException("SQLite reference index build failed");
    }
    try {
      boolean skipDelete = freshBuild && builtDocuments != null && builtDocuments.add(document.uri);
      if (!skipDelete && foreignKeysDisabled) {
        ensureForeignKeysEnabled();
      }
      if (!atomicDelta && buildBatchBytes + document.bytes > BUILD_BATCH_BYTES) {
        commitBuildBatch(document.event);
      }
      if (!buildTransaction) {
        db.setAutoCommit(false);
        buildTransaction = true;
      }
      writeDocument(document, writer, skipDelete);
      writer.clearParameters();
      buildBatchDocuments++;
      buildBatchBytes += document.bytes;
      if (!atomicDelta && (buildBatchDocuments >= BUILD_BATCH_DOCUMENTS || buildBatchBytes >= BUILD_BATCH_BYTES)) {
        commitBuildBatch(document.event);
      }
    } catch (SQLException failure) {
      rollbackBuildBatch(failure);
      throw error(failure);
    } catch (RuntimeException | Error failure) {
      rollbackBuildBatch(failure);
      throw failure;
    }
  }

  private void commitBuildBatch(@Nullable ReferenceWriteEvent event) throws SQLException {
    if (!buildTransaction) {
      return;
    }
    try {
      long start = event == null ? 0 : System.nanoTime();
      db.commit();
      db.setAutoCommit(true);
      if (event != null) {
        event.commitTime += System.nanoTime() - start;
      }
      resetBuildBatch();
    } catch (SQLException failure) {
      rollbackBuildBatch(failure);
      throw failure;
    }
  }

  private void rollbackBuildBatch(Throwable failure) {
    buildFailed = true;
    if (!buildTransaction) {
      return;
    }
    try {
      db.rollback();
      db.setAutoCommit(true);
    } catch (SQLException cleanup) {
      failure.addSuppressed(cleanup);
      try {
        db.close();
      } catch (SQLException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
    } finally {
      resetBuildBatch(true);
      recentTypes.invalidateAll();
      exportingModules.invalidateAll();
    }
  }

  private void resetBuildBatch() {
    resetBuildBatch(false);
  }

  private void resetBuildBatch(boolean clearTargetIds) {
    buildTransaction = false;
    buildBatchDocuments = 0;
    buildBatchBytes = 0;
    if (clearTargetIds) {
      var statements = buildStatements;
      if (statements != null) {
        statements.targetIds.clear();
      }
    }
  }

  static long textBytes(@Nullable String text) {
    return text == null ? 0 : 3L * text.length();
  }

  private static void writeTypes(long doc, Map<String, TypeSet> returns, PreparedStatement sql) throws SQLException {
    int rows = 0;
    for (var entry : returns.entrySet()) {
      for (var ref : entry.getValue().refs()) {
        sql.setLong(1, doc);
        sql.setString(2, entry.getKey());
        sql.setString(3, ref.kind().name());
        sql.setString(4, ref.qualifiedName());
        sql.addBatch();
        if (++rows == PAGE_INSERT_BATCH) {
          sql.executeLargeBatch();
          rows = 0;
        }
      }
    }
    if (rows != 0) {
      sql.executeLargeBatch();
    }
  }

  public synchronized Optional<TypeSet> returnTypes(URI uri, String method) {
    try (var sql = db.prepareStatement("SELECT t.kind,t.name FROM return_types t JOIN documents d ON d.id=t.doc "
        + "WHERE d.uri=? AND t.method=?")) {
      sql.setString(1, uri.toString());
      sql.setString(2, method.toLowerCase(Locale.ROOT));
      try (var rows = sql.executeQuery()) {
        var refs = new ArrayList<TypeRef>();
        while (rows.next()) {
          refs.add(new TypeRef(TypeKind.valueOf(rows.getString(1)), rows.getString(2)));
        }
        return refs.isEmpty() ? Optional.empty() : Optional.of(TypeSet.of(refs));
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  /** Bounded on-demand inference. A concurrent document edit makes an in-flight answer uncacheable. */
  public TypeSet infer(URI uri, String name, boolean reusable,
                       java.util.function.Supplier<com.github._1c_syntax.bsl.languageserver.types.index.MethodReturnTypeIndexer.ComputedReturnTypes> body) {
    var key = new MethodKey(uri, name.toLowerCase(Locale.ROOT));
    long revision;
    synchronized (this) {
      revision = generation;
      var cached = reusable ? recentTypes.getIfPresent(key) : null;
      if (cached != null) {
        return cached;
      }
    }
    var active = activeMethods.get();
    if (active.size() >= 10 || !active.add(key)) {
      return TypeSet.EMPTY;
    }
    try {
      var computed = body.get();
      var types = computed.types();
      if (active.size() == 1 && reusable && !computed.incomplete() && !types.isEmpty()
          && types.lazyFields().isEmpty() && types.lazyElements().isEmpty() && types.localFields().isEmpty()
          && types.elementTypes().isEmpty() && types.describedTypes().isEmpty()
          && computed.consulted().isEmpty()) {
        synchronized (this) {
          if (revision == generation) {
            recentTypes.put(key, types);
          }
        }
      }
      return types;
    } finally {
      active.remove(key);
      if (active.isEmpty()) {
        activeMethods.remove();
      }
    }
  }

  public synchronized boolean contains(URI uri) {
    try (var sql = db.prepareStatement("SELECT 1 FROM documents WHERE uri=?")) {
      sql.setString(1, uri.toString());
      try (var row = sql.executeQuery()) {
        return row.next();
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  private record TargetModule(String mdo, ModuleType module) {
    static TargetModule of(Symbol symbol) {
      return new TargetModule(symbol.mdoRef(), symbol.moduleType());
    }
  }

  /** Statements belong to the writer connection. IDs are reused only within its current transaction. */
  private static final class WriteStatements implements AutoCloseable {
    private final Connection connection;
    private final Map<String, PreparedStatement> statements = new HashMap<>();
    private final Map<TargetModule, Long> targetIds = new HashMap<>();

    private WriteStatements(Connection connection) {
      this.connection = connection;
    }

    PreparedStatement get(String query) throws SQLException {
      var sql = statements.get(query);
      if (sql == null) {
        sql = connection.prepareStatement(query);
        statements.put(query, sql);
      }
      return sql;
    }

    long targetId(Symbol symbol) throws SQLException {
      var key = TargetModule.of(symbol);
      var known = targetIds.get(key);
      if (known != null) {
        return known;
      }
      var find = get("SELECT id FROM target_modules WHERE mdo=? AND module=?");
      find.setString(1, key.mdo());
      find.setString(2, key.module().name());
      long id;
      try (var row = find.executeQuery()) {
        if (row.next()) {
          id = row.getLong(1);
          targetIds.put(key, id);
          return id;
        }
      }
      var insert = get("INSERT INTO target_modules(mdo,module) VALUES(?,?) RETURNING id");
      insert.setString(1, key.mdo());
      insert.setString(2, key.module().name());
      try (var row = insert.executeQuery()) {
        row.next();
        id = row.getLong(1);
      }
      targetIds.put(key, id);
      return id;
    }

    void clearParameters() throws SQLException {
      for (var sql : statements.values()) {
        sql.clearParameters();
      }
    }

    @Override
    public void close() throws SQLException {
      SQLException failure = null;
      for (var sql : statements.values()) {
        try {
          sql.close();
        } catch (SQLException closeFailure) {
          if (failure == null) {
            failure = closeFailure;
          } else {
            failure.addSuppressed(closeFailure);
          }
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  private record Entry(SymbolOccurrence occurrence, int slot, int index) {
    long start() {
      return position(occurrence.startLine(), occurrence.startCharacter());
    }
  }

  private record SymbolPage(Symbol symbol, byte[] data) {}
  private record PositionPage(long start, int seq, byte[] data) {}

  private record PreparedBlocks(List<SymbolPage> symbols, List<PositionPage> positions) {
    long payloadBytes() {
      long bytes = 0;
      for (var page : symbols) {
        var symbol = page.symbol();
        bytes += 48 + page.data().length + textBytes(symbol.mdoRef()) + textBytes(symbol.scopeName())
          + textBytes(symbol.symbolName());
      }
      for (var page : positions) {
        bytes += 32 + page.data().length;
      }
      return bytes;
    }
  }

  private static PreparedBlocks prepareBlocks(List<SymbolOccurrence> occurrences) {
    var positions = new ArrayList<Entry>(occurrences.size());
    record Block(int slot, Symbol symbol, List<SymbolOccurrence> values) {}
    var blocks = new ArrayList<Block>();
    var current = new HashMap<Symbol, Block>();
    var unique = new HashSet<SymbolOccurrence>();
    for (var occurrence : occurrences) {
      if (!unique.add(occurrence)) {
        continue;
      }
      var symbol = occurrence.symbol();
      var block = current.get(symbol);
      if (block == null || block.values().size() == SYMBOL_PAGE_ENTRIES) {
        block = new Block(blocks.size(), symbol, new ArrayList<>());
        current.put(symbol, block);
        blocks.add(block);
      }
      positions.add(new Entry(occurrence, block.slot(), block.values().size()));
      block.values().add(occurrence);
    }
    var symbols = new ArrayList<SymbolPage>(blocks.size());
    for (var block : blocks) {
      symbols.add(new SymbolPage(block.symbol(), OccurrenceBlock.encode(block.values())));
    }
    positions.sort(Comparator.comparingLong(Entry::start));
    var pages = new ArrayList<PositionPage>();
    for (int base = 0; base < positions.size(); base += POSITION_PAGE_ENTRIES) {
      int end = Math.min(base + POSITION_PAGE_ENTRIES, positions.size());
      var buffer = ByteBuffer.allocate((end - base) * ENTRY_BYTES);
      for (int i = base; i < end; i++) {
        var entry = positions.get(i);
        buffer.putLong(entry.start()).putInt(entry.slot()).putInt(entry.index());
      }
      pages.add(new PositionPage(positions.get(base).start(), base, buffer.array()));
    }
    return new PreparedBlocks(symbols, pages);
  }

  private static void writeBlocks(long doc, PreparedBlocks blocks, WriteStatements writer) throws SQLException {
    var sql = writer.get("INSERT INTO blocks VALUES(?,?,?,?,?,?,?)");
    int slot = 0;
    for (var page : blocks.symbols()) {
      sql.setLong(1, doc);
      sql.setInt(2, slot);
      sql.setLong(3, writer.targetId(page.symbol()));
      sql.setString(4, page.symbol().scopeName());
      sql.setInt(5, page.symbol().symbolKind().getValue());
      sql.setString(6, page.symbol().symbolName());
      sql.setBytes(7, page.data());
      sql.addBatch();
      if (++slot % PAGE_INSERT_BATCH == 0 || slot == blocks.symbols().size()) {
        sql.executeLargeBatch();
      }
    }

    sql = writer.get("INSERT INTO position_blocks VALUES(?,?,?,?)");
    int position = 0;
    for (var page : blocks.positions()) {
      sql.setLong(1, doc);
      sql.setLong(2, page.start());
      sql.setInt(3, page.seq());
      sql.setBytes(4, page.data());
      sql.addBatch();
      if (++position % PAGE_INSERT_BATCH == 0 || position == blocks.positions().size()) {
        sql.executeLargeBatch();
      }
    }
  }

  private static void bindSymbol(PreparedStatement sql, int i, Symbol symbol) throws SQLException {
    sql.setString(i, symbol.mdoRef());
    sql.setString(i + 1, symbol.moduleType().name());
    sql.setString(i + 2, symbol.scopeName());
    sql.setInt(i + 3, symbol.symbolKind().getValue());
    sql.setString(i + 4, symbol.symbolName());
  }

  private static long position(int line, int character) {
    return ((long) line << 32) | Integer.toUnsignedLong(character);
  }

  public synchronized Optional<SymbolOccurrence> at(URI uri, Position cursor) {
    long position = position(cursor.getLine(), cursor.getCharacter());
    try (var page = db.prepareStatement("SELECT p.doc,p.data FROM position_blocks p JOIN documents d ON d.id=p.doc "
          + "WHERE d.uri=? AND p.start<=? ORDER BY p.start DESC,p.seq DESC LIMIT 1")) {
      page.setString(1, uri.toString());
      page.setLong(2, position);
      try (var rows = page.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        var buffer = ByteBuffer.wrap(rows.getBytes(2));
        int offset = buffer.limit() - ENTRY_BYTES;
        while (buffer.getLong(offset) > position) {
          offset -= ENTRY_BYTES;
        }
        try (var sql = db.prepareStatement(BLOCK_SELECT + "WHERE b.doc=? AND b.slot=?")) {
          sql.setLong(1, rows.getLong(1));
          sql.setInt(2, buffer.getInt(offset + Long.BYTES));
          try (var row = sql.executeQuery()) {
            if (!row.next()) {
              throw new SQLException("Position block points to missing symbol");
            }
            var found = unpack(row).get(buffer.getInt(offset + Long.BYTES + Integer.BYTES));
            return Optional.of(found).filter(value -> Ranges.containsPosition(value.range(), cursor));
          }
        }
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized List<SymbolOccurrence> from(URI uri) {
    try (var sql = db.prepareStatement(BLOCK_SELECT + "WHERE d.uri=? ORDER BY b.slot")) {
      sql.setString(1, uri.toString());
      var result = readBlocks(sql);
      result.sort(Comparator.comparingInt(SymbolOccurrence::startLine).thenComparingInt(SymbolOccurrence::startCharacter));
      return result;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized List<SymbolOccurrence> to(Symbol symbol) {
    try (var sql = db.prepareStatement(BLOCK_SELECT + "WHERE m.mdo=? AND m.module=? AND b.scope=? AND b.kind=? AND b.name=?")) {
      bindSymbol(sql, 1, symbol);
      var result = readBlocks(sql);
      result.sort(SymbolOccurrence.COMPARATOR);
      return result;
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  private static List<SymbolOccurrence> readBlocks(PreparedStatement sql) throws SQLException {
    var result = new ArrayList<SymbolOccurrence>();
    try (var rows = sql.executeQuery()) {
      while (rows.next()) {
        result.addAll(unpack(rows));
      }
    }
    return result;
  }

  private static List<SymbolOccurrence> unpack(ResultSet row) throws SQLException {
    var symbol = new Symbol(row.getString(2), ModuleType.valueOf(row.getString(3)), row.getString(4),
      SymbolKind.forValue(row.getInt(5)), row.getString(6));
    return OccurrenceBlock.decode(row.getBytes(7), URI.create(row.getString(1)), symbol);
  }

  public synchronized List<com.github._1c_syntax.bsl.languageserver.types.index.Entry> workspaceSymbols(
    String first, String fragment, org.eclipse.lsp4j.jsonrpc.CancelChecker cancel) {
    try {
      return CachedDeclarations.workspaceSymbols(db, first, fragment, cancel);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<List<DocumentSymbol>> outline(URI uri) {
    try (var sql = db.prepareStatement("SELECT id FROM documents WHERE uri=?")) {
      sql.setString(1, uri.toString());
      try (var row = sql.executeQuery()) {
        return row.next() ? Optional.of(CachedDeclarations.outline(db, row.getLong(1))) : Optional.empty();
      }
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public record Navigation(CachedDeclarations.Target target, org.eclipse.lsp4j.Range origin) {}

  public synchronized boolean hasIndexedSymbol(URI uri, Position position) {
    try {
      return at(uri, position).isPresent() || CachedDeclarations.selection(db, uri, position).isPresent();
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public record CallHierarchy(@Nullable CallHierarchyItem target, List<CallHierarchyIncomingCall> incoming,
                              List<CallHierarchyOutgoingCall> outgoing) {
    public static final Comparator<CallHierarchyItem> ITEM_ORDER = Comparator
      .comparing(CallHierarchyItem::getDetail)
      .thenComparing(CallHierarchyItem::getSelectionRange, Ranges::compare);
  }

  public synchronized Optional<CallHierarchy> callHierarchy(URI uri, Position cursor, boolean bsl, Predicate<URI> owns) {
    if (!verified) {
      return Optional.empty();
    }
    try {
      return CachedCallHierarchy.read(this, db, uri, cursor, bsl, owns);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<Navigation> resolve(URI uri, Position cursor) {
    try {
      var found = at(uri, cursor);
      if (found.isPresent()) {
        var occurrence = found.get();
        if ("$self".equals(occurrence.symbol().scopeName())) {
          return Optional.empty();
        }
        return CachedDeclarations.resolve(db, occurrence.symbol(), uri)
          .map(target -> new Navigation(target, occurrence.range()));
      }
      return CachedDeclarations.selection(db, uri, cursor).map(target -> new Navigation(target, target.selection()));
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  public synchronized Optional<List<org.eclipse.lsp4j.Location>> references(URI uri, Position cursor,
                                                                             boolean includeDeclaration) {
    return resolve(uri, cursor).map(navigation -> {
      var target = navigation.target();
      var locations = new ArrayList<org.eclipse.lsp4j.Location>();
      for (var occurrence : to(target.key())) {
        if (target.exported() || target.uri().equals(occurrence.uri())) {
          locations.add(new org.eclipse.lsp4j.Location(occurrence.uri().toString(), occurrence.range()));
        }
      }
      var declaration = new org.eclipse.lsp4j.Location(target.uri().toString(), target.selection());
      if (includeDeclaration && !locations.contains(declaration)) {
        locations.add(declaration);
      }
      return locations;
    });
  }

  @FunctionalInterface
  private interface Work {
    void run() throws SQLException;
  }

  private void transaction(Work work) {
    transaction(work, null);
  }

  private void transaction(Work work, @Nullable ReferenceWriteEvent event) {
    try {
      commitBuildBatch(event);
      if (foreignKeysDisabled) {
        ensureForeignKeysEnabled();
      }
      if (verified) {
        Files.deleteIfExists(sealFile(path));
      }
      if (readOnly) {
        var writer = writable(path);
        db.close();
        db = writer;
        readOnly = false;
      }
      verified = false;
      db.setAutoCommit(false);
      try {
        work.run();
        long commitStart = event == null ? 0 : System.nanoTime();
        db.commit();
        if (event != null) {
          event.commitTime = System.nanoTime() - commitStart;
        }
      } catch (SQLException | RuntimeException | Error failure) {
        db.rollback();
        throw failure;
      } finally {
        db.setAutoCommit(true);
      }
    } catch (IOException failure) {
      throw new java.io.UncheckedIOException(failure);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }

  private static IllegalStateException error(SQLException failure) {
    return new IllegalStateException("SQLite reference index: " + failure.getMessage(), failure);
  }

  @Override
  public synchronized void close() {
    try {
      diagnostics.close();
      closeBuildStatements();
      db.close();
      if (verified && walIsEmpty(path) && !sealed(path)) {
        writeSeal();
      }
    } catch (IOException failure) {
      throw new java.io.UncheckedIOException(failure);
    } catch (SQLException failure) {
      throw error(failure);
    }
  }
}
