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

import com.github._1c_syntax.bsl.languageserver.context.IndexBuildProgress;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.mcp.dto.WorkspaceFolderDto;
import com.github._1c_syntax.bsl.languageserver.references.model.ReferenceDatabase;
import com.github._1c_syntax.bsl.languageserver.references.model.ManagedSnapshotDelta;
import com.github._1c_syntax.bsl.languageserver.utils.WorkspaceInput;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.lsp4j.ServerInfo;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.function.Supplier;

/** Owns workspace registrations and reader leases for the authenticated Hub. */
@Slf4j
@Component
@Profile("hub-managed")
public class HubWorkspaceService {

  private static final Pattern OWNER = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
  private static final Pattern PROJECT = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}");
  private static final Pattern INSTANCE = Pattern.compile("[A-Za-z0-9_-]{1,64}");
  private static final Pattern VERSION = Pattern.compile("[0-9a-f]{64}");
  private static final String DIRTY_INPUTS = "changed-inputs";
  private static final JsonMapper OPERATION_JSON = JsonMapper.builder().build();

  record Project(String owner, String project) {
    Project {
      if (!matches(OWNER, owner) || !matches(PROJECT, project)) {
        throw invalid("Invalid workspace project");
      }
    }
  }

  record Key(Project project, String instance) {
    Key {
      if (!matches(INSTANCE, instance)) {
        throw invalid("Invalid workspace instance");
      }
    }
  }

  record Prepare(String generation, String operationId, String path, String publishedVersion,
                 boolean sealedTree, @Nullable ManagedSnapshotDelta delta,
                 @Nullable Boolean trustExistingSnapshot, @Nullable String expectedSnapshot,
                 @Nullable String platformHelpPath) {
    Prepare(String generation, String operationId, String path, String publishedVersion,
            boolean sealedTree, @Nullable ManagedSnapshotDelta delta,
            @Nullable Boolean trustExistingSnapshot) {
      this(generation, operationId, path, publishedVersion, sealedTree, delta, trustExistingSnapshot, null, null);
    }

    Prepare(String generation, String operationId, String path, String publishedVersion,
            boolean sealedTree, @Nullable ManagedSnapshotDelta delta,
            @Nullable Boolean trustExistingSnapshot, @Nullable String expectedSnapshot) {
      this(generation, operationId, path, publishedVersion, sealedTree, delta, trustExistingSnapshot, expectedSnapshot,
        null);
    }

    boolean trustExisting() {
      return Boolean.TRUE.equals(trustExistingSnapshot);
    }
  }

  record Release(String generation, @Nullable String operationId, boolean delete) {
  }

  record Capabilities(int protocolVersion, String analyzerVersion, String generation,
                      int snapshotFormat, List<String> indexModes) {
  }

  record State(String generation, String phase, @Nullable String operationId, @Nullable URI uri,
               @Nullable String publishedVersion, @Nullable String snapshot, @Nullable String mode,
               @Nullable String reason, int documents, int documentsRead, long snapshotBytes,
               @Nullable String stage, int stageCurrent, int stageTotal) {
  }

  record ReadScope(String owner, @Nullable String project, @Nullable Set<String> readyProjects) {
    ReadScope {
      if (!matches(OWNER, owner) || project != null && !matches(PROJECT, project)
        || readyProjects != null && readyProjects.stream().anyMatch(name -> !matches(PROJECT, name))) {
        throw invalid("Invalid workspace scope");
      }
    }

    boolean includes(Project candidate) {
      return owner.equals(candidate.owner()) && (project == null || project.equals(candidate.project()))
        && (readyProjects == null || readyProjects.contains(candidate.project()));
    }
  }

  private record Operation(Key key, String fingerprint) {
  }

  private static final class Slot {
    private final Key key;
    private final @Nullable Prepare prepare;
    private final @Nullable Path root;
    private @Nullable WorkspaceInput external;
    private @Nullable URI uri;
    private @Nullable ReferenceDatabase database;
    private @Nullable String snapshot;
    private @Nullable String mode;
    private @Nullable String reason;
    private int documents;
    private int documentsRead;
    private long snapshotBytes;
    private int readers;
    private boolean building;
    private boolean releasing;
    private boolean releaseRunning;
    private boolean purge;
    private final IndexBuildProgress progress = new IndexBuildProgress();

    Slot(Key key, @Nullable Prepare prepare, @Nullable Path root) {
      this.key = key;
      this.prepare = prepare;
      this.root = root;
      building = prepare != null;
    }
  }

  private final McpWorkspaceBootstrap bootstrap;
  private final Path workspaceRoot;
  private final Path cacheRoot;
  private final String analyzerVersion;
  private final String generation = UUID.randomUUID().toString();
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Map<Project, Slot> slots = new HashMap<>();
  private final Map<String, Operation> operations = new HashMap<>();
  private final Set<Key> purged = new HashSet<>();
  private final ThreadLocal<ReadScope> scope = new ThreadLocal<>();
  @Value("${BSL_HUB_EXTERNAL_ROOTS:false}")
  private boolean externalRoots;
  private boolean indexing;
  private boolean stopping;

  public HubWorkspaceService(McpWorkspaceBootstrap bootstrap, ServerInfo info,
      @Value("${BSL_HUB_WORKSPACE_ROOT:/workspaces}") String workspaceRoot,
      @Value("${BSL_HUB_CACHE_ROOT:/hub-cache}") String cacheRoot) throws IOException {
    this.bootstrap = bootstrap;
    this.workspaceRoot = Path.of(workspaceRoot).toRealPath();
    this.cacheRoot = Path.of(cacheRoot).toRealPath();
    if (this.cacheRoot.startsWith(this.workspaceRoot) || this.workspaceRoot.startsWith(this.cacheRoot)) {
      throw new IllegalArgumentException("Workspace root and snapshot root must be separate");
    }
    analyzerVersion = Objects.requireNonNull(info.getVersion());
  }

  Capabilities capabilities() {
    var modes = externalRoots
      ? List.of("full", "restore", "delta", "external", "fast-restore", "platform-help")
      : List.of("full", "restore", "delta", "fast-restore", "platform-help");
    return new Capabilities(1, analyzerVersion, generation, ReferenceDatabase.FORMAT, modes);
  }

  synchronized State status(Key key) {
    var slot = slots.get(key.project());
    return slot != null && key.equals(slot.key) ? state(slot) : absent();
  }

  synchronized State prepare(Key key, Prepare request) {
    if (stopping) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Analyzer is stopping");
    }
    requireGeneration(request.generation());
    if (!matches(INSTANCE, request.operationId()) || !matches(VERSION, request.publishedVersion())) {
      throw invalid("Invalid indexing operation");
    }
    var fingerprint = HexFormat.of().formatHex(ManagedSnapshotDelta.digest(OPERATION_JSON.writeValueAsBytes(request)));
    var operation = new Operation(key, fingerprint);
    var prior = operations.get(request.operationId());
    var slot = slots.get(key.project());
    if (prior != null) {
      if (!prior.equals(operation)) {
        throw conflict("Operation identifier is bound to another request");
      }
      return slot != null && request.equals(slot.prepare) ? state(slot) : absent();
    }
    if (slot != null || (!externalRoots && purged.contains(key))) {
      throw conflict("Workspace must be released before starting another operation");
    }
    if (indexing) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Analyzer is building another index");
    }

    var requested = request.path();
    if (requested == null) {
      throw invalid("Workspace path is required");
    }
    var expected = workspaceRoot.resolve(key.project().owner()).resolve(key.project().project());
    WorkspaceInput external = null;
    try {
      if (externalRoots) {
        if (request.sealedTree()) {
          throw invalid("External workspaces are mutable");
        }
        external = WorkspaceInput.bind(Path.of(requested), Objects.requireNonNull(cacheRoot.getParent()));
        expected = external.root();
      } else if (!expected.equals(Path.of(requested).toAbsolutePath().normalize())
        || !Files.isDirectory(expected, LinkOption.NOFOLLOW_LINKS) || !expected.equals(expected.toRealPath())) {
        throw invalid("Workspace path does not match the mounted project");
      }
    } catch (IOException | IllegalArgumentException failure) {
      throw invalid(externalRoots ? "External workspace directory is unavailable"
        : "Workspace path does not match the mounted project");
    }

    var created = new Slot(key, request, expected);
    created.external = external;
    created.uri = expected.toUri();
    operations.put(request.operationId(), operation);
    slots.put(key.project(), created);
    indexing = true;
    var root = expected;
    executor.execute(() -> build(created, root, request));
    return state(created);
  }

  synchronized State release(Key key, Release request) {
    if (stopping) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Analyzer is stopping");
    }
    requireGeneration(request.generation());
    var slot = slots.get(key.project());
    if (slot == null) {
      if (!request.delete() || purged.contains(key)) {
        return absent();
      }
      slot = new Slot(key, null, null);
      slots.put(key.project(), slot);
    } else if (!key.equals(slot.key) || slot.prepare != null
      && !Objects.equals(slot.prepare.operationId(), request.operationId())) {
      throw conflict("Workspace instance or operation changed");
    }
    slot.purge |= request.delete();
    slot.releasing = true;
    startRelease(slot);
    return state(slot);
  }

  private void build(Slot slot, Path root, Prepare request) {
    var version = request.publishedVersion();
    try {
      var instanceCache = instanceCache(slot.key, true);
      if (slot.external == null) {
        verifyTree(instanceCache, root, request);
      } else {
        slot.external.verifyRoot();
      }
      URI uri = Objects.requireNonNull(slot.uri);
      var previousVerified = resolveVerifiedSqlite(instanceCache, request.expectedSnapshot());
      var platformHelp = resolvePlatformHelp(request.platformHelpPath(), slot.key);
      ServerContext context = bootstrap.indexManaged(
        root, uri, slot.key.project().project(), instanceCache, request, slot.progress, previousVerified, platformHelp);
      slot.progress.setStage("finalize");
      var database = Objects.requireNonNull(context.getReferenceDatabase());
      var snapshot = database.confirmedIdentity();
      if (snapshot == null) {
        throw new IllegalStateException("Workspace snapshot could not be verified");
      }
      database.sealManagedSnapshot(snapshot);
      int deltaFiles = context.managedDeltaFiles();
      String mode = deltaFiles >= 0 ? "delta" : context.canReadClosedSnapshot() ? "restore" : "full";
      int files = database.sourceCount();
      var current = instanceCache.resolve(ManagedSnapshotDelta.snapshotDirectory(snapshot));
      long snapshotBytes = snapshotBytes(current);
      retainSnapshots(instanceCache, current, request.delta());
      synchronized (this) {
        slot.database = database;
        slot.snapshot = snapshot;
        slot.mode = mode;
        slot.documents = files;
        slot.documentsRead = deltaFiles >= 0 ? deltaFiles : "full".equals(mode) ? files : 0;
        slot.snapshotBytes = snapshotBytes;
      }
      LOGGER.info("Hub index {} {} {} {} documents={} read={} snapshotBytes={}", slot.key.project().project(),
        slot.key.instance(), version, mode, files, slot.documentsRead, snapshotBytes);
    } catch (Exception | LinkageError | VirtualMachineError failure) {
      String reason = failure instanceof OutOfMemoryError ? "out_of_memory"
        : failure instanceof PublishedTreeChanged ? "input_mismatch" : "index_build_failed";
      LOGGER.error("Hub index failed, project={} instance={} revision={} reason={} type={} message={}",
        slot.key.project().project(), slot.key.instance(), version, reason,
        failure.getClass().getSimpleName(), failure.getMessage(), failure);
      synchronized (this) {
        slot.reason = reason;
      }
    } finally {
      synchronized (this) {
        indexing = false;
        slot.building = false;
        startRelease(slot);
      }
    }
  }

  private static final long CACHE_BYTES = 8L * 1024 * 1024 * 1024;

  private static void retainSnapshots(Path instanceCache, Path current, @Nullable ManagedSnapshotDelta delta) {
    try (var snapshots = Files.list(instanceCache)) {
      var older = snapshots.filter(path -> !path.equals(current))
        .filter(path -> path.getFileName().toString().matches("[A-Za-z0-9_-]{43}"))
        .sorted(Comparator.comparingLong(HubWorkspaceService::modified).reversed()).toList();
      var keep = delta == null ? older.stream().filter(HubWorkspaceService::containsVerified).findFirst().orElse(null)
        : instanceCache.resolve(ManagedSnapshotDelta.snapshotDirectory(delta.baseSnapshot()));
      if (keep != null && !snapshotBudgetFits(current, keep)) {
        keep = null;
      }
      for (var candidate : older) {
        if (!candidate.equals(keep)) {
          deleteCache(candidate);
        }
      }
    } catch (IOException | RuntimeException failure) {
      LOGGER.warn("Could not prune old Hub snapshots: {}", failure.getClass().getSimpleName());
    }
  }

  private static long modified(Path path) {
    try {
      return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
    } catch (IOException ignored) {
      return 0L;
    }
  }

  private static @Nullable Path resolveVerifiedSqlite(Path instanceCache, @Nullable String expectedSnapshot) {
    if (expectedSnapshot != null) {
      if (!ManagedSnapshotDelta.isDigest(expectedSnapshot)) {
        return null;
      }
      var dir = instanceCache.resolve(ManagedSnapshotDelta.snapshotDirectory(expectedSnapshot));
      var sqlite = dir.resolve("index.sqlite");
      return containsVerified(dir) && Files.isRegularFile(sqlite) ? sqlite : null;
    }
    return latestVerifiedSqlite(instanceCache);
  }

  private static @Nullable Path latestVerifiedSqlite(Path instanceCache) {
    try (var snapshots = Files.list(instanceCache)) {
      return snapshots
        .filter(path -> path.getFileName().toString().matches("[A-Za-z0-9_-]{43}"))
        .filter(HubWorkspaceService::containsVerified)
        .sorted(Comparator.comparingLong(HubWorkspaceService::modified).reversed())
        .map(dir -> dir.resolve("index.sqlite"))
        .filter(Files::isRegularFile)
        .findFirst()
        .orElse(null);
    } catch (IOException failure) {
      return null;
    }
  }

  private static boolean containsVerified(Path path) {
    try (var files = Files.find(path, 2, (file, attrs) -> attrs.isRegularFile()
        && file.getFileName().toString().endsWith(".sqlite.verified"))) {
      return files.findAny().isPresent();
    } catch (IOException failure) {
      return false;
    }
  }

  private static boolean snapshotBudgetFits(Path current, Path previous) {
    return snapshotBytes(current) + snapshotBytes(previous) <= CACHE_BYTES;
  }

  private static long snapshotBytes(Path snapshot) {
    try (var files = Files.find(snapshot, 2, (file, attributes) -> attributes.isRegularFile())) {
      long bytes = 0;
      for (var file : files.toList()) {
        bytes += Files.size(file);
      }
      return bytes;
    } catch (IOException failure) {
      return 0;
    }
  }

  private static void verifyTree(Path cache, Path root, Prepare request) throws IOException {
    // The instance pins the container-visible directory even across JVM restarts.
    var tree = cache.resolve("tree");
    var attributes = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    String key = String.valueOf(attributes.fileKey());
    if (!attributes.isDirectory() || Files.exists(tree) && !Files.readString(tree).equals(key)) {
      throw new PublishedTreeChanged();
    }
    if (!Files.exists(tree)) {
      writeReceipt(tree, key);
    }
    var delta = request.delta();
    var dirty = cache.resolve(DIRTY_INPUTS);
    if (Files.isDirectory(dirty, LinkOption.NOFOLLOW_LINKS)) {
      try (var markers = Files.list(dirty)) {
        for (var marker : markers.filter(path -> !path.getFileName().toString().endsWith(".tmp")).toList()) {
          verifyRepairedInput(root, cache, marker, delta);
        }
      }
    }
    if (delta != null) {
      for (var change : delta.changes()) {
        verifyChange(root, cache, change);
      }
    }
  }

  private static void verifyRepairedInput(Path root, Path cache, Path marker, @Nullable ManagedSnapshotDelta delta)
    throws IOException {
    String[] receipt = Files.readString(marker).split("\n", -1);
    if (receipt.length != 2) {
      throw new PublishedTreeChanged();
    }
    var repaired = delta == null ? null : delta.changes().stream()
      .filter(change -> change.path().equals(receipt[0])).findFirst().orElse(null);
    var path = root.resolve(receipt[0]).normalize();
    if (!path.startsWith(root)) {
      throw new PublishedTreeChanged();
    }
    if (repaired != null) {
      verifyChange(root, cache, repaired);
    } else if (receipt[1].isEmpty() ? Files.exists(path, LinkOption.NOFOLLOW_LINKS)
      : !matchesInput(path, receipt[1])) {
      throw new PublishedTreeChanged();
    }
    Files.delete(marker);
    syncParent(marker);
  }

  private static boolean matchesInput(Path path, String digest) throws IOException {
    return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && path.equals(path.toRealPath())
      && digest.equals(ManagedSnapshotDelta.hash(path));
  }

  private static void recordChangedInput(Path cache, String path, @Nullable String digest) throws IOException {
    var dirty = cache.resolve(DIRTY_INPUTS);
    Files.createDirectories(dirty);
    String marker = HexFormat.of().formatHex(ManagedSnapshotDelta.digest(path.getBytes(StandardCharsets.UTF_8)));
    writeReceipt(dirty.resolve(marker), path + "\n" + (digest == null ? "" : digest));
    syncParent(dirty);
  }

  private static void verifyChange(Path root, Path cache, ManagedSnapshotDelta.Change change) throws IOException {
    try {
      change.verify(root);
    } catch (ManagedSnapshotDelta.InputMismatch failure) {
      recordChangedInput(cache, change.path(), change.sha256());
      throw new PublishedTreeChanged();
    }
  }

  private static void writeReceipt(Path receipt, String content) throws IOException {
    var temporary = Files.createTempFile(receipt.getParent(), "receipt-", ".tmp");
    try {
      Files.writeString(temporary, content);
      try (var file = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
        file.force(true);
      }
      Files.move(temporary, receipt, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      syncParent(receipt);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static final class PublishedTreeChanged extends IOException {
  }

  // The registry lock only protects admissions and transitions. Closing SQLite
  // and deleting the cache happen on the lifecycle worker after the last reader.
  private void startRelease(Slot slot) {
    if (!executor.isShutdown() && slot.releasing && !slot.releaseRunning && !slot.building && slot.readers == 0) {
      slot.releaseRunning = true;
      executor.execute(() -> completeRelease(slot));
    }
  }

  private void completeRelease(Slot slot) {
    try {
      boolean unloaded = false;
      if (slot.uri != null) {
        bootstrap.removeManaged(slot.uri);
        unloaded = true;
      }
      if (slot.external != null) {
        slot.external.close();
      }
      boolean purge;
      synchronized (this) {
        slot.database = null;
        purge = slot.purge;
      }
      if (purge) {
        deleteCache(instanceCache(slot.key, false));
      }
      if (unloaded && !stopping && !externalRoots) {
        // Reclaim unloaded workspace heap and uncommit empty G1 regions before reporting absent.
        System.gc();
      }
      synchronized (this) {
        if (!purge && slot.purge) {
          purge = true;
        } else {
          if (purge && !externalRoots) {
            purged.add(slot.key);
          }
          slots.remove(slot.key.project());
          return;
        }
      }
      deleteCache(instanceCache(slot.key, false));
      synchronized (this) {
        if (!externalRoots) {
          purged.add(slot.key);
        }
        slots.remove(slot.key.project());
      }
    } catch (IOException | RuntimeException failure) {
      LOGGER.warn("Hub workspace release failed, project={} instance={} type={}",
        slot.key.project().project(), slot.key.instance(), failure.getClass().getSimpleName());
      synchronized (this) {
        slot.reason = "release_failed";
        slot.releaseRunning = false;
      }
    } finally {
      synchronized (this) {
        notifyAll();
      }
    }
  }

  Path instanceCache(Key key, boolean create) throws IOException {
    // A compact digest keeps deep SQLite filenames within Windows path limits.
    String scope = key.project().owner() + "/" + key.project().project() + "/" + key.instance();
    String keyDigest = HexFormat.of().formatHex(ManagedSnapshotDelta.digest(scope.getBytes(StandardCharsets.UTF_8)));
    var dir = cacheRoot.resolve(ManagedSnapshotDelta.snapshotDirectory(keyDigest));
    if (create && !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
      Files.createDirectory(dir);
    }
    if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Invalid snapshot directory");
    }
    return dir;
  }

  private static void deleteCache(Path cache) throws IOException {
    if (Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) {
      Files.walkFileTree(cache, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
          Files.delete(file);
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path directory, @Nullable IOException error) throws IOException {
          if (error != null) {
            throw error;
          }
          Files.delete(directory);
          return FileVisitResult.CONTINUE;
        }
      });
    }
    syncParent(cache);
  }

  private static void syncParent(Path child) throws IOException {
    if (System.getProperty("os.name").equals("Linux") && Files.isDirectory(child.getParent())) {
      try (var dir = FileChannel.open(child.getParent(), StandardOpenOption.READ)) {
        dir.force(true);
      }
    }
  }

  <T> T read(ReadScope reader, Map<String, Object> args, boolean list, Supplier<T> action) {
    Slot slot = null;
    Path fileToVerify = null;
    if (!list) {
      var file = args.get("file");
      var folder = args.get("workspaceFolder");
      Path target;
      try {
        if (file instanceof String name && folder == null && Path.of(name).isAbsolute()) {
          target = Path.of(name).normalize();
          fileToVerify = target;
        } else if (folder instanceof String name && file == null) {
          if (externalRoots) {
            var value = McpWorkspaceFolders.normalizeWindowsFileUri(name.trim());
            target = value.startsWith("file:") ? Path.of(URI.create(value)).normalize() : Path.of(value).normalize();
          } else {
            target = Path.of(McpWorkspaceFolders.toWorkspaceFolderUri(name)).toRealPath();
          }
        } else {
          throw invalid("An absolute managed file or workspace folder is required");
        }
      } catch (IOException | IllegalArgumentException failure) {
        throw invalid("Managed workspace path is unavailable");
      }
      slot = beginRead(reader, target, folder != null);
    }
    scope.set(reader);
    try {
      if (slot != null && slot.external != null) {
        var project = slot;
        var file = fileToVerify;
        try {
          var path = file == null ? slot.external.root() : file;
          return slot.external.read(path, () -> {
            if (file != null) {
              verifyRead(project, file);
            }
            return action.get();
          });
        } catch (IOException failure) {
          throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "External workspace input unavailable");
        }
      }
      if (slot != null && fileToVerify != null) {
        verifyRead(slot, fileToVerify);
      }
      return action.get();
    } finally {
      scope.remove();
      if (slot != null) {
        endRead(slot);
      }
    }
  }

  private static URI canonicalFileUri(Path file) {
    try {
      return file.toRealPath(LinkOption.NOFOLLOW_LINKS).toUri();
    } catch (IOException failure) {
      return file.toAbsolutePath().normalize().toUri();
    }
  }

  private void verifyRead(Slot slot, Path file) {
    var database = Objects.requireNonNull(slot.database);
    var root = Objects.requireNonNull(slot.root);
    var expected = database.managedSourceDigest(canonicalFileUri(file)).map(HexFormat.of()::formatHex)
      .orElseThrow(() -> invalid("File is outside the confirmed workspace index"));
    try {
      if (matchesInput(file, expected)) {
        return;
      }
      var cache = instanceCache(slot.key, false);
      var relative = root.relativize(file).toString().replace(java.io.File.separatorChar, '/');
      if (slot.external == null) {
        recordChangedInput(cache, relative, expected);
      }
    } catch (IOException failure) {
      LOGGER.warn("Could not verify managed workspace input: {}", failure.getClass().getSimpleName());
    }
    synchronized (this) {
      slot.reason = "input_mismatch";
    }
    database.invalidateDiagnosticKey();
    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Published workspace input changed");
  }

  private synchronized Slot beginRead(ReadScope reader, Path target, boolean folder) {
    if (externalRoots) {
      for (var candidate : slots.values()) {
        var root = candidate.root;
        if (root != null && reader.includes(candidate.key.project())
          && (folder ? target.equals(root) : target.startsWith(root))) {
          if (!ready(candidate)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Workspace index is unavailable");
          }
          candidate.readers++;
          return candidate;
        }
      }
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Workspace outside the authorized scope");
    }
    if (!target.startsWith(workspaceRoot)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Workspace outside the authorized scope");
    }
    var relative = workspaceRoot.relativize(target);
    if (relative.getNameCount() < 2) {
      throw invalid("Managed workspace path is unavailable");
    }
    var key = new Project(relative.getName(0).toString(), relative.getName(1).toString());
    if (!reader.includes(key)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Workspace outside the authorized scope");
    }
    var slot = slots.get(key);
    if (slot == null || !ready(slot) || (folder && !target.equals(slot.root))) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Workspace index is unavailable");
    }
    slot.readers++;
    return slot;
  }

  private synchronized void endRead(Slot slot) {
    slot.readers--;
    startRelease(slot);
  }

  public synchronized List<WorkspaceFolderDto> visibleFolders() {
    var reader = scope.get();
    if (reader == null) {
      return List.of();
    }
    return slots.values().stream()
      .filter(slot -> reader.includes(slot.key.project()) && ready(slot))
      .map(slot -> new WorkspaceFolderDto(Objects.requireNonNull(slot.uri), slot.external == null
        ? slot.key.project().project() : slot.external.root().getFileName().toString()))
      .sorted(Comparator.comparing(folder -> folder.uri().toString()))
      .toList();
  }

  private static boolean ready(Slot slot) {
    if (slot.building || slot.releasing || slot.reason != null || slot.database == null || slot.snapshot == null
      || !slot.snapshot.equals(slot.database.confirmedIdentity()) || slot.root == null) {
      return false;
    }
    if (slot.external == null) {
      return Files.isDirectory(slot.root, LinkOption.NOFOLLOW_LINKS);
    }
    try {
      slot.external.verifyRoot();
      return true;
    } catch (IOException failure) {
      return false;
    }
  }

  private State state(Slot slot) {
    boolean ready = ready(slot);
    var phase = slot.releasing ? "releasing" : slot.building ? "building" : ready ? "ready" : "failed";
    var prepare = slot.prepare;
    return new State(generation, phase, prepare == null ? null : prepare.operationId(), slot.uri,
      ready ? Objects.requireNonNull(prepare).publishedVersion() : null, ready ? slot.snapshot : null,
      ready ? slot.mode : null, slot.reason, ready ? slot.documents : 0,
      ready ? slot.documentsRead : 0, ready ? slot.snapshotBytes : 0,
      slot.building ? slot.progress.stage() : null,
      slot.building ? slot.progress.current() : 0,
      slot.building ? slot.progress.total() : 0);
  }

  private State absent() {
    return new State(generation, "absent", null, null, null, null, null, null, 0, 0, 0, null, 0, 0);
  }

  private void requireGeneration(String expected) {
    if (!generation.equals(expected)) {
      throw conflict("Analyzer generation changed");
    }
  }

  @PreDestroy
  synchronized void stop() {
    if (stopping) {
      return;
    }
    stopping = true;
    for (var slot : slots.values()) {
      slot.releasing = true;
      startRelease(slot);
    }
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!slots.isEmpty()) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        break;
      }
      try {
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    if (!slots.isEmpty()) {
      LOGGER.warn("Hub shutdown left {} workspace(s) unresolved", slots.size());
    }
    executor.shutdownNow();
  }

  @Nullable Path resolvePlatformHelp(@Nullable String requested, Key key) {
    if (requested == null || requested.isBlank()) {
      return null;
    }
    try {
      var candidate = Path.of(requested).toAbsolutePath().normalize();
      if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
        LOGGER.warn("Platform help path is not a directory for project {}: {}", key.project().project(), requested);
        return null;
      }
      var real = candidate.toRealPath();
      if (externalRoots) {
        var serviceRoot = Objects.requireNonNull(cacheRoot.getParent());
        if (real.startsWith(serviceRoot) || serviceRoot.startsWith(real)) {
          LOGGER.warn("Platform help path overlaps service storage for project {}", key.project().project());
          return null;
        }
      } else {
        var ownerRoot = workspaceRoot.resolve(key.project().owner());
        if (!candidate.equals(real) || !real.startsWith(ownerRoot) || real.equals(ownerRoot)) {
          LOGGER.warn("Platform help path is outside owner scope for project {}", key.project().project());
          return null;
        }
      }
      if (!Files.isRegularFile(real.resolve("shcntx_ru.hbk"), LinkOption.NOFOLLOW_LINKS)) {
        LOGGER.warn("Platform help directory does not contain shcntx_ru.hbk for project {}", key.project().project());
        return null;
      }
      return real;
    } catch (IOException | IllegalArgumentException failure) {
      LOGGER.warn("Cannot resolve platform help path for project {}: {}",
        key.project().project(), failure.getClass().getSimpleName());
      return null;
    }
  }

  private static boolean matches(Pattern pattern, @Nullable String value) {
    return value != null && pattern.matcher(value).matches();
  }

  private static ResponseStatusException invalid(String reason) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
  }

  private static ResponseStatusException conflict(String reason) {
    return new ResponseStatusException(HttpStatus.CONFLICT, reason);
  }
}
