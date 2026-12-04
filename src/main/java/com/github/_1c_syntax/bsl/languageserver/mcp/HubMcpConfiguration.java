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

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStreamableServerTransportProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
@Profile("hub-managed")
class HubMcpConfiguration {

  static final String SCOPE = HubMcpConfiguration.class.getName() + ".scope";

  @Bean
  WebMvcStreamableServerTransportProvider hubStreamableTransport(
    @Qualifier("mcpServerJsonMapper") JsonMapper mapper,
    McpServerStreamableHttpProperties properties
  ) {
    return WebMvcStreamableServerTransportProvider.builder()
      .jsonMapper(new JacksonMcpJsonMapper(mapper))
      .mcpEndpoint(properties.getMcpEndpoint())
      .keepAliveInterval(properties.getKeepAliveInterval())
      .disallowDelete(properties.isDisallowDelete())
      .contextExtractor(request -> request.attribute(SCOPE)
        .map(scope -> McpTransportContext.create(Map.of(SCOPE, scope))).orElse(McpTransportContext.EMPTY))
      .build();
  }

  @Bean
  HubAuthenticationFilter hubAuthenticationFilter(
      @Value("${BSL_HUB_CONTROL_TOKEN_FILE:/run/bsl-hub-control-token}") String tokenFile,
      McpServerStreamableHttpProperties properties
  ) throws IOException {
    return new HubAuthenticationFilter(Path.of(tokenFile), properties.getMcpEndpoint());
  }

  @Order(Ordered.HIGHEST_PRECEDENCE + 10)
  static final class HubAuthenticationFilter extends OncePerRequestFilter {
    private final byte[] token;
    private final String endpoint;

    HubAuthenticationFilter(Path tokenFile, String endpoint) throws IOException {
      String secret = Files.readString(tokenFile).strip();
      if (!secret.matches("[A-Za-z0-9_-]{32,128}")) {
        throw new IllegalArgumentException("Invalid Hub service credential");
      }
      token = secret.getBytes(StandardCharsets.US_ASCII);
      this.endpoint = endpoint;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
      String path = request.getServletPath();
      @Nullable String presented = request.getHeader("X-BSL-Hub-Token");
      if (presented == null || !MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.US_ASCII))) {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        return;
      }
      if (path.equals(endpoint)) {
        var owner = request.getHeader("X-BSL-Hub-Owner");
        var ready = request.getHeader("X-BSL-Hub-Projects");
        try {
          Set<String> projects = ready == null ? null : ready.isEmpty() ? Set.of() : Set.of(ready.split(",", -1));
          request.setAttribute(SCOPE, new HubWorkspaceService.ReadScope(
            owner, request.getHeader("X-BSL-Hub-Project"), projects));
        } catch (ResponseStatusException | IllegalArgumentException failure) {
          response.setStatus(HttpServletResponse.SC_FORBIDDEN);
          return;
        }
      }
      chain.doFilter(request, response);
    }
  }
}
