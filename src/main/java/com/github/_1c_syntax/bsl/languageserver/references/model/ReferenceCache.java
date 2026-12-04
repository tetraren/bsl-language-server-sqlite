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
import com.github._1c_syntax.bsl.languageserver.infrastructure.CachePathProvider;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceScope;
import jakarta.annotation.PreDestroy;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.nio.charset.StandardCharsets;

/** Owns the database and its exclusive workspace lease until workspace removal. */
@Component
@WorkspaceScope
@ConditionalOnProperty(name = "bsl.index.enabled", havingValue = "true")
public class ReferenceCache {
  private final Path directory;
  private final String revision;
  private @Nullable Path managedDirectory;
  private @Nullable String managedRevision;
  private boolean sealedTree;
  private volatile @Nullable ReferenceDatabase database;
  private @Nullable FileChannel channel;
  private @Nullable FileLock lease;
  private @Nullable Path inPlaceBaseDir;
  private @Nullable Path inPlaceTargetDir;

  public ReferenceCache(CachePathProvider paths, @Value("${app.cache.basePath}") String base,
                        @Value("${app.cache.fullPath:}") String full, @Value("${bsl.index.revision:}") String revision) {
    this.directory = paths.getCachePath(base, full).resolve("references");
    this.revision = revision;
  }

  public @Nullable ReferenceDatabase current() {
    return database;
  }

  public boolean hasTrustedRevision() {
    return managedRevision == null ? revision != null && !revision.isBlank() : sealedTree;
  }

  /** Called in workspace scope before opening a managed database. */
  public synchronized void configureManaged(Path instanceDirectory, String publishedVersion, boolean sealedTree) {
    if (database != null || managedDirectory != null) {
      throw new IllegalStateException("Workspace cache already configured");
    }
    managedDirectory = instanceDirectory;
    managedRevision = publishedVersion;
    this.sealedTree = sealedTree;
  }

  public String identity(Path root, Path metadata, LanguageServerConfiguration settings) {
    return identity(root, metadata, settings, managedRevision);
  }

  public String identity(Path root, Path metadata, LanguageServerConfiguration settings, @Nullable String version) {
    return identity(root, metadata, settings, version, Map.of());
  }

