/*
 * This file is a part of BSL Language Server.
 * Copyright (c) 2018-2026 Alexey Sosnoviy, Nikita Fedkin and contributors
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.references.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CachedDiagnosticsTest {

  @Test
  void readingCorruptDatabasePreservesItUntilTheNextWrite(@TempDir Path folder) throws Exception {
    var path = Files.writeString(folder.resolve("diagnostics.sqlite"), "not a database");
    var uri = folder.resolve("Example.bsl").toUri();
    var fingerprint = new byte[] {1, 2, 3};
    try (var cache = new CachedDiagnostics(path)) {
      assertThat(cache.find("snapshot", uri, fingerprint)).isEmpty();
      assertThat(Files.readString(path)).isEqualTo("not a database");

      cache.write("snapshot", List.of(new CachedDiagnostics.Entry(uri, fingerprint, List.of())));

      assertThat(cache.find("snapshot", uri, fingerprint)).contains(List.of());
      assertThat(cache.find("old-snapshot", uri, fingerprint)).isEmpty();
      assertThat(cache.find("snapshot", uri, new byte[] {0})).isEmpty();
    }
  }
}
