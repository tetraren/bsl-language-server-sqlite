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

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.types.model.BilingualString;
import com.github._1c_syntax.bsl.languageserver.types.model.MemberDescriptor;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeDetails;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeRef;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeSet;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Document object type data. An absent row says nothing about the existence of the type. */
@Slf4j
public final class CachedDocumentTypes {
  private static final JsonMapper MAPPER = JsonMapper.builder()
    .changeDefaultVisibility(visibility -> visibility.withFieldVisibility(Visibility.ANY)
      .withGetterVisibility(Visibility.NONE).withIsGetterVisibility(Visibility.NONE))
    .addMixIn(MemberDescriptor.class, DetachedMember.class)
    .addMixIn(TypeSet.class, DisplayTypes.class)
    .build();

  @JsonIgnoreProperties("sourceSymbol")
  private interface DetachedMember {
  }

  @JsonIgnoreProperties({"elementTypes", "localFields", "lazyElements", "lazyFields", "describedTypes"})
  private abstract static class DisplayTypes {
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    DisplayTypes(@JsonProperty("refs") Set<TypeRef> refs) {
    }
  }

  public record Entry(String name, String alias, Language configurationLanguage, byte[] data) {
  }

  /** A computed answer. Empty details means the live registry confirmed absence. */
  public record Lookup(@Nullable TypeDetails details) {
  }

  private record Query(String name, Language configurationLanguage) {
  }

  private final Cache<Query, Lookup> loaded = Caffeine.newBuilder().maximumSize(64).build();

  static void create(Statement sql) throws SQLException {
    sql.execute("""
      CREATE TABLE document_types (
        doc INTEGER PRIMARY KEY REFERENCES documents(id) ON DELETE CASCADE,
        name TEXT NOT NULL, alias TEXT NOT NULL, language TEXT NOT NULL, data BLOB NOT NULL
      )
      """);
    sql.execute("CREATE INDEX document_types_name ON document_types(name)");
    sql.execute("CREATE INDEX document_types_alias ON document_types(alias)");
  }

  public static Entry encode(TypeDetails details, String alias, Language configurationLanguage) {
    return new Entry(key(details.ref().qualifiedName()), key(alias), configurationLanguage,
      MAPPER.writeValueAsBytes(detachedDetails(details)));
  }

  public static byte[] encodeCompressed(TypeDetails details) throws IOException {
    var buffer = new ByteArrayOutputStream();
    try (var compressed = new GZIPOutputStream(buffer)) {
      MAPPER.writeValue(compressed, detachedDetails(details));
    }
    return buffer.toByteArray();
  }

  static Optional<Lookup> decodeCompressed(byte[] data, String name) {
    try (var compressed = new GZIPInputStream(new ByteArrayInputStream(data))) {
      return Optional.of(new Lookup(MAPPER.readValue(compressed, TypeDetails.class)));
    } catch (IOException | JacksonException malformed) {
      LOGGER.warn("Cannot decode cached members of type {}", name, malformed);
      return Optional.empty();
    }
  }

  private static TypeDetails detachedDetails(TypeDetails details) {
    var members = details.members().stream()
      .filter(member -> !member.generic())
      .map(CachedDocumentTypes::preserveSourceMemberNames)
      .toList();
    return new TypeDetails(details.ref(), details.description(), members, details.constructors(),
      details.definingUri(), details.metadata());
  }

  private static MemberDescriptor preserveSourceMemberNames(MemberDescriptor member) {
    // Source-defined names apply to both locales even when only one spelling is available.
    return !member.hasSourceSymbol() ? member : member.withBilingualName(
      BilingualString.of(member.displayName(Language.RU), member.displayName(Language.EN)));
  }

  static void write(Connection db, long doc, Entry entry) throws SQLException {
    try (var sql = db.prepareStatement("INSERT INTO document_types(doc,name,alias,language,data) VALUES(?,?,?,?,?)")) {
      sql.setLong(1, doc);
      sql.setString(2, entry.name());
      sql.setString(3, entry.alias());
      sql.setString(4, entry.configurationLanguage().name());
      sql.setBytes(5, entry.data());
      sql.executeUpdate();
    }
  }

  Optional<Lookup> read(Connection db, String name, Language configurationLanguage) throws SQLException {
    var query = new Query(key(name), configurationLanguage);
    var cached = loaded.getIfPresent(query);
    if (cached != null) {
      return Optional.of(cached);
    }
    // OneScript can register aliases while files are being processed. Their final precedence
    // is known by the live registry after preparation.
    try (var sql = db.prepareStatement("""
      SELECT data FROM document_types
      WHERE (name=? OR alias=?) AND language=?
        AND NOT EXISTS (SELECT 1 FROM oscript_modules)
        AND NOT EXISTS (SELECT 1 FROM library_entries)
      LIMIT 2
      """)) {
      sql.setString(1, query.name());
      sql.setString(2, query.name());
      sql.setString(3, configurationLanguage.name());
      try (var rows = sql.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        var data = rows.getBytes(1);
        if (rows.next()) {
          return Optional.empty();
        }
        var result = new Lookup(MAPPER.readValue(data, TypeDetails.class));
        loaded.put(query, result);
        return Optional.of(result);
      }
    } catch (JacksonException malformed) {
      LOGGER.warn("Cannot decode cached members of type {}", name, malformed);
      return Optional.empty();
    }
  }

  void clear() {
    loaded.invalidateAll();
  }

  void rememberMissing(String name, Language configurationLanguage) {
    loaded.put(new Query(key(name), configurationLanguage), new Lookup(null));
  }

  static String key(String name) {
    var normalized = new StringBuilder(name.length());
    name.codePoints().map(Character::toUpperCase).map(Character::toLowerCase)
      .forEach(normalized::appendCodePoint);
    return normalized.toString();
  }
}
