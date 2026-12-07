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
package com.github._1c_syntax.bsl.languageserver.types.registry;

import com.github._1c_syntax.bsl.context.PlatformContextGrabber;
import com.github._1c_syntax.bsl.context.PlatformFinder;
import com.github._1c_syntax.bsl.context.api.ContextProvider;
import com.github._1c_syntax.bsl.context.api.QueryContextProvider;
import com.github._1c_syntax.bsl.languageserver.configuration.LanguageServerConfiguration;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceScope;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Фабрика {@link ContextProvider} от {@code bsl-context}: создаёт парсер
 * синтакс-помощника установленной 1С и возвращает готовый провайдер. Подходящий
 * каталог {@code bin} платформы выбирается по
 * {@link com.github._1c_syntax.bsl.languageserver.configuration.platform.V8PlatformOptions#getBinPath()}
 * либо через {@code PlatformFinder.autoDetect()} (самая свежая установка на машине).
 * <p>
 * Распарсенные контексты кэшируются на уровне JVM по SHA-256 отпечатку файлов справки,
 * чтобы несколько рабочих областей на одном сервере разделяли один экземпляр
 * {@link PlatformContexts} без повторного разбора HBK и лишнего расхода памяти.
 */
@Slf4j
@Component
@WorkspaceScope
@RequiredArgsConstructor
public class PlatformContextProviderFactory {
  private static final List<String> HELP_FILES = List.of(
    "shcntx_ru.hbk", "shcntx_root.hbk", "shlang_ru.hbk", "shlang_root.hbk", "shquery_ru.hbk", "shquery_root.hbk"
  );

  private static final Cache<String, PlatformContexts> SHARED_CONTEXTS = Caffeine.newBuilder()
    .maximumSize(2)
    .softValues()
    .build();
  private static final Object PARSE_LOCK = new Object();
  private static final AtomicReference<Optional<Path>> AUTO_DETECTED_BIN = new AtomicReference<>();

  private final LanguageServerConfiguration configuration;

  /**
   * Включение загрузки платформенного контекста (1С синтакс-помощник).
   * По умолчанию включено; в тестах выключается через {@code application.properties}, чтобы
   * избежать дорогой автодетекции и парсинга HBK при подъёме контекста.
   */
  @Value("${app.platform-context.enabled:true}")
  private boolean platformContextEnabled;

  /**
   * Контексты одного разбора справки.
   *
   * @param provider      контекст встроенного языка: типы, коллекции, глобальный контекст.
   * @param queryProvider контекст языка запросов: таблицы и элементы языка.
   *                      Внутри текста запроса действует только он, поэтому и
   *                      держится отдельно; {@code null}, если справка его не дала.
   */
  public record PlatformContexts(ContextProvider provider, @Nullable QueryContextProvider queryProvider,
                                 @Nullable String diagnosticsFingerprint) {
    public PlatformContexts(ContextProvider provider, @Nullable QueryContextProvider queryProvider) {
      this(provider, queryProvider, null);
    }
  }

  /**
   * Создаёт новые контексты (или возвращает разделяемый экземпляр из кэша JVM),
   * прочитав HBK-файлы платформы.
   *
   * @return полностью инициализированные контексты, либо {@link Optional#empty()},
   *   если платформа не найдена / HBK не открылся
   * @throws IOException если парсинг упал на IO-ошибке (для логирования в caller'е)
   */
  public Optional<PlatformContexts> create() throws IOException {
    if (!platformContextEnabled) {
      LOGGER.debug("Platform context loader is disabled via app.platform-context.enabled=false");
      return Optional.empty();
    }
    var platformOptions = configuration.getV8PlatformOptions();
    if (!platformOptions.isEnabled()) {
      LOGGER.debug("Platform context loader is disabled via configuration");
      return Optional.empty();
    }
    var binPath = platformOptions.getBinPath();
    if (binPath == null) {
      binPath = autoDetectedBin();
      if (binPath == null) {
        LOGGER.debug("No 1C platform installations found on this machine");
        return Optional.empty();
      }
    }
    var fingerprint = helpFingerprint(binPath);
    if (fingerprint != null) {
      var cached = SHARED_CONTEXTS.getIfPresent(fingerprint);
      if (cached != null) {
        return Optional.of(cached);
      }
    }
    synchronized (PARSE_LOCK) {
      if (fingerprint != null) {
        var cached = SHARED_CONTEXTS.getIfPresent(fingerprint);
        if (cached != null) {
          return Optional.of(cached);
        }
      }
      var workDir = Files.createTempDirectory("bsl-context-");
      try {
        var grabber = PlatformContextGrabber.fromPlatformBin(binPath, workDir);
        grabber.parse();
        var provider = grabber.getProvider();
        if (provider == null) {
          return Optional.empty();
        }
        LOGGER.info("Loaded {} platform contexts from 1C syntax helper ({})",
          provider.getContexts().size(), binPath);
        var stableFingerprint = fingerprint != null && fingerprint.equals(helpFingerprint(binPath)) ? fingerprint : null;
        var contexts = new PlatformContexts(provider, grabber.getQueryProvider(), stableFingerprint);
        if (stableFingerprint != null) {
          SHARED_CONTEXTS.put(stableFingerprint, contexts);
        }
        return Optional.of(contexts);
      } finally {
        deleteQuietly(workDir);
      }
    }
  }

  private static @Nullable Path autoDetectedBin() {
    var cached = AUTO_DETECTED_BIN.get();
    if (cached != null) {
      return cached.orElse(null);
    }
    var detected = PlatformFinder.findLatest().map(PlatformFinder.PlatformInstall::binDir);
    AUTO_DETECTED_BIN.compareAndSet(null, detected);
    return AUTO_DETECTED_BIN.get().orElse(null);
  }

  private static void deleteQuietly(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort cleanup of empty temporary directory.
        }
      });
    } catch (IOException ignored) {
      // Best-effort cleanup of empty temporary directory.
    }
  }

  /** These are the inputs read by PlatformContextGrabber from a platform bin directory. */
  private static @Nullable String helpFingerprint(Path bin) {
    try {
      var combined = MessageDigest.getInstance("SHA-256");
      for (var name : HELP_FILES) {
        var path = bin.resolve(name);
        if (Files.notExists(path)) {
          combined.update((byte) 0);
          continue;
        }
        combined.update((byte) 1);
        try (var input = new DigestInputStream(Files.newInputStream(path), MessageDigest.getInstance("SHA-256"))) {
          input.transferTo(OutputStream.nullOutputStream());
          combined.update(input.getMessageDigest().digest());
        }
      }
      return HexFormat.of().formatHex(combined.digest());
    } catch (IOException | NoSuchAlgorithmException failure) {
      LOGGER.debug("Cannot fingerprint platform help in {}", bin, failure);
      return null;
    }
  }
}
