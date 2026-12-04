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
package com.github._1c_syntax.bsl.languageserver.mcp;

import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.DocumentContentReader;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.context.ServerContextProvider;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceContextHolder;
import com.github._1c_syntax.utils.Absolute;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.function.Function;

/**
 * Доступ MCP-инструментов к документам через общий {@link ServerContextProvider} —
 * тот же, что наполняет LSP-сессия (и {@code analyze}/{@code format}).
 * <p>
 * Никакого отдельного состояния: документ ищется в зарегистрированных рабочих
 * папках провайдера. Чтение выполняется в контексте рабочей папки
 * ({@link WorkspaceContextHolder}) и под блокировкой документа — так же, как обработчики
 * LSP-запросов (см. {@code BSLTextDocumentService#withFreshDocumentContext}).
 * <p>
 * Доступ различается по тому, нужен ли инструменту свежий AST:
 * <ul>
 *   <li>{@link #read} — для вычисленных данных (дерево символов, индекс ссылок), которые
 *       переживают очистку AST: уже проиндексированный документ читается как есть,
 *       без повторного разбора;</li>
 *   <li>{@link #analyze} — для диагностик: AST пересобирается из файла, после чтения
 *       освобождается ({@link ServerContext#tryClearDocument});</li>
 *   <li>открытый в редакторе документ в обоих случаях читается «живым» под read-lock'ом
 *       и никогда не очищается.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class McpDocumentReader {

  private final ServerContextProvider serverContextProvider;

  /**
   * Прочитать вычисленные данные документа (дерево символов, ссылки) без повторного разбора AST.
   *
   * @param path Путь к файлу (абсолютный или относительный).
   * @param action Действие над контекстом документа.
   * @param <T> Тип результата.
   * @return Результат действия.
   */
  public <T> T read(String path, Function<DocumentContext, T> action) {
    return access(path, action, false);
  }

  /**
   * Прочитать данные, требующие свежего AST (диагностики).
   * <p>
   * Открытый документ использует буфер редактора. Восстановленный документ читает и сохраняет
   * AST подтверждённой редакции при первом обращении. Остальные документы пересобираются из файла.
   *
   * @param path Путь к файлу (абсолютный или относительный).
   * @param action Действие над контекстом документа.
   * @param <T> Тип результата.
   * @return Результат действия.
   */
  public <T> T analyze(String path, Function<DocumentContext, T> action) {
    return access(path, action, true);
  }

  /** Runs a cache lookup against a closed document under the same lock used by editor updates. */
  public <T> java.util.Optional<T> cached(String path,
      Function<DocumentContext, java.util.Optional<T>> lookup) {
    var uri = Absolute.uri(new File(path));
    return serverContextProvider.getServerContext(uri).flatMap(server -> {
      if (server.getReferenceDatabase() == null) {
        return java.util.Optional.empty();
      }
      var lock = server.getDocumentLock(uri).readLock();
      lock.lock();
      try (var ignored = WorkspaceContextHolder.forUri(server.getWorkspaceUri())) {
        var doc = server.getDocumentNoLock(uri);
        return doc != null && doc.isSnapshotDeferred() ? lookup.apply(doc) : java.util.Optional.empty();
      } finally {
        lock.unlock();
      }
    });
  }

  private <T> T access(String path, Function<DocumentContext, T> action, boolean requireFreshAst) {
    var uri = Absolute.uri(new File(path));
    var serverContext = serverContextProvider.getServerContext(uri)
      .orElseThrow(() -> new IllegalArgumentException(
        "File is not part of any registered workspace folder: " + path + ". "
          + McpWorkspaceFolders.registrationHint(serverContextProvider.getAllContexts().keySet())));

    var lock = serverContext.getDocumentLock(uri);
    var existing = serverContext.getDocument(uri);
    if (existing != null && existing.retainsSnapshotContent()) {
      return DocumentContentReader.read(serverContext, uri, existing, action);
    }

    // Открытый в редакторе документ — читаем живой буфер; уже проиндексированный документ для
    // read-доступа тоже читаем как есть: дерево символов и индекс ссылок переживают очистку AST.
    // Повторный разбор нужен только для свежих диагностик (requireFreshAst).
    if (existing != null) {
      lock.readLock().lock();
      try (var ignored = WorkspaceContextHolder.forUri(serverContext.getWorkspaceUri())) {
        if (serverContext.isDocumentOpened(existing) || !requireFreshAst && !existing.isSnapshotDeferred()) {
          return action.apply(existing);
        }
      } finally {
        lock.readLock().unlock();
      }
    }

    // Нужна сборка: новый документ либо инструмент, которому требуется свежий AST.
    return DocumentContentReader.read(serverContext, uri, null, action);
  }
}
