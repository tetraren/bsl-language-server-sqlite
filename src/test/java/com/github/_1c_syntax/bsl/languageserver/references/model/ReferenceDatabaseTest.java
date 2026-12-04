/*
 * This file is a part of BSL Language Server.
 * Copyright (c) 2018-2026 Alexey Sosnoviy, Nikita Fedkin and contributors
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.references.model;

import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.context.symbol.MethodSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.ModuleSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.RegionSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.RegularMethodSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SourceDefinedSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SymbolTree;
import com.github._1c_syntax.bsl.languageserver.utils.Ranges;
import com.github._1c_syntax.bsl.mdo.MD;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.MdoReference;
import com.github._1c_syntax.bsl.types.ModuleType;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SymbolKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReferenceDatabaseTest {
  private static final URI URI_VALUE = URI.create("file:///module.bsl");
  private static final Symbol SYMBOL = new Symbol("CommonModule.Test", ModuleType.CommonModule, "",
    SymbolKind.Method, "method");

  @TempDir
  Path tempDir;

  @Test
  void publishedSnapshotSurvivesRestartAndReplacementAndRemovalInvalidateIt() throws IOException {
    var path = tempDir.resolve("references.db");
    var first = occurrence(1);
    var second = occurrence(2);
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("First"), List.of(first));
      assertThat(db.publish("revision-1", 1)).isTrue();
    }

    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("wrong-revision")).isFalse();
      assertThat(db.restore("revision-1")).isTrue();
      assertThat(db.documents()).hasSize(1);
      assertThat(db.at(URI_VALUE, new Position(1, 2))).contains(first);
      assertThat(db.to(SYMBOL)).containsExactly(first);
      assertThat(db.outline(URI_VALUE).orElseThrow()).extracting("name").containsExactly("First");

      db.replace(document("Second"), List.of(second));
      assertThat(db.at(URI_VALUE, new Position(1, 2))).isEmpty();
      assertThat(db.at(URI_VALUE, new Position(2, 2))).contains(second);
      assertThat(db.to(SYMBOL)).containsExactly(second);
      assertThat(db.outline(URI_VALUE).orElseThrow()).extracting("name").containsExactly("Second");
      db.remove(URI_VALUE);
      assertThat(db.documents()).isEmpty();
      assertThat(db.outline(URI_VALUE)).isEmpty();
      assertThat(db.to(SYMBOL)).isEmpty();
    }

    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision-1")).isFalse();
    }
  }

  @Test
  void managedSnapshotIsSealedAndCopyableBeforeWorkspaceCloses() throws IOException {
    var path = tempDir.resolve("index.sqlite");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("Published"), List.of(occurrence(1)));
      assertThat(db.publish("revision", 1)).isTrue();
      db.finishBuild();
      db.sealManagedSnapshot("revision");

      assertThat(ReferenceDatabase.sealed(path)).isTrue();
      assertThat(db.to(SYMBOL)).containsExactly(occurrence(1));
      var standalone = Files.copy(path, tempDir.resolve("copy.sqlite"));
      try (var copied = ReferenceDatabase.open(standalone)) {
        assertThat(copied.restore("revision")).isTrue();
        assertThat(copied.to(SYMBOL)).containsExactly(occurrence(1));
      }

      db.replace(document("Edited"), List.of(occurrence(2)));
      assertThat(path.resolveSibling("index.sqlite.verified")).doesNotExist();
    }
  }

  @Test
  void restoringAnOlderManagedSnapshotSealsItsWal() throws IOException {
    var path = tempDir.resolve("previous.sqlite");
    try (var original = ReferenceDatabase.open(path)) {
      original.beginBuild();
      original.replace(document("Published"), List.of(occurrence(1)));
      assertThat(original.publish("revision", 1)).isTrue();
      original.finishBuild();
      assertThat(Files.size(path.resolveSibling("previous.sqlite-wal"))).isPositive();

      try (var restored = ReferenceDatabase.open(path)) {
        assertThat(restored.restore("revision")).isTrue();
        restored.sealManagedSnapshot("revision");
        assertThat(ReferenceDatabase.sealed(path)).isTrue();
        assertThat(restored.to(SYMBOL)).containsExactly(occurrence(1));
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void metadataTypeAbsenceRequiresACompleteCatalog(boolean complete) throws Exception {
    var path = tempDir.resolve("metadata-catalog.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path); var sql = connection.createStatement()) {
        sql.executeUpdate("INSERT INTO metadata_catalog VALUES(1,NULL,'RU'," + (complete ? 1 : 0) + ")");
        sql.executeUpdate("""
          INSERT INTO metadata_objects VALUES('Справочник.Пример','Catalog.Пример','id','CATALOG','пример',NULL)
          """);
      }
      assertThat(db.publish("metadata", 0)).isTrue();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("metadata")).isTrue();
      var missing = db.metadataTypeDetails(MDOType.CATALOG, "НетТакого", Language.RU);
      assertThat(missing).isEqualTo(complete ? Optional.of(new CachedDocumentTypes.Lookup(null)) : Optional.empty());
      assertThat(db.metadataTypeDetails(MDOType.CATALOG, "Пример", Language.RU)).isEmpty();
      assertThat(db.metadataTypeDetails(MDOType.CATALOG, "НетТакого", Language.EN)).isEmpty();
      assertThat(db.lookupMetadataObject(MDOType.CATALOG, "Отсутствует")).isEqualTo(
        complete ? Optional.of(new CachedMetadataCatalog.ObjectLookup(null)) : Optional.empty());
      assertThat(db.metadataObject(MDOType.CATALOG, "ПРИМЕР")).hasValueSatisfying(
        object -> assertThat(object.name()).isEqualTo("Справочник.Пример"));
    }
  }

  @Test
  void incompleteSnapshotIsNotRestored() throws IOException {
    var path = tempDir.resolve("incomplete.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("Incomplete"), List.of(occurrence(1)));
      assertThat(db.publish("revision-2", 2)).isFalse();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision-2")).isFalse();
      db.beginBuild();
      assertThat(db.documents()).isEmpty();
      assertThat(db.outline(URI_VALUE)).isEmpty();
      assertThat(db.to(SYMBOL)).isEmpty();
    }
  }

  @Test
  void uncommittedBuildRowsAreVisibleToResolverAndRollbackTogether() throws IOException {
    var path = tempDir.resolve("build-batch.db");
    var first = occurrence(1);
    var secondUri = URI.create("file:///other.bsl");
    var invalid = document("Invalid");
    when(invalid.getUri()).thenReturn(secondUri);
    when(invalid.getContentFingerprint()).thenReturn(null);
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.startBuildWrites();
      db.replace(document("First"), List.of(first));
      assertThat(db.to(SYMBOL)).containsExactly(first);

      assertThatThrownBy(() -> db.replace(invalid, List.of())).isInstanceOf(IllegalStateException.class);
      assertThat(db.documents()).isEmpty();
      assertThat(db.publish("revision", Set.of(URI_VALUE), 1, null)).isFalse();
      db.finishBuild();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isFalse();
      db.beginBuild();
      db.startBuildWrites();
      db.replace(document("First"), List.of(first));
      assertThat(db.publish("revision", Set.of(URI_VALUE), 1, null)).isTrue();
      db.finishBuild();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isTrue();
      assertThat(db.to(SYMBOL)).containsExactly(first);
    }
  }

  @Test
  void snapshotRequiresTheExpectedUrisEvenWhenTheCountMatches() throws IOException {
    var path = tempDir.resolve("wrong-uris.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.startBuildWrites();
      db.replace(document("First"), List.of());
      assertThat(db.publish("revision", Set.of(URI.create("file:///missing.bsl")), 1, null)).isFalse();
      db.finishBuild();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isFalse();
    }
  }

  @Test
  void blocksKeepTheirSlotsAcrossJdbcBatches() throws IOException {
    var path = tempDir.resolve("symbol-batches.db");
    var occurrences = new ArrayList<SymbolOccurrence>();
    for (int line = 0; line < 258; line++) {
      var key = new Symbol(SYMBOL.mdoRef(), SYMBOL.moduleType(), "", SymbolKind.Method, "method" + line);
      occurrences.add(SymbolOccurrence.of(OccurrenceType.REFERENCE, key, URI_VALUE, line, 1, line, 4));
    }
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.startBuildWrites();
      db.replace(document("Methods"), occurrences);
      assertThat(db.publish("revision", Set.of(URI_VALUE), 1, null)).isTrue();
      db.finishBuild();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isTrue();
      assertThat(db.from(URI_VALUE)).containsExactlyElementsOf(occurrences);
      assertThat(db.at(URI_VALUE, new Position(256, 2))).contains(occurrences.get(256));
    }
  }

  @Test
  void restoresSnapshotWithLegacyDependenciesAndClearsThemOnReplacement() throws Exception {
    var path = tempDir.resolve("legacy-dependencies.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("Original"), List.of(occurrence(1)));
      try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
           var sql = connection.createStatement()) {
        assertThat(sql.executeUpdate("INSERT INTO dependencies "
          + "SELECT documents.id, 'caller', target_modules.id, 'method' FROM documents CROSS JOIN target_modules"))
          .isEqualTo(1);
        try (var rows = sql.executeQuery("PRAGMA user_version")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isEqualTo(ReferenceDatabase.FORMAT);
        }
      }
      assertThat(db.publish("legacy", 1)).isTrue();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("legacy")).isTrue();
      assertThat(db.to(SYMBOL)).containsExactly(occurrence(1));
      db.replace(document("Replacement"), List.of(occurrence(2)));
      assertThat(db.to(SYMBOL)).containsExactly(occurrence(2));
    }
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
         var sql = connection.createStatement();
         var rows = sql.executeQuery("SELECT count(*) FROM dependencies")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getInt(1)).isZero();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {4, 5, 6, 7})
  void olderSnapshotRequiresOneRebuild(int version) throws Exception {
    var path = tempDir.resolve("old-format.db");
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE snapshot(id INTEGER PRIMARY KEY, identity TEXT, source_count INTEGER)");
      sql.execute("INSERT INTO snapshot VALUES(1,'old',1)");
      sql.execute("CREATE TABLE documents(id INTEGER PRIMARY KEY,uri TEXT,mdo TEXT,module TEXT,digest BLOB)");
      sql.execute("PRAGMA user_version=" + version);
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("old")).isFalse();
      db.beginBuild();
      db.replace(document("New"), List.of(occurrence(1)));
      assertThat(db.publish("new", 1)).isTrue();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("new")).isTrue();
      assertThat(db.outline(URI_VALUE).orElseThrow()).extracting("name").containsExactly("New");
    }
  }

  private static SymbolOccurrence occurrence(int line) {
    return SymbolOccurrence.of(OccurrenceType.REFERENCE, SYMBOL, URI_VALUE, line, 1, line, 5);
  }

  @Test
  void declarationsPreserveOrderAndParentsAcrossBatchBoundary() throws Exception {
    var context = document("unused");
    var regions = new ArrayList<RegionSymbol>();
    for (int i = 0; i < 257; i++) {
      regions.add(RegionSymbol.builder().name("Region" + i).owner(context)
        .startRange(Ranges.create(i, 0, i, 8)).endRange(Ranges.create(i, 9, i, 10))
        .regionNameRange(Ranges.create(i, 1, i, 7)).build());
    }
    var module = ModuleSymbol.builder().name("module").owner(context).range(Ranges.create(0, 0, 258, 0))
      .selectionRange(Ranges.create(0, 0, 0, 0)).children(new ArrayList<>(regions)).build();
    when(context.getSymbolTree()).thenReturn(new SymbolTree(module));
    var path = tempDir.resolve("declaration-batches.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(context, List.of());
      assertThat(db.outline(URI_VALUE).orElseThrow()).extracting("name")
        .containsExactlyElementsOf(regions.stream().map(RegionSymbol::getName).toList());
    }
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
         var sql = connection.createStatement();
         var rows = sql.executeQuery("SELECT seq, parent, name FROM declarations ORDER BY seq")) {
      for (int seq = 0; seq <= 257; seq++) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getInt("seq")).isEqualTo(seq);
        assertThat(rows.getInt("parent")).isEqualTo(seq == 0 ? -1 : 0);
        assertThat(rows.getString("name")).isEqualTo(seq == 0 ? "module" : "Region" + (seq - 1));
      }
      assertThat(rows.next()).isFalse();
    }
  }

  @Test
  void sharedTargetModulesKeepExactKeysAndSurviveRemovalOfOneCaller() throws Exception {
    var path = tempDir.resolve("shared-target.db");
    var second = document("Second");
    var secondUri = URI.create("file:///second.bsl");
    when(second.getUri()).thenReturn(secondUri);
    var otherType = new Symbol(SYMBOL.mdoRef(), ModuleType.ManagerModule, "", SymbolKind.Method, SYMBOL.symbolName());
    var otherOwner = new Symbol("CommonModule.Other", SYMBOL.moduleType(), "", SymbolKind.Method, SYMBOL.symbolName());
    var common = SymbolOccurrence.of(OccurrenceType.REFERENCE, SYMBOL, secondUri, 0, 0, 0, 1);
    var manager = SymbolOccurrence.of(OccurrenceType.REFERENCE, otherType, secondUri, 1, 0, 1, 1);
    var other = SymbolOccurrence.of(OccurrenceType.REFERENCE, otherOwner, secondUri, 2, 0, 2, 1);
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("First"), List.of(occurrence(1)));
      db.replace(second, List.of(common, manager, other));
      assertThat(db.publish("shared", 2)).isTrue();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.to(SYMBOL)).containsExactly(occurrence(1), common);
      assertThat(db.to(otherType)).containsExactly(manager);
      assertThat(db.to(otherOwner)).containsExactly(other);
      db.remove(URI_VALUE);
      assertThat(db.to(SYMBOL)).containsExactly(common);
      assertThat(db.from(secondUri)).containsExactly(common, manager, other);
    }
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path); var sql = connection.createStatement();
         var rows = sql.executeQuery("SELECT count(*) FROM target_modules")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getInt(1)).isEqualTo(3);
    }
  }

  @Test
  void positionPagesPointIntoTheCorrectSymbolBlockAcrossBoundaries() throws Exception {
    var input = new ArrayList<SymbolOccurrence>();
    for (int line = 0; line < 145; line++) {
      input.add(occurrence(line));
    }
    Collections.reverse(input);
    input.add(occurrence(64));
    var path = tempDir.resolve("pages.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("Pages"), input);
      assertThat(db.publish("pages", 1)).isTrue();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.to(SYMBOL)).hasSize(145);
      for (int line = 0; line < 145; line++) {
        assertThat(db.at(URI_VALUE, new Position(line, 3))).contains(occurrence(line));
      }
    }
    try (var sql = DriverManager.getConnection("jdbc:sqlite:" + path); var query = sql.createStatement();
         var rows = query.executeQuery("SELECT count(*) FROM dependencies")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getInt(1)).isZero();
    }
  }

  @Test
  void exportingModuleCandidatesMatchExportedMethodsInEligibleModules() throws IOException {
    var common = indexedMethodDocument("common", ModuleType.CommonModule, true, "Найти", "Найти");
    var application = indexedMethodDocument("app", ModuleType.ManagedApplicationModule, true, "Найти");
    var hidden = indexedMethodDocument("hidden", ModuleType.CommonModule, false, "Найти");
    var manager = indexedMethodDocument("manager", ModuleType.ManagerModule, true, "Найти");
    try (var db = ReferenceDatabase.open(tempDir.resolve("exported-methods.db"))) {
      for (var context : List.of(common, application, hidden, manager)) {
        db.replace(context, List.of());
      }
      assertThat(db.exportingModuleCandidates("НАЙТИ")).containsExactly(application.getUri(), common.getUri());
      assertThat(db.exportingModuleCandidates("Искать")).isEmpty();
      var newExport = indexedMethodDocument("hidden", ModuleType.CommonModule, true, "Искать");
      db.replace(newExport, List.of());
      assertThat(db.exportingModuleCandidates("ИСКАТЬ")).containsExactly(newExport.getUri());
      db.remove(newExport.getUri());
      assertThat(db.exportingModuleCandidates("искать")).isEmpty();
    }
  }

  private static DocumentContext indexedMethodDocument(String file, ModuleType type, boolean exported, String... names) {
    var context = document(file);
    when(context.getUri()).thenReturn(URI.create("file:///" + file + ".bsl"));
    when(context.getModuleType()).thenReturn(type);
    var methods = new ArrayList<SourceDefinedSymbol>();
    for (var name : names) {
      methods.add(RegularMethodSymbol.builder().owner(context).name(name).export(exported)
        .description(Optional.empty()).build());
    }
    var module = ModuleSymbol.builder().name(file).owner(context).range(Ranges.create(0, 0, 1, 0))
      .selectionRange(Ranges.create(0, 0, 0, 0)).children(methods).build();
    when(context.getSymbolTree()).thenReturn(new SymbolTree(module));
    return context;
  }

  @Test
  void workspaceSymbolsReadTheLocalizedContainerFromTheirDocument() throws IOException {
    var context = document("Module");
    var md = mock(MD.class);
    when(md.getMdoReference()).thenReturn(MdoReference.create("CommonModule.Test"));
    when(context.getMdObject()).thenReturn(Optional.of(md));
    var range = Ranges.create(0, 0, 1, 0);
    var method = mock(MethodSymbol.class);
    when(method.getName()).thenReturn("SearchMe");
    when(method.getSymbolKind()).thenReturn(SymbolKind.Method);
    when(method.getRange()).thenReturn(range);
    when(method.getSelectionRange()).thenReturn(range);
    var module = ModuleSymbol.builder().name("Module").owner(context).range(range).selectionRange(range)
      .children(List.of(method)).build();
    when(context.getSymbolTree()).thenReturn(new SymbolTree(module));
    try (var db = ReferenceDatabase.open(tempDir.resolve("containers.db"))) {
      when(context.getScriptVariantLanguage()).thenReturn(Language.RU);
      db.replace(context, List.of());
      assertThat(db.workspaceSymbols("search", "searchme", () -> {}))
        .extracting("containerName").containsExactly("ОбщийМодуль.Test");
      when(context.getScriptVariantLanguage()).thenReturn(Language.EN);
      db.replace(context, List.of());
      assertThat(db.workspaceSymbols("search", "searchme", () -> {}))
        .extracting("containerName").containsExactly("CommonModule.Test");
    }
  }

  @Test
  void failedReplacementKeepsThePublishedDocumentAndItsOccurrences() throws IOException {
    var path = tempDir.resolve("rollback.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("Original"), List.of(occurrence(1)));
      assertThat(db.publish("revision", 1)).isTrue();
      var invalid = document("Invalid");
      when(invalid.getContentFingerprint()).thenReturn(null); // fail the INSERT after removing the old row
      assertThatThrownBy(() -> db.replace(invalid, List.of(occurrence(2))))
        .isInstanceOf(IllegalStateException.class);
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isTrue();
      assertThat(db.to(SYMBOL)).containsExactly(occurrence(1));
      assertThat(db.outline(URI_VALUE).orElseThrow()).extracting("name").containsExactly("Original");
    }
  }

  @Test
  void damagedCacheCanBeRebuilt() throws IOException {
    var path = tempDir.resolve("damaged.db");
    Files.writeString(path, "invalid SQLite header");
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isFalse();
      db.beginBuild();
      db.replace(document("Rebuilt"), List.of(occurrence(1)));
      assertThat(db.publish("revision", 1)).isTrue();
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isTrue();
    }
  }

  @Test
  void restoreRejectsLegacySingleSlashFileUri() throws Exception {
    var path = tempDir.resolve("legacy-uri.db");
    try (var db = ReferenceDatabase.open(path)) {
      db.beginBuild();
      db.replace(document("Legacy"), List.of(occurrence(1)));
      assertThat(db.publish("revision", 1)).isTrue();
    }
    try (var raw = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
         var sql = raw.createStatement()) {
      sql.executeUpdate("UPDATE documents SET uri='file:/C:/dev/%23vibe/Module.bsl'");
    }
    try (var db = ReferenceDatabase.open(path)) {
      assertThat(db.restore("revision")).isFalse();
    }
  }

  private static DocumentContext document(String name) {
    var context = mock(DocumentContext.class);
    var region = RegionSymbol.builder().name(name).owner(context)
      .startRange(Ranges.create(0, 0, 0, 8)).endRange(Ranges.create(3, 0, 3, 10))
      .regionNameRange(Ranges.create(0, 1, 0, 7)).build();
    var module = ModuleSymbol.builder().name("module").owner(context).range(Ranges.create(0, 0, 4, 0))
      .selectionRange(Ranges.create(0, 0, 0, 0)).children(List.of(region)).build();
    when(context.getUri()).thenReturn(URI_VALUE);
    when(context.getMdoRef()).thenReturn("CommonModule.Test");
    when(context.getModuleType()).thenReturn(ModuleType.CommonModule);
    when(context.getContentFingerprint()).thenReturn(new byte[]{1});
    when(context.getSymbolTree()).thenReturn(new SymbolTree(module));
    return context;
  }
}
