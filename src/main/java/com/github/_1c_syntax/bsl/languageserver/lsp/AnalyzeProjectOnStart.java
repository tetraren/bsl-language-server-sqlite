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
package com.github._1c_syntax.bsl.languageserver.lsp;

import com.github._1c_syntax.bsl.languageserver.configuration.LanguageServerConfiguration;
import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.context.events.PersistentIndexReadyEvent;
import com.github._1c_syntax.bsl.languageserver.context.events.ServerContextPopulatedEvent;
import com.github._1c_syntax.bsl.languageserver.client.LanguageClientHolder;
import com.github._1c_syntax.bsl.languageserver.client.WorkDoneProgressHelper;
import com.github._1c_syntax.bsl.languageserver.providers.DiagnosticProvider;
import com.github._1c_syntax.bsl.languageserver.configuration.Resources;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedDiagnostics;
import com.github._1c_syntax.bsl.languageserver.references.model.ReferenceDatabase;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceContextHolder;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;

/**
 * Перехватчик события заполнения контекста сервера, запускающий анализ всех файлов контекста.
 */
@Component
@RequiredArgsConstructor
public class AnalyzeProjectOnStart {
  private static final int BATCH_SIZE = 128;

  private final DiagnosticProvider diagnosticProvider;
  private final LanguageClientHolder languageClientHolder;
  private final WorkDoneProgressHelper workDoneProgressHelper;
  private final LanguageServerConfiguration configuration;
  @Qualifier("analyzeOnStartExecutor")
  private final ExecutorService executor;

  @EventListener
  public void handleEvent(ServerContextPopulatedEvent event) {
    var server = event.getSource();
    if (server.isPersistentCacheEnabled() || !enabled(server)) {
      return;
    }
    analyze(server, new ArrayList<>(server.getDocuments().keySet()), null, false, true);
  }

  @EventListener
  public void handlePersistentIndexReady(PersistentIndexReadyEvent event) {
    var server = event.server();
    if (enabled(server)) {
      var database = server.getReferenceDatabase();
      analyze(server, server.getDocumentUris(), database, server.isCatalogRestored(), true);
    }
  }

  public record FileChange(ReferenceDatabase database, byte @Nullable [] fingerprint, Set<URI> neighbors) {
  }

  public @Nullable FileChange beforeFileChange(ServerContext server, URI uri) {
    var database = server.getReferenceDatabase();
    if (database == null || database.isBuilding() || !enabled(server)) {
      return null;
    }
    return new FileChange(database, database.documentFingerprint(uri).orElse(null), database.diagnosticNeighbors(uri));
  }

  public void afterFileChange(ServerContext server, URI uri, @Nullable FileChange previous) {
    if (previous == null || server.getReferenceDatabase() != previous.database()) {
      return;
    }
    var database = previous.database();
    var fingerprint = database.documentFingerprint(uri).orElse(null);
    if (Arrays.equals(fingerprint, previous.fingerprint())) {
      return;
    }
    var affected = new LinkedHashSet<URI>();
    if (fingerprint == null) {
      database.diagnostics().remove(uri);
      diagnosticProvider.publishDiagnostics(uri, List.of(), 0);
    } else {
      affected.add(uri);
    }
    affected.addAll(previous.neighbors());
    affected.addAll(database.diagnosticNeighbors(uri));
    analyze(server, new ArrayList<>(affected), database, false, false);
  }

  private boolean enabled(ServerContext server) {
    return languageClientHolder.isConnected()
      && server.getLanguageServerConfiguration().getDiagnosticsOptions().isAnalyzeOnStart();
  }

  private void analyze(ServerContext server, List<URI> uris, @Nullable ReferenceDatabase database,
                       boolean readCache, boolean startup) {
    if (uris.isEmpty()) {
      return;
    }
    try (var ignored = WorkspaceContextHolder.forUri(server.getWorkspaceUri())) {
      var progress = workDoneProgressHelper.createProgress(uris.size(), getMessage("filesSuffix"));
      if (startup) {
        progress.beginProgress(getMessage("analyzeProject"));
      }
      try {
        for (int from = 0; from < uris.size(); from += BATCH_SIZE) {
          var batch = uris.subList(from, Math.min(from + BATCH_SIZE, uris.size()));
          var key = database == null ? null : database.diagnosticKey();
          var storageKey = key == null ? null : diagnosticProvider.diagnosticStorageKey(key);
          var cached = database != null && readCache && storageKey != null
            ? database.diagnostics().findAll(storageKey, batch) : Map.<URI, CachedDiagnostics.Entry>of();
          var misses = new ArrayList<URI>(batch.size());
          for (var uri : batch) {
            var entry = cached.get(uri);
            if (entry != null && publishCached(server, database, key, entry)) {
              if (startup) {
                progress.tick();
              }
            } else {
              misses.add(uri);
            }
          }
          if (!misses.isEmpty()) {
            var results = executor.submit(() -> misses.parallelStream().map(uri -> {
              var result = analyzeDocument(server, uri);
              if (startup) {
                progress.tick();
              }
              return result;
            }).filter(Objects::nonNull).toList()).get();
            if (database != null && key != null && storageKey != null) {
              database.storeDiagnostics(key, storageKey, results);
            }
          }
        }
      } finally {
        if (startup) {
          progress.endProgress(getMessage("projectAnalyzed"));
        }
      }
    } catch (ExecutionException e) {
      throw new IllegalStateException("Can't analyze project on start", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while analyzing project on start", e);
    }
  }

  private boolean publishCached(ServerContext server, @Nullable ReferenceDatabase database, @Nullable String key,
                                CachedDiagnostics.Entry entry) {
    var uri = entry.uri();
    var lock = server.getDocumentLock(uri);
    lock.readLock().lock();
    try {
      if (database == null || key == null || !key.equals(database.diagnosticKey())
          || !server.matchesDiagnosticFingerprint(uri, entry.fingerprint())) {
        return false;
      }
      diagnosticProvider.publishDiagnostics(uri, entry.diagnostics(), server.diagnosticVersion(uri));
      return true;
    } finally {
      lock.readLock().unlock();
    }
  }

  private CachedDiagnostics.@Nullable Entry analyzeDocument(ServerContext server, URI uri) {
    server.prepareDocumentServices(uri);
    var lock = server.getDocumentLock(uri);
    lock.writeLock().lock();
    try {
      var document = server.getDocumentNoLock(uri);
      if (document == null) {
        return null;
      }
      if (document.retainsSnapshotContent()) {
        if (document.readSnapshotAst().isEmpty()) {
          return null;
        }
      } else if (server.isDocumentOpened(document) && document.isSnapshotDeferred()) {
        server.openDocument(document, document.getContent(), document.getVersion());
      } else {
        server.rebuildDocument(document);
      }
      try {
        if (!document.hasSnapshotContent()) {
          return null;
        }
        document.clearDiagnostics();
        var diagnostics = document.getDiagnostics();
        diagnosticProvider.publishDiagnostics(uri, diagnostics, server.diagnosticVersion(uri));
        return server.isDocumentOpened(document) ? null
          : new CachedDiagnostics.Entry(uri, document.getContentFingerprint(), diagnostics);
      } finally {
        server.tryClearDocument(document);
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  private String getMessage(String key) {
    var language = configuration.getLanguage();
    return Resources.getResourceString(language, getClass(), key);
  }

}
