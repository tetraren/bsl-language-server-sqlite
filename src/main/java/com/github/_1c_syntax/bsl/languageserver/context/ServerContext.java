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
package com.github._1c_syntax.bsl.languageserver.context;

import com.github._1c_syntax.bsl.languageserver.client.WorkDoneProgressHelper;
import com.github._1c_syntax.bsl.languageserver.configuration.GlobalLanguageServerConfiguration;
import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.configuration.LanguageServerConfiguration;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceContextHolder;
import com.github._1c_syntax.bsl.languageserver.utils.BSLFiles;
import com.github._1c_syntax.bsl.languageserver.utils.WorkspaceInput;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedMetadataCatalog;
import com.github._1c_syntax.bsl.languageserver.references.model.ReferenceCache;
import com.github._1c_syntax.bsl.languageserver.references.model.ManagedSnapshotDelta;
import com.github._1c_syntax.bsl.languageserver.references.model.ReferenceDatabase;
import com.github._1c_syntax.bsl.languageserver.references.model.SnapshotIdentity;
import com.github._1c_syntax.bsl.languageserver.context.events.ServerContextDocumentClearedEvent;
import com.github._1c_syntax.bsl.languageserver.context.events.PersistentIndexReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.OptionalInt;
import com.github._1c_syntax.bsl.languageserver.configuration.Resources;
import com.github._1c_syntax.bsl.mdclasses.Configuration;
import com.github._1c_syntax.bsl.mdclasses.MDCReadSettings;
import com.github._1c_syntax.bsl.mdclasses.MDClasses;
import com.github._1c_syntax.bsl.mdclasses.Solution;
import com.github._1c_syntax.bsl.mdo.CommonAttribute;
import com.github._1c_syntax.bsl.mdo.CommonModule;
import com.github._1c_syntax.bsl.mdo.MD;
import com.github._1c_syntax.bsl.mdo.Role;
import com.github._1c_syntax.bsl.mdo.Subsystem;
import com.github._1c_syntax.bsl.types.ConfigurationSource;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.MdoReference;
import com.github._1c_syntax.bsl.types.ModuleType;
import com.github._1c_syntax.bsl.types.ScriptVariant;
import com.github._1c_syntax.utils.Absolute;
import com.github._1c_syntax.utils.Lazy;
import com.github.benmanes.caffeine.cache.Cache;
import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.collect.Maps;
import com.google.common.util.concurrent.Uninterruptibles;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.apache.commons.io.FilenameUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * Контекст сервера - центральное хранилище информации о рабочей области.
 * <p>
 * Управляет коллекцией всех документов проекта, метаданными конфигурации 1С,
 * обеспечивает доступ к контекстам отдельных документов и их синхронизацию.
 */
@Slf4j
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
@RequiredArgsConstructor
public class ServerContext {
  private static final MDCReadSettings SOLUTION_READ_SETTINGS = MDCReadSettings.builder()
    .skipDataCompositionSchema(true)
    .skipRoleData(true)
    .skipXdtoPackage(true)
    .build();

  private final ObjectProvider<DocumentContext> documentContextProvider;
  private final ApplicationEventPublisher eventPublisher;
  private final WorkDoneProgressHelper workDoneProgressHelper;
  private final GlobalLanguageServerConfiguration globalConfiguration;
  @Qualifier("computeConfigurationExecutor")
  private final ExecutorService computeConfigurationExecutor;
  @Qualifier("populateContextExecutor")
  private final ExecutorService populateContextExecutor;

  /**
   * Ограниченный кэш резолва общего модуля по имени ({@code имя -> Optional<CommonModule>},
   * кэшируются и промахи) — workspace-scoped бин (см. {@code CacheConfiguration#commonModuleCache}).
   * Резолв зависит только от конфигурации воркспейса, а {@code findCommonModule} вызывается на
   * каждый идентификатор при заполнении индекса ссылок — memo снимает повторное сворачивание
   * регистра в {@code CaseInsensitiveMap} конфигурации. Сбрасывается в {@link #clear()}.
   */
  private final Cache<String, Optional<CommonModule>> commonModuleCache;
  private volatile CommonModuleNameFilter commonModuleNameFilter = CommonModuleNameFilter.ALLOW_ALL;

  @Getter
  @Setter
  @SuppressWarnings("NullAway.Init")
  private LanguageServerConfiguration languageServerConfiguration;

  @Getter
  @Setter
  @SuppressWarnings("NullAway.Init")
  private URI workspaceUri;

  @Autowired(required = false)
  private @Nullable ReferenceCache referenceCache;
  @Getter
  private volatile @Nullable ReferenceDatabase referenceDatabase;
  private volatile boolean servicesReady;
  private final Object servicesLock = new Object();
  private final Set<FileType> snapshotGlobals = EnumSet.noneOf(FileType.class);
  private boolean preparingServices;
  private volatile boolean catalogRestored;
  private volatile boolean emptyMetadataSnapshot;
  private volatile @Nullable SnapshotMetadata snapshotMetadata;
  private final Map<String, URI> snapshotScriptsByName = new ConcurrentHashMap<>();
  private final Set<URI> snapshotScriptTypes = new HashSet<>();
  private int populatedSources = -1;
  private volatile @Nullable Path populatedRoot;
  private @Nullable String buildIdentity;
  private @Nullable Map<URI, byte[]> buildBslDigests;
  @Autowired
  private ObjectProvider<com.github._1c_syntax.bsl.languageserver.types.MetadataCatalogSnapshot> metadataSnapshot;
  @Autowired
  private ObjectProvider<com.github._1c_syntax.bsl.languageserver.types.registry.ConfigurationTypesProvider> snapshotTypes;
  @Autowired
  private ObjectProvider<com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptLibraryIndex> scriptLibraries;

  public boolean isPersistentCacheEnabled() {
    return referenceCache != null && configurationRoot != null;
  }

  private boolean managedSnapshot;
  private int managedDeltaFiles = -1;
  private volatile @Nullable IndexBuildProgress buildProgress;

  public void setBuildProgress(@Nullable IndexBuildProgress buildProgress) {
    this.buildProgress = buildProgress;
  }

  public void configureManagedSnapshot(Path instanceDirectory, String publishedVersion, boolean sealedTree) {
    Objects.requireNonNull(referenceCache).configureManaged(instanceDirectory, publishedVersion, sealedTree);
    managedSnapshot = true;
  }

  public boolean isManagedSnapshot() {
    return managedSnapshot;
  }

  /** Number of document writes for delta, or -1 for a normal load. */
  public int managedDeltaFiles() {
    return managedDeltaFiles;
  }

  public boolean canReadClosedSnapshot() {
    return catalogRestored && openedDocuments.isEmpty();
  }

  public boolean isCatalogRestored() {
    return catalogRestored;
  }

  /** The restored catalog can address the physical configuration or confirms its absence. */
  public boolean hasSnapshotMetadataSource() {
    var metadata = snapshotMetadata;
    return catalogRestored && (emptyMetadataSnapshot || metadata != null && metadata.source().isPresent());
  }

  public void prepareDocumentServices(URI uri) {
    var fileType = DocumentContext.computeFileType(uri);
    prepareTypeServices(fileType);
    if (catalogRestored && fileType == FileType.OS && !servicesReady) {
      try (var ignored = WorkspaceContextHolder.forUri(workspaceUri)) {
        registerSnapshotScript(uri);
      }
    }
  }

  public void prepareTypeServices(FileType fileType) {
    if (!catalogRestored || fileType == FileType.BSL && !hasSnapshotMetadataSource()) {
      prepareSnapshotServices();
    } else if (!servicesReady) {
      try (var ignored = WorkspaceContextHolder.forUri(workspaceUri)) {
        snapshotTypes.getObject().enableSnapshot(this);
      }
    }
  }

  public void registerSnapshotScriptType(String name) {
    if (!catalogRestored || servicesReady) {
      return;
    }
    var uri = scriptLibraries.getObject().findUri(name)
      .orElseGet(() -> snapshotScriptsByName.get(scriptTypeKey(name)));
    if (uri != null) {
      registerSnapshotScript(uri);
    }
  }

  private void registerSnapshotScript(URI uri) {
    synchronized (snapshotScriptTypes) {
      var database = referenceDatabase;
      if (database != null && documentEntries.get(uri) instanceof SnapshotDocument document && document.isDeferred()
        && snapshotScriptTypes.add(uri)) {
        try {
          scriptMembers.getObject().registerSnapshot(uri, document.type, document, database);
        } catch (RuntimeException failure) {
          snapshotScriptTypes.remove(uri);
          throw failure;
        }
      }
    }
  }

  private static String scriptTypeKey(String name) {
    return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
  }

  private static String snapshotScriptKey(URI uri) {
    return scriptTypeKey(FilenameUtils.getBaseName(uri.getPath()));
  }

  /** Only global declarations are needed by the workspace-wide member tools. */
  public void prepareGlobalMembers(FileType fileType) {
    if (!isPersistentCacheEnabled() || servicesReady) {
      return;
    }
    synchronized (servicesLock) {
      if (servicesReady || snapshotGlobals.contains(fileType)) {
        return;
      }
      var database = referenceDatabase;
      if (catalogRestored && database != null) {
        try (var ignored = WorkspaceContextHolder.forUri(workspaceUri)) {
          if (fileType == FileType.OS) {
            for (var uri : database.libraryModuleUris()) {
              registerSnapshotScript(uri);
            }
            snapshotGlobals.add(fileType);
            return;
          }
          if (snapshotTypes.getObject().declareSnapshotGlobals(database)) {
            snapshotGlobals.add(fileType);
            return;
          }
        }
      }
      prepareSnapshotServices();
    }
  }

  public void prepareSnapshotServices() {
    prepareSnapshotServices(null);
  }

  private void prepareSnapshotServices(@Nullable Path rootWithoutLibraries) {
    if (!isPersistentCacheEnabled() || servicesReady) {
      return;
    }
    synchronized (servicesLock) {
      if (servicesReady || preparingServices) {
        return;
      }
      preparingServices = true;
      try (var ignored = WorkspaceContextHolder.forUri(workspaceUri)) {
        snapshotTypes.getObject().tryRegister();
        if (catalogRestored) {
          var database = Objects.requireNonNull(referenceDatabase);
          var members = configurationMembers.getObject();
          documentEntries.forEach((uri, entry) -> {
            if (entry instanceof SnapshotDocument snapshot && snapshot.isDeferred()) {
              if (DocumentContext.computeFileType(uri) == FileType.OS) {
                scriptMembers.getObject().registerSnapshot(uri, snapshot.type, snapshot, database);
              } else {
                members.registerSnapshot(uri, snapshot.type, this, snapshot);
              }
            }
          });
        } else {
          scriptLibraries.getObject().reindex(this, rootWithoutLibraries);
        }
        servicesReady = true;
      } finally {
        preparingServices = false;
      }
    }
  }

  private final Map<URI, Supplier<DocumentContext>> documentEntries = new ConcurrentHashMap<>();
  private final Map<URI, Optional<SnapshotMetadata.Binding>> newSnapshotBindings = new ConcurrentHashMap<>();
  // Keys are available immediately after restore; a lookup materializes at most one Spring prototype.
  private final Map<URI, DocumentContext> documents =
    Collections.unmodifiableMap(Maps.transformValues(documentEntries, Supplier::get));
  private final Lazy<Solution> configurationMetadata = new Lazy<>(this::computeConfigurationMetadata);
  private final Lazy<List<CommonAttribute>> snapshotCommonAttributes = new Lazy<>(
    () -> metadataObjects(MDOType.COMMON_ATTRIBUTE, CommonAttribute.class));
  private final Lazy<List<Subsystem>> snapshotSubsystems = new Lazy<>(
    () -> metadataObjects(MDOType.SUBSYSTEM, Subsystem.class));
  private final Lazy<Optional<ConfigurationMetadataSource>> metadataSource = new Lazy<>(
    () -> ConfigurationMetadataSource.base(this.configurationRoot, getConfiguration())
      .map(ConfigurationMetadataSource::new));
  private final Map<String, Boolean> roleNewObjectPermissions = new ConcurrentHashMap<>();
  private final Lazy<Map<String, Boolean>> mergedRoleNewObjectPermissions =
    new Lazy<>(this::readMergedRoleNewObjectPermissions);
  @Nullable
  @Setter
  @Getter
  private Path configurationRoot;
  private final Map<URI, String> mdoRefs = new ConcurrentHashMap<>();
  /**
   * Внутренний EnumMap не потокобезопасен; создаётся обёрнутый в
   * {@link Collections#synchronizedMap(Map)} (см. {@link #addMdoRefByUri(URI, DocumentContext)}).
   */
  private final Map<String, Map<ModuleType, Supplier<DocumentContext>>> documentsByMDORef
    = new ConcurrentHashMap<>();
  private final Map<URI, ReadWriteLock> documentLocks = new ConcurrentHashMap<>();

  private final Map<DocumentContext, DocumentState> states = new ConcurrentHashMap<>();
  private final Set<DocumentContext> openedDocuments = ConcurrentHashMap.newKeySet();
  private volatile boolean clearing;

