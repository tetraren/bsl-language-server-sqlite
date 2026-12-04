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
package com.github._1c_syntax.bsl.languageserver.types;

import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.FileType;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.context.symbol.VariableSymbol;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedDocumentTypes;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeKind;
import com.github._1c_syntax.bsl.languageserver.types.registry.BslContextHolder;
import com.github._1c_syntax.bsl.languageserver.types.registry.ConfigurationModuleMembersProvider;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.ModuleType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

import java.util.Optional;

/** Provides detached metadata and exported signatures for document object types. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentTypeSnapshot {
  private final TypeService types;
  private final BslContextHolder platformContext;

  public CachedDocumentTypes.@Nullable Entry capture(DocumentContext document) {
    if (document.getFileType() != FileType.BSL || document.getModuleType() != ModuleType.ObjectModule) {
      return null;
    }
    var server = document.getServerContext();
    var metadata = document.getMdObject().orElse(null);
    boolean hasExtensions = !server.hasSnapshotMetadataSource()
      && !server.getConfiguration().getExtensions().isEmpty();
    if (metadata == null || metadata.getMdoType() != MDOType.DOCUMENT
      || hasExtensions || platformContext.get().isPresent()) {
      return null;
    }

    // Types of exported variables can depend on comments resolved against other modules
    // that are still being indexed. Their owner must be resolved by the live registry.
    if (document.getSymbolTree().getVariables().stream().anyMatch(VariableSymbol::isExport)) {
      return null;
    }
    var name = ConfigurationModuleMembersProvider.selfTypeQualifiedName(ModuleType.ObjectModule, metadata)
      .orElse(null);
    if (name == null) {
      return null;
    }
    var ref = types.resolve(name, FileType.BSL).orElse(null);
    if (ref == null || ref.kind() != TypeKind.CONFIGURATION
      || types.definingUri(ref).filter(document.getUri()::equals).isEmpty()) {
      return null;
    }
    var alias = "DocumentObject." + metadata.getName();
    if (types.resolve(alias, FileType.BSL).filter(ref::equals).isEmpty()) {
      return null;
    }
    try {
      return CachedDocumentTypes.encode(types.uncachedTypeDetails(ref, FileType.BSL), alias,
        server.getLanguageServerConfiguration().getLanguage());
    } catch (JacksonException failure) {
      LOGGER.warn("Cannot store cached members of type {}", name, failure);
      return null;
    }
  }

  public Optional<CachedDocumentTypes.Lookup> find(ServerContext server, String name, FileType fileType) {
    if (!isDocumentTypeQuery(name, fileType) || !server.canReadClosedSnapshot()) {
      return Optional.empty();
    }
    var database = server.getReferenceDatabase();
    if (database == null) {
      return Optional.empty();
    }
    var detail = database.documentTypeDetails(name, server.getLanguageServerConfiguration().getLanguage());
    // The built-in platform pack is versioned with the server. Installed syntax helper files
    // have their own lifecycle, so those workspaces use live type resolution.
    return detail.filter(ignored -> platformContext.get().isEmpty());
  }

  /** Called only after an ordinary type lookup in a prepared workspace. */
  public void rememberMissing(ServerContext server, String name, FileType fileType) {
    if (!isDocumentTypeQuery(name, fileType) || !server.canReadClosedSnapshot()
      || !server.hasMetadataConfiguration() || platformContext.get().isPresent()) {
      return;
    }
    var database = server.getReferenceDatabase();
    if (database != null) {
      database.rememberMissingDocumentType(name, server.getLanguageServerConfiguration().getLanguage());
    }
  }

  private static boolean isDocumentTypeQuery(String name, FileType fileType) {
    return fileType == FileType.BSL && name != null
      && (name.regionMatches(true, 0, "ДокументОбъект.", 0, "ДокументОбъект.".length())
      || name.regionMatches(true, 0, "DocumentObject.", 0, "DocumentObject.".length()));
  }
}
