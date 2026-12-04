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
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with BSL Language Server.
 */
package com.github._1c_syntax.bsl.languageserver.references.model;

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.mdclasses.Solution;
import com.github._1c_syntax.bsl.mdo.Catalog;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.ScriptVariant;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/** Metadata names and relationships published together with the document index. */
public final class CachedMetadataCatalog {

  private static final int BATCH_SIZE = 128;

  public record Input(Solution solution, @Nullable URI source, Language language,
                      Map<String, List<String>> recorders,
                      Function<Catalog, byte @Nullable []> catalogRefType, Map<String, byte[]> literalTypes) {
  }

  public record Header(boolean complete, @Nullable URI source) {
  }

  public record MetadataObject(String name, String englishName, String uuid, MDOType type, @Nullable URI source) {
  }

  public record ObjectLookup(@Nullable MetadataObject object) {
  }

  public record GlobalNames(List<String> commonModules, Set<MDOType> objectKinds) {
  }

  private CachedMetadataCatalog() {
  }

  static void create(Statement sql) throws SQLException {
    sql.execute("""
      CREATE TABLE metadata_catalog (
        id INTEGER PRIMARY KEY CHECK(id=1), source TEXT, language TEXT NOT NULL, complete INTEGER NOT NULL
      )
      """);
    sql.execute("""
      CREATE TABLE metadata_objects (
        name TEXT NOT NULL, english_name TEXT NOT NULL, uuid TEXT NOT NULL,
        kind TEXT NOT NULL, short_name TEXT NOT NULL, type_details BLOB,
        PRIMARY KEY(name,uuid)
      ) WITHOUT ROWID
      """);
    sql.execute("""
      CREATE TABLE metadata_literal_types (
        name TEXT PRIMARY KEY, data BLOB NOT NULL
      ) WITHOUT ROWID
      """);
    sql.execute("CREATE INDEX metadata_objects_kind_name ON metadata_objects(kind,short_name)");
    sql.execute("""
      CREATE TABLE metadata_recorders (
        register_name TEXT NOT NULL, ordinal INTEGER NOT NULL, document_name TEXT NOT NULL,
        PRIMARY KEY(register_name,ordinal)
      ) WITHOUT ROWID
      """);
  }

  static void clear(Statement sql) throws SQLException {
    sql.executeUpdate("DELETE FROM metadata_objects");
    sql.executeUpdate("DELETE FROM metadata_recorders");
    sql.executeUpdate("DELETE FROM metadata_literal_types");
    sql.executeUpdate("DELETE FROM metadata_catalog");
  }

  static void write(Connection db, Input input) throws SQLException {
    try (var sql = db.createStatement()) {
      clear(sql);
    }
    try (var header = db.prepareStatement("INSERT INTO metadata_catalog VALUES(1,?,?,?)")) {
      header.setString(1, input.source() == null ? null : input.source().toString());
      header.setString(2, input.language().name());
      header.setBoolean(3, !input.solution().isEmpty());
      header.executeUpdate();
    }
    try (var insert = db.prepareStatement("""
      INSERT INTO metadata_objects VALUES(?,?,?,?,?,?) ON CONFLICT(name,uuid) DO NOTHING
      """)) {
      int count = 0;
      for (var md : input.solution().getChildren()) {
        var reference = md.getMdoReference();
        insert.setString(1, reference.getMdoRefRu());
        insert.setString(2, reference.getMdoRef(ScriptVariant.ENGLISH));
        insert.setString(3, md.getUuid());
        insert.setString(4, md.getMdoType().name());
        insert.setString(5, CachedDocumentTypes.key(md.getName()));
        insert.setBytes(6, md instanceof Catalog catalog ? input.catalogRefType().apply(catalog) : null);
        insert.addBatch();
        if (++count % BATCH_SIZE == 0) {
          insert.executeBatch();
        }
      }
      if (count % BATCH_SIZE != 0) {
        insert.executeBatch();
      }
    }
    try (var insert = db.prepareStatement("INSERT INTO metadata_literal_types VALUES(?,?)")) {
      for (var entry : input.literalTypes().entrySet()) {
        insert.setString(1, entry.getKey());
        insert.setBytes(2, entry.getValue());
        insert.addBatch();
      }
      insert.executeBatch();
    }
    try (var insert = db.prepareStatement("INSERT INTO metadata_recorders VALUES(?,?,?)")) {
      int count = 0;
      for (var register : input.recorders().entrySet()) {
        int ordinal = 0;
        for (var document : register.getValue()) {
          insert.setString(1, register.getKey());
          insert.setInt(2, ordinal++);
          insert.setString(3, document);
          insert.addBatch();
          if (++count % BATCH_SIZE == 0) {
            insert.executeBatch();
          }
        }
      }
      if (count % BATCH_SIZE != 0) {
        insert.executeBatch();
      }
    }
  }