  /**
   * Подготовка рабочей области, идущая в фоне (см. {@link #beginPreparation()}); завершена,
   * если рабочая область не готовится.
   */
  private final AtomicReference<CompletableFuture<@Nullable Void>> preparation
    = new AtomicReference<>(CompletableFuture.completedFuture(null));

  /** Документы, заведённые, пока рабочая область готовилась в фоне. */
  private final Set<DocumentContext> createdWhilePreparing = ConcurrentHashMap.newKeySet();

  /**
   * Отметить начало подготовки рабочей области в фоне — чтения метаданных и регистрации типов
   * конфигурации. Подготовка идёт до {@link #finishPreparation()}; если она уже идёт, вызов
   * ничего не меняет.
   * <p>
   * Пока рабочая область готовится, {@link #getConfiguration()} при непрочитанных метаданных
   * отвечает пустой конфигурацией, а не ждёт чтения. Документы, заведённые за это время, по
   * окончании подготовки привязываются к конфигурации заново
   * ({@link #refreshDocumentsCreatedWhilePreparing()}). Наполнение начинается не раньше конца
   * подготовки.
   */
  void beginPreparation() {
    preparation.updateAndGet(current -> current.isDone() ? new CompletableFuture<>() : current);
  }

  /**
   * Закончить подготовку рабочей области: заново привязать к конфигурации документы,
   * заведённые за время подготовки, и отпустить тех, кто её ждёт.
   * <p>
   * Берёт блокировки документов по одной, поэтому вызывающий поток не должен держать
   * блокировку какого-либо документа.
   */
  public void finishPreparation() {
    try {
      refreshDocumentsCreatedWhilePreparing();
    } finally {
      preparation.get().complete(null);
    }
    // Документ, заведённый, пока перепривязывались прочие, остался в очереди, если узнал о
    // подготовке до её конца; узнавший после перепривязал себя сам (createDocumentContext).
    refreshDocumentsCreatedWhilePreparing();
  }

  /**
   * Дождаться конца подготовки рабочей области, если она идёт в фоне: метаданные конфигурации
   * прочитаны, её типы зарегистрированы.
   */
  public void awaitPreparation() {
    preparation.get().join();
  }

  /**
   * Дождаться конца подготовки, показывая клиенту, что ждём регистрацию типов конфигурации:
   * на большой конфигурации это десятки секунд, и без индикатора они выглядят зависанием.
   */
  private void awaitPreparationShowingProgress() {
    var current = preparation.get();
    if (current.isDone()) {
      return;
    }
    var progress = workDoneProgressHelper.createProgress(0, "");
    progress.beginProgress(getMessage("registerConfigurationTypes"));
    try {
      current.join();
    } finally {
      progress.endProgress(getMessage("registerConfigurationTypesDone"));
    }
  }

  /**
   * Пересчитать привязку к метаданным конфигурации у документов, заведённых, пока шла
   * подготовка рабочей области в фоне: их тип модуля и ссылка на объект метаданных могли быть
   * посчитаны без конфигурации ({@link #rebindDocument(DocumentContext)}). Документы,
   * пересчитанные раньше, повторно не трогаются.
   * <p>
   * Берёт блокировки документов по одной, поэтому вызывающий поток не должен держать
   * блокировку какого-либо документа.
   */
  public void refreshDocumentsCreatedWhilePreparing() {
    if (createdWhilePreparing.isEmpty()) {
      return;
    }
    // Пересчёт и слушатели изменения привязки обращаются к бинам рабочей области, а поток
    // подготовки её не знает.
    WorkspaceContextHolder.run(workspaceUri, () -> {
      for (var documentContext : List.copyOf(createdWhilePreparing)) {
        var lock = getDocumentLock(documentContext.getUri());
        lock.writeLock().lock();
        try {
          if (createdWhilePreparing.remove(documentContext)) {
            rebindDocument(documentContext);
          }
        } finally {
          lock.writeLock().unlock();
        }
      }
    });
  }

  public void populateContext() {
    if (configurationRoot == null) {
      LOGGER.info("Can't populate server context. Configuration root is not defined.");
      return;
    }

    if (populatePersistent(configurationRoot).isPresent()) {
      WorkspaceContextHolder.run(workspaceUri, () -> eventPublisher.publishEvent(new PersistentIndexReadyEvent(this)));
      return;
    }
    var startedAt = System.nanoTime();
    var workDoneProgressReporter = workDoneProgressHelper.createProgress(0, "");
    workDoneProgressReporter.beginProgress(getMessage("populateFindFiles"));

    LOGGER.debug("Finding files to populate context...");
    var files = BSLFiles.listBslFiles(configurationRoot, languageServerConfiguration.getExcludePaths());
    workDoneProgressReporter.endProgress("");
    LOGGER.info("Found {} files to populate context of {} in {} ms",
      files.size(), configurationRoot, millisSince(startedAt));
    populateContext(files);
    // Слушатели события наполнения (дорасчёт типов и прочее) отработали в этом же вызове.
    LOGGER.info("Workspace {} is ready in {} ms: context populated, post-population work done",
      configurationRoot, millisSince(startedAt));
  }

  /** Open the catalog before the editor starts serving requests. */
  public void preparePersistentEditor() {
    var root = configurationRoot;
    if (root != null && referenceCache != null && !root.equals(populatedRoot)) {
      openPersistent(root);
    }
  }

  private boolean openPersistent(Path root) {
    return openPersistent(root, null, false, null);
  }

  private boolean openPersistent(Path root, @Nullable Path previousVerified, boolean trustExistingSnapshot,
                                 @Nullable String expectedSnapshot) {
    var cache = referenceCache;
    if (cache == null || configurationRoot == null) {
      return false;
    }
    awaitPreparation();
    synchronized (servicesLock) {
      if (populatedRoot != null) {
        return populatedRoot.equals(root);
      }
      if (trustExistingSnapshot && previousVerified != null && !servicesReady && documents.isEmpty()
        && tryFastRestoreVerified(root, previousVerified, cache, expectedSnapshot)) {
        populatedRoot = root;
        return true;
      }
      var detailed = cache.identityDetailed(root, configurationRoot, languageServerConfiguration);
      var identity = detailed.identity();
      var database = cache.open(workspaceUri, identity);
      referenceDatabase = database;
      if (!servicesReady && documents.isEmpty() && database.restore(identity)) {
        restoreCatalog(database);
      } else {
        database.beginBuild();
        if (managedSnapshot) {
          database.enableManagedSources();
        }
        buildIdentity = identity;
        buildBslDigests = detailed.bslDigests();
        if (servicesReady) {
          // Services were initialized before SQLite, so their library catalog still needs persisting.
          scriptLibraries.getObject().reindex(this);
        }
      }
      populatedRoot = root;
      return true;
    }
  }

  private boolean tryFastRestoreVerified(Path root, Path previousVerified, ReferenceCache cache,
                                         @Nullable String expectedSnapshot) {
    String storedIdentity;
    try (var prevDb = ReferenceDatabase.openSealedReadOnly(previousVerified)) {
      if (prevDb == null || !prevDb.hasManagedSourcesTable()) {
        return false;
      }
      storedIdentity = prevDb.storedIdentity().orElse(null);
    } catch (IOException | RuntimeException failure) {
      LOGGER.debug("Cannot inspect previous verified snapshot for fast restore", failure);
      return false;
    }
    if (!ManagedSnapshotDelta.isDigest(storedIdentity)) {
      return false;
    }
    if (expectedSnapshot != null && !expectedSnapshot.equals(storedIdentity)) {
      return false;
    }
    var parentDir = previousVerified.getParent();
    if (parentDir == null
      || !ManagedSnapshotDelta.snapshotDirectory(storedIdentity).equals(parentDir.getFileName().toString())) {
      return false;
    }
    var database = cache.open(workspaceUri, storedIdentity);
    referenceDatabase = database;
    if (database.restore(storedIdentity)) {
      restoreCatalog(database);
      LOGGER.info("Fast-restored verified snapshot for {} ({} documents, skipped tree walk)", root, populatedSources);
      return true;
    }
    cache.close();
    referenceDatabase = null;
    return false;
  }

  private void restoreCatalog(ReferenceDatabase database) {
    var metadataHeader = database.metadataCatalogHeader().orElse(null);
    if (metadataHeader != null) {
      emptyMetadataSnapshot = !metadataHeader.complete();
      if (metadataHeader.complete()) {
        snapshotMetadata = new SnapshotMetadata(database, metadataHeader.source());
      }
    }
    for (var entry : database.documents()) {
      var document = new SnapshotDocument(entry.uri(), entry.module(), entry.digest());
      documentEntries.put(entry.uri(), document);
      addMdoRef(entry.uri(), entry.mdo(), entry.module(), document);
      if (DocumentContext.computeFileType(entry.uri()) == FileType.OS) {
        snapshotScriptsByName.put(snapshotScriptKey(entry.uri()), entry.uri());
      }
    }
    scriptLibraries.getObject().restoreCatalog(this, database);
    catalogRestored = true;
    populatedSources = database.sourceCount();
  }

  /** Builds on a copy of the previous snapshot (or in-place WAL transaction for external roots). */
  public synchronized boolean populateManagedDelta(Path root, ManagedSnapshotDelta delta) throws IOException {
    var progress = buildProgress;
    if (progress != null) {
      progress.setStage("prepare");
    }
    var cache = Objects.requireNonNull(referenceCache);
    var metadata = Objects.requireNonNull(configurationRoot);
    var input = WorkspaceInput.forWorkspace(root);
    if ((!cache.hasTrustedRevision() && input == null) || delta.changes().isEmpty()) {
      LOGGER.debug("Delta rejected: precheck trusted={} input={} changes={}",
        cache.hasTrustedRevision(), input != null, delta.changes().size());
      return false;
    }
    if (input != null) {
      return populateExternalDelta(root, delta, cache, metadata, input, progress);
    }
    // Server mode (input == null, sealedTree == true): in-place ACID WAL delta with O(1) non-BSL check.
    long started = System.nanoTime();
    var baseSqlite = cache.verifiedBaseSqlite(delta.baseSnapshot());
    if (baseSqlite == null) {
      LOGGER.debug("Delta rejected: verified base snapshot {} not found", delta.baseSnapshot());
      return false;
    }
    List<ManagedSnapshotDelta.Change> bslChanges = new ArrayList<>();
    List<ManagedSnapshotDelta.Change> nonBslChanges = new ArrayList<>();
    for (var change : delta.changes()) {
      if (change.isBslChange()) {
        bslChanges.add(change);
      } else {
        nonBslChanges.add(change);
      }
    }
    boolean needsResolve = bslChanges.stream()
      .anyMatch(c -> "upsert".equals(c.action()) || ("delete".equals(c.action()) && c.previousSha256() == null));
    if (needsResolve) {
      return false;
    }
    if (!nonBslChanges.isEmpty()) {
      try (var baseDb = ReferenceDatabase.openSealedReadOnly(baseSqlite)) {
        if (baseDb == null || !baseDb.hasManagedSourcesTable()
          || baseDb.storedIdentity().filter(delta.baseSnapshot()::equals).isEmpty()) {
          return false;
        }
        for (var change : nonBslChanges) {
          var file = root.resolve(change.path()).toAbsolutePath().normalize();
          if (!file.startsWith(root)) {
            return false;
          }
          if ("delete".equals(change.action())) {
            if (Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
              return false;
            }
          } else if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            || !file.equals(file.toRealPath())) {
            return false;
          }
          if (!isUnreferencedExternalMetadataPath(file, baseDb)) {
            LOGGER.debug("Server delta rejected: relevant metadata path {}", file);
            return false;
          }
        }
      }
    }
    var pair = cache.identityPair(root, metadata, languageServerConfiguration, delta.baseVersion(),
      SnapshotIdentity.DeltaOverlay.EMPTY);
    if (!delta.baseSnapshot().equals(pair.baseIdentity())) {
      LOGGER.debug("Delta rejected: baseSnapshot mismatch expected={} actual={}", delta.baseSnapshot(), pair.baseIdentity());
      return false;
    }
    var identity = pair.currentIdentity();
    var database = cache.openForInPlaceDelta(workspaceUri, delta.baseSnapshot(), identity);
    if (database == null) {
      LOGGER.debug("Delta rejected: cannot open base snapshot {} in place", delta.baseSnapshot());
      return false;
    }
    referenceDatabase = database;
    if (database.restore(identity)) {
      restoreCatalog(database);
      populatedRoot = root;
      return true;
    }
    if (!database.restore(delta.baseSnapshot()) || !database.catalog().entries().isEmpty()
      || !database.catalog().configs().isEmpty()) {
      LOGGER.debug("Delta rejected: cannot restore baseSnapshot={}", delta.baseSnapshot());
      cache.close();
      referenceDatabase = null;
      return false;
    }

    var toModify = new java.util.LinkedHashMap<URI, String>();
    var toAdd = new java.util.LinkedHashMap<URI, String>();
    var toDelete = new java.util.LinkedHashSet<URI>();
    var beforeInterfaces = new HashMap<URI, String>();
    var neighbors = new java.util.LinkedHashMap<URI, String>();

