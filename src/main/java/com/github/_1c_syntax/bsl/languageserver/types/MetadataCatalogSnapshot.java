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
 * You should have received a copy of the GNU Lesser General Public
 * License along with BSL Language Server.
 */
package com.github._1c_syntax.bsl.languageserver.types;

import com.github._1c_syntax.bsl.languageserver.context.FileType;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedDocumentTypes;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedMetadataCatalog;
import com.github._1c_syntax.bsl.languageserver.types.inferencer.ExpressionTypeInferencer;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeKind;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeRef;
import com.github._1c_syntax.bsl.languageserver.types.registry.BslContextHolder;
import com.github._1c_syntax.bsl.languageserver.types.registry.RecorderIndex;
import com.github._1c_syntax.bsl.mdo.Catalog;
import com.github._1c_syntax.bsl.types.MDOType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Takes small metadata projections from the registry that already prepared the cold index. */
@Slf4j
@Component
@RequiredArgsConstructor
public class MetadataCatalogSnapshot {
  private static final String CATALOG_REF_RU = "СправочникСсылка.";
  private static final String CATALOG_REF_EN = "CatalogRef.";
  private static final Pattern OBJECT_NAME = Pattern.compile("[\\p{L}_][\\p{L}\\p{Nd}_]*");

  private final TypeService types;
  private final BslContextHolder platformContext;
  private final RecorderIndex recorderIndex;

  public CachedMetadataCatalog.Input capture(ServerContext server) {
    var solution = server.getConfiguration();
    var portableTypes = platformContext.get().isEmpty();
    return new CachedMetadataCatalog.Input(solution, server.configurationMetadataSource().orElse(null),
      server.getLanguageServerConfiguration().getLanguage(), recorderIndex.snapshot(),
      catalog -> portableTypes ? captureCatalogRef(catalog) : null,
      portableTypes ? captureLiteralTypes() : Map.of());
  }

  public Optional<CachedDocumentTypes.Lookup> find(ServerContext server, String name, FileType fileType) {
    if (fileType != FileType.BSL || !server.canReadClosedSnapshot()) {
      return Optional.empty();
    }
    var separator = name.indexOf('.');
    if (separator < 0) {
      return types.resolve(name, fileType).flatMap(ref -> findLiteral(server, ref));
    }
    if (separator == 0 || separator == name.length() - 1) {
      return Optional.empty();
    }
    var kind = switch (name.substring(0, separator).toLowerCase(Locale.ROOT)) {
      case "справочникссылка", "catalogref" -> MDOType.CATALOG;
      case "документобъект", "documentobject" -> MDOType.DOCUMENT;
      default -> null;
    };
    var database = server.getReferenceDatabase();
    if (kind == null || database == null || platformContext.get().isPresent()) {
      return Optional.empty();
    }
    var shortName = name.substring(separator + 1);
    return database.metadataTypeDetails(kind, shortName, server.getLanguageServerConfiguration().getLanguage())
      // Only ordinary metadata names are covered by the catalog. Platform types and aliases
      // already known to the registry still use the standard resolution path.
      .filter(lookup -> lookup.details() != null
        || OBJECT_NAME.matcher(shortName).matches() && types.resolve(name, fileType).isEmpty());
  }

  public Optional<CachedDocumentTypes.Lookup> findLiteral(ServerContext server, TypeRef ref) {
    var database = server.getReferenceDatabase();
    if (!server.canReadClosedSnapshot() || database == null || platformContext.get().isPresent()) {
      return Optional.empty();
    }
    return database.literalTypeDetails(ref.qualifiedName(), server.getLanguageServerConfiguration().getLanguage());
  }

  private Map<String, byte[]> captureLiteralTypes() {
    Map<String, byte[]> result = new HashMap<>();
    for (var ref : ExpressionTypeInferencer.literalTypeRefs()) {
      var canonical = types.resolve(ref.qualifiedName(), FileType.BSL).orElse(ref);
      // A common module can reuse a platform type name, wiring members from source.
      if (types.definingUri(ref).isPresent() || types.definingUri(canonical).isPresent()) {
        continue;
      }
      var data = encode(ref);
      if (data != null) {
        result.put(ref.qualifiedName(), data);
      }
    }
    return result;
  }

  private byte @Nullable [] captureCatalogRef(Catalog catalog) {
    var name = CATALOG_REF_RU + catalog.getName();
    var alias = CATALOG_REF_EN + catalog.getName();
    var ref = types.resolve(name, FileType.BSL).orElse(null);
    if (ref == null || ref.kind() != TypeKind.CONFIGURATION
        || !name.equals(ref.qualifiedName())
        || types.resolve(alias, FileType.BSL).filter(ref::equals).isEmpty()) {
      return null;
    }
    return encode(ref);
  }

  private byte @Nullable [] encode(TypeRef ref) {
    try {
      return CachedDocumentTypes.encodeCompressed(types.uncachedTypeDetails(ref, FileType.BSL));
    } catch (IOException | JacksonException failure) {
      LOGGER.warn("Cannot store cached members of type {}", ref.qualifiedName(), failure);
      return null;
    }
  }
}
