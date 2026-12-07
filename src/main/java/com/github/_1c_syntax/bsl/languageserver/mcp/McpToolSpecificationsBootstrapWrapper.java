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

import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.function.BiFunction;

/**
 * Оборачивает каждый {@link SyncToolSpecification}, собранный Spring AI MCP по
 * {@code @McpTool}-методам, в обёртку, которая перед делегированием в исходный
 * handler вызывает {@link McpRootsBootstrapper}. Это даёт проактивный
 * {@code roots/list} (как требует MCP-спека) без какого-либо знания о
 * bootstrap-логике в самих tool-методах.
 * <p>
 * Обёртка же гарантирует ответ на вызов, упавший с {@link VirtualMachineError} (например,
 * {@link StackOverflowError}) или {@link LinkageError}: Spring AI превращает в результат-ошибку
 * только исключения, а Reactor такие ошибки считает фатальными для JVM и пробрасывает мимо
 * {@code onError} — запрос остаётся без ответа, и клиент ждёт его бесконечно. Вместо этого
 * клиент получает результат с {@code isError}, а ошибка пишется в лог.
 * <p>
 * Spring AI autoconfig публикует список как {@code @Bean public List<SyncToolSpecification> toolSpecs(...)}
 * в {@code McpServerSpecificationFactoryAutoConfiguration}; имя bean'а — {@code "toolSpecs"}.
 * Мы перехватываем post-init этого bean'а и подменяем его на список обёрток.
 * <p>
 * Зависимость на {@link McpRootsBootstrapper} ленивая через {@link ObjectProvider},
 * чтобы не вынуждать создание workspace-scoped бина в момент инициализации
 * {@code BeanPostProcessor}'а.
 */
@Slf4j
@Component
@Profile("mcp")
@RequiredArgsConstructor
public class McpToolSpecificationsBootstrapWrapper implements BeanPostProcessor {

  private static final String SPRING_AI_TOOL_SPECS_BEAN_NAME = "toolSpecs";

  private final ObjectProvider<McpRootsBootstrapper> rootsBootstrapper;
  private final ObjectProvider<HubWorkspaceService> managedWorkspaces;

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (!SPRING_AI_TOOL_SPECS_BEAN_NAME.equals(beanName) || !(bean instanceof List<?> list)) {
      return bean;
    }
    return list.stream()
      .map(item -> item instanceof SyncToolSpecification spec ? wrap(spec) : item)
      .toList();
  }

  private SyncToolSpecification wrap(SyncToolSpecification original) {
    return new SyncToolSpecification(original.tool(), wrapHandler(original.callHandler()));
  }

  private BiFunction<McpSyncServerExchange, CallToolRequest, CallToolResult> wrapHandler(
    BiFunction<McpSyncServerExchange, CallToolRequest, CallToolResult> original
  ) {
    return (McpSyncServerExchange exchange, CallToolRequest request) -> {
      var managed = managedWorkspaces.getIfAvailable();
      if (managed != null) {
        return managedCall(managed, exchange, request, original);
      }
      try {
        rootsBootstrapper.getObject().bootstrapIfNeeded(exchange);
      } catch (RuntimeException e) {
        // Никогда не валим tool-вызов из-за проблем bootstrap'а — tools без зарегистрированных
        // workspace'ов сами кинут понятное «No registered workspace».
        LOGGER.warn("Failed to bootstrap MCP roots before tool call", e);
      }
      try {
        return original.apply(exchange, request);
      } catch (VirtualMachineError | LinkageError e) {
        LOGGER.error("MCP tool {} failed", request.name(), e);
        return CallToolResult.builder()
          .isError(true)
          .addTextContent("Internal error in tool %s: %s".formatted(request.name(), e))
          .build();
      }
    };
  }

  private CallToolResult managedCall(HubWorkspaceService managed, McpSyncServerExchange exchange,
                                     CallToolRequest request,
                                     BiFunction<McpSyncServerExchange, CallToolRequest, CallToolResult> handler) {
    if (exchange == null || !(exchange.transportContext().get(HubMcpConfiguration.SCOPE)
      instanceof HubWorkspaceService.ReadScope scope)) {
      return managedError("Managed workspace scope is required");
    }
    try {
      boolean list = McpWorkspaceFolders.LIST_TOOL.equals(request.name());
      var args = request.arguments() == null ? java.util.Map.<String, Object>of() : request.arguments();
      var result = managed.read(scope, args, list, () -> handler.apply(exchange, request));
      return Boolean.TRUE.equals(result.isError()) ? sanitizeManagedError(request.name(), result) : result;
    } catch (ResponseStatusException failure) {
      return managedError(failure.getReason());
    } catch (VirtualMachineError | LinkageError failure) {
      LOGGER.error("Managed MCP tool {} failed: {}", request.name(), failure.getClass().getSimpleName());
      return managedError("Analyzer failed while reading the workspace");
    }
  }

  private static CallToolResult sanitizeManagedError(String toolName, CallToolResult result) {
    var message = extractErrorText(result);
    LOGGER.warn("Managed MCP tool {} returned error: {}", toolName, message);
    var safe = safeClientError(message);
    return managedError(safe != null ? safe : "BSL tool failed for the selected workspace");
  }

  private static String extractErrorText(CallToolResult result) {
    if (result.content() == null || result.content().isEmpty()) {
      return "";
    }
    var parts = result.content().stream()
      .filter(TextContent.class::isInstance)
      .map(TextContent.class::cast)
      .map(TextContent::text)
      .filter(text -> text != null && !text.isBlank())
      .map(String::strip)
      .distinct()
      .toList();
    return String.join("; ", parts);
  }

  private static @Nullable String safeClientError(String message) {
    if (message.isEmpty() || message.length() > 256) {
      return null;
    }
    var firstLine = message.lines().findFirst().orElse("").strip();
    if (firstLine.isEmpty()
      || firstLine.indexOf('/') >= 0
      || firstLine.indexOf('\\') >= 0
      || firstLine.contains("file:")) {
      return null;
    }
    if (firstLine.startsWith("Type is not found: ") || firstLine.startsWith("Global member is not found: ")) {
      return firstLine;
    }
    return null;
  }

  private static CallToolResult managedError(String message) {
    return CallToolResult.builder().isError(true).addTextContent(message).build();
  }
}