  static Optional<Header> header(Connection db) throws SQLException {
    try (var sql = db.createStatement();
         var header = sql.executeQuery("SELECT complete,source FROM metadata_catalog WHERE id=1")) {
      if (!header.next()) {
        return Optional.empty();
      }
      var source = header.getString(2);
      return Optional.of(new Header(header.getBoolean(1), source == null ? null : URI.create(source)));
    }
  }

  static Optional<GlobalNames> globalNames(Connection db) throws SQLException {
    try (var sql = db.createStatement(); var header = sql.executeQuery("SELECT id FROM metadata_catalog")) {
      if (!header.next()) {
        return Optional.empty();
      }
    }

    var kinds = EnumSet.noneOf(MDOType.class);
    try (var sql = db.createStatement(); var rows = sql.executeQuery("SELECT DISTINCT kind FROM metadata_objects")) {
      while (rows.next()) {
        kinds.add(MDOType.valueOf(rows.getString(1)));
      }
    }
    var modules = new ArrayList<String>();
    try (var query = db.prepareStatement("SELECT name FROM metadata_objects WHERE kind=?")) {
      query.setString(1, MDOType.COMMON_MODULE.name());
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          var reference = rows.getString(1);
          modules.add(reference.substring(reference.indexOf('.') + 1));
        }
      }
    }
    return Optional.of(new GlobalNames(List.copyOf(modules), Set.copyOf(kinds)));
  }

  static Optional<ObjectLookup> lookupObject(Connection db, MDOType kind, String shortName) throws SQLException {
    try (var sql = db.prepareStatement("""
      SELECT o.name,o.english_name,o.uuid,c.source,c.complete
      FROM metadata_catalog c LEFT JOIN metadata_objects o ON o.kind=? AND o.short_name=?
      WHERE c.id=1 LIMIT 2
      """)) {
      sql.setString(1, kind.name());
      sql.setString(2, CachedDocumentTypes.key(shortName));
      try (var rows = sql.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        var name = rows.getString(1);
        if (name == null && !rows.getBoolean(5)) {
          return Optional.empty();
        }
        var source = rows.getString(4);
        var object = name == null ? null : new MetadataObject(name, rows.getString(2), rows.getString(3), kind,
          source == null ? null : URI.create(source));
        return rows.next() ? Optional.empty() : Optional.of(new ObjectLookup(object));
      }
    }
  }

  static List<MetadataObject> objects(Connection db, MDOType kind) throws SQLException {
    try (var sql = db.prepareStatement("""
      SELECT o.name,o.english_name,o.uuid,c.source FROM metadata_objects o CROSS JOIN metadata_catalog c
      WHERE o.kind=? AND c.complete=1 ORDER BY o.short_name,o.name,o.uuid
      """)) {
      sql.setString(1, kind.name());
      try (var rows = sql.executeQuery()) {
        var objects = new ArrayList<MetadataObject>();
        while (rows.next()) {
          var source = rows.getString(4);
          objects.add(new MetadataObject(rows.getString(1), rows.getString(2), rows.getString(3), kind,
            source == null ? null : URI.create(source)));
        }
        return objects;
      }
    }
  }

  static Optional<List<String>> recorders(Connection db, String register) throws SQLException {
    try (var sql = db.prepareStatement("""
      SELECT r.document_name FROM metadata_catalog c
      LEFT JOIN metadata_recorders r ON register_name=?
      WHERE c.complete=1 ORDER BY r.ordinal
      """)) {
      sql.setString(1, register);
      try (var rows = sql.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        var documents = new ArrayList<String>();
        do {
          var document = rows.getString(1);
          if (document != null) {
            documents.add(document);
          }
        } while (rows.next());
        return Optional.of(documents);
      }
    }
  }

  static Optional<CachedDocumentTypes.Lookup> typeDetails(Connection db, MDOType kind, String name, Language language)
    throws SQLException {
    try (var sql = db.prepareStatement("""
      SELECT c.complete, o.name, o.type_details FROM metadata_catalog c
      LEFT JOIN metadata_objects o ON o.kind=? AND o.short_name=?
      WHERE c.language=?
        AND NOT EXISTS (SELECT 1 FROM oscript_modules)
        AND NOT EXISTS (SELECT 1 FROM library_entries)
      LIMIT 2
      """)) {
      sql.setString(1, kind.name());
      sql.setString(2, CachedDocumentTypes.key(name));
      sql.setString(3, language.name());
      try (var rows = sql.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        if (rows.getString(2) == null) {
          return rows.getBoolean(1) ? Optional.of(new CachedDocumentTypes.Lookup(null)) : Optional.empty();
        }
        var data = rows.getBytes(3);
        return data == null || rows.next() ? Optional.empty()
          : CachedDocumentTypes.decodeCompressed(data, name);
      }
    }
  }

  static Optional<CachedDocumentTypes.Lookup> literalType(Connection db, String name, Language language)
    throws SQLException {
    try (var sql = db.prepareStatement("""
      SELECT data FROM metadata_literal_types CROSS JOIN metadata_catalog
      WHERE name=? AND language=?
        AND NOT EXISTS (SELECT 1 FROM oscript_modules)
        AND NOT EXISTS (SELECT 1 FROM library_entries)
      """)) {
      sql.setString(1, name);
      sql.setString(2, language.name());
      try (var row = sql.executeQuery()) {
        return row.next() ? CachedDocumentTypes.decodeCompressed(row.getBytes(1), name) : Optional.empty();
      }
    }
  }

  /** Verifies that a previously stored metadata catalog matches the newly captured configuration metadata. */
  static boolean matches(Connection db, Input input) throws SQLException {
    return Arrays.equals(fingerprintDatabase(db), fingerprintInput(input));
  }

  private static byte[] fingerprintDatabase(Connection db) throws SQLException {
    var md = sha256();
    try (var sql = db.createStatement()) {
      try (var header = sql.executeQuery("SELECT source,language,complete FROM metadata_catalog WHERE id=1")) {
        if (!header.next()) {
          return new byte[0];
        }
        updateString(md, header.getString(1));
        updateString(md, header.getString(2));
        md.update((byte) (header.getBoolean(3) ? 1 : 0));
      }
      try (var rows = sql.executeQuery(
        "SELECT name,english_name,uuid,kind,short_name,type_details FROM metadata_objects ORDER BY name,uuid")) {
        while (rows.next()) {
          updateString(md, rows.getString(1));
          updateString(md, rows.getString(2));
          updateString(md, rows.getString(3));
          updateString(md, rows.getString(4));
          updateString(md, rows.getString(5));
          updateBytes(md, rows.getBytes(6));
        }
      }
      md.update((byte) 0x7e);
      try (var rows = sql.executeQuery("SELECT name,data FROM metadata_literal_types ORDER BY name")) {
        while (rows.next()) {
          updateString(md, rows.getString(1));
          updateBytes(md, rows.getBytes(2));
        }
      }
      md.update((byte) 0x7f);
      try (var rows = sql.executeQuery(
        "SELECT register_name,ordinal,document_name FROM metadata_recorders ORDER BY register_name,ordinal")) {
        while (rows.next()) {
          updateString(md, rows.getString(1));
          updateInt(md, rows.getInt(2));
          updateString(md, rows.getString(3));
        }
      }
    }
    return md.digest();
  }

  private static byte[] fingerprintInput(Input input) {
    var md = sha256();
    updateString(md, input.source() == null ? null : input.source().toString());
    updateString(md, input.language().name());
    md.update((byte) (!input.solution().isEmpty() ? 1 : 0));

    record ObjRow(String name, String englishName, String uuid, String kind, String shortName, byte @Nullable [] details) {
    }
    var seen = new TreeMap<String, ObjRow>();
    for (var mdObj : input.solution().getChildren()) {
      var ref = mdObj.getMdoReference();
      var name = ref.getMdoRefRu();
      var uuid = mdObj.getUuid();
      var key = name + "\u0000" + uuid;
      seen.putIfAbsent(key, new ObjRow(
        name,
        ref.getMdoRef(ScriptVariant.ENGLISH),
        uuid,
        mdObj.getMdoType().name(),
        CachedDocumentTypes.key(mdObj.getName()),
        mdObj instanceof Catalog catalog ? input.catalogRefType().apply(catalog) : null
      ));
    }
    var sortedObjects = new ArrayList<>(seen.values());
    sortedObjects.sort(Comparator.comparing(ObjRow::name).thenComparing(ObjRow::uuid));
    for (var row : sortedObjects) {
      updateString(md, row.name());
      updateString(md, row.englishName());
      updateString(md, row.uuid());
      updateString(md, row.kind());
      updateString(md, row.shortName());
      updateBytes(md, row.details());
    }
    md.update((byte) 0x7e);
    var sortedLiterals = new TreeMap<>(input.literalTypes());
    for (var entry : sortedLiterals.entrySet()) {
      updateString(md, entry.getKey());
      updateBytes(md, entry.getValue());
    }
    md.update((byte) 0x7f);
    var sortedRecorders = new TreeMap<>(input.recorders());
    for (var register : sortedRecorders.entrySet()) {
      int ordinal = 0;
      for (var doc : register.getValue()) {
        updateString(md, register.getKey());
        updateInt(md, ordinal++);
        updateString(md, doc);
      }
    }
    return md.digest();
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void updateInt(MessageDigest md, int value) {
    md.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
  }

  private static void updateString(MessageDigest md, @Nullable String value) {
    if (value == null) {
      updateInt(md, -1);
    } else {
      updateBytes(md, value.getBytes(StandardCharsets.UTF_8));
    }
  }

  private static void updateBytes(MessageDigest md, byte @Nullable [] value) {
    if (value == null) {
      updateInt(md, -1);
    } else {
      updateInt(md, value.length);
      md.update(value);
    }
  }
}
