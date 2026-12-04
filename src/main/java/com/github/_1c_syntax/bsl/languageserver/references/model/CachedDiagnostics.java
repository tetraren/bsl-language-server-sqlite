/*
 * This file is a part of BSL Language Server.
 *
 * Copyright (c) 2018-2026 BSL Language Server contributors
 *
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.references.model;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Optional LSP results, stored separately from the reference index under the same workspace lease. */
public final class CachedDiagnostics implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(CachedDiagnostics.class);
  private static final int FORMAT = 1;
  private static final int MAX_BATCH = 128;
  private static final Type DIAGNOSTICS_TYPE = new TypeToken<List<Diagnostic>>() { }.getType();
  private static final Gson JSON = new MessageJsonHandler(Map.of()).getGson();

  private final Path path;
  private @Nullable Connection connection;
  private boolean writable;
  private boolean rebuildRequired;
  private boolean unavailable;
  private boolean closed;

  CachedDiagnostics(Path path) {
    this.path = path;
  }

  public record Entry(URI uri, byte[] fingerprint, List<Diagnostic> diagnostics) {
    public boolean matches(byte[] value) {
      return Arrays.equals(fingerprint, value);
    }
  }

  public synchronized Optional<List<Diagnostic>> find(String identity, URI uri, byte[] fingerprint) {
    return Optional.ofNullable(findAll(identity, List.of(uri)).get(uri))
      .filter(entry -> entry.matches(fingerprint))
      .map(Entry::diagnostics);
  }

  public synchronized Map<URI, Entry> findAll(String identity, List<URI> uris) {
    if (uris.isEmpty() || unavailable || rebuildRequired || closed) {
      return Map.of();
    }
    try {
      var db = connect(false);
      if (db == null) {
        return Map.of();
      }
      var result = new HashMap<URI, Entry>();
      for (int from = 0; from < uris.size(); from += MAX_BATCH) {
        var batch = uris.subList(from, Math.min(from + MAX_BATCH, uris.size()));
        var placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
        try (var query = db.prepareStatement(
          "SELECT uri,digest,result FROM diagnostics WHERE identity=? AND uri IN (" + placeholders + ")")) {
          query.setString(1, identity);
          for (int i = 0; i < batch.size(); i++) {
            query.setString(i + 2, batch.get(i).toString());
          }
          try (var rows = query.executeQuery()) {
            while (rows.next()) {
              var uri = URI.create(rows.getString(1));
              try {
                List<Diagnostic> diagnostics = JSON.fromJson(rows.getString(3), DIAGNOSTICS_TYPE);
                if (diagnostics != null && diagnostics.stream().noneMatch(Objects::isNull)) {
                  result.put(uri, new Entry(uri, rows.getBytes(2), List.copyOf(diagnostics)));
                }
              } catch (JsonParseException failure) {
                LOGGER.debug("Cannot read cached diagnostics for {}", uri, failure);
              }
            }
          }
        }
      }
      return result;
    } catch (SQLException failure) {
      handleFailure(failure);
      return Map.of();
    }
  }

  public synchronized void write(String identity, List<Entry> entries) {
    if (entries.isEmpty() || unavailable || closed) {
      return;
    }
    var encoded = new ArrayList<String>(entries.size());
    for (var entry : entries) {
      encoded.add(JSON.toJson(entry.diagnostics(), DIAGNOSTICS_TYPE));
    }
    try {
      var db = connect(true);
      if (db == null) {
        return;
      }
      db.setAutoCommit(false);
      try (var query = db.prepareStatement("INSERT INTO diagnostics(uri,identity,digest,result) VALUES(?,?,?,?) "
        + "ON CONFLICT(uri) DO UPDATE SET identity=excluded.identity, digest=excluded.digest, result=excluded.result")) {
        for (int i = 0; i < entries.size(); i++) {
          var entry = entries.get(i);
          query.setString(1, entry.uri().toString());
          query.setString(2, identity);
          query.setBytes(3, entry.fingerprint());
          query.setString(4, encoded.get(i));
          query.addBatch();
        }
        query.executeBatch();
        db.commit();
      } catch (SQLException failure) {
        db.rollback();
        throw failure;
      } finally {
        db.setAutoCommit(true);
      }
    } catch (SQLException failure) {
      handleFailure(failure);
    }
  }

  public synchronized void remove(URI uri) {
    if (unavailable || rebuildRequired || closed || !Files.isRegularFile(path)) {
      return;
    }
    try {
      var db = connect(true);
      if (db != null) {
        try (var query = db.prepareStatement("DELETE FROM diagnostics WHERE uri=?")) {
          query.setString(1, uri.toString());
          query.executeUpdate();
        }
      }
    } catch (SQLException failure) {
      handleFailure(failure);
    }
  }

  private @Nullable Connection connect(boolean write) throws SQLException {
    if (connection != null && (!write || writable)) {
      return connection;
    }
    if (!write && !Files.isRegularFile(path)) {
      return null;
    }
    disconnect();
    if (write && rebuildRequired) {
      try {
        Files.deleteIfExists(path);
        rebuildRequired = false;
      } catch (IOException failure) {
        throw new SQLException("Cannot rebuild the diagnostics cache", failure);
      }
    }
    var config = new org.sqlite.SQLiteConfig();
    config.setReadOnly(!write);
    var opened = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath(), config.toProperties());
    try (var sql = opened.createStatement()) {
      int version;
      try (var rows = sql.executeQuery("PRAGMA user_version")) {
        version = rows.next() ? rows.getInt(1) : 0;
      }
      if (version != FORMAT) {
        if (!write) {
          opened.close();
          return null;
        }
        opened.setAutoCommit(false);
        sql.executeUpdate("DROP TABLE IF EXISTS diagnostics");
        sql.executeUpdate("CREATE TABLE diagnostics(uri TEXT PRIMARY KEY,identity TEXT NOT NULL,"
          + "digest BLOB NOT NULL,result TEXT NOT NULL) WITHOUT ROWID");
        sql.execute("PRAGMA user_version=" + FORMAT);
        opened.commit();
        opened.setAutoCommit(true);
      }
      connection = opened;
      writable = write;
      return opened;
    } catch (SQLException failure) {
      opened.close();
      throw failure;
    }
  }

  private void handleFailure(SQLException failure) {
    disconnect();
    if (failure.getErrorCode() == 11 || failure.getErrorCode() == 26) {
      rebuildRequired = true;
      LOGGER.warn("Diagnostics cache {} will be rebuilt on the next write", path, failure);
      return;
    }
    unavailable = true;
    LOGGER.warn("Cannot use the optional LSP diagnostics cache {}", path, failure);
  }

  @Override
  public synchronized void close() {
    closed = true;
    disconnect();
  }

  private void disconnect() {
    if (connection != null) {
      try {
        connection.close();
      } catch (SQLException failure) {
        LOGGER.debug("Cannot close the LSP diagnostics cache {}", path, failure);
      } finally {
        connection = null;
      }
    }
  }
}