    for (var change : bslChanges) {
      var file = root.resolve(change.path()).toAbsolutePath().normalize();
      if (!file.startsWith(root)) {
        cache.close();
        referenceDatabase = null;
        return false;
      }
      var uri = file.toUri();
      var existing = database.managedSourceDigest(uri).map(HexFormat.of()::formatHex);
      switch (change.action()) {
        case "modify" -> {
          if (existing.isEmpty() || !existing.get().equals(change.previousSha256())) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          var iface = database.externalInterfaceFingerprint(uri);
          if (iface.isEmpty()) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          beforeInterfaces.put(uri, iface.get());
          toModify.put(uri, Objects.requireNonNull(change.sha256()));
        }
        case "add" -> {
          if (existing.isPresent()) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          toAdd.put(uri, Objects.requireNonNull(change.sha256()));
        }
        case "delete" -> {
          if (existing.isEmpty() || !existing.get().equals(change.previousSha256())) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          toDelete.add(uri);
          for (var neighbor : database.diagnosticNeighbors(uri)) {
            if (toDelete.contains(neighbor) || toModify.containsKey(neighbor) || neighbors.containsKey(neighbor)) {
              continue;
            }
            if (neighbors.size() + toModify.size() + toAdd.size() >= 256 || !Path.of(neighbor).startsWith(root)) {
              cache.close();
              referenceDatabase = null;
              return false;
            }
            var nf = database.managedSourceDigest(neighbor).map(HexFormat.of()::formatHex);
            if (nf.isEmpty()) {
              cache.close();
              referenceDatabase = null;
              return false;
            }
            neighbors.put(neighbor, nf.get());
          }
        }
        default -> {
          cache.close();
          referenceDatabase = null;
          return false;
        }
      }
    }

