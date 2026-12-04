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
import com.github._1c_syntax.bsl.languageserver.utils.WorkspaceInput;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.net.URI;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

/** Идентичность входных данных снимка индекса. */
@Slf4j
public final class SnapshotIdentity {
  // Менять при изменении формата снимка или семантики анализатора в локальной сборке.
  private static final String PROTOCOL_VERSION = "try2-snapshot-1";
  private static final JsonMapper MAPPER = JsonMapper.builder()
    .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
    .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
    .build();

  private SnapshotIdentity() {
  }

  public record DeltaOverlay(Map<Path, byte[]> replaceDigests, Set<Path> omitPaths, Map<Path, byte[]> injectDigests) {
    public static final DeltaOverlay EMPTY = new DeltaOverlay(Map.of(), Set.of(), Map.of());
  }

  public record Detailed(String identity, Map<URI, byte[]> bslDigests) {
  }

  public record Pair(String baseIdentity, String currentIdentity) {
  }

  private record RelHashed(Path file, String nativeRel, byte[] sha256) {
  }

  /** Trusted revision должна охватывать также внешние библиотеки OneScript. */
  public static String compute(Path root, Path configurationRoot, LanguageServerConfiguration settings,
                               String revision, Path cacheDirectory) throws IOException {
    return compute(root, configurationRoot, settings, revision, cacheDirectory, false, false);
  }

  static String compute(Path root, Path configurationRoot, LanguageServerConfiguration settings,
                        String revision, Path cacheDirectory, boolean managed, boolean sealedTree) throws IOException {
    return compute(root, configurationRoot, settings, revision, cacheDirectory, managed, sealedTree, Map.of());
  }

  static String compute(Path root, Path configurationRoot, LanguageServerConfiguration settings,
                        String revision, Path cacheDirectory, boolean managed, boolean sealedTree,
                        Map<Path, byte[]> previousDigests) throws IOException {
    var overlay = previousDigests.isEmpty() ? DeltaOverlay.EMPTY
      : new DeltaOverlay(previousDigests, Set.of(), Map.of());
    return computeDetailed(root, configurationRoot, settings, revision, cacheDirectory, managed, sealedTree, overlay, false)
      .identity();
  }

  static Detailed computeDetailed(Path root, Path configurationRoot, LanguageServerConfiguration settings,
                                  @Nullable String revision, Path cacheDirectory, boolean managed,
                                  boolean sealedTree) throws IOException {
    return computeDetailed(root, configurationRoot, settings, revision, cacheDirectory, managed, sealedTree,
      DeltaOverlay.EMPTY, true);
  }

  static Pair computePair(Path root, Path configurationRoot, LanguageServerConfiguration settings,
                          @Nullable String baseRevision, @Nullable String currentRevision,
                          Path cacheDirectory, boolean managed, boolean sealedTree,
                          DeltaOverlay baseOverlay) throws IOException {
    long startedAt = System.nanoTime();
    Path workspace = normalize(root);
    Path configuration = normalize(configurationRoot);
    Path cache = normalize(cacheDirectory);
    var input = WorkspaceInput.forWorkspace(workspace);
    var baseDigest = sha256();
    var currentDigest = sha256();
    var roots = addCommonHeader(baseDigest, currentDigest, workspace, configuration, settings, managed, sealedTree, input);
    if (baseRevision != null && !baseRevision.isBlank()) {
      add(baseDigest, "revision");
      add(baseDigest, baseRevision);
    }
    if (currentRevision != null && !currentRevision.isBlank()) {
      add(currentDigest, "revision");
      add(currentDigest, currentRevision);
    }
    boolean hashFilesBase = managed || baseRevision == null || baseRevision.isBlank();
    boolean hashFilesCurrent = managed || currentRevision == null || currentRevision.isBlank();
    if (hashFilesBase) {
      add(baseDigest, "files");
    }
    if (hashFilesCurrent) {
      add(currentDigest, "files");
    }
    if (hashFilesBase || hashFilesCurrent) {
      var allRoots = collectScanRoots(workspace, configuration, roots);
      boolean allFiles = managed && input == null;
      for (Path scanRoot : allRoots) {
        if (managed && sealedTree && scanRoot.startsWith(workspace)) {
          continue;
        }
        boolean rejectLinks = managed && scanRoot.startsWith(workspace);
        var scanned = scanRoot(scanRoot, cache, rejectLinks, allFiles, input, Map.of());
        if (hashFilesCurrent) {
          feedRoot(currentDigest, scanRoot, scanned.resolvedRoot(), scanned.entries(), DeltaOverlay.EMPTY, null);
        }
        if (hashFilesBase) {
          feedRoot(baseDigest, scanRoot, scanned.resolvedRoot(), scanned.entries(), baseOverlay, null);
        }
      }
    }
    String baseId = HexFormat.of().formatHex(baseDigest.digest());
    String currentId = HexFormat.of().formatHex(currentDigest.digest());
    long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
    if (elapsedMs >= 1000) {
      LOGGER.info("Computed snapshot identity pair for {} in {} ms", workspace, elapsedMs);
    }
    return new Pair(baseId, currentId);
  }

