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
package com.github._1c_syntax.bsl.languageserver.context;

import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceContextHolder;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.function.Function;

/** Reads the current document revision for an AST-dependent query. */
public final class DocumentContentReader {
  private DocumentContentReader() {
  }

  public static <T> T read(ServerContext server, URI uri, @Nullable DocumentContext expected,
                           Function<DocumentContext, T> action) {
    try (var ignored = WorkspaceContextHolder.forUri(server.getWorkspaceUri())) {
      var restored = server.getDocumentNoLock(uri);
      if (restored != null && restored.retainsSnapshotContent()) {
        if (expected != null && expected != restored) {
          throw new DocumentContentUnavailableException(uri);
        }
        return restored.withRestoredContent(action);
      }
      server.prepareDocumentServices(uri);
      var lock = server.getDocumentLock(uri);
      DocumentContext document;
      boolean fromDisk;
      lock.writeLock().lock();
      try {
        if (expected != null && server.getDocumentNoLock(uri) != expected) {
          throw new DocumentContentUnavailableException(uri);
        }
        document = expected != null ? expected : server.addDocument(uri);
        fromDisk = !server.isDocumentOpened(document);
        if (fromDisk) {
          server.rebuildDocument(document);
        } else if (document.isSnapshotDeferred()) {
          server.openDocument(document, document.getContent(), document.getVersion());
        }
        lock.readLock().lock();
      } finally {
        lock.writeLock().unlock();
      }

      try {
        return action.apply(document);
      } finally {
        lock.readLock().unlock();
        if (fromDisk) {
          lock.writeLock().lock();
          try {
            server.tryClearDocument(document);
          } finally {
            lock.writeLock().unlock();
          }
        }
      }
    }
  }
}
