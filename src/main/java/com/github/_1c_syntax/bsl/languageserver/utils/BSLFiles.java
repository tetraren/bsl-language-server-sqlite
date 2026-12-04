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
package com.github._1c_syntax.bsl.languageserver.utils;

import lombok.experimental.UtilityClass;
import org.apache.commons.io.filefilter.IOFileFilter;
import org.apache.commons.io.filefilter.SuffixFileFilter;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.ObjLongConsumer;

/**
 * Поиск BSL/OS файлов внутри каталога с учётом исключений.
 * Каталоги под {@code excludePaths} не разворачиваются — обход обрезается
 * на уровне directory-фильтра.
 */
@UtilityClass
public class BSLFiles {

  private static final String[] BSL_EXTENSIONS = {"bsl", "os"};
  private static final IOFileFilter BSL_FILE_FILTER = new SuffixFileFilter(BSL_EXTENSIONS);

  /**
   * Возвращает все BSL/OS файлы внутри {@code srcDir}, не попадающие под {@code excludePaths}.
   * Каталоги, совпадающие с паттернами исключения, не разворачиваются.
   *
   * @param srcDir       корневой каталог поиска
   * @param excludePaths паттерны исключения (см. {@link PathExclusionUtils}); {@code null} или пустой
   *                     список означает «без фильтрации»
   * @return найденные файлы; пустая коллекция, если ничего не найдено
   */
  public static Collection<File> listBslFiles(Path srcDir, @Nullable List<String> excludePaths) {
    var files = new ArrayList<File>();
    walk(srcDir, new BslFileCollector(srcDir, PathExclusionUtils.filters(excludePaths), false,
      (path, size) -> files.add(path.toFile())));
    return files;
  }

  public record SourceFile(File file, long bytes) {}

  public record SourceDiscovery(List<SourceFile> files, boolean oneScriptScanRequired) {}

  public static SourceDiscovery discoverSources(Path srcDir, @Nullable List<String> excludePaths,
                                                boolean checkForOneScript) {
    var files = new ArrayList<SourceFile>();
    var collector = new BslFileCollector(srcDir, PathExclusionUtils.filters(excludePaths), checkForOneScript,
      (path, size) -> files.add(new SourceFile(path.toFile(), size)));
    walk(srcDir, collector);
    return new SourceDiscovery(files, collector.oneScriptScanRequired);
  }

  private static void walk(Path srcDir, BslFileCollector collector) {
    try {
      var workspace = WorkspaceInput.forWorkspace(srcDir);
      if (workspace != null) {
        workspace.walk(srcDir, Integer.MAX_VALUE, collector);
        return;
      }
      // Атрибуты файла приходят из самого обхода. Фильтр FileUtils.listFiles спрашивал их
      // у файловой системы заново, на каждый файл и до проверки расширения, — а в выгрузке
      // конфигурации модулей лишь малая часть файлов.
      Files.walkFileTree(srcDir, collector);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Обход каталога, собирающий BSL/OS файлы и не заходящий в исключённые каталоги.
   */
  private static final class BslFileCollector extends SimpleFileVisitor<Path> {

    private final Path root;
    private final PathExclusionUtils.ExclusionFilters exclusions;
    private final ObjLongConsumer<Path> found;
    private boolean oneScriptScanRequired;

    private BslFileCollector(Path root, PathExclusionUtils.ExclusionFilters exclusions, boolean checkForOneScript,
                             ObjLongConsumer<Path> found) {
      this.root = root;
      this.exclusions = exclusions;
      this.found = found;
      oneScriptScanRequired = !checkForOneScript;
    }

    @Override
    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
      if (!dir.equals(root) && !accepts(exclusions.directoryFilter(), dir, attributes)) {
        oneScriptScanRequired = true;
        return FileVisitResult.SKIP_SUBTREE;
      }
      return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
      if (!oneScriptScanRequired) {
        var name = file.getFileName().toString();
        // The library scanner follows aliases and traverses excluded directories.
        oneScriptScanRequired = attributes.isSymbolicLink() || attributes.isOther()
          || "lib.config".equalsIgnoreCase(name) || name.regionMatches(true, name.length() - 3, ".os", 0, 3);
      }
      if (accepts(BSL_FILE_FILTER, file, attributes) && accepts(exclusions.fileFilter(), file, attributes)) {
        var source = regularFileAttributes(file, attributes);
        if (source != null) {
          found.accept(file, source.size());
        }
      }
      return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFileFailed(Path file, IOException exc) {
      // Корня нет, файл удалён посреди обхода либо каталог не читается — модулей там не
      // найти, а остальные искать надо. Так же поступал и FileUtils.listFiles.
      oneScriptScanRequired = true;
      return FileVisitResult.CONTINUE;
    }
  }

  private static boolean accepts(IOFileFilter filter, Path path, BasicFileAttributes attributes) {
    return filter.accept(path, attributes) == FileVisitResult.CONTINUE;
  }

  private static @Nullable BasicFileAttributes regularFileAttributes(Path file, BasicFileAttributes attributes) {
    // Обход по ссылкам не идёт, и атрибуты ссылки — её собственные; на что она указывает,
    // приходится спросить отдельно.
    if (attributes.isSymbolicLink()) {
      try {
        attributes = Files.readAttributes(file, BasicFileAttributes.class);
      } catch (IOException unavailable) {
        return null;
      }
    }
    return attributes.isRegularFile() ? attributes : null;
  }
}