  public String identity(Path root, Path metadata, LanguageServerConfiguration settings, @Nullable String version,
                         Map<Path, byte[]> previousDigests) {
    try {
      var managed = managedDirectory;
      return managed == null ? SnapshotIdentity.compute(root, metadata, settings, revision, directory)
        : SnapshotIdentity.compute(root, metadata, settings, version, managed, true, sealedTree, previousDigests);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  public SnapshotIdentity.Detailed identityDetailed(Path root, Path metadata, LanguageServerConfiguration settings) {
    try {
      var managed = managedDirectory;
      return managed == null
        ? SnapshotIdentity.computeDetailed(root, metadata, settings, revision, directory, false, false)
        : SnapshotIdentity.computeDetailed(root, metadata, settings, managedRevision, managed, true, sealedTree);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  public SnapshotIdentity.Pair identityPair(Path root, Path metadata, LanguageServerConfiguration settings,
                                            @Nullable String baseVersion, SnapshotIdentity.DeltaOverlay baseOverlay) {
    try {
      var managed = managedDirectory;
      if (managed == null) {
        throw new IllegalStateException("Delta pair requires a managed cache");
      }
      return SnapshotIdentity.computePair(root, metadata, settings, baseVersion, managedRevision,
        managed, true, sealedTree, baseOverlay);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  public String externalDeltaIdentity(Path root, Path metadata, LanguageServerConfiguration settings,
                                      String baseSnapshot, List<ManagedSnapshotDelta.Change> resolvedChanges) {
    try {
      var managed = managedDirectory;
      if (managed == null) {
        throw new IllegalStateException("External delta requires a managed cache");
      }
      return SnapshotIdentity.computeExternalDelta(root, metadata, settings, managedRevision, managed,
        baseSnapshot, resolvedChanges);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /**
   * Opens a verified base snapshot in place (without copying the SQLite file) to apply an ACID WAL delta
   * and atomically rename the snapshot directory to {@code targetIdentity} on commit.
   */
  public synchronized @Nullable ReferenceDatabase openForInPlaceDelta(URI workspace, String baseSnapshot,
                                                                      String targetIdentity) {
    if (database != null) {
      return database;
    }
    var managed = managedDirectory;
    if (managed == null || !ManagedSnapshotDelta.isDigest(baseSnapshot)
      || !ManagedSnapshotDelta.isDigest(targetIdentity)) {
      return null;
    }
    var targetDir = managed.resolve(ManagedSnapshotDelta.snapshotDirectory(targetIdentity));
    var targetSqlite = targetDir.resolve("index.sqlite");
    try {
      if (Files.isRegularFile(targetSqlite) && ReferenceDatabase.sealed(targetSqlite)) {
        return open(workspace, targetIdentity);
      }
      var baseDir = managed.resolve(ManagedSnapshotDelta.snapshotDirectory(baseSnapshot));
      var baseSqlite = baseDir.resolve("index.sqlite");
      if (!Files.isRegularFile(baseSqlite) || !ReferenceDatabase.sealed(baseSqlite)) {
        return null;
      }
      channel = FileChannel.open(baseDir.resolve("index.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      lease = channel.tryLock();
      if (lease == null) {
        throw new IllegalStateException("Reference cache in use: " + workspace);
      }
      if (!ReferenceDatabase.sealed(baseSqlite)) {
        close();
        return null;
      }
      database = ReferenceDatabase.open(baseSqlite);
      inPlaceBaseDir = baseDir;
      inPlaceTargetDir = targetDir;
      return database;
    } catch (IOException | RuntimeException failure) {
      close();
      throw new IllegalStateException("Cannot open reference cache for in-place delta: " + workspace, failure);
    }
  }

  public synchronized @Nullable ReferenceDatabase commitInPlaceDelta(URI workspace, String identity,
                                                                     Set<URI> expected, int sourceCount)
    throws IOException {
    var active = database;
    var baseDir = inPlaceBaseDir;
    var targetDir = inPlaceTargetDir;
    if (active == null || baseDir == null || targetDir == null) {
      throw new IllegalStateException("No in-place delta active for " + workspace);
    }
    if (!active.commitAtomicDeltaAndClose(identity, expected, sourceCount)) {
      return null;
    }
    database = null;
    inPlaceBaseDir = null;
    inPlaceTargetDir = null;
    try {
      if (channel != null) {
        channel.close();
      }
    } finally {
      lease = null;
      channel = null;
    }
    deleteQuietly(baseDir.resolve("index.sqlite.diagnostics.sqlite"));
    deleteQuietly(baseDir.resolve("index.sqlite.diagnostics.sqlite-wal"));
    deleteQuietly(baseDir.resolve("index.sqlite.diagnostics.sqlite-shm"));
    if (!baseDir.equals(targetDir)) {
      if (Files.exists(targetDir)) {
        deleteDirectoryRecursively(targetDir);
      }
      moveDirectoryWithRetry(baseDir, targetDir);
    }
    var targetSqlite = targetDir.resolve("index.sqlite");
    channel = FileChannel.open(targetDir.resolve("index.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    lease = channel.tryLock();
    if (lease == null) {
      close();
      throw new IllegalStateException("Reference cache in use after delta commit: " + workspace);
    }
    database = ReferenceDatabase.openJustCommitted(targetSqlite, identity);
    return database;
  }

  public synchronized void rollbackInPlaceDelta() {
    try {
      if (database != null) {
        database.rollbackAtomicDelta();
      }
    } finally {
      inPlaceBaseDir = null;
      inPlaceTargetDir = null;
      close();
    }
  }

  public synchronized void deleteUnsealedSnapshot(String identity) {
    var managed = managedDirectory;
    if (managed == null || !ManagedSnapshotDelta.isDigest(identity)) {
      return;
    }
    var dir = managed.resolve(ManagedSnapshotDelta.snapshotDirectory(identity));
    var sqlite = dir.resolve("index.sqlite");
    try {
      if (Files.exists(dir) && (!Files.isRegularFile(sqlite) || !ReferenceDatabase.sealed(sqlite))) {
        deleteDirectoryRecursively(dir);
      }
    } catch (IOException ignored) {
      // Best-effort cleanup of empty draft directory before in-place move.
    }
  }

  private static void moveDirectoryWithRetry(Path source, Path target) throws IOException {
    IOException last = null;
    for (int attempt = 0; attempt < 10; attempt++) {
      try {
        try {
          Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
          Files.move(source, target);
        }
        return;
      } catch (FileSystemException transientLock) {
        last = transientLock;
        try {
          Thread.sleep(25);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw transientLock;
        }
      }
    }
    throw last;
  }

  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException ignored) {
      // Non-fatal cleanup of stale diagnostics cache.
    }
  }

  private static void deleteDirectoryRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    Files.walkFileTree(dir, new SimpleFileVisitor<>() {
      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        Files.deleteIfExists(file);
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult postVisitDirectory(Path d, @Nullable IOException err) throws IOException {
        if (err != null) {
          throw err;
        }
        Files.deleteIfExists(d);
        return FileVisitResult.CONTINUE;
      }
    });
  }

  public @Nullable Path verifiedBaseSqlite(String baseSnapshot) {
    var managed = managedDirectory;
    if (managed == null || !ManagedSnapshotDelta.isDigest(baseSnapshot)) {
      return null;
    }
    var candidate = managed.resolve(ManagedSnapshotDelta.snapshotDirectory(baseSnapshot)).resolve("index.sqlite");
    try {
      return Files.isRegularFile(candidate) && ReferenceDatabase.sealed(candidate) ? candidate : null;
    } catch (IOException failure) {
      return null;
    }
  }

  public synchronized ReferenceDatabase seedFromVerified(URI workspace, String identity, Path verifiedSqlite) {
    var managed = managedDirectory;
    if (managed == null) {
      throw new IllegalStateException("Snapshot seeding requires a managed cache");
    }
    var cache = managed.resolve(ManagedSnapshotDelta.snapshotDirectory(identity));
    var target = cache.resolve("index.sqlite");
    try {
      if (database != null) {
        database.close();
        database = null;
      }
      Files.deleteIfExists(target.resolveSibling(target.getFileName() + "-wal"));
      Files.deleteIfExists(target.resolveSibling(target.getFileName() + "-shm"));
      Files.deleteIfExists(target.resolveSibling(target.getFileName() + ".verified"));
      Files.deleteIfExists(target);
      copyConfirmedBase(verifiedSqlite, target, "index");
      database = ReferenceDatabase.open(target);
      return database;
    } catch (IOException | RuntimeException failure) {
      close();
      throw new IllegalStateException("Cannot seed reference cache for " + workspace, failure);
    }
  }

  public synchronized ReferenceDatabase open(URI workspace) {
    return open(workspace, "");
  }

  public synchronized ReferenceDatabase open(URI workspace, String identity) {
    return open(workspace, identity, null);
  }

  public synchronized ReferenceDatabase open(URI workspace, String identity, @Nullable ManagedSnapshotDelta delta) {
    if (database != null) {
      return database;
    }
    var managed = managedDirectory;
    var key = managed == null ? UUID.nameUUIDFromBytes(workspace.toASCIIString().getBytes(StandardCharsets.UTF_8)).toString()
      : "index";
    var cache = managed == null ? directory : managed.resolve(ManagedSnapshotDelta.snapshotDirectory(identity));
    try {
      Files.createDirectories(cache);
      channel = FileChannel.open(cache.resolve(key + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      lease = channel.tryLock();
      if (lease == null) {
        throw new IllegalStateException("Reference cache in use: " + workspace);
      }
      var path = cache.resolve(key + ".sqlite");
      if (managed != null && delta != null && !Files.exists(path)) {
        var base = managed.resolve(ManagedSnapshotDelta.snapshotDirectory(delta.baseSnapshot())).resolve(path.getFileName());
        copyConfirmedBase(base, path, key);
      }
      database = ReferenceDatabase.open(path);
      return database;
    } catch (IOException | RuntimeException failure) {
      close();
      throw new IllegalStateException("Cannot open reference cache for " + workspace, failure);
    }
  }

  private static void copyConfirmedBase(Path base, Path target, String key) throws IOException {
    if (!Files.isRegularFile(base) || !ReferenceDatabase.sealed(base)) {
      return;
    }
    try (var baseChannel = FileChannel.open(base.resolveSibling(key + ".lock"),
         StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         var baseLock = baseChannel.tryLock()) {
      if (baseLock == null || !ReferenceDatabase.sealed(base)) {
        return;
      }
      var temporary = target.resolveSibling(key + ".seed-tmp");
      try {
        Files.copy(base, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try (var copy = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
          copy.force(true);
        }
        Files.move(temporary, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      } finally {
        Files.deleteIfExists(temporary);
      }
    }
  }

  @PreDestroy
  public synchronized void close() {
    try {
      if (database != null) {
        database.close();
      }
    } finally {
      database = null;
      inPlaceBaseDir = null;
      inPlaceTargetDir = null;
      try {
        if (channel != null) {
          channel.close(); // releases its FileLock as well
        }
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      } finally {
        lease = null;
        channel = null;
      }
    }
  }
}
