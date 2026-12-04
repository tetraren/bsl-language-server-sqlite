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

import com.github._1c_syntax.bsl.languageserver.configuration.LanguageServerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SnapshotIdentityTest {
  @TempDir
  Path root;

  @Test
  void tracksFilesSettingsAndTrustedRevision() throws IOException {
    var settings = new LanguageServerConfiguration();
    var cache = root.resolve("cache");
    var file = root.resolve("module.bsl");
    Files.writeString(file, "first");
    String original = SnapshotIdentity.compute(root, root, settings, "", cache);
    String trusted = SnapshotIdentity.compute(root, root, settings, "revision-1", cache);
    Files.writeString(file, "second");
    assertThat(SnapshotIdentity.compute(root, root, settings, null, cache)).isNotEqualTo(original);
    assertThat(SnapshotIdentity.compute(root, root, settings, "revision-1", cache)).isEqualTo(trusted);
    assertThat(SnapshotIdentity.compute(root, root, settings, "revision-2", cache)).isNotEqualTo(trusted);
    settings.setSupportThickClientFileMode(true);
    assertThat(SnapshotIdentity.compute(root, root, settings, "revision-1", cache)).isNotEqualTo(trusted);
  }
}
