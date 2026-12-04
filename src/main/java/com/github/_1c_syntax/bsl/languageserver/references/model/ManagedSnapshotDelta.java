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

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The net change between a confirmed snapshot and the Hub's published tree. */
public record ManagedSnapshotDelta(String baseVersion, String baseSnapshot, List<Change> changes) {
  private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");

  public ManagedSnapshotDelta {
    if (!isDigest(baseVersion) || !isDigest(baseSnapshot) || changes == null || changes.size() > 256) {
      throw new IllegalArgumentException("Invalid snapshot delta");
    }
    changes = List.copyOf(changes);
    if (changes.stream().map(Change::path).distinct().count() != changes.size()) {
      throw new IllegalArgumentException("Duplicate snapshot input");
    }
  }

  public record Change(String path, String action, @Nullable String previousSha256, @Nullable String sha256) {
    public Change {
      if (path == null || path.length() > 800 || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0 || path.chars().anyMatch(Character::isISOControl)
        || List.of(path.split("/", -1)).stream().anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))) {
        throw new IllegalArgumentException("Invalid snapshot input");
      }
      var valid = switch (action) {
        case "add", "upsert" -> previousSha256 == null && isDigest(sha256);
        case "modify" -> isDigest(previousSha256) && isDigest(sha256);
        case "delete" -> (previousSha256 == null || isDigest(previousSha256)) && sha256 == null;
        default -> false;
      };
      if (!valid) {
        throw new IllegalArgumentException("Invalid snapshot change");
      }
    }

    public boolean isBslChange() {
      return (action.equals("modify") || action.equals("add") || action.equals("delete") || action.equals("upsert"))
        && path.toLowerCase(Locale.ROOT).endsWith(".bsl");
    }

    public Path verify(Path workspace) throws IOException {
      var file = workspace.resolve(path).normalize();
      if (!file.startsWith(workspace)) {
        throw new InputMismatch(path);
      }
      if ("delete".equals(action)) {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
          throw new InputMismatch(path);
        }
      } else if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())
        || !hash(file).equals(sha256)) {
        throw new InputMismatch(path);
      }
      return file;
    }
  }

  public boolean editsBslOnly() {
    return changes.stream().allMatch(Change::isBslChange);
  }

  public static boolean isDigest(@Nullable String value) {
    return value != null && SHA.matcher(value).matches();
  }

  public static String snapshotDirectory(String identity) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(HexFormat.of().parseHex(identity));
  }

  public static byte[] digest(byte[] bytes) {
    return sha256().digest(bytes);
  }

  public static String hash(Path file) throws IOException {
    var digest = sha256();
    try (InputStream input = Files.newInputStream(file)) {
      byte[] buffer = new byte[8192];
      int read;
      while ((read = input.read(buffer)) != -1) {
        digest.update(buffer, 0, read);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  public static final class InputMismatch extends IOException {
    private final String path;

    InputMismatch(String path) {
      super("Published input does not match the Hub receipt");
      this.path = path;
    }

    public String path() {
      return path;
    }
  }
}
