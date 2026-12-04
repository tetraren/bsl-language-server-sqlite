/*
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.reader.common;

import com.github._1c_syntax.bsl.languageserver.utils.WorkspaceInput;
import com.github._1c_syntax.bsl.supconf.ParseSupportData;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

public final class MetadataInput {
  private MetadataInput() {
  }

  public static boolean exists(Path path, @Nullable WorkspaceInput input) {
    if (input == null) {
      return path.toFile().exists();
    }
    try {
      input.attributes(path);
      return true;
    } catch (NoSuchFileException absent) {
      return false;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  public static boolean isFile(Path path, @Nullable WorkspaceInput input) {
    return input == null ? path.toFile().isFile() : input.isRegularFile(path);
  }

  public static void checkReaderRoot(Path path, @Nullable WorkspaceInput input) {
    if (input != null && (!path.isAbsolute() || !path.equals(path.normalize()) || !path.startsWith(input.root()))) {
      throw new UncheckedIOException(new AccessDeniedException(path.toString()));
    }
  }

  public static void readSupportData(Path path, @Nullable WorkspaceInput input) {
    if (input == null) {
      if (path.toFile().exists()) {
        ParseSupportData.read(path);
      }
      return;
    }
    try {
      input.read(path, () -> {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
          throw new IOException("Expected a support configuration file: " + path);
        }
        ParseSupportData.read(path);
        return null;
      });
    } catch (NoSuchFileException absent) {
      // The export may have no support data.
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }
}