  /**
   * Computes a deterministic O(changed files) snapshot identity for an external-root incremental delta
   * chained from a verified base snapshot, avoiding full-tree hashing of untouched workspace files.
   */
  static String computeExternalDelta(Path root, Path configurationRoot, LanguageServerConfiguration settings,
                                     @Nullable String currentRevision, Path cacheDirectory, String baseSnapshot,
                                     List<ManagedSnapshotDelta.Change> resolvedChanges) throws IOException {
    Path workspace = normalize(root);
    Path configuration = normalize(configurationRoot);
    var input = WorkspaceInput.forWorkspace(workspace);
    var digest = sha256();
    add(digest, "try2-external-delta-1");
    addCommonHeader(digest, null, workspace, configuration, settings, true, false, input);
    add(digest, "base-snapshot");
    add(digest, baseSnapshot);
    if (currentRevision != null && !currentRevision.isBlank()) {
      add(digest, "revision");
      add(digest, currentRevision);
    }
    add(digest, "delta-changes");
    var sorted = new ArrayList<>(resolvedChanges);
    sorted.sort(Comparator.comparing(ManagedSnapshotDelta.Change::path)
      .thenComparing(ManagedSnapshotDelta.Change::action));
    for (var change : sorted) {
      add(digest, change.path());
      add(digest, change.action());
      add(digest, change.previousSha256() == null ? "" : change.previousSha256());
      add(digest, change.sha256() == null ? "" : change.sha256());
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static Detailed computeDetailed(Path root, Path configurationRoot, LanguageServerConfiguration settings,
                                          @Nullable String revision, Path cacheDirectory, boolean managed,
                                          boolean sealedTree, DeltaOverlay overlay, boolean collectBsl) throws IOException {
    long startedAt = System.nanoTime();
    Path workspace = normalize(root);
    Path configuration = normalize(configurationRoot);
    Path cache = normalize(cacheDirectory);
    var input = WorkspaceInput.forWorkspace(workspace);
    var digest = sha256();
    var roots = addCommonHeader(digest, null, workspace, configuration, settings, managed, sealedTree, input);
    if (revision != null && !revision.isBlank()) {
      add(digest, "revision");
      add(digest, revision);
    }
    Map<URI, byte[]> bslDigests = collectBsl ? new HashMap<>() : Map.of();
    if (managed || revision == null || revision.isBlank()) {
      add(digest, "files");
      var allRoots = collectScanRoots(workspace, configuration, roots);
      boolean allFiles = managed && input == null;
      for (Path scanRoot : allRoots) {
        if (managed && sealedTree && scanRoot.startsWith(workspace)) {
          continue;
        }
        boolean rejectLinks = managed && scanRoot.startsWith(workspace);
        var scanned = scanRoot(scanRoot, cache, rejectLinks, allFiles, input, overlay.replaceDigests());
        feedRoot(digest, scanRoot, scanned.resolvedRoot(), scanned.entries(), overlay, collectBsl ? bslDigests : null);
      }
    }
    String result = HexFormat.of().formatHex(digest.digest());
    long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
    if (elapsedMs >= 1000) {
      LOGGER.info("Computed snapshot identity for {} in {} ms", workspace, elapsedMs);
    }
    return new Detailed(result, bslDigests);
  }

  private static List<Path> addCommonHeader(MessageDigest first, @Nullable MessageDigest second,
                                            Path workspace, Path configuration, LanguageServerConfiguration settings,
                                            boolean managed, boolean sealedTree, @Nullable WorkspaceInput input)
    throws IOException {
    addBoth(first, second, PROTOCOL_VERSION);
    addBoth(first, second, Integer.toString(ReferenceDatabase.FORMAT));
    addBoth(first, second, analyzerVersion());
    addBoth(first, second, workspace.toUri().toString());
    addBoth(first, second, configuration.toUri().toString());
    addBoth(first, second, settingsJson(settings));
    if (managed && sealedTree) {
      addBoth(first, second, "hub-published-tree");
      addBoth(first, second, String.valueOf(Files.readAttributes(workspace, BasicFileAttributes.class).fileKey()));
    }
    // Порядок корней значим для разрешения одинаковых имён библиотек.
    var roots = libraryRoots(configuration, settings, input);
    for (Path libraryRoot : roots) {
      addBoth(first, second, libraryRoot.toUri().toString());
    }
    return roots;
  }

  private static void addBoth(MessageDigest first, @Nullable MessageDigest second, String value) {
    add(first, value);
    if (second != null) {
      add(second, value);
    }
  }

  private static LinkedHashSet<Path> collectScanRoots(Path workspace, Path configuration, List<Path> roots) {
    var allRoots = new LinkedHashSet<Path>();
    allRoots.add(workspace);
    allRoots.add(configuration);
    allRoots.addAll(roots);
    return allRoots;
  }

  private static List<Path> libraryRoots(Path configuration, LanguageServerConfiguration settings,
                                         @Nullable WorkspaceInput input) {
    var roots = new LinkedHashSet<Path>();
    roots.add(configuration);
    for (String name : settings.getOscriptOptions().getLibRoots()) {
      Path path = Path.of(name);
      roots.add(input == null ? normalize(path.isAbsolute() ? path : configuration.resolve(path))
        : input.resolve(configuration, path));
    }
    if (input == null && settings.getOscriptOptions().isUseEnvLibLocation()) {
      String env = System.getenv("OSCRIPT_LIB_LOCATION");
      if (env != null && !env.isBlank()) {
        for (String part : env.split(Pattern.quote(File.pathSeparator))) {
          if (!part.isBlank()) {
            roots.add(normalize(Path.of(part)));
          }
        }
      }
    }
    return List.copyOf(roots);
  }

  private static String settingsJson(LanguageServerConfiguration settings) throws IOException {
    // Workspace configuration is a scoped proxy. Serialize the public configuration contract.
    ObjectNode tree = (ObjectNode) MAPPER.readTree(
      MAPPER.writerFor(LanguageServerConfiguration.class).writeValueAsBytes(settings));
    sortSet(tree, "diagnostics", "ignoredAuthors");
    sortSet(tree, "diagnostics", "subsystemsFilter", "include");
    sortSet(tree, "diagnostics", "subsystemsFilter", "exclude");
    sortSet(tree, "codeLens", "testRunner", "testSources");
    sortSet(tree, "codeLens", "testRunner", "annotations");
    return MAPPER.writeValueAsString(tree);
  }

  private static void sortSet(ObjectNode root, String... path) {
    var node = root;
    for (int i = 0; i < path.length - 1; i++) {
      if (!(node.get(path[i]) instanceof ObjectNode child)) {
        return;
      }
      node = child;
    }
    if (!(node.get(path[path.length - 1]) instanceof ArrayNode array)) {
      return;
    }
    var values = new ArrayList<String>();
    array.forEach(value -> values.add(value.asString()));
    values.sort(String::compareTo);
    array.removeAll();
    values.forEach(array::add);
  }

  private record ScannedRoot(Path resolvedRoot, @Nullable List<RelHashed> entries) {
  }

  private static ScannedRoot scanRoot(Path requestedRoot, Path cache, boolean rejectLinks,
                                      boolean allFiles, @Nullable WorkspaceInput input,
                                      Map<Path, byte[]> precomputedDigests) throws IOException {
    var root = input == null && allFiles && !rejectLinks && Files.exists(requestedRoot)
      ? requestedRoot.toRealPath() : requestedRoot;
    boolean directory;
    try {
      directory = input == null ? Files.isDirectory(root) : input.attributes(root).isDirectory();
    } catch (NoSuchFileException absent) {
      directory = false;
    }
    if (!directory) {
      return new ScannedRoot(root, null);
    }
    if (input != null) {
      var hashed = input.hashTree(root, cache, rejectLinks, allFiles, SnapshotIdentity::relevant, precomputedDigests);
      var entries = new ArrayList<RelHashed>(hashed.size());
      for (var item : hashed) {
        entries.add(new RelHashed(item.file(), root.relativize(item.file()).toString(), item.sha256()));
      }
      entries.sort(Comparator.comparing(RelHashed::nativeRel));
      return new ScannedRoot(root, entries);
    }

    var files = new ArrayList<Path>();
    var visitor = new SimpleFileVisitor<Path>() {
      @Override
      public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
        if (directory.startsWith(cache) || (directory.getFileName() != null
          && directory.getFileName().toString().equals(".git"))) {
          return FileVisitResult.SKIP_SUBTREE;
        }
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
        if (rejectLinks && attributes.isSymbolicLink()) {
          throw new IOException("Managed workspace contains a symbolic link");
        }
        if (!file.startsWith(cache) && (attributes.isRegularFile()
          || (attributes.isSymbolicLink() && Files.isRegularFile(file))) && (allFiles || relevant(file))) {
          files.add(file);
        }
        return FileVisitResult.CONTINUE;
      }
    };
    Files.walkFileTree(root, visitor);
    files.sort((a, b) -> root.relativize(a).toString().compareTo(root.relativize(b).toString()));

    var entries = new ArrayList<RelHashed>(files.size());
    int workers = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
    if (workers > 1 && files.size() >= 64) {
      byte[][] fileDigests = new byte[files.size()][];
      var cursor = new AtomicInteger();
      var failure = new AtomicReference<Throwable>();
      var pool = new ForkJoinPool(workers);
      try {
        pool.submit(() -> java.util.stream.IntStream.range(0, workers).parallel().forEach(worker -> {
          byte[] buffer = new byte[65536];
          var md = sha256();
          while (failure.get() == null) {
            int idx = cursor.getAndIncrement();
            if (idx >= files.size()) {
              return;
            }
            var file = files.get(idx);
            var previous = precomputedDigests.get(file);
            if (previous != null) {
              fileDigests[idx] = previous;
              continue;
            }
            md.reset();
            try (var stream = Files.newInputStream(file)) {
              int read;
              while ((read = stream.read(buffer)) != -1) {
                md.update(buffer, 0, read);
              }
              fileDigests[idx] = md.digest();
            } catch (Throwable err) {
              failure.compareAndSet(null, err);
              return;
            }
          }
        })).join();
      } finally {
        pool.shutdownNow();
      }
      var err = failure.get();
      if (err != null) {
        if (err instanceof IOException io) {
          throw io;
        }
        if (err instanceof RuntimeException runtime) {
          throw runtime;
        }
        if (err instanceof Error error) {
          throw error;
        }
        throw new IOException(err);
      }
      for (int i = 0; i < files.size(); i++) {
        var file = files.get(i);
        entries.add(new RelHashed(file, root.relativize(file).toString(), fileDigests[i]));
      }
      return new ScannedRoot(root, entries);
    }

    byte[] buffer = new byte[65536];
    var fileDigest = sha256();
    for (Path file : files) {
      var previous = precomputedDigests.get(file);
      byte[] hash;
      if (previous != null) {
        hash = previous;
      } else {
        fileDigest.reset();
        try (var stream = Files.newInputStream(file)) {
          int read;
          while ((read = stream.read(buffer)) != -1) {
            fileDigest.update(buffer, 0, read);
          }
        }
        hash = fileDigest.digest();
      }
      entries.add(new RelHashed(file, root.relativize(file).toString(), hash));
    }
    return new ScannedRoot(root, entries);
  }

  private static void feedRoot(MessageDigest digest, Path requestedRoot, Path resolvedRoot,
                               @Nullable List<RelHashed> entries, DeltaOverlay overlay,
                               @Nullable Map<URI, byte[]> collectBsl) {
    add(digest, requestedRoot.toUri().toString());
    if (!resolvedRoot.equals(requestedRoot)) {
      add(digest, resolvedRoot.toUri().toString());
    }
    if (entries == null) {
      add(digest, "missing");
      return;
    }
    add(digest, "directory");
    List<RelHashed> effective = entries;
    boolean hasOverlay = !overlay.replaceDigests().isEmpty() || !overlay.omitPaths().isEmpty()
      || !overlay.injectDigests().isEmpty();
    if (hasOverlay) {
      var adjusted = new ArrayList<RelHashed>(entries.size() + overlay.injectDigests().size());
      for (var entry : entries) {
        if (overlay.omitPaths().contains(entry.file())) {
          continue;
        }
        var replaced = overlay.replaceDigests().get(entry.file());
        adjusted.add(replaced != null ? new RelHashed(entry.file(), entry.nativeRel(), replaced) : entry);
      }
      boolean injected = false;
      for (var inject : overlay.injectDigests().entrySet()) {
        var path = inject.getKey();
        if (path.startsWith(resolvedRoot)) {
          adjusted.add(new RelHashed(path, resolvedRoot.relativize(path).toString(), inject.getValue()));
          injected = true;
        }
      }
      if (injected) {
        adjusted.sort(Comparator.comparing(RelHashed::nativeRel));
      }
      effective = adjusted;
    }
    for (var entry : effective) {
      add(digest, entry.nativeRel().replace(File.separatorChar, '/'));
      add(digest, entry.sha256());
      if (collectBsl != null && entry.nativeRel().toLowerCase(Locale.ROOT).endsWith(".bsl")) {
        collectBsl.put(entry.file().toUri(), entry.sha256());
      }
    }
  }

  private static boolean relevant(Path file) {
    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
    return name.endsWith(".bsl") || name.endsWith(".os") || name.endsWith(".xml")
      || name.endsWith(".mdo") || name.endsWith(".form") || name.endsWith(".dcss")
      || name.endsWith(".json") || name.equals("lib.config") || name.equals("parentconfigurations.bin");
  }

  private static Path normalize(Path path) {
    return path.toAbsolutePath().normalize();
  }

  private static String analyzerVersion() throws IOException {
    String version = SnapshotIdentity.class.getPackage().getImplementationVersion();
    if (version != null && !version.isBlank()) {
      return version;
    }
    try (var input = Thread.currentThread().getContextClassLoader().getResourceAsStream("META-INF/MANIFEST.MF")) {
      if (input != null) {
        version = new Manifest(input).getMainAttributes().getValue(Attributes.Name.IMPLEMENTATION_VERSION);
      }
    }
    return version == null || version.isBlank() ? "local-try2" : version;
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void add(MessageDigest digest, String value) {
    add(digest, value.getBytes(StandardCharsets.UTF_8));
  }

  private static void add(MessageDigest digest, byte[] value) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
    digest.update(value);
  }
}