    int count = database.sourceCount() + toAdd.size() - toDelete.size();
    if (progress != null) {
      progress.setStage("delta");
    }
    restoreCatalog(database);
    if (hasSnapshotMetadataSource()) {
      prepareTypeServices(FileType.BSL);
    } else {
      prepareSnapshotServices();
    }
    database.beginAtomicDelta(delta.baseSnapshot());
    boolean committedOk = false;
    try {
      for (var uri : toDelete) {
        database.removeBuildDocument(uri);
        removeDocumentMdoRefByUri(uri);
        documentEntries.remove(uri);
        newSnapshotBindings.remove(uri);
      }
      int readCount = 0;
      for (var entry : toModify.entrySet()) {
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), false)) {
          return false;
        }
        readCount++;
      }
      for (var entry : toAdd.entrySet()) {
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), true)) {
          LOGGER.debug("Delta rejected: rebuildManagedDocument(add) failed for {}", entry.getKey());
          return false;
        }
        readCount++;
      }
      for (var entry : neighbors.entrySet()) {
        if (toDelete.contains(entry.getKey()) || toModify.containsKey(entry.getKey())) {
          continue;
        }
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), false)) {
          return false;
        }
        readCount++;
      }
      for (var entry : beforeInterfaces.entrySet()) {
        var after = database.externalInterfaceFingerprint(entry.getKey());
        if (after.isEmpty() || !entry.getValue().equals(after.get())) {
          return false;
        }
      }
      for (var uri : toAdd.keySet()) {
        if (database.hasExternalExports(uri)) {
          LOGGER.debug("Delta rejected: added file has external exports {}", uri);
          return false;
        }
      }
      if (!verifyServerNonBslInputs(root, nonBslChanges)) {
        return false;
      }
      if (progress != null) {
        progress.setStage("finalize");
      }
      var recheckedIdentity = cache.identity(root, metadata, languageServerConfiguration);
      if (!identity.equals(recheckedIdentity)) {
        LOGGER.debug("Delta rejected: identity drifted during rebuild");
        return false;
      }
      var committed = cache.commitInPlaceDelta(workspaceUri, identity, documentEntries.keySet(), count);
      if (committed == null) {
        LOGGER.debug("Delta rejected: commitInPlaceDelta returned null docEntries={} count={}",
          documentEntries.size(), count);
        return false;
      }
      committedOk = true;
      referenceDatabase = committed;
      var restoredMeta = snapshotMetadata;
      if (restoredMeta != null) {
        restoredMeta.rebind(committed);
      }
      managedDeltaFiles = readCount;
      populatedRoot = root;
      populatedSources = count;
      LOGGER.info("Applied managed in-place delta for {} in {} ms (read={})", root, millisSince(started), readCount);
      return true;
    } catch (IOException | RuntimeException | Error failure) {
      try {
        cache.rollbackInPlaceDelta();
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      referenceDatabase = null;
      throw failure;
    } finally {
      if (!committedOk) {
        cache.rollbackInPlaceDelta();
        referenceDatabase = null;
      }
    }
  }

  private static boolean verifyServerNonBslInputs(Path root, List<ManagedSnapshotDelta.Change> nonBslChanges)
    throws IOException {
    for (var change : nonBslChanges) {
      var file = root.resolve(change.path()).toAbsolutePath().normalize();
      if (!file.startsWith(root)) {
        return false;
      }
      if ("delete".equals(change.action())) {
        if (Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
          return false;
        }
      } else if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        || !file.equals(file.toRealPath())) {
        return false;
      }
    }
    return true;
  }

  /**
   * O(changed files) in-place ACID WAL delta for local external-root workspaces:
   * skips full-tree hashing, avoids copying the multi-GB SQLite file, and avoids redundant quick_check passes.
   */
  private boolean populateExternalDelta(Path root, ManagedSnapshotDelta delta, ReferenceCache cache, Path metadata,
                                        WorkspaceInput input, @Nullable IndexBuildProgress progress)
    throws IOException {
    long started = System.nanoTime();
    var baseSqlite = cache.verifiedBaseSqlite(delta.baseSnapshot());
    if (baseSqlite == null) {
      LOGGER.debug("External delta rejected: verified base snapshot {} not found", delta.baseSnapshot());
      return false;
    }

    // Partition changes into BSL-only and non-BSL (XML, MDO, Form, DCSS, JSON).
    List<ManagedSnapshotDelta.Change> bslChanges = new ArrayList<>();
    List<ManagedSnapshotDelta.Change> nonBslChanges = new ArrayList<>();
    for (var change : delta.changes()) {
      if (change.isBslChange()) {
        bslChanges.add(change);
      } else {
        nonBslChanges.add(change);
      }
    }

    boolean needsResolve = bslChanges.stream()
      .anyMatch(c -> "upsert".equals(c.action())
        || ("delete".equals(c.action()) && c.previousSha256() == null));
    List<ManagedSnapshotDelta.Change> effectiveBslChanges = bslChanges;
    if (needsResolve || !nonBslChanges.isEmpty()) {
      try (var baseDb = ReferenceDatabase.openSealedReadOnly(baseSqlite)) {
        if (baseDb == null || !baseDb.hasManagedSourcesTable()
          || baseDb.storedIdentity().filter(delta.baseSnapshot()::equals).isEmpty()) {
          return false;
        }
        for (var change : nonBslChanges) {
          var file = input.resolve(root, Path.of(change.path()));
          if ("delete".equals(change.action())) {
            if (!isConfirmedAbsent(input, file)) {
              LOGGER.debug("External delta rejected: deleted non-BSL file still present or invalid {}", file);
              return false;
            }
          } else if (!isConfirmedRegularFile(input, file)) {
            LOGGER.debug("External delta rejected: non-BSL file not a regular file {}", file);
            return false;
          }
          if (!isUnreferencedExternalMetadataPath(file, baseDb)) {
            LOGGER.debug("External delta rejected: relevant metadata path {}", file);
            return false;
          }
        }
        if (needsResolve) {
          var resolved = new ArrayList<ManagedSnapshotDelta.Change>(bslChanges.size());
          for (var change : bslChanges) {
            var file = input.resolve(root, Path.of(change.path()));
            var uri = file.toUri();
            if ("upsert".equals(change.action())) {
              var prev = baseDb.managedSourceDigest(uri).map(HexFormat.of()::formatHex).orElse(null);
              var next = Objects.requireNonNull(change.sha256());
              if (prev == null) {
                resolved.add(new ManagedSnapshotDelta.Change(change.path(), "add", null, next));
              } else if (!prev.equals(next)) {
                resolved.add(new ManagedSnapshotDelta.Change(change.path(), "modify", prev, next));
              }
            } else if ("delete".equals(change.action()) && change.previousSha256() == null) {
              var prev = baseDb.managedSourceDigest(uri).map(HexFormat.of()::formatHex).orElse(null);
              if (prev != null) {
                resolved.add(new ManagedSnapshotDelta.Change(change.path(), "delete", prev, null));
              }
            } else {
              resolved.add(change);
            }
          }
          effectiveBslChanges = resolved;
        }
      }
    }
    for (var change : effectiveBslChanges) {
      if ("delete".equals(change.action())) {
        var file = input.resolve(root, Path.of(change.path()));
        if (!isConfirmedAbsent(input, file)) {
          LOGGER.debug("External delta rejected: deleted file still present or invalid {}", file);
          return false;
        }
      }
    }

    List<ManagedSnapshotDelta.Change> identityChanges = new ArrayList<>(
      effectiveBslChanges.size() + nonBslChanges.size());
    identityChanges.addAll(effectiveBslChanges);
    identityChanges.addAll(nonBslChanges);

    var identity = cache.externalDeltaIdentity(root, metadata, languageServerConfiguration,
      delta.baseSnapshot(), identityChanges);
    var database = cache.openForInPlaceDelta(workspaceUri, delta.baseSnapshot(), identity);
    if (database == null) {
      LOGGER.debug("External delta rejected: cannot open base snapshot {} in place", delta.baseSnapshot());
      return false;
    }
    referenceDatabase = database;
    if (database.restore(identity)) {
      restoreCatalog(database);
      populatedRoot = root;
      return true;
    }
    if (!database.restore(delta.baseSnapshot()) || !database.catalog().entries().isEmpty()
      || !database.catalog().configs().isEmpty()) {
      LOGGER.debug("External delta rejected: cannot restore baseSnapshot={}", delta.baseSnapshot());
      cache.close();
      referenceDatabase = null;
      return false;
    }

    var toModify = new java.util.LinkedHashMap<URI, String>();
    var toAdd = new java.util.LinkedHashMap<URI, String>();
    var toDelete = new java.util.LinkedHashSet<URI>();
    var beforeInterfaces = new HashMap<URI, String>();
    var neighbors = new java.util.LinkedHashMap<URI, String>();

    for (var change : effectiveBslChanges) {
      var file = input.resolve(root, Path.of(change.path()));
      var uri = file.toUri();
      var existing = database.managedSourceDigest(uri).map(HexFormat.of()::formatHex);
      switch (change.action()) {
        case "modify" -> {
          if (existing.isEmpty() || !existing.get().equals(change.previousSha256())) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          var iface = database.externalInterfaceFingerprint(uri);
          if (iface.isEmpty()) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          beforeInterfaces.put(uri, iface.get());
          toModify.put(uri, Objects.requireNonNull(change.sha256()));
        }
        case "add" -> {
          if (existing.isPresent()) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          toAdd.put(uri, Objects.requireNonNull(change.sha256()));
        }
        case "delete" -> {
          if (existing.isEmpty() || !existing.get().equals(change.previousSha256())) {
            cache.close();
            referenceDatabase = null;
            return false;
          }
          toDelete.add(uri);
          for (var neighbor : database.diagnosticNeighbors(uri)) {
            if (toDelete.contains(neighbor) || toModify.containsKey(neighbor) || neighbors.containsKey(neighbor)) {
              continue;
            }
            if (neighbors.size() + toModify.size() + toAdd.size() >= 256 || !Path.of(neighbor).startsWith(root)) {
              cache.close();
              referenceDatabase = null;
              return false;
            }
            var nf = database.managedSourceDigest(neighbor).map(HexFormat.of()::formatHex);
            if (nf.isEmpty()) {
              cache.close();
              referenceDatabase = null;
              return false;
            }
            neighbors.put(neighbor, nf.get());
          }
        }
        default -> {
          cache.close();
          referenceDatabase = null;
          return false;
        }
      }
    }

    int count = database.sourceCount() + toAdd.size() - toDelete.size();
    long openMs = millisSince(started);
    long catalogStarted = System.nanoTime();
    if (progress != null) {
      progress.setStage("delta");
    }
    restoreCatalog(database);
    if (hasSnapshotMetadataSource()) {
      prepareTypeServices(FileType.BSL);
    } else {
      prepareSnapshotServices();
    }
    long catalogMs = millisSince(catalogStarted);
    long rebuildStarted = System.nanoTime();

    database.beginAtomicDelta(delta.baseSnapshot());
    boolean committedOk = false;
    try {
      for (var uri : toDelete) {
        database.removeBuildDocument(uri);
        removeDocumentMdoRefByUri(uri);
        documentEntries.remove(uri);
        newSnapshotBindings.remove(uri);
      }
      int readCount = 0;
      for (var entry : toModify.entrySet()) {
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), false)) {
          return false;
        }
        readCount++;
      }
      for (var entry : toAdd.entrySet()) {
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), true)) {
          LOGGER.debug("External delta rejected: rebuildManagedDocument(add) failed for {}", entry.getKey());
          return false;
        }
        readCount++;
      }
      for (var entry : neighbors.entrySet()) {
        if (toDelete.contains(entry.getKey()) || toModify.containsKey(entry.getKey())) {
          continue;
        }
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), false)) {
          return false;
        }
        readCount++;
      }
      for (var entry : beforeInterfaces.entrySet()) {
        var after = database.externalInterfaceFingerprint(entry.getKey());
        if (after.isEmpty() || !entry.getValue().equals(after.get())) {
          LOGGER.debug("External delta rejected: external interface changed for {}", entry.getKey());
          return false;
        }
      }
      for (var uri : toAdd.keySet()) {
        if (database.hasExternalExports(uri)) {
          LOGGER.debug("External delta rejected: added file has external exports {}", uri);
          return false;
        }
      }
      if (!verifyExternalDeltaInputs(input, toDelete, toModify, toAdd, neighbors)
        || !verifyExternalNonBslInputs(input, root, nonBslChanges)) {
        LOGGER.debug("External delta rejected: changed input drifted during rebuild");
        return false;
      }
      long rebuildMs = millisSince(rebuildStarted);
      long commitStarted = System.nanoTime();
      if (progress != null) {
        progress.setStage("finalize");
      }
      var committed = cache.commitInPlaceDelta(workspaceUri, identity, documentEntries.keySet(), count);
      if (committed == null) {
        LOGGER.debug("External delta rejected: commitInPlaceDelta returned null docEntries={} count={}",
          documentEntries.size(), count);
        return false;
      }
      committedOk = true;
      referenceDatabase = committed;
      var restoredMeta = snapshotMetadata;
      if (restoredMeta != null) {
        restoredMeta.rebind(committed);
      }
      managedDeltaFiles = readCount;
      populatedRoot = root;
      populatedSources = count;
      long commitMs = millisSince(commitStarted);
      LOGGER.info("Applied external delta for {} in {} ms (read={}, open={} ms, catalog={} ms, rebuild={} ms, commit={} ms)",
        root, millisSince(started), readCount, openMs, catalogMs, rebuildMs, commitMs);
      return true;
    } catch (IOException | RuntimeException | Error failure) {
      try {
        cache.rollbackInPlaceDelta();
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      referenceDatabase = null;
      throw failure;
    } finally {
      if (!committedOk) {
        cache.rollbackInPlaceDelta();
        referenceDatabase = null;
      }
    }
  }

  private static boolean verifyExternalNonBslInputs(WorkspaceInput input, Path root,
                                                    List<ManagedSnapshotDelta.Change> nonBslChanges) {
    for (var change : nonBslChanges) {
      var file = input.resolve(root, Path.of(change.path()));
      if ("delete".equals(change.action())) {
        if (!isConfirmedAbsent(input, file)) {
          return false;
        }
      } else if (!isConfirmedRegularFile(input, file)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isConfirmedRegularFile(WorkspaceInput input, Path file) {
    try {
      return input.attributes(file).isRegularFile();
    } catch (IOException failure) {
      return false;
    }
  }

  private static boolean isConfirmedAbsent(WorkspaceInput input, Path file) {
    try {
      input.attributes(file);
      return false;
    } catch (NoSuchFileException absent) {
      return true;
    } catch (IOException failure) {
      return false;
    }
  }

  private static boolean matchesWorkspaceDigest(WorkspaceInput input, Path file, String expectedHex) {
    try {
      var bytes = WorkspaceInput.readAllBytes(input.root(), file);
      return HexFormat.of().formatHex(ManagedSnapshotDelta.digest(bytes)).equals(expectedHex);
    } catch (IOException failure) {
      return false;
    }
  }

  private static final Map<String, List<MDOType>> MDO_TYPES_BY_GROUP = initMdoTypesByGroup();

  private static Map<String, List<MDOType>> initMdoTypesByGroup() {
    var result = new HashMap<String, List<MDOType>>();
    for (var type : MDOType.values()) {
      if (type == MDOType.CONFIGURATION || type == MDOType.EXTERNAL_REPORT
        || type == MDOType.EXTERNAL_DATA_PROCESSOR || type == MDOType.UNKNOWN) {
        continue;
      }
      var group = type.groupName();
      if (group == null || group.isBlank()) {
        continue;
      }
      var key = group.toLowerCase(Locale.ROOT);
      result.computeIfAbsent(key, k -> new ArrayList<>()).add(type);
    }
    return result;
  }

  private static boolean isUnreferencedExternalMetadataPath(Path file, ReferenceDatabase database) {
    var fileName = file.getFileName();
    if (fileName == null) {
      return false;
    }
    String lower = fileName.toString().toLowerCase(Locale.ROOT);
    // Always relevant (return false - these are configuration files we always check)
    if (lower.equals("configuration.xml")
      || lower.equals("configuration.mdo")
      || lower.endsWith(".distr")
      || lower.equals("parentconfigurations.bin")
      || lower.equals("lib.config")
      || lower.endsWith(".bsl-language-server.json")
      || lower.endsWith(".os")) {
      return false;
    }
    // Check extension: must end with .xml, .mdo, .form, .dcss, or .json
    if (!(lower.endsWith(".xml") || lower.endsWith(".mdo") || lower.endsWith(".form")
      || lower.endsWith(".dcss") || lower.endsWith(".json"))) {
      return false;
    }
    // Non-config .json files (other than .bsl-language-server.json excluded above) do not affect 1C metadata
    if (lower.endsWith(".json")) {
      return true;
    }
    var header = database.metadataCatalogHeader().orElse(null);
    if (header == null) {
      return false;
    }
    if (!header.complete()) {
      return true; // workspace has no 1C configuration, and Configuration.xml/MDO were already excluded
    }
    if (header.source() == null) {
      return false; // extensions or non-standard layout -> conservative fallback
    }
    Path sourcePath = Path.of(header.source());
    var sourceNameNode = sourcePath.getFileName();
    if (sourceNameNode == null) {
      return false;
    }
    String sourceName = sourceNameNode.toString();
    // Designer/CF format: Configuration.xml
    if ("Configuration.xml".equalsIgnoreCase(sourceName)) {
      Path configDir = sourcePath.getParent();
      if (configDir == null) {
        return false;
      }
      if (!file.startsWith(configDir)) {
        return true;
      }
      Path rel = configDir.relativize(file);
      if (rel.getNameCount() == 1) {
        return true; // top-level non-Configuration.xml file like Configuration - Copy.xml, ConfigDumpInfo.xml
      }
      String topDir = rel.getName(0).toString();
      if ("Ext".equalsIgnoreCase(topDir)) {
        return false;
      }
      var kinds = MDO_TYPES_BY_GROUP.get(topDir.toLowerCase(Locale.ROOT));
      if (kinds == null) {
        return true; // not a 1C metadata group folder
      }
      if (rel.getNameCount() == 2) {
        String second = rel.getName(1).toString();
        if (!second.toLowerCase(Locale.ROOT).endsWith(".xml")) {
          return true;
        }
        String objName = second.substring(0, second.length() - 4);
        return isAbsentInMetadataCatalog(database, kinds, objName);
      }
      // rel.getNameCount() >= 3
      return isAbsentInMetadataCatalog(database, kinds, rel.getName(1).toString());
    }
    // EDT format: Configuration.mdo
    if ("Configuration.mdo".equalsIgnoreCase(sourceName)) {
      Path configSubdir = sourcePath.getParent();
      Path configDir = configSubdir == null ? null : configSubdir.getParent();
      if (configDir == null) {
        return false;
      }
      if (!file.startsWith(configDir)) {
        return true;
      }
      Path rel = configDir.relativize(file);
      if (rel.getNameCount() == 1) {
        return true;
      }
      String topDir = rel.getName(0).toString();
      if ("Configuration".equalsIgnoreCase(topDir)) {
        // any other .xml/.mdo directly in src/Configuration/ like Configuration - Copy.mdo
        // is never read by EDTReader; subdirectories/other files return false
        return rel.getNameCount() == 2 && (lower.endsWith(".xml") || lower.endsWith(".mdo"));
      }
      var kinds = MDO_TYPES_BY_GROUP.get(topDir.toLowerCase(Locale.ROOT));
      if (kinds == null) {
        return true;
      }
      if (rel.getNameCount() == 2) {
        return true; // EDT MDOs live in <Group>/<Obj>/<Obj>.mdo
      }
      return isAbsentInMetadataCatalog(database, kinds, rel.getName(1).toString());
    }
    // Unknown extension / layout
    return false;
  }

  private static boolean isAbsentInMetadataCatalog(ReferenceDatabase database, List<MDOType> kinds,
                                                   String objName) {
    for (var kind : kinds) {
      var lookup = database.lookupMetadataObject(kind, objName);
      if (lookup.isEmpty() || lookup.get().object() != null) {
        return false;
      }
    }
    return true;
  }

  private static boolean verifyExternalDeltaInputs(WorkspaceInput input, Set<URI> toDelete,
                                                   Map<URI, String> toModify, Map<URI, String> toAdd,
                                                   Map<URI, String> neighbors) {
    for (var uri : toDelete) {
      if (!isConfirmedAbsent(input, Path.of(uri))) {
        return false;
      }
    }
    for (var entry : toModify.entrySet()) {
      if (!matchesWorkspaceDigest(input, Path.of(entry.getKey()), entry.getValue())) {
        return false;
      }
    }
    for (var entry : toAdd.entrySet()) {
      if (!matchesWorkspaceDigest(input, Path.of(entry.getKey()), entry.getValue())) {
        return false;
      }
    }
    for (var entry : neighbors.entrySet()) {
      if (!toDelete.contains(entry.getKey()) && !toModify.containsKey(entry.getKey())
        && !matchesWorkspaceDigest(input, Path.of(entry.getKey()), entry.getValue())) {
        return false;
      }
    }
    return true;
  }

  private boolean rebuildManagedDocument(ReferenceDatabase database, URI uri, String expected, boolean allowCreate)
    throws IOException {
    var file = Path.of(uri);
    var input = WorkspaceInput.forWorkspace(Path.of(workspaceUri));
    if (input == null && !file.equals(file.toRealPath())) {
      return false;
    }
    var bytes = WorkspaceInput.readAllBytes(Path.of(workspaceUri), file);
    if (!HexFormat.of().formatHex(ManagedSnapshotDelta.digest(bytes)).equals(expected)) {
      return false;
    }
    var lock = getDocumentLock(uri).writeLock();
    lock.lock();
    try {
      var document = getDocumentNoLock(uri);
      if (document == null) {
        if (!allowCreate) {
          return false;
        }
        document = createDocumentContext(uri);
      }
      var current = document;
      var prepared = snapshotFiller.getObject().prepareAfterRebuild(current, () -> {
        current.rebuildManagedSource(bytes);
        current.freezeComputedData();
        tryClearDocument(current);
      });
      if (prepared != null) {
        database.replace(prepared);
      }
      return prepared != null || database.managedSourceDigest(uri)
        .map(HexFormat.of()::formatHex).filter(expected::equals).isPresent();
    } finally {
      lock.unlock();
    }
  }

  public synchronized OptionalInt populatePersistent(Path root) {
    return populatePersistent(root, null, false);
  }

  public synchronized OptionalInt populatePersistent(Path root, @Nullable Path previousVerified) {
    return populatePersistent(root, previousVerified, false, null);
  }

  public synchronized OptionalInt populatePersistent(Path root, @Nullable Path previousVerified,
                                                     boolean trustExistingSnapshot) {
    return populatePersistent(root, previousVerified, trustExistingSnapshot, null);
  }

  public synchronized OptionalInt populatePersistent(Path root, @Nullable Path previousVerified,
                                                     boolean trustExistingSnapshot,
                                                     @Nullable String expectedSnapshot) {
    var progress = buildProgress;
    if (progress != null) {
      progress.setStage("prepare");
    }
    if (!openPersistent(root, previousVerified, trustExistingSnapshot, expectedSnapshot)) {
      return OptionalInt.empty();
    }
    if (populatedSources >= 0) {
      return OptionalInt.of(populatedSources);
    }
    var database = Objects.requireNonNull(referenceDatabase);
    var identity = Objects.requireNonNull(buildIdentity);
    var currentDigests = buildBslDigests;
    try {
      var cache = Objects.requireNonNull(referenceCache);
      if (progress != null) {
        progress.setStage("scan");
      }
      long started = System.nanoTime();
      var discovery = BSLFiles.discoverSources(root, languageServerConfiguration.getExcludePaths(), true);
      var files = discovery.files();
      LOGGER.info("Discovered {} BSL/OS sources in {} ms", files.size(), millisSince(started));
      if (progress != null) {
        progress.setStage("metadata");
      }
      var rootWithoutLibraries = discovery.oneScriptScanRequired() ? null : root.toAbsolutePath().normalize();
      prepareSnapshotServices(rootWithoutLibraries);

      if (previousVerified != null && !discovery.oneScriptScanRequired() && currentDigests != null
        && openedDocuments.isEmpty()) {
        if (tryReusePreviousSnapshot(root, identity, previousVerified, files, currentDigests)) {
          return OptionalInt.of(populatedSources);
        }
        // Reset database to a clean build state before falling through to full populate.
        database = Objects.requireNonNull(referenceDatabase);
      }

      var expected = ConcurrentHashMap.<URI>newKeySet(files.size());
      database.startBuildWrites();
      populateFiles(files, BSLFiles.SourceFile::file, BSLFiles.SourceFile::bytes, expected);
      if (progress != null) {
        progress.setStage("finalize");
      }
      if (openedDocuments.isEmpty() && identity.equals(cache.identity(root, configurationRoot, languageServerConfiguration))) {
        expected.addAll(documentEntries.keySet());
        try (var ignored = WorkspaceContextHolder.forUri(workspaceUri)) {
          database.publish(identity, expected, files.size(), metadataSnapshot.getObject().capture(this));
        }
      }
      database.finishBuild();
      populatedSources = files.size();
      buildIdentity = null;
      buildBslDigests = null;
      return OptionalInt.of(populatedSources);
    } catch (RuntimeException | Error failure) {
      var activeDb = referenceDatabase;
      if (activeDb != null) {
        activeDb.abortBuild(failure);
      }
      throw failure;
    }
  }

  /**
   * Reuses a previous verified snapshot when configuration metadata did not change
   * (e.g. an unreferenced XML was added or a few BSL files changed offline).
   */
  private boolean tryReusePreviousSnapshot(Path root, String identity, Path previousVerified,
                                           List<BSLFiles.SourceFile> files,
                                           Map<URI, byte[]> currentBslDigests) {
    var cache = Objects.requireNonNull(referenceCache);
    var workspaceInput = WorkspaceInput.forWorkspace(workspaceUri);
    CachedMetadataCatalog.Input newMeta;
    try (var ignored = WorkspaceContextHolder.forUri(workspaceUri)) {
      newMeta = metadataSnapshot.getObject().capture(this);
    }
    Map<URI, byte[]> prevDigests;
    String prevIdentity;
    try (var prevDb = ReferenceDatabase.openSealedReadOnly(previousVerified)) {
      if (prevDb == null || !prevDb.hasManagedSourcesTable()
        || !prevDb.catalog().entries().isEmpty() || !prevDb.catalog().configs().isEmpty()
        || !prevDb.matchesMetadataCatalog(newMeta)) {
        LOGGER.debug("Reuse rejected: prevDb={} managed={} metaMatch={}",
          prevDb != null, prevDb != null && prevDb.hasManagedSourcesTable(),
          prevDb != null && prevDb.matchesMetadataCatalog(newMeta));
        return false;
      }
      prevIdentity = prevDb.storedIdentity().orElse(null);
      prevDigests = prevDb.allManagedSourceDigests();
    } catch (IOException | RuntimeException failure) {
      LOGGER.debug("Cannot inspect previous verified snapshot for reuse", failure);
      return false;
    }

    var currentUris = new HashMap<URI, byte[]>(files.size());
    for (var source : files) {
      var uri = workspaceInput == null
        ? Absolute.uri(source.file().toURI())
        : workspaceInput.resolve(workspaceInput.root(), source.file().toPath()).toUri();
      byte[] digest = currentBslDigests.get(uri);
      if (digest == null) {
        return false;
      }
      currentUris.put(uri, digest);
    }

    var toAdd = new java.util.LinkedHashMap<URI, String>();
    var toModify = new java.util.LinkedHashMap<URI, String>();
    var toDelete = new java.util.LinkedHashSet<URI>();
    for (var entry : currentUris.entrySet()) {
      byte[] prev = prevDigests.get(entry.getKey());
      if (prev == null) {
        toAdd.put(entry.getKey(), HexFormat.of().formatHex(entry.getValue()));
      } else if (!Arrays.equals(prev, entry.getValue())) {
        toModify.put(entry.getKey(), HexFormat.of().formatHex(entry.getValue()));
      }
    }
    for (var uri : prevDigests.keySet()) {
      if (!currentUris.containsKey(uri)) {
        toDelete.add(uri);
      }
    }
    if (toAdd.size() + toModify.size() + toDelete.size() > 256) {
      return false;
    }

    var progress = buildProgress;
    if (progress != null) {
      progress.setStage("delta");
    }
    boolean useInPlace = workspaceInput != null && ManagedSnapshotDelta.isDigest(prevIdentity)
      && previousVerified.getParent() != null
      && ManagedSnapshotDelta.snapshotDirectory(prevIdentity).equals(previousVerified.getParent().getFileName().toString());
    ReferenceDatabase database;
    if (useInPlace) {
      cache.close();
      referenceDatabase = null;
      cache.deleteUnsealedSnapshot(identity);
      database = cache.openForInPlaceDelta(workspaceUri, Objects.requireNonNull(prevIdentity), identity);
      if (database == null || !database.restore(prevIdentity)) {
        cache.close();
        var fresh = cache.open(workspaceUri, identity);
        referenceDatabase = fresh;
        fresh.beginBuild();
        if (managedSnapshot) {
          fresh.enableManagedSources();
        }
        return false;
      }
      referenceDatabase = database;
    } else {
      database = cache.seedFromVerified(workspaceUri, identity, previousVerified);
      referenceDatabase = database;
    }
    boolean applied = false;
    try {
      var beforeInterfaces = new HashMap<URI, String>();
      var neighbors = new java.util.LinkedHashMap<URI, String>();
      for (var uri : toModify.keySet()) {
        var iface = database.externalInterfaceFingerprint(uri);
        if (iface.isEmpty()) {
          return false;
        }
        beforeInterfaces.put(uri, iface.get());
      }
      for (var uri : toDelete) {
        for (var neighbor : database.diagnosticNeighbors(uri)) {
          if (toDelete.contains(neighbor) || toModify.containsKey(neighbor) || neighbors.containsKey(neighbor)) {
            continue;
          }
          if (neighbors.size() + toModify.size() + toAdd.size() >= 256 || !Path.of(neighbor).startsWith(root)) {
            return false;
          }
          var nf = database.managedSourceDigest(neighbor).map(HexFormat.of()::formatHex);
          if (nf.isEmpty()) {
            return false;
          }
          neighbors.put(neighbor, nf.get());
        }
      }

      for (var entry : database.documents()) {
        var doc = new SnapshotDocument(entry.uri(), entry.module(), entry.digest());
        documentEntries.put(entry.uri(), doc);
        addMdoRef(entry.uri(), entry.mdo(), entry.module(), doc);
      }
      if (useInPlace) {
        database.beginAtomicDelta(Objects.requireNonNull(prevIdentity));
      } else {
        database.beginDelta();
      }
      for (var uri : toDelete) {
        database.removeBuildDocument(uri);
        removeDocumentMdoRefByUri(uri);
        documentEntries.remove(uri);
        newSnapshotBindings.remove(uri);
      }
      int readCount = 0;
      for (var entry : toModify.entrySet()) {
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), false)) {
          return false;
        }
        readCount++;
      }
      for (var entry : toAdd.entrySet()) {
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), true)) {
          LOGGER.debug("Delta rejected: rebuildManagedDocument(add) failed for {}", entry.getKey());
          return false;
        }
        readCount++;
      }
      for (var entry : neighbors.entrySet()) {
        if (toDelete.contains(entry.getKey()) || toModify.containsKey(entry.getKey())) {
          continue;
        }
        if (!rebuildManagedDocument(database, entry.getKey(), entry.getValue(), false)) {
          return false;
        }
        readCount++;
      }
      if (!useInPlace) {
        database.finishBuildWrites();
      }
      for (var entry : beforeInterfaces.entrySet()) {
        var after = database.externalInterfaceFingerprint(entry.getKey());
        if (after.isEmpty() || !entry.getValue().equals(after.get())) {
          return false;
        }
      }
      for (var uri : toAdd.keySet()) {
        if (database.hasExternalExports(uri)) {
          return false;
        }
      }
      if (progress != null) {
        progress.setStage("finalize");
      }
      if (useInPlace) {
        if (!openedDocuments.isEmpty()
          || !verifyExternalDeltaInputs(Objects.requireNonNull(workspaceInput), toDelete, toModify, toAdd, neighbors)) {
          return false;
        }
        var committed = cache.commitInPlaceDelta(workspaceUri, identity, documentEntries.keySet(), files.size());
        if (committed == null) {
          return false;
        }
        referenceDatabase = committed;
        var restoredMeta = snapshotMetadata;
        if (restoredMeta != null) {
          restoredMeta.rebind(committed);
        }
      } else {
        if (!openedDocuments.isEmpty()
          || !identity.equals(cache.identity(root, configurationRoot, languageServerConfiguration))
          || !database.publish(identity, documentEntries.keySet(), files.size(), null)) {
          return false;
        }
        database.finishBuild();
      }
      managedDeltaFiles = readCount;
      populatedSources = files.size();
      buildIdentity = null;
      buildBslDigests = null;
      applied = true;
      LOGGER.info("Reused previous snapshot for {} (added={}, modified={}, deleted={}, read={})",
        root, toAdd.size(), toModify.size(), toDelete.size(), readCount);
      return true;
    } catch (IOException | RuntimeException failure) {
      LOGGER.debug("Snapshot reuse fell back to full build", failure);
      return false;
    } finally {
      if (!applied) {
        documentEntries.clear();
        mdoRefs.clear();
        documentsByMDORef.clear();
        newSnapshotBindings.clear();
        if (useInPlace) {
          cache.rollbackInPlaceDelta();
          var fresh = cache.open(workspaceUri, identity);
          referenceDatabase = fresh;
          fresh.beginBuild();
          if (managedSnapshot) {
            fresh.enableManagedSources();
          }
        } else {
          database.finishBuild();
          database.beginBuild();
          if (managedSnapshot) {
            database.enableManagedSources();
          }
        }
      }
    }
  }

  @Autowired
  private ObjectProvider<com.github._1c_syntax.bsl.languageserver.types.registry.ConfigurationModuleMembersProvider> configurationMembers;
  @Autowired
  private ObjectProvider<com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptModuleMembersProvider> scriptMembers;

  @Autowired
  private ObjectProvider<com.github._1c_syntax.bsl.languageserver.references.ReferenceIndexFiller> snapshotFiller;

  public void registerSnapshotModuleMembers(String mdoRef) {
    var group = documentsByMDORef.get(mdoRef);
    if (group == null) {
      return;
    }
    var entries = new EnumMap<ModuleType, Supplier<DocumentContext>>(ModuleType.class);
    synchronized (group) {
      entries.putAll(group);
    }
    entries.forEach((type, entry) -> {
      if (entry instanceof SnapshotDocument snapshot && snapshot.isDeferred()) {
        configurationMembers.getObject().registerSnapshot(snapshot.uri, type, this, snapshot);
      }
    });
  }

  DocumentContext detachedDocument(URI uri) {
    return documentContextProvider.getObject(uri, this);
  }

  @RequiredArgsConstructor
  private final class SnapshotDocument implements Supplier<DocumentContext> {
    private final URI uri;
    private final ModuleType type;
    private final byte[] digest;
    private volatile @Nullable DocumentContext instance;

    boolean isDeferred() {
      var document = instance;
      return document == null || document.isSnapshotDeferred();
    }

    @Override
    public DocumentContext get() {
      var document = instance;
      return document == null ? materialize() : document;
    }

    private synchronized DocumentContext materialize() {
      if (instance == null) {
        try (var ignored = WorkspaceContextHolder.forUri(workspaceUri)) {
          var document = documentContextProvider.getObject(uri, ServerContext.this);
          document.restoreSnapshot(digest);
          instance = document;
        }
      }
      return instance;
    }
  }

  void releaseDetachedDocument(DocumentContext document) {
    document.clearSecondaryData();
    // CFG and flow indexes also own parse nodes. Evict their URI buckets without changing editor state.
    eventPublisher.publishEvent(new ServerContextDocumentClearedEvent(this, document));
  }

  public void populateContext(Collection<File> files) {
    populateFiles(files, Function.identity(), ignored -> 0, null);
  }

  private static final int COLD_MAX_CONCURRENT_WORKERS = 6;
  private static final int COLD_DESKTOP_MAX_WORKERS = 12;
  private static final int COLD_SOURCE_BUDGET_KIB = 3072;
  private static final int COLD_EXCLUSIVE_FILE_THRESHOLD_KIB = 2048;
  private static final int COLD_WARMUP_FILE_THRESHOLD_KIB = 512;
  private static final int COLD_MAX_SHARED_FILE_PERMITS_KIB = 1024;
  private static final int COLD_WRITE_BUDGET_KIB = 3072;
  private static final int COLD_MAX_WRITE_PERMITS_KIB = 1536;

  private record ColdPopulationBudget(Semaphore syntax, Semaphore writes, int sourceBudgetKiB,
                                      long exclusiveBytes, int maxWorkers) {
    ColdPopulationBudget() {
      this(computeScale());
    }

    private ColdPopulationBudget(int scale) {
      this(
        new Semaphore(COLD_SOURCE_BUDGET_KIB * scale, true),
        new Semaphore(COLD_WRITE_BUDGET_KIB * scale, true),
        COLD_SOURCE_BUDGET_KIB * scale,
        (long) COLD_EXCLUSIVE_FILE_THRESHOLD_KIB * scale * 1024L,
        scale > 1 ? COLD_DESKTOP_MAX_WORKERS : COLD_MAX_CONCURRENT_WORKERS
      );
    }

    private static int computeScale() {
      long maxHeapMiB = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
      if (maxHeapMiB >= 5120L) {
        return 2;
      }
      return 1;
    }
  }

  private static int permitsFor(long bytes, int limit) {
    return (int) Math.min(limit, 1 + Math.max(0, bytes - 1) / 1024);
  }

  private <T> void populateFiles(Collection<T> files, Function<T, File> file, ToLongFunction<T> bytes,
                                 @Nullable Set<URI> discovered) {
    // Деревья символов опираются на типы конфигурации и запоминают посчитанное, поэтому
    // документы разбираются только после того, как типы зарегистрированы.
    awaitPreparationShowingProgress();
    // Документы, заведённые во время подготовки, перепривязываются до разбора остальных, даже
    // если подготовка до них ещё не добралась.
    refreshDocumentsCreatedWhilePreparing();

    var workDoneProgressReporter = workDoneProgressHelper.createProgress(
      files.size(),
      getMessage("populateFilesPostfix")
    );
    workDoneProgressReporter.beginProgress(getMessage("populatePopulatingContext"));

    LOGGER.debug("Populating context...");
    var startedAt = System.nanoTime();

    // Конфигурацию спрашивает каждый создаваемый документ — из неё берётся его mdoRef, — и
    // спрашивает под блокировкой своих вычислений. Лениво из задачи заполнения её читать
    // нельзя: чтение идёт в другом ForkJoinPool, и ждущий его воркер пула заполнения
    // подхватывает чужие задачи заполнения. Те встают на блокировках документов, держатели
    // которых ждут эту же конфигурацию, — и ожидание замыкается.
    getConfiguration();

    var failure = new AtomicReference<Throwable>();
    var budget = discovered == null ? null : new ColdPopulationBudget();
    var workspaceInput = WorkspaceInput.forWorkspace(workspaceUri);
    var progress = buildProgress;
    if (progress != null) {
      progress.beginCounted("populate", files.size());
    }
    Runnable populateWork;
    if (discovered == null) {
      populateWork = () -> files.parallelStream().forEach(input -> {
        if (failure.get() != null) {
          return;
        }
        try {
          workDoneProgressReporter.tick();
          var source = file.apply(input);
          var uri = workspaceInput == null ? Absolute.uri(source.toURI())
            : workspaceInput.read(source.toPath(), () -> source.toPath().toAbsolutePath().normalize().toUri());
          populateDocument(uri, null, 0, failure);
          if (progress != null) {
            progress.increment();
          }
        } catch (InterruptedException interrupted) {
          failure.compareAndSet(null, interrupted);
          Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | Error error) {
          failure.compareAndSet(null, error);
        }
      });
    } else {
      // Warmup + interleaved LPT order:
      // 1. First ~160 files in 512 KiB..1 MiB warm Eden smoothly to ~1.9 GiB without Old Gen spikes.
      // 2. Remaining 512 KiB..2 MiB and >= 2 MiB giant modules are interleaved with small (< 512 KiB)
      //    non-humongous buffers (~30 files between giants) so G1 reclaims each giant's promoted AST
      //    before the next giant starts.
      // 3. Remaining < 512 KiB files finish descending to eliminate tail stragglers.
      long exclusiveBytes = budget.exclusiveBytes();
      long warmupBytes = (long) COLD_WARMUP_FILE_THRESHOLD_KIB * 1024;
      var giants = new ArrayList<T>();
      var largeMedium = new ArrayList<T>();
      var warmup = new ArrayList<T>();
      var small = new ArrayList<T>();
      for (var item : files) {
        long size = bytes.applyAsLong(item);
        if (size >= exclusiveBytes) {
          giants.add(item);
        } else if (size >= 1024L * 1024) {
          largeMedium.add(item);
        } else if (size >= warmupBytes) {
          warmup.add(item);
        } else {
          small.add(item);
        }
      }
      var bySizeDesc = java.util.Comparator.comparingLong(bytes).reversed();
      giants.sort(bySizeDesc);
      largeMedium.sort(bySizeDesc);
      warmup.sort(bySizeDesc);
      small.sort(bySizeDesc);
      var ordered = new ArrayList<T>(files.size());
      int initialWarmup = Math.min(warmup.size(), 160);
      for (int i = 0; i < initialWarmup; i++) {
        ordered.add(warmup.get(i));
      }
      int smallIndex = 0;
      for (var giant : giants) {
        ordered.add(giant);
        int gapEnd = Math.min(small.size(), smallIndex + 30);
        while (smallIndex < gapEnd) {
          ordered.add(small.get(smallIndex++));
        }
      }
      ordered.addAll(largeMedium);
      for (int i = initialWarmup; i < warmup.size(); i++) {
        ordered.add(warmup.get(i));
      }
      while (smallIndex < small.size()) {
        ordered.add(small.get(smallIndex++));
      }
      var cursor = new java.util.concurrent.atomic.AtomicInteger();
      int workerCount = Math.min(ordered.size(),
        Math.max(1, Math.min(budget.maxWorkers(), Runtime.getRuntime().availableProcessors())));
      populateWork = () -> java.util.stream.IntStream.range(0, workerCount).parallel().forEach(worker -> {
        while (failure.get() == null) {
          int index = cursor.getAndIncrement();
          if (index >= ordered.size()) {
            return;
          }
          var input = ordered.get(index);
          try {
            workDoneProgressReporter.tick();
            var source = file.apply(input);
            var uri = workspaceInput == null ? Absolute.uri(source.toURI())
              : workspaceInput.resolve(workspaceInput.root(), source.toPath()).toUri();
            discovered.add(uri);
            long sourceBytes = bytes.applyAsLong(input);
            int permits = sourceBytes >= exclusiveBytes
              ? budget.sourceBudgetKiB()
              : permitsFor(sourceBytes, COLD_MAX_SHARED_FILE_PERMITS_KIB);
            populateDocument(uri, budget, permits, failure);
            if (progress != null) {
              progress.increment();
            }
          } catch (InterruptedException interrupted) {
            failure.compareAndSet(null, interrupted);
            Thread.currentThread().interrupt();
            return;
          } catch (RuntimeException | Error error) {
            // Let in-flight files leave their document locks before the caller aborts the build.
            failure.compareAndSet(null, error);
            return;
          }
        }
      });
    }
    var task = populateContextExecutor.submit(populateWork);
    try {
      task.get();
    } catch (ExecutionException e) {
      throw new IllegalStateException("Error populating context", e);
    } catch (InterruptedException e) {
      failure.compareAndSet(null, e);
      try {
        Uninterruptibles.getUninterruptibly(task);
      } catch (ExecutionException completionFailure) {
        e.addSuppressed(completionFailure);
      } finally {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("Interrupted while populating context", e);
    }
    if (failure.get() != null) {
      throw new IllegalStateException("Error populating context", failure.get());
    }

    workDoneProgressReporter.endProgress(getMessage("populateContextPopulated"));
    LOGGER.info("Context of {} populated with {} files in {} ms",
      configurationRoot, files.size(), millisSince(startedAt));
  }

  private void populateDocument(URI uri, @Nullable ColdPopulationBudget budget, int permits,
                                AtomicReference<Throwable> failure)
    throws InterruptedException {
    if (budget != null) {
      budget.syntax().acquire(permits);
    }
    try {
      if (failure.get() != null) {
        return;
      }
      var lock = getDocumentLock(uri).writeLock();
      lock.lock();
      try {
        var database = referenceDatabase;
        var document = documents.get(uri);
        if (document != null) {
          if (database == null || database.contains(uri)) {
            return;
          }
          if (getDocumentState(document) == DocumentState.WITH_CONTENT) {
            snapshotFiller.getObject().fill(document);
            return;
          }
        } else {
          document = createDocumentContext(uri);
        }
        if (database != null && database.isBuilding() && !isDocumentOpened(document)) {
          var current = document;
          var prepared = snapshotFiller.getObject().prepareAfterRebuild(current, () -> rebuildAndRelease(current));
          if (prepared != null) {
            if (budget == null) {
              database.replace(prepared);
            } else {
              // Keep the original permit until the detached values have a place at the writer.
              // Exclusive >= 2 MiB modules also hold syntax until their write finishes so two giant
              // payloads never overlap in memory.
              int writePermits = permitsFor(prepared.payloadBytes(), COLD_MAX_WRITE_PERMITS_KIB);
              budget.writes().acquire(writePermits);
              boolean exclusive = permits >= budget.sourceBudgetKiB();
              if (!exclusive) {
                budget.syntax().release(permits);
                permits = 0;
              }
              try {
                database.replace(prepared);
              } finally {
                budget.writes().release(writePermits);
              }
            }
          }
        } else {
          rebuildAndRelease(document);
        }
      } finally {
        lock.unlock();
      }
    } finally {
      if (budget != null && permits != 0) {
        budget.syntax().release(permits);
      }
    }
  }

  private void rebuildAndRelease(DocumentContext document) {
    rebuildDocument(document);
    document.freezeComputedData();
    tryClearDocument(document);
  }

  public Map<URI, DocumentContext> getDocuments() {
    return documents;
  }

  public List<URI> getDocumentUris() {
    return List.copyOf(documentEntries.keySet());
  }

  /** The caller holds the document lock. A restored entry can be checked without constructing a document. */
  public boolean matchesDiagnosticFingerprint(URI uri, byte[] fingerprint) {
    var entry = documentEntries.get(uri);
    if (entry instanceof SnapshotDocument snapshot && snapshot.instance == null) {
      return Arrays.equals(snapshot.digest, fingerprint);
    }
    return entry != null && entry.get().matchesFingerprint(fingerprint);
  }

  /** The caller holds the document lock. */
  public int diagnosticVersion(URI uri) {
    var entry = documentEntries.get(uri);
    if (entry == null) {
      return 0;
    }
    var document = entry instanceof SnapshotDocument snapshot ? snapshot.instance : entry.get();
    return document != null && isDocumentOpened(document) ? document.getVersion() : 0;
  }

  public Optional<DocumentContext> getDocument(String mdoRef, ModuleType moduleType) {
    var documentsGroup = documentsByMDORef.get(mdoRef);
    if (documentsGroup != null) {
      return Optional.ofNullable(documentsGroup.get(moduleType)).map(Supplier::get);
    }
    return Optional.empty();
  }

  /**
   * Получить документ по URI.
   * <p>
   * URI должен быть уже нормализован (например, получен из DocumentContext или через Absolute.uri).
   *
   * @param uri нормализованный URI документа
   * @return Контекст документа или {@code null}, если документ не найден
   */
  @Nullable
  public DocumentContext getDocument(URI uri) {
    var lock = getDocumentLock(uri);
    lock.readLock().lock();
    try {
      return documents.get(uri);
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Получить документ по URI без захвата блокировки.
   * <p>
   * Этот метод предоставляет прямой доступ к хранилищу документов без синхронизации.
   * Используйте его только в случаях, когда:
   * <ul>
   *   <li>блокировка уже захвачена вызывающим кодом;</li>
   *   <li>операция только на чтение и допускается eventual consistency;</li>
   *   <li>критична производительность и накладные расходы на блокировку недопустимы.</li>
   * </ul>
   * <p>
   * <b>Внимание:</b> использование этого метода без внешней синхронизации может привести
   * к состояниям гонки, если другой поток одновременно модифицирует документ или коллекцию.
   *
   * @param uri нормализованный URI документа
   * @return Контекст документа или {@code null}, если документ не найден
   * @see #getDocument(URI) безопасная версия с захватом блокировки
   * @see #getDocumentLock(URI) получение блокировки для внешней синхронизации
   */
  @Nullable
  public DocumentContext getDocumentNoLock(URI uri) {
    return documents.get(uri);
  }

  /**
   * Получить документ по URI с нормализацией.
   * <p>
   * Используется для внешних вызовов (CLI, Service), где URI может быть не нормализован.
   *
   * @param uri URI документа (будет нормализован)
   * @return Контекст документа или {@code null}, если документ не найден
   */
  @Nullable
  public DocumentContext getDocumentUnsafe(URI uri) {
    return getDocument(Absolute.uri(uri));
  }


  /**
   * Получить документ по строковому URI с нормализацией.
   * <p>
   * Используется для внешних вызовов (CLI, Service), где URI может быть не нормализован.
   *
   * @param uri строковый URI документа
   * @return Контекст документа или {@code null}, если документ не найден
   */
  @Nullable
  public DocumentContext getDocumentUnsafe(String uri) {
    return getDocument(Absolute.uri(uri));
  }

  public Map<ModuleType, DocumentContext> getDocuments(String mdoRef) {
    var group = documentsByMDORef.get(mdoRef);
    return group == null ? Collections.emptyMap() : Maps.transformValues(group, Supplier::get);
  }

  /**
   * Добавить документ в контекст.
   * <p>
   * URI должен быть уже нормализован.
   *
   * @param uri нормализованный URI документа
   * @return Контекст документа
   */
  public DocumentContext addDocument(URI uri) {
    prepareDocumentServices(uri);
    var lock = getDocumentLock(uri);
    lock.writeLock().lock();
    try {
      var documentContext = documents.get(uri);
      if (documentContext == null) {
        documentContext = createDocumentContext(uri);
      }
      return documentContext;
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Удалить документ из контекста.
   * <p>
   * URI должен быть уже нормализован.
   *
   * @param uri нормализованный URI документа
   */
  public void removeDocument(URI uri) {
    if (!clearing) {
      var documentContext = documents.get(uri);
      if (documentContext == null) {
        return;
      }
      if (openedDocuments.contains(documentContext)) {
        throw new IllegalStateException("Document %s is opened".formatted(uri));
      }
      states.remove(documentContext);
    }

    removeDocumentMdoRefByUri(uri);
    newSnapshotBindings.remove(uri);
    if (DocumentContext.computeFileType(uri) == FileType.OS) {
      snapshotScriptsByName.remove(snapshotScriptKey(uri), uri);
      synchronized (snapshotScriptTypes) {
        snapshotScriptTypes.remove(uri);
      }
    }
    if (documentEntries.remove(uri) instanceof SnapshotDocument snapshot && snapshot.instance != null) {
      snapshot.instance.releaseRestoredContent();
    }
    documentLocks.remove(uri);
  }

  /**
   * Удалить все документы из контекста.
   * <p>
   * Каждый документ удаляется через {@link #removeDocument(URI)} — это даёт
   * {@code ServerContextDocumentRemovedEvent} через AOP-аспект, на который
   * подписаны downstream-индексы ({@link com.github._1c_syntax.bsl.languageserver.references.ReferenceIndex},
   * {@link com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptLibraryIndex}
   * и прочие singleton'ы со state, индексирующим документы).
   * <p>
   * Open-документы сначала «закрываются» сбросом {@code openedDocuments}, чтобы
   * {@link #removeDocument(URI)} не падал на guard'е «document is opened».
   * После — финальная очистка карт, не привязанных к конкретному URI
   * ({@code configurationMetadata}).
   * <p>
   * На всё время очистки {@link #isClearing()} отвечает {@code true}.
   */
  public synchronized void clear() {
    clearing = true;
    try {
      openedDocuments.clear();
      for (var uri : new ArrayList<>(documents.keySet())) {
        removeDocument(uri);
      }
      // safety net: если какие-то карты не очистились через removeDocument'ы
      // (например, документ был оторван от mdoRef'а), убираем что осталось.
      documentEntries.clear();
      states.clear();
      documentsByMDORef.clear();
      mdoRefs.clear();
      documentLocks.clear();
      commonModuleNameFilter = CommonModuleNameFilter.ALLOW_ALL;
      commonModuleCache.invalidateAll();
      configurationMetadata.clear();
      snapshotCommonAttributes.clear();
      snapshotSubsystems.clear();
      newSnapshotBindings.clear();
      snapshotScriptsByName.clear();
      synchronized (snapshotScriptTypes) {
        snapshotScriptTypes.clear();
      }
      metadataSource.clear();
      roleNewObjectPermissions.clear();
      mergedRoleNewObjectPermissions.clear();
      referenceDatabase = null;
      populatedSources = -1;
      populatedRoot = null;
      buildIdentity = null;
      synchronized (servicesLock) {
        servicesReady = false;
        snapshotGlobals.clear();
        catalogRestored = false;
        emptyMetadataSnapshot = false;
        snapshotMetadata = null;
      }
      if (referenceCache != null) {
        referenceCache.close();
      }
    } finally {
      clearing = false;
    }
  }

  /**
   * Очищается ли контекст целиком.
   * <p>
   * Пока идёт {@link #clear()}, документы удаляются по одному и о каждом публикуется событие
   * удаления, но к концу не останется ни одного. Подписчик, которому дорого удалять данные
   * по документу, может по такому событию снести свои данные по контексту разом.
   *
   * @return {@code true}, пока идёт {@link #clear()}.
   */
  public boolean isClearing() {
    return clearing;
  }

  /**
   * Получить блокировку для выполнения операций над документом по URI.
   * <p>
   * Может использоваться для операций, требующих долгосрочной установки блокировки на изменение объекта.
   *
   * @param uri URI документа
   * @return блокировка, связанная с URI документа.
   */
  public ReadWriteLock getDocumentLock(URI uri) {
    return documentLocks.computeIfAbsent(uri, k -> new ReentrantReadWriteLock());
  }

  /**
   * Помечает документ как открытый и перестраивает его содержимое
   * <p>
   * Документы, помеченные как открытые, не будут удаляться из контекста сервера при вызове {@link #removeDocument(URI)},
   * а так же не будут очищаться при вызове {@link #tryClearDocument(DocumentContext)}.
   * <p>
   * Если вспомогательные данные документа был в "замороженном" состоянии, то перед перестроением документа
   * они будут разморожены.
   *
   * @param documentContext документ, который необходимо открыть.
   * @param content         новое содержимое документа.
   * @param version         версия документа.
   */
  public void openDocument(DocumentContext documentContext, String content, Integer version) {
    openedDocuments.add(documentContext);
    documentContext.unfreezeComputedData();
    rebuildDocument(documentContext, content, version);
  }

  /** Attach an editor buffer with the exact text already indexed in SQLite. */
  public boolean tryOpenSnapshotBuffer(DocumentContext document, String content, int version) {
    if (!catalogRestored || !document.attachSnapshotBuffer(content, version)) {
      return false;
    }
    openedDocuments.add(document);
    return true;
  }

  /**
   * Проверяет, открыт ли документ в редакторе.
   * <p>
   * Открытые документы управляются клиентом через события textDocument/didOpen,
   * textDocument/didChange и textDocument/didClose. Для таких документов содержимое
   * хранится в памяти сервера и может отличаться от содержимого файла на диске.
   * <p>
   * Открытые документы не будут удалены при вызове {@link #removeDocument(URI)}
   * и не будут очищены при вызове {@link #tryClearDocument(DocumentContext)}.
   *
   * @param documentContext документ для проверки
   * @return {@code true}, если документ открыт в редакторе, {@code false} в противном случае
   */
  public boolean isDocumentOpened(DocumentContext documentContext) {
    return openedDocuments.contains(documentContext);
  }

  /**
   * Возвращает иммутабельный снимок открытых документов workspace
   * (т.е. тех, для которых клиент прислал {@code textDocument/didOpen}
   * и не прислал {@code textDocument/didClose}).
   */
  public Set<DocumentContext> getOpenedDocuments() {
    return Set.copyOf(openedDocuments);
  }

  /**
   * Состояние документа в контексте.
   * <p>
   * Ответ действителен ровно до ближайшей операции над документом; чтобы он не устарел
   * посреди работы, спрашивать состояние и читать вторичные данные надо под одной
   * блокировкой (см. {@link #getDocumentLock(URI)}).
   *
   * @param documentContext документ.
   * @return состояние документа; {@link DocumentState#WITHOUT_CONTENT} для документа, о котором
   *     контексту ещё ничего не известно.
   */
  public DocumentState getDocumentState(DocumentContext documentContext) {
    return states.getOrDefault(documentContext, DocumentState.WITHOUT_CONTENT);
  }

  /**
   * Перестроить документ. В качестве содержимого будут использоваться данные,
   * прочитанные из файла, с которым связан документ.
   * <p>
   * Если файл прочитать не удалось, состояние документа не меняется: документ без текста
   * остаётся {@link DocumentState#WITHOUT_CONTENT}, и следующий вызов прочитает файл снова.
   *
   * @param documentContext документ, который необходимо перестроить.
   */
  public void rebuildDocument(DocumentContext documentContext) {
    if (isDocumentOpened(documentContext) || states.get(documentContext) == DocumentState.WITH_CONTENT) {
      return;
    }

    if (documentContext.rebuildFromFileSystem()) {
      states.put(documentContext, DocumentState.WITH_CONTENT);
    }
  }

  /**
   * Перестроить документ, используя новое содержимое.
   *
   * @param documentContext документ, который необходимо перестроить.
   * @param content         новое содержимое документа.
   * @param version         версия документа.
   */
  public void rebuildDocument(DocumentContext documentContext, String content, Integer version) {
    documentContext.rebuild(content, version);
    states.put(documentContext, DocumentState.WITH_CONTENT);
  }

  /**
   * Попытаться очистить документ, если он не открыт.
   *
   * @param documentContext документ, который необходимо попытаться закрыть.
   * @return {@code true}, если вторичные данные документа были реально освобождены;
   *         {@code false}, если документ открыт или сохраняет данные подтверждённого снимка.
   */
  public boolean tryClearDocument(DocumentContext documentContext) {
    if (openedDocuments.contains(documentContext) || documentContext.retainsSnapshotContent()) {
      return false;
    }

    states.remove(documentContext);
    if (referenceDatabase != null) {
      documentContext.freezeComputedData();
    }
    documentContext.clearSecondaryData();
    return true;
  }


  /**
   * Закрыть документ и очистить его содержимое.
   *
   * @param documentContext документ, который необходимо закрыть.
   */
  public void closeDocument(DocumentContext documentContext) {
    var lock = getDocumentLock(documentContext.getUri()).writeLock();
    lock.lock();
    try {
      boolean unchangedBuffer = referenceDatabase != null && documentContext.closeUnchangedSnapshotBuffer();
      if (!unchangedBuffer && referenceDatabase != null && documentContext.isSnapshotDeferred()) {
        lock.unlock();
        try {
          prepareDocumentServices(documentContext.getUri());
        } finally {
          lock.lock();
        }
      }
      openedDocuments.remove(documentContext);
      states.remove(documentContext);
      if (unchangedBuffer) {
        return;
      }
      if (referenceDatabase != null) {
        if (!documentContext.rebuildFromFileSystem()) {
          documentContext.clearSecondaryData();
          removeDocument(documentContext.getUri());
          return;
        }
        documentContext.freezeComputedData();
      }
      documentContext.clearSecondaryData();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Метаданные конфигурации рабочей области; читаются при первом обращении.
   * <p>
   * Пока рабочая область готовится в фоне ({@code beginPreparation()}), а метаданные ещё не
   * прочитаны, отвечает пустой конфигурацией, не дожидаясь чтения.
   *
   * @return метаданные конфигурации; пустые, если конфигурации нет или она ещё читается.
   */
  public Solution getConfiguration() {
    if (!configurationMetadata.isPresent() && isPreparing()) {
      // На большой конфигурации чтение занимает десятки секунд. До его конца рабочая область
      // выглядит как каталог без конфигурации, а документы, заведённые за это время,
      // по окончании подготовки привязываются к ней заново.
      return Solution.EMPTY;
    }
    return configurationMetadata.getOrCompute();
  }

  /**
   * Метаданные конфигурации рабочей области, дождавшись их чтения. В отличие от
   * {@link #getConfiguration()}, пустой конфигурацией, пока рабочая область готовится, не
   * отвечает: метаданные читаются здесь же или дожидаются чтения, начатого раньше.
   *
   * @return метаданные конфигурации; пустые, если конфигурации нет.
   */
  public Solution awaitConfiguration() {
    return configurationMetadata.getOrCompute();
  }

  public Optional<URI> configurationMetadataSource() {
    return configurationMetadataReader().map(ConfigurationMetadataSource::uri);
  }

  private Optional<ConfigurationMetadataSource> configurationMetadataReader() {
    var restored = snapshotMetadata;
    return restored == null ? metadataSource.getOrCompute() : restored.source();
  }

  public Configuration configurationSettings() {
    var restored = snapshotMetadata;
    if (restored != null && restored.source().isPresent() && !configurationMetadata.isPresent()) {
      return restored.settings().orElseThrow(() -> metadataUnavailable("configuration settings"));
    }
    return getConfiguration().getMergedConfiguration();
  }

  public <T extends MD> List<T> metadataObjects(MDOType kind, Class<T> type) {
    var restored = snapshotMetadata;
    if (restored != null && restored.source().isPresent() && !configurationMetadata.isPresent()) {
      return restored.objects(kind, type).orElseThrow(() -> metadataUnavailable(kind.name()));
    }
    return getConfiguration().getChildren().stream()
      .filter(object -> object.getMdoType() == kind && type.isInstance(object))
      .map(type::cast).toList();
  }

  public List<CommonAttribute> commonAttributes() {
    return hasSnapshotMetadataSource() && !configurationMetadata.isPresent()
      ? snapshotCommonAttributes.getOrCompute() : getConfiguration().getCommonAttributes();
  }

  public List<Subsystem> includedSubsystems(MD object) {
    if (hasSnapshotMetadataSource() && !configurationMetadata.isPresent()) {
      return snapshotSubsystems.getOrCompute().stream()
        .flatMap(subsystem -> subsystem.included(object.getMdoReference(), true).stream()).toList();
    }
    return getConfiguration().includedSubsystems(object, true);
  }

  public Set<ModuleType> documentModuleTypes(String mdoRef) {
    if (hasSnapshotMetadataSource() && !configurationMetadata.isPresent()) {
      var group = documentsByMDORef.get(mdoRef);
      if (group == null) {
        return Set.of();
      }
      synchronized (group) {
        return Set.copyOf(group.keySet());
      }
    }
    return getConfiguration().mdoModuleTypes(mdoRef).keySet();
  }

  public boolean hasMetadataConfiguration() {
    if (emptyMetadataSnapshot) {
      return false;
    }
    return snapshotMetadata != null || getConfiguration().getConfigurationSource() != ConfigurationSource.EMPTY;
  }

  public boolean containsMetadata(MdoReference reference) {
    var restored = snapshotMetadata;
    if (restored != null && !configurationMetadata.isPresent()) {
      var contains = restored.contains(reference).orElse(null);
      if (contains != null) {
        return contains;
      }
      if (restored.source().isPresent()) {
        throw metadataUnavailable(reference.getMdoRef());
      }
    }
    return getConfiguration().findChild(reference).isPresent();
  }

  public Optional<MD> findMetadata(MdoReference reference) {
    var restored = snapshotMetadata;
    if (restored != null && !configurationMetadata.isPresent()) {
      var result = restored.find(reference).orElse(null);
      if (result != null) {
        return result.value();
      }
      if (restored.source().isPresent()) {
        throw metadataUnavailable(reference.getMdoRef());
      }
    }
    return getConfiguration().findChild(reference);
  }

  Optional<String> snapshotMdoRef(URI uri) {
    return catalogRestored && documentEntries.get(uri) instanceof SnapshotDocument
      ? Optional.ofNullable(mdoRefs.get(uri))
      : Optional.empty();
  }

  Optional<ModuleType> snapshotModuleType(URI uri) {
    if (catalogRestored && documentEntries.get(uri) instanceof SnapshotDocument document) {
      return Optional.of(document.type);
    }
    return newSnapshotBinding(uri).map(SnapshotMetadata.Binding::module);
  }

  public Optional<MD> findDocumentMetadata(URI uri) {
    var restored = snapshotMetadata;
    if (restored != null && !configurationMetadata.isPresent()) {
      var binding = snapshotMdoRef(uri).orElse(null);
      if (uri.toString().equals(binding)) {
        return Optional.empty();
      }
      var object = Optional.ofNullable(binding).flatMap(MdoRefBuilder::parseMetadataReference).flatMap(restored::find);
      if (object.isPresent()) {
        return object.get().value();
      }
      var newBinding = newSnapshotBinding(uri);
      if (newBinding.isPresent()) {
        return Optional.ofNullable(newBinding.get().object());
      }
      if (restored.source().isPresent()) {
        if (binding != null) {
          throw new DocumentContentUnavailableException(uri);
        }
        return Optional.empty();
      }
    }
    return getConfiguration().findChild(uri);
  }

  private Optional<SnapshotMetadata.Binding> newSnapshotBinding(URI uri) {
    var metadata = snapshotMetadata;
    if (!catalogRestored || documentEntries.get(uri) instanceof SnapshotDocument || metadata == null
      || configurationMetadata.isPresent()) {
      return Optional.empty();
    }
    return newSnapshotBindings.computeIfAbsent(uri, metadata::bindNewDocument);
  }

  public boolean roleSetsPermissionsForNewObjects(Role role) {
    var reference = role.getMdoRef();
    return roleNewObjectPermissions.computeIfAbsent(reference, key -> configurationMetadataReader()
      .flatMap(source -> source.read(key, role.getUuid()))
      .filter(Role.class::isInstance)
      .map(Role.class::cast)
      .map(readRole -> readRole.getData().setForNewObjects())
      .orElseGet(() -> mergedRoleNewObjectPermissions.getOrCompute().getOrDefault(key, false)));
  }

  public List<String> rolesSettingPermissionsForNewObjects(Collection<String> excludedNames) {
    var database = referenceDatabase;
    if (database != null && hasSnapshotMetadataSource() && !configurationMetadata.isPresent()) {
      return database.metadataObjects(MDOType.ROLE).stream()
        .filter(entry -> !excludedNames.contains(entry.name().substring(entry.name().indexOf('.') + 1)))
        .flatMap(entry -> MdoRefBuilder.parseMetadataReference(entry.name()).flatMap(this::findMetadata).stream())
        .filter(Role.class::isInstance).map(Role.class::cast)
        .filter(role -> role.getData().setForNewObjects())
        .map(Role::getName).toList();
    }
    return getConfiguration().getRoles().stream()
      .filter(role -> !excludedNames.contains(role.getName()))
      .filter(this::roleSetsPermissionsForNewObjects).map(Role::getName).toList();
  }

  private static IllegalStateException metadataUnavailable(String reference) {
    return new IllegalStateException("Snapshot metadata is not available for " + reference);
  }

  private Map<String, Boolean> readMergedRoleNewObjectPermissions() {
    var flags = new HashMap<String, Boolean>();
    for (var role : loadConfiguration(ConfigurationMetadataSource.DETAILS).getRoles()) {
      flags.put(role.getMdoRef(), role.getData().setForNewObjects());
    }
    return flags;
  }

  /**
   * Язык исходников проекта: для конфигурации с заданным {@code ScriptVariant} — именно он
   * (русский/английский); для проекта без mdclasses-конфы и при нераспознанном варианте —
   * {@link LanguageServerConfiguration#getLanguage()}.
   * <p>
   * Этот язык — преобладающий в коде: на нём пишет пользователь и на нём же платформа
   * заполняет то, что зависит от варианта языка. Не путать с языком интерфейса LS.
   * <p>
   * Расчёт живёт здесь, а не у документа, потому что зависит только от конфигурации
   * рабочей области — его спрашивают и там, где документа нет (регистрация типов).
   * У документа остаётся единственная своя поправка — OS-файл
   * (см. {@link DocumentContext#getScriptVariantLanguage()}).
   *
   * @return язык исходников проекта.
   */
  public Language getScriptVariantLanguage() {
    var restored = snapshotMetadata;
    if (restored != null && restored.source().isPresent() && !configurationMetadata.isPresent()) {
      return restored.scriptLanguage().orElseGet(() -> getLanguageServerConfiguration().getLanguage());
    }
    var mdConfiguration = getConfiguration();
    if (mdConfiguration.getConfigurationSource() == ConfigurationSource.EMPTY) {
      return getLanguageServerConfiguration().getLanguage();
    }
    var scriptVariant = mdConfiguration.getScriptVariant();
    if (scriptVariant == ScriptVariant.UNKNOWN) {
      return getLanguageServerConfiguration().getLanguage();
    }
    return "en".equalsIgnoreCase(scriptVariant.shortName()) ? Language.EN : Language.RU;
  }

  /**
   * Найти общий модуль по имени с мемоизацией (ограниченный кэш {@link #commonModuleCache}).
   * Эквивалентно {@code getConfiguration().findCommonModule(name)}, но без повторного прохода
   * по case-insensitive карте конфигурации на каждый вызов.
   * <p>
   * Ключ кэша — сырой текст идентификатора (намеренно не нормализуется): на попадании это дешёвый
   * lookup без сворачивания регистра — ровно то, ради чего кэш и нужен. {@code toLowerCase} на
   * каждый вызов вернул бы посимвольное сворачивание + аллокацию строки на горячий путь, а
   * экономия (схлопывание редких регистровых вариантов одного имени) — околонулевая. Сам резолв
   * внутри остаётся регистронезависимым.
   *
   * @param name имя общего модуля
   * @return общий модуль или {@link Optional#empty()}, если такого нет
   */
  public Optional<CommonModule> findCommonModule(String name) {
    if (snapshotMetadata != null && !configurationMetadata.isPresent()) {
      return commonModuleCache.get(name, key -> findMetadata(MdoReference.create(MDOType.COMMON_MODULE, key))
        .filter(CommonModule.class::isInstance).map(CommonModule.class::cast));
    }
    if (!configurationMetadata.isPresent()) {
      // Ответ по ещё не прочитанной конфигурации запоминать нельзя: промах остался бы в кэше.
      return getConfiguration().findCommonModule(name);
    }
    return commonModuleCache.get(name, key -> getConfiguration().findCommonModule(key));
  }

  /**
   * Найти общий модуль по полному имени типа.
   * <p>
   * Составное имя отбрасывается только тогда, когда загруженный словарь гарантированно
   * не содержит имён с точкой. Пока метаданные не прочитаны, действует обычный резолв.
   *
   * @param name полное имя типа.
   * @return общий модуль с совпадающим именем либо пустой результат.
   */
  public Optional<CommonModule> findCommonModuleForTypeName(String name) {
    if (configurationMetadata.isPresent() && !commonModuleNameFilter.mayContain(name)) {
      return Optional.empty();
    }
    return findCommonModule(name);
  }

  private DocumentContext createDocumentContext(URI uri) {
    var whilePreparing = isPreparing();
    var documentContext = documentContextProvider.getObject(uri, this);

    documentEntries.put(uri, Suppliers.ofInstance(documentContext));
    addMdoRefByUri(uri, documentContext);

    if (whilePreparing) {
      createdWhilePreparing.add(documentContext);
      // Подготовка могла закончиться, пока документ заводился, и пересчитать его уже некому.
      // Блокировка этого документа у вызывающего уже взята, а текста у нового документа нет.
      if (!isPreparing() && createdWhilePreparing.remove(documentContext)) {
        rebindDocument(documentContext);
      }
    }

    return documentContext;
  }

  /**
   * Пересчитать привязку документа к метаданным текущей конфигурации — тип модуля, объект
   * метаданных и ссылку на него ({@link DocumentContext#rebindToConfiguration()}) — и
   * переложить документ в индексе по ссылке на объект метаданных.
   * <p>
   * Берёт блокировку документа на запись.
   *
   * @param documentContext документ.
   * @return {@code true}, если дерево символов документа построено заново; {@code false}, если
   *     документ уже снят с рабочей области или у него нет текста.
   */
  public boolean rebindDocument(DocumentContext documentContext) {
    var uri = documentContext.getUri();
    var lock = getDocumentLock(uri);
    lock.writeLock().lock();
    try {
      if (documents.get(uri) != documentContext) {
        return false;
      }
      removeDocumentMdoRefByUri(uri);
      var rebuilt = documentContext.rebindToConfiguration();
      addMdoRefByUri(uri, documentContext);
      return rebuilt;
    } finally {
      lock.writeLock().unlock();
    }
  }

  private boolean isPreparing() {
    return !preparation.get().isDone();
  }

  private Solution computeConfigurationMetadata() {
    if (configurationRoot == null || emptyMetadataSnapshot) {
      return Solution.EMPTY;
    }

    var startedAt = System.nanoTime();
    var progress = workDoneProgressHelper.createProgress(0, "");
    progress.beginProgress(getMessage("computeConfigurationMetadata"));

    var configuration = loadConfiguration(SOLUTION_READ_SETTINGS);
    commonModuleNameFilter = CommonModuleNameFilter.fromNames(
      configuration.getMergedConfiguration().getCommonModulesByName().keySet());
    progress.endProgress(getMessage("computeConfigurationMetadataDone"));
    LOGGER.info("Configuration metadata of {} read in {} ms", configurationRoot, millisSince(startedAt));

    return configuration;
  }

  private Solution loadConfiguration(MDCReadSettings settings) {
    var root = configurationRoot;
    if (root == null) {
      return Solution.EMPTY;
    }
    try {
      var input = WorkspaceInput.forWorkspace(workspaceUri);
      return computeConfigurationExecutor.submit(() -> input == null ? MDClasses.createSolution(root, settings)
        : MDClasses.createSolution(root, settings, input)).get();
    } catch (ExecutionException e) {
      if (WorkspaceInput.forWorkspace(workspaceUri) != null) {
        throw new IllegalStateException("External workspace metadata could not be read", e.getCause());
      }
      LOGGER.error("Can't parse configuration metadata. Execution exception: {}", e.getMessage(), e);
    } catch (InterruptedException e) {
      LOGGER.error("Can't parse configuration metadata. Interrupted exception: {}", e.getMessage(), e);
      Thread.currentThread().interrupt();
    }
    return Solution.EMPTY;
  }

  private static long millisSince(long startedAt) {
    return (System.nanoTime() - startedAt) / 1_000_000;
  }

  /**
   * Регистрирует документ в индексе по {@code mdoRef}.
   * Внутренний {@link EnumMap} оборачивается в
   * {@link Collections#synchronizedMap(Map)}, чтобы конкурентные {@code put}
   * для разных типов модулей одного объекта были безопасны.
   */
  private void addMdoRefByUri(URI uri, DocumentContext documentContext) {
    addMdoRef(uri, documentContext.getMdoRef(), documentContext.getModuleType(), documentEntries.get(uri));
  }

  private void addMdoRef(URI uri, String mdoRef, ModuleType moduleType, Supplier<DocumentContext> document) {
    mdoRefs.put(uri, mdoRef);
    documentsByMDORef.computeIfAbsent(
      mdoRef,
      k -> Collections.synchronizedMap(new EnumMap<>(ModuleType.class))
    ).put(moduleType, document);
  }

  private void removeDocumentMdoRefByUri(URI uri) {
    var mdoRef = mdoRefs.get(uri);
    if (mdoRef != null) {
      var documentsGroup = documentsByMDORef.get(mdoRef);
      if (documentsGroup != null) {
        // По самому документу, а не по типу модуля: документ, заведённый до прочтения
        // конфигурации, лежит в группе под типом, посчитанным без неё, а тип, посчитанный заново
        // после очистки вторичных данных, уже другой.
        documentsGroup.values().remove(documentEntries.get(uri));
        if (documentsGroup.isEmpty()) {
          documentsByMDORef.remove(mdoRef);
        }
      }
      mdoRefs.remove(uri);
    }
  }

  private String getMessage(String key) {
    return Resources.getResourceString(globalConfiguration.getLanguage(), getClass(), key);
  }


}
