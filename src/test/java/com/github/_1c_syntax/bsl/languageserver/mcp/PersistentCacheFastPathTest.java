/*
 * This file is a part of BSL Language Server.
 * Copyright (c) 2018-2026 Alexey Sosnoviy, Nikita Fedkin and contributors
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.mcp;

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.client.LanguageClientHolder;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.context.ServerContextProvider;
import com.github._1c_syntax.bsl.languageserver.events.WorkspaceAddedEvent;
import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.DocumentContentReader;
import com.github._1c_syntax.bsl.languageserver.context.DocumentContentUnavailableException;
import com.github._1c_syntax.bsl.languageserver.lsp.BSLTextDocumentService;
import com.github._1c_syntax.bsl.languageserver.lsp.BSLWorkspaceService;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DocumentDiagnosticParams;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.services.LanguageClient;
import com.github._1c_syntax.bsl.languageserver.mcp.dto.CallHierarchyItemDto;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.AnalyzeFileTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.CallHierarchyTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.DefinitionTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.DocumentSymbolsTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.FindReferencesTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.GlobalMemberInfoTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.GlobalMemberSearchTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.HoverTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.RegisterWorkspaceFolderTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.SymbolTextTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.TypeAtPositionTool;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.TypeInfoTool;
import com.github._1c_syntax.bsl.languageserver.context.FileType;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.UnregisterWorkspaceFolderTool;
import com.github._1c_syntax.bsl.languageserver.utils.BSLFiles;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceContextHolder;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SourceDefinedSymbol;
import com.github._1c_syntax.bsl.languageserver.types.model.MemberKind;
import com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptLibraryScanner;
import com.github._1c_syntax.bsl.languageserver.types.registry.TypeRegistry;
import com.github._1c_syntax.bsl.mdo.Form;
import com.github._1c_syntax.bsl.parser.BSLTokenizer;
import com.github._1c_syntax.bsl.reader.designer.DesignerReader;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.MdoReference;
import com.github._1c_syntax.bsl.types.ModuleType;
import com.github._1c_syntax.utils.Absolute;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(properties = {
  "spring.ai.mcp.server.enabled=false",
  "spring.ai.mcp.server.annotation-scanner.enabled=false",
  "spring.main.web-application-type=none",
  "bsl.index.enabled=true",
  "bsl.index.revision=trusted-test-revision"
})
@ActiveProfiles("mcp")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class PersistentCacheFastPathTest {
  @TempDir
  static Path temp;

  @DynamicPropertySource
  static void cachePath(DynamicPropertyRegistry properties) {
    properties.add("app.cache.fullPath", () -> temp.resolve("cache").toString());
  }

  @Autowired private RegisterWorkspaceFolderTool register;
  @Autowired private UnregisterWorkspaceFolderTool unregister;
  @Autowired private DocumentSymbolsTool symbols;
  @Autowired private SymbolTextTool text;
  @Autowired private DefinitionTool definition;
  @Autowired private FindReferencesTool references;
  @Autowired private GlobalMemberInfoTool globalInfo;
  @Autowired private GlobalMemberSearchTool globalSearch;
  @Autowired private CallHierarchyTool hierarchy;
  @Autowired private AnalyzeFileTool analyze;
  @Autowired private ServerContextProvider contexts;
  @Autowired private TypeAtPositionTool types;
  @Autowired private TypeInfoTool typeInfo;
  @Autowired private TypeRegistry registry;
  @Autowired private HoverTool hover;
  @Autowired private BSLTextDocumentService lsp;
  @Autowired private BSLWorkspaceService workspaceService;
  @Autowired private LanguageClientHolder clientHolder;
  @MockitoSpyBean private OScriptLibraryScanner libraryScanner;
  @MockitoSpyBean(name = "workspaceServiceExecutor") private AsyncTaskExecutor workspaceExecutor;
  @MockitoSpyBean(name = "computeConfigurationExecutor") private ExecutorService metadataExecutor;

  // The disk-backed spellchecker is unrelated to navigation and maps files on Windows.
  @MockitoBean(name = "ehcacheManager")
  private org.ehcache.CacheManager spellCache;

  @AfterEach
  void releaseWorkspaces() {
    clientHolder.connect(null);
    contexts.clear();
  }

  @Test
  void persistentWorkspaceHasNoBackgroundPreparationToAwait() throws Exception {
    var folder = Files.createDirectory(temp.resolve("preparation")).toRealPath().toUri();
    var server = contexts.addWorkspace(folder);
    server.awaitPreparation();
    // Deliver the marker listener alone, without a matching async completion.
    contexts.onWorkspaceAdded(new WorkspaceAddedEvent(contexts, folder));
    try {
      org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
        server::awaitPreparation);
    } finally {
      server.finishPreparation();
    }
  }

  @Test
  void restoredDocumentTypeInfoLoadsOnlyRequestedCachedData() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("document-types")).toRealPath();
    var fixture = Path.of("src/test/resources/metadata/registerRecorders");
    try (var files = Files.walk(fixture)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        var target = workspace.resolve(fixture.relativize(file));
        Files.createDirectories(target.getParent());
        Files.copy(file, target);
      }
    }
    var firstModule = workspace.resolve("Documents/Документ1/Ext/ObjectModule.bsl");
    var secondModule = workspace.resolve("Documents/ПланСчетов1/Ext/ObjectModule.bsl");
    Files.createDirectories(firstModule.getParent());
    Files.createDirectories(secondModule.getParent());
    Files.writeString(firstModule, """
      // Возвращает значение.
      // Параметры:
      //  Значение - Число - исходное значение.
      // Возвращаемое значение:
      //  Число - результат.
      Функция ЗначениеДляЗаписи(Значение = 1) Экспорт
          Возврат Значение;
      КонецФункции
      """);
    Files.writeString(secondModule, "Процедура Вторая() Экспорт\nКонецПроцедуры");
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri().toString();
    var first = "ДокументОбъект.Документ1";
    var second = "ДокументОбъект.ПланСчетов1";
    var expected = typeInfo.typeInfo(first, FileType.BSL, folder, Language.RU);
    var expectedEnglish = typeInfo.typeInfo("DocumentObject.Документ1", FileType.BSL, folder, Language.EN);
    var expectedSecond = typeInfo.typeInfo(second, FileType.BSL, folder, Language.RU);
    var expectedRef = typeInfo.typeInfo("ДокументСсылка.Документ1", FileType.BSL, folder, Language.RU);
    assertThat(expected.properties()).isNotEmpty();
    assertThat(expected.methods()).extracting("name").contains("ЗначениеДляЗаписи");
    assertThat(expectedSecond.methods()).extracting("name").contains("Вторая");
    unregister.unregisterWorkspaceFolder(folder);
    register.registerWorkspaceFolder(workspace.toString(), null);
    var server = contexts.getAllContexts().get(Absolute.uri(workspace.toUri()));
    var database = server.getReferenceDatabase();
    assertThat(database.metadataRecorders("РегистрСведений.РегистрСведений1")).hasValue(List.of("Документ1"));
    assertThat(database.metadataRecorders("РегистрСведений.НетРегистра")).hasValue(List.of());
    var configurationLanguage = server.getLanguageServerConfiguration().getLanguage();

    var configurationFile = workspace.resolve("Configuration.xml");
    var savedConfiguration = Files.move(configurationFile, temp.resolve("document-types-configuration.xml"));
    var savedFirst = Files.move(firstModule, temp.resolve("document-types-first.bsl"));
    var savedSecond = Files.move(secondModule, temp.resolve("document-types-second.bsl"));
    var missing = "ДокументОбъект.ОтсутствующийДокумент";
    clearInvocations(metadataExecutor);
    try (var scanner = mockStatic(BSLFiles.class);
         var documents = mockConstruction(DocumentContext.class);
         var parser = mockConstruction(BSLTokenizer.class)) {
      assertThatIllegalArgumentException().isThrownBy(() -> typeInfo.typeInfo(missing, FileType.BSL, folder, null))
        .withMessage("Type is not found: " + missing);
      assertThat(typeInfo.typeInfo(first, FileType.BSL, folder, Language.RU)).isEqualTo(expected);
      assertThat(typeInfo.typeInfo("documentobject.документ1", FileType.BSL, folder, Language.EN))
        .isEqualTo(expectedEnglish);
      assertThat(typeInfo.typeInfo(second, FileType.BSL, folder, Language.RU)).isEqualTo(expectedSecond);
      assertThat(typeInfo.typeInfo(first, FileType.BSL, folder, Language.RU)).isEqualTo(expected);
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor);
      assertThat(documents.constructed()).isEmpty();
      assertThat(parser.constructed()).isEmpty();
    }
    Files.move(savedConfiguration, configurationFile);
    Files.move(savedFirst, firstModule);
    Files.move(savedSecond, secondModule);

    // A type outside the persisted family still resolves when no row is available.
    assertThat(typeInfo.typeInfo("ДокументСсылка.Документ1", FileType.BSL, folder, Language.RU))
      .isEqualTo(expectedRef);
    assertThat(database.metadataTypeDetails(MDOType.DOCUMENT, "ОтсутствующийДокумент", configurationLanguage))
      .hasValueSatisfying(answer -> assertThat(answer.details()).isNull());

    try (var ignored = WorkspaceContextHolder.forUri(server.getWorkspaceUri())) {
      var document = server.addDocument(Absolute.uri(firstModule.toUri()));
      server.openDocument(document, "Процедура ИзБуфера() Экспорт\nКонецПроцедуры", 1);
      assertThat(typeInfo.typeInfo(first, FileType.BSL, folder, Language.RU).methods()).extracting("name")
        .contains("ИзБуфера").doesNotContain("ЗначениеДляЗаписи");
      assertThat(database.metadataTypeDetails(MDOType.DOCUMENT, "ОтсутствующийДокумент", configurationLanguage))
        .isEmpty();
    }
  }

  @Test
  void restoredMetadataCatalogAnswersCatalogRefAndLiteralTypeWithoutConfigurationScan() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("metadata-catalog")).toRealPath();
    var fixture = Path.of("src/test/resources/metadata/catalogOwners");
    try (var files = Files.walk(fixture)) {
      for (var source : files.filter(Files::isRegularFile).toList()) {
        var copy = workspace.resolve(fixture.relativize(source));
        Files.createDirectories(copy.getParent());
        Files.copy(source, copy);
      }
    }
    var file = workspace.resolve("Example.bsl");
    Files.writeString(file, """
      Процедура Проверка()
          Сообщить("Текст");
          Возврат;
      КонецПроцедуры
      """);
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var russian = "СправочникСсылка.Справочник1";
    var english = "CatalogRef.Справочник1";
    var expected = typeInfo.typeInfo(russian, FileType.BSL, folder.toString(), Language.RU);
    var expectedEnglish = typeInfo.typeInfo(english, FileType.BSL, folder.toString(), Language.EN);
    var stringType = typeInfo.typeInfo("String", FileType.BSL, folder.toString(), Language.EN);
    assertThat(expected.properties()).anySatisfy(property -> {
      assertThat(property.name()).isEqualTo("Владелец");
      assertThat(property.types()).containsExactly("СправочникСсылка.Справочник2");
    });
    var literal = types.typeAtPosition(file.toString(), 1, 15);
    assertThat(literal.types()).containsExactly("Строка");
    var noExpression = types.typeAtPosition(file.toString(), 4, 0);
    assertThat(noExpression.types()).isEmpty();
    var keyword = hover.hover(file.toString(), 2, 5);
    assertThat(keyword.contents()).contains("Возврат");
    unregister.unregisterWorkspaceFolder(folder.toString());

    var source = workspace.resolve("Configuration.xml");
    Files.move(source, workspace.resolve("Configuration.saved"));
    clearInvocations(metadataExecutor, libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class)) {
      register.registerWorkspaceFolder(workspace.toString(), null);
      for (var missing : List.of("СправочникСсылка.НетТакого", "catalogref.неттакого", "СправочникСсылка.НетТакого")) {
        assertThatIllegalArgumentException()
          .isThrownBy(() -> typeInfo.typeInfo(missing, FileType.BSL, folder.toString(), Language.RU))
          .withMessage("Type is not found: " + missing);
      }
      var database = contexts.getAllContexts().get(folder).getReferenceDatabase();
      assertThat(database.metadataObject(MDOType.CATALOG, "справочник1")).hasValueSatisfying(object -> {
        assertThat(object.name()).isEqualTo("Справочник.Справочник1");
        assertThat(object.englishName()).isEqualTo("Catalog.Справочник1");
        assertThat(object.source()).isEqualTo(source.toUri());
      });
      assertThat(types.typeAtPosition(file.toString(), 1, 15)).isEqualTo(literal);
      assertThat(types.typeAtPosition(file.toString(), 4, 0)).isEqualTo(noExpression);
      assertThat(hover.hover(file.toString(), 2, 5)).isEqualTo(keyword);
      assertThat(typeInfo.typeInfo(russian, FileType.BSL, folder.toString(), Language.RU)).isEqualTo(expected);
      assertThat(typeInfo.typeInfo(english, FileType.BSL, folder.toString(), Language.EN)).isEqualTo(expectedEnglish);
      assertThat(typeInfo.typeInfo("String", FileType.BSL, folder.toString(), Language.EN)).isEqualTo(stringType);
      verifyNoInteractions(metadataExecutor, libraryScanner);
      scanner.verifyNoInteractions();
    }
  }


  @Test
  void restoredTypeAndHoverResolveLocalDeclarationsWithMetadata() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("metadata-semantics")).toRealPath();
    FileUtils.copyDirectory(Path.of("src/test/resources/metadata/catalogOwners").toFile(), workspace.toFile());
    var descriptor = workspace.resolve("Configuration.xml");
    Files.writeString(descriptor, Files.readString(descriptor)
      .replace("<ChildObjects>", "<ChildObjects>\n<CommonModule>Поставщик</CommonModule>"));
    var moduleFolder = Files.createDirectories(workspace.resolve("CommonModules/Поставщик/Ext"));
    Files.copy(Path.of("src/test/resources/metadata/moduleVariableCells/CommonModules/Поставщик.xml"),
      workspace.resolve("CommonModules/Поставщик.xml"));
    var file = Files.writeString(moduleFolder.resolve("Module.bsl"), """
      // Параметры:
      //  Партнер - СправочникСсылка.Справочник1 - партнер.
      Функция ПолучитьПартнера(Партнер)
          Возврат Партнер;
      КонецФункции

      Процедура Проверка()
          ПолучитьПартнера(Неопределено);
      КонецПроцедуры
      """);
    var workspaceUri = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var folder = workspaceUri.toString();
    var binding = contexts.getAllContexts().get(workspaceUri).getDocument(Absolute.uri(file.toFile())).getMdoRef();
    var path = file.toString();
    var expectedType = types.typeAtPosition(path, 3, 14);
    assertThat(expectedType.types()).containsExactly("СправочникСсылка.Справочник1");
    assertThat(expectedType.members()).extracting("name").contains("Владелец");
    var expectedHover = hover.hover(path, 7, 9);
    assertThat(expectedHover.contents()).contains("ПолучитьПартнера", "СправочникСсылка.Справочник1");
    var expectedDiagnostics = analyze.analyzeFile(path);
    unregister.unregisterWorkspaceFolder(folder);

    clearInvocations(metadataExecutor, libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class); var references = mockStatic(MdoReference.class, CALLS_REAL_METHODS)) {
      // The cold seed shares this JVM, but a restarted server has no interned reference for the binding.
      references.when(() -> MdoReference.find(binding)).thenReturn(java.util.Optional.empty());
      register.registerWorkspaceFolder(workspace.toString(), null);
      assertThat(types.typeAtPosition(path, 3, 14)).isEqualTo(expectedType);
      assertThat(types.typeAtPosition(path, 3, 14)).isEqualTo(expectedType);
      unregister.unregisterWorkspaceFolder(folder);
      register.registerWorkspaceFolder(workspace.toString(), null);
      assertThat(hover.hover(path, 7, 9)).isEqualTo(expectedHover);
      unregister.unregisterWorkspaceFolder(folder);
      register.registerWorkspaceFolder(workspace.toString(), null);
      assertThat(analyze.analyzeFile(path).diagnostics())
        .containsExactlyInAnyOrderElementsOf(expectedDiagnostics.diagnostics());
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor, libraryScanner);
    }
  }

  @Test
  void restoredLspCompletesMetadataMembersInNewAndEditedBuffers() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("editor-metadata-semantics")).toRealPath();
    FileUtils.copyDirectory(Path.of("src/test/resources/metadata/catalogOwners").toFile(), workspace.toFile());
    var file = Files.writeString(workspace.resolve("Example.bsl"), "Процедура Исходная()\nКонецПроцедуры");
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri().toString();
    unregister.unregisterWorkspaceFolder(folder);

    var source = """
      // Параметры:
      //  Партнер - СправочникСсылка.Справочник1 - партнер.
      Процедура Проверка(Партнер)
          Партнер.Вла
      КонецПроцедуры
      """;
    clearInvocations(metadataExecutor, libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class)) {
      register.registerWorkspaceFolder(workspace.toString(), null);
      for (var path : List.of(file, workspace.resolve("New.bsl"))) {
        var uri = Absolute.uri(path.toFile()).toString();
        lsp.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "bsl", 1, source)));
        var params = new CompletionParams(new TextDocumentIdentifier(uri), new Position(3, 15));
        assertThat(lsp.completion(params).join().getRight().getItems()).extracting("label").contains("Владелец");
        lsp.didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
      }
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor, libraryScanner);
    }
  }

  @Test
  void restoredMetadataUsesSqliteForBindingAndReadsOnlyTheRequestedOwner() throws Exception {
    var workspace = Path.of("src/test/resources/metadata/formDecorationEvents").toRealPath();
    var file = workspace.resolve("DataProcessors/Обработка1/Forms/Форма/Ext/Form/Module.bsl");
    var uri = Absolute.uri(file.toFile());
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var source = contexts.getAllContexts().get(folder);
    var original = (Form) source.getDocument(uri).getMdObject().orElseThrow();
    var reference = original.getMdoReference();
    var owner = MdoReference.create(MDOType.DATA_PROCESSOR, "Обработка1");
    var absent = MdoReference.create(MDOType.DATA_PROCESSOR, "Отсутствует");
    var originalElements = original.getData().getPlainElements();
    assertThat(originalElements).isNotEmpty();
    unregister.unregisterWorkspaceFolder(folder.toString());

    clearInvocations(metadataExecutor, libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class)) {
      register.registerWorkspaceFolder(workspace.toString(), null);
      var server = contexts.getAllContexts().get(folder);
      var document = server.getDocument(uri);
      assertThat(server.getReferenceDatabase().metadataCatalogHeader()).hasValueSatisfying(header ->
        assertThat(header.source()).isEqualTo(workspace.resolve("Configuration.xml").toUri()));
      try (var readers = mockConstruction(DesignerReader.class)) {
        assertThat(server.hasMetadataConfiguration()).isTrue();
        assertThat(server.getScriptVariantLanguage()).isEqualTo(Language.RU);
        assertThat(server.containsMetadata(owner)).isTrue();
        assertThat(server.containsMetadata(absent)).isFalse();
        assertThat(server.findMetadata(absent)).isEmpty();
        assertThat(document.getModuleType()).isEqualTo(ModuleType.FormModule);
        assertThat(document.getMdoRef()).isEqualTo(original.getMdoRef());
        assertThat(readers.constructed()).isEmpty();
      }
      verifyNoInteractions(metadataExecutor, libraryScanner);

      assertThat(server.findMetadata(owner)).isPresent();
      verifyNoInteractions(metadataExecutor);
      var restored = (Form) document.getMdObject().orElseThrow();
      assertThat(restored.getData().getPlainElements()).isEqualTo(originalElements);
      assertThat(server.findMetadata(reference)).hasValueSatisfying(form -> assertThat(form).isSameAs(restored));
      assertThat(server.containsMetadata(reference)).isTrue();
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor, libraryScanner);
    }
  }

  @Test
  void restoredCatalogWithExtensionAnswersNamesAndUsesMergedConfigurationForDetails() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("metadata-with-extension")).toRealPath();
    var fixtures = Path.of("src/test/resources/metadata");
    FileUtils.copyDirectory(fixtures.resolve("moduleVariableCells").toFile(), workspace.resolve("base").toFile());
    FileUtils.copyDirectory(fixtures.resolve("commonModuleNameServerCallExtension").toFile(),
      workspace.resolve("extension").toFile());
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var reference = MdoReference.create(MDOType.COMMON_MODULE, "Поставщик");
    var cold = contexts.getAllContexts().get(folder).getConfiguration();
    assertThat(cold.getExtensions()).isNotEmpty();
    var expected = cold.findChild(reference).orElseThrow();
    unregister.unregisterWorkspaceFolder(folder.toString());

    clearInvocations(metadataExecutor);
    register.registerWorkspaceFolder(workspace.toString(), null);
    var restored = contexts.getAllContexts().get(folder);
    assertThat(restored.configurationMetadataSource()).isEmpty();
    assertThat(restored.hasMetadataConfiguration()).isTrue();
    assertThat(restored.containsMetadata(reference)).isTrue();
    assertThat(restored.containsMetadata(MdoReference.create(MDOType.COMMON_MODULE, "Отсутствует"))).isFalse();
    verifyNoInteractions(metadataExecutor);
    assertThat(restored.findMetadata(reference)).hasValueSatisfying(metadata ->
      assertThat(metadata.getMdoReference()).isEqualTo(expected.getMdoReference()));
    org.mockito.Mockito.verify(metadataExecutor).submit(org.mockito.ArgumentMatchers.<java.util.concurrent.Callable<?>>any());
  }

  @Test
  @Timeout(20)
  void restoredDocumentReusesSyntaxBetweenSnapshotAccessAndDocumentReader() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("restored-syntax")).toRealPath();
    var contents = "Процедура Пример()\nКонецПроцедуры";
    var file = Files.writeString(workspace.resolve("Example.bsl"), contents);
    var uri = Absolute.uri(file.toFile());
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    unregister.unregisterWorkspaceFolder(folder.toString());
    register.registerWorkspaceFolder(workspace.toString(), null);

    try (var ignored = WorkspaceContextHolder.forUri(folder)) {
      var server = contexts.getAllContexts().get(folder);
      var document = server.getDocument(uri);
      Files.delete(file);
      assertThatThrownBy(() -> document.withSnapshotContent(DocumentContext::getAst))
        .isInstanceOf(DocumentContentUnavailableException.class);
      Files.writeString(file, contents);
      assertThat(document.readSnapshotText()).contains(contents);
      assertThat(document.hasSnapshotContent()).isFalse();

      try (var readers = Executors.newFixedThreadPool(2)) {
        var ready = new CountDownLatch(2);
        var parseOne = readers.submit(() -> {
          try (var scope = WorkspaceContextHolder.forUri(folder)) {
            ready.countDown();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            return document.withSnapshotContent(DocumentContext::getAst);
          }
        });
        var parseTwo = readers.submit(() -> {
          ready.countDown();
          assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
          return DocumentContentReader.read(server, uri, document, DocumentContext::getAst);
        });
        var ast = parseOne.get(10, TimeUnit.SECONDS);
        assertThat(parseTwo.get(10, TimeUnit.SECONDS)).isSameAs(ast);
        assertThat(document.withSnapshotContent(java.util.function.Function.identity())).isSameAs(document);
        var tree = document.getSymbolTree();
        server.openDocument(document, contents, 4);
        server.openDocument(document, contents, 5);
        assertThat(document.getVersion()).isEqualTo(5);
        server.closeDocument(document);
        assertThat(document.getAst()).isSameAs(ast);
        assertThat(document.getSymbolTree()).isSameAs(tree);

        var reading = new CompletableFuture<>();
        var edited = new CompletableFuture<Void>();
        var oldRevision = readers.submit(() -> DocumentContentReader.read(server, uri, document, current -> {
          var previous = current.getAst();
          reading.complete(previous);
          edited.join();
          return previous;
        }));
        try {
          assertThat(reading.get(5, TimeUnit.SECONDS)).isSameAs(ast);
          server.openDocument(document, contents.replace("Пример", "Правка"), 6);
        } finally {
          edited.complete(null);
        }
        assertThatThrownBy(() -> oldRevision.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(DocumentContentUnavailableException.class);
        assertThat(document.getAst()).isNotSameAs(ast);
      }
    }
  }

  @Test
  void analyzeFileUsesRecordedEmptyConfigurationAfterRestore() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("analyze-without-metadata")).toRealPath();
    var file = Files.writeString(workspace.resolve("Example.bsl"), "Сообщить(1);");
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri().toString();
    var expected = analyze.analyzeFile(file.toString());
    unregister.unregisterWorkspaceFolder(folder);

    clearInvocations(metadataExecutor, libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class)) {
      register.registerWorkspaceFolder(workspace.toString(), null);
      assertThat(analyze.analyzeFile(file.toString())).isEqualTo(expected);
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor, libraryScanner);
    }
  }


  @Test
  void restoredMcpDiagnosticsUseStoredEmptyResultsAndRecomputeOnMiss() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("mcp-diagnostics-miss")).toRealPath();
    FileUtils.copyDirectory(Path.of("src/test/resources/metadata/catalogOwners").toFile(), workspace.toFile());
    var blank = Files.writeString(workspace.resolve("Blank.bsl"), "");
    var file = Files.writeString(workspace.resolve("Example.bsl"), """
      Процедура Проверка()
        Если Истина Тогда
        КонецЕсли;
      КонецПроцедуры
      """);
    var folder = Absolute.uri(workspace.toFile());
    var client = mock(LanguageClient.class);
    clientHolder.connect(client);

    startWithEmptyBlockDiagnostics(folder);
    var expected = analyze.analyzeFile(file.toString());
    assertThat(expected.diagnostics()).singleElement().satisfies(diagnostic ->
      assertThat(diagnostic.code()).isEqualTo("EmptyCodeBlock"));
    contexts.clear();

    clearInvocations(metadataExecutor, libraryScanner);
    var restored = startWithEmptyBlockDiagnostics(folder);
    try (var tokenizer = mockConstruction(BSLTokenizer.class)) {
      assertThat(analyze.analyzeFile(blank.toString()).diagnostics()).isEmpty();
      assertThat(analyze.analyzeFile(file.toString())).isEqualTo(expected);
      assertThat(tokenizer.constructed()).isEmpty();
    }
    var fileUri = Absolute.uri(file.toFile());
    var database = java.util.Objects.requireNonNull(restored.getReferenceDatabase());
    var document = restored.getDocument(fileUri);
    assertThat(document.hasSnapshotContent()).isFalse();
    database.diagnostics().remove(fileUri);
    assertThat(analyze.analyzeFile(file.toString())).isEqualTo(expected);
    assertThat(document.hasSnapshotContent()).isTrue();
    assertThat(database.diagnostics().find(database.diagnosticKey(), fileUri, document.getContentFingerprint()))
      .isEmpty();
    assertThat(analyze.analyzeFile(file.toString())).isEqualTo(expected);
    verifyNoInteractions(metadataExecutor, libraryScanner);
  }

  private ServerContext startWithEmptyBlockDiagnostics(URI folder) {
    var server = contexts.addWorkspace(folder);
    try (var ignored = WorkspaceContextHolder.forUri(folder)) {
      var options = server.getLanguageServerConfiguration().getDiagnosticsOptions();
      options.setMode(com.github._1c_syntax.bsl.languageserver.configuration.diagnostics.Mode.ONLY);
      options.getParameters().put("EmptyCodeBlock", org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(true));
      options.setAnalyzeOnStart(true);
      server.populateContext();
    }
    return server;
  }

  @Test
  void firstLspOpenOfRestoredWorkspaceWithoutMetadataKeepsTheEditorBuffer() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("editor-without-metadata")).toRealPath();
    var file = Files.writeString(workspace.resolve("Example.bsl"), "Процедура Исходная()\nКонецПроцедуры");
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri().toString();
    unregister.unregisterWorkspaceFolder(folder);

    clearInvocations(metadataExecutor, libraryScanner);
    var uri = Absolute.uri(file.toFile()).toString();
    var buffer = new TextDocumentItem(uri, "bsl", 1, "Процедура Черновик()\nКонецПроцедуры");
    try (var scanner = mockStatic(BSLFiles.class)) {
      register.registerWorkspaceFolder(workspace.toString(), null);
      lsp.didOpen(new DidOpenTextDocumentParams(buffer));
      assertThat(symbols.documentSymbols(file.toString()).symbols()).extracting("name").containsExactly("Черновик");
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor, libraryScanner);
    }
  }

  @Test
  void restoredLspPublishesStartupDiagnosticsAndOpensUnchangedBufferWithoutLoadingMetadata() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("editor-diagnostics")).toRealPath();
    FileUtils.copyDirectory(Path.of("src/test/resources/metadata/moduleVariableCells").toFile(), workspace.toFile());
    var blank = Absolute.uri(Files.writeString(workspace.resolve("Blank.bsl"), "").toFile()).toString();
    var modulePath = workspace.resolve("CommonModules/Поставщик/Ext/Module.bsl");
    var module = Absolute.uri(modulePath.toFile()).toString();
    var source = Files.readString(modulePath);
    var client = mock(LanguageClient.class);
    clientHolder.connect(client);

    var folder = Absolute.uri(workspace.toFile());
    startWithDiagnostics(folder);
    var cold = ArgumentCaptor.forClass(PublishDiagnosticsParams.class);
    verify(client, times(3)).publishDiagnostics(cold.capture());
    assertThat(cold.getAllValues()).filteredOn(result -> result.getUri().equals(blank))
      .singleElement().satisfies(result -> assertThat(result.getDiagnostics()).isEmpty());
    contexts.clear();
    clearInvocations(metadataExecutor, libraryScanner, client);

    try (var scanner = mockStatic(BSLFiles.class); var tokenizer = mockConstruction(BSLTokenizer.class)) {
      var server = contexts.addWorkspace(folder);
      try (var ignored = WorkspaceContextHolder.forUri(folder)) {
        server.getLanguageServerConfiguration().getDiagnosticsOptions().setAnalyzeOnStart(true);
      }
      var pull = lsp.diagnostic(new DocumentDiagnosticParams(new TextDocumentIdentifier(blank))).join();
      assertThat(pull.getLeft().getItems()).isEmpty();
      assertThat(server.isCatalogRestored()).isTrue();
      server.populateContext();
      var hot = ArgumentCaptor.forClass(PublishDiagnosticsParams.class);
      verify(client, times(3)).publishDiagnostics(hot.capture());
      assertThat(hot.getAllValues()).containsExactlyInAnyOrderElementsOf(cold.getAllValues());
      assertThat(workspaceService.symbol(new WorkspaceSymbolParams("")).join().getRight())
        .extracting(org.eclipse.lsp4j.WorkspaceSymbol::getName).contains("НовыйСостав");

      lsp.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(module, "bsl", 7, source)));
      var document = server.getDocument(URI.create(module));
      assertThat(document.isSnapshotDeferred()).isTrue();
      assertThat(document.getContent()).isEqualTo(source);
      assertThat(document.getVersion()).isEqualTo(7);
      lsp.didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(module)));
      assertThat(server.isDocumentOpened(document)).isFalse();
      assertThat(document.isSnapshotDeferred()).isTrue();
      assertThat(tokenizer.constructed()).isEmpty();
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor, libraryScanner);
    }
  }

  @Test
  void watchedFilesRefreshDiagnosticsOfChangedAndLinkedModulesOnly() throws Exception {
    doAnswer(invocation -> {
      invocation.getArgument(0, Runnable.class).run();
      return null;
    }).when(workspaceExecutor).execute(any(Runnable.class));

    var workspace = Files.createDirectory(temp.resolve("watched-diagnostics")).toRealPath();
    FileUtils.copyDirectory(Path.of("src/test/resources/metadata/moduleVariableCells").toFile(), workspace.toFile());
    Files.writeString(workspace.resolve("Unrelated.bsl"), "");
    var changedFile = workspace.resolve("CommonModules/Поставщик/Ext/Module.bsl");
    var changed = Absolute.uri(changedFile.toFile());
    var caller = Absolute.uri(workspace.resolve("CommonModules/Потребитель/Ext/Module.bsl").toFile());
    var client = mock(LanguageClient.class);
    clientHolder.connect(client);
    var server = startWithDiagnostics(Absolute.uri(workspace.toFile()));
    var database = server.getReferenceDatabase();

    clearInvocations(client);
    Files.writeString(changedFile, Files.readString(changedFile).replace("НовыйСостав", "ДругойСостав"));
    notifyFileChange(changed, FileChangeType.Changed);
    var changedResults = ArgumentCaptor.forClass(PublishDiagnosticsParams.class);
    verify(client, times(2)).publishDiagnostics(changedResults.capture());
    assertThat(changedResults.getAllValues()).extracting(PublishDiagnosticsParams::getUri)
      .containsExactlyInAnyOrder(changed.toString(), caller.toString());
    assertThat(database.diagnostics().find(database.diagnosticKey(), changed,
      database.documentFingerprint(changed).orElseThrow())).isPresent();

    clearInvocations(client);
    notifyFileChange(changed, FileChangeType.Changed);
    verifyNoInteractions(client);

    var added = Absolute.uri(Files.writeString(workspace.resolve("Added.bsl"), "").toFile());
    notifyFileChange(added, FileChangeType.Created);
    assertThat(database.diagnostics().find(database.diagnosticKey(), added,
      database.documentFingerprint(added).orElseThrow())).contains(List.of());

    clearInvocations(client);
    Files.delete(Path.of(added));
    notifyFileChange(added, FileChangeType.Deleted);
    verify(client).publishDiagnostics(new PublishDiagnosticsParams(added.toString(), List.of(), 0));
    assertThat(database.documentFingerprint(added)).isEmpty();
  }

  private ServerContext startWithDiagnostics(URI folder) {
    var server = contexts.addWorkspace(folder);
    try (var ignored = WorkspaceContextHolder.forUri(folder)) {
      server.getLanguageServerConfiguration().getDiagnosticsOptions().setAnalyzeOnStart(true);
      server.populateContext();
    }
    return server;
  }

  private void notifyFileChange(URI uri, FileChangeType type) {
    workspaceService.didChangeWatchedFiles(
      new DidChangeWatchedFilesParams(List.of(new FileEvent(uri.toString(), type))));
  }

  @Test
  void restoredGlobalMembersUseCatalogAndPlatformWithoutReadingConfiguration() throws Exception {
    var workspace = Path.of("src/test/resources/metadata/moduleVariableCells").toRealPath();
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri().toString();
    var expectedModule = globalInfo.globalMemberInfo("Поставщик", FileType.BSL, folder, Language.EN);
    var expectedPlatform = globalInfo.globalMemberInfo("Message", FileType.BSL, folder, Language.EN);
    var expectedSearch = globalSearch.globalMemberSearch(FileType.BSL, folder, null, null, Language.EN);
    assertThat(expectedModule.kind()).isEqualTo("PROPERTY");
    assertThat(expectedPlatform.kind()).isEqualTo("FUNCTION");
    unregister.unregisterWorkspaceFolder(folder);

    clearInvocations(metadataExecutor, libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class); var documents = mockConstruction(DocumentContext.class)) {
      register.registerWorkspaceFolder(workspace.toString(), null);
      assertThat(globalInfo.globalMemberInfo("пОСТАВЩИК", FileType.BSL, folder, Language.EN)).isEqualTo(expectedModule);
      assertThat(globalInfo.globalMemberInfo("Message", FileType.BSL, folder, Language.EN)).isEqualTo(expectedPlatform);
      assertThatIllegalArgumentException().isThrownBy(
        () -> globalInfo.globalMemberInfo("Отсутствует", FileType.BSL, folder, null));
      assertThat(globalSearch.globalMemberSearch(FileType.BSL, folder, null, null, Language.EN))
        .isEqualTo(expectedSearch);
      assertThat(documents.constructed()).isEmpty();
      scanner.verifyNoInteractions();
      verifyNoInteractions(metadataExecutor, libraryScanner);
    }
  }

  @Test
  void coldModuleMembersSurviveReleaseOfTheSymbolTree() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("cold-exports")).toRealPath();
    FileUtils.copyDirectory(Path.of("src/test/resources/metadata/moduleVariableCells").toFile(), workspace.toFile());
    var file = workspace.resolve("CommonModules/Поставщик/Ext/Module.bsl");
    Files.writeString(file, """
      Перем Счетчик Экспорт; // Число

      // Возвращает значение.
      // Параметры:
      //  Значение - Число - исходное значение.
      // Возвращаемое значение:
      //  Число - результат.
      Функция ЗначениеДляЗаписи(Значение = 1) Экспорт
          Возврат Значение;
      КонецФункции
      """);
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var server = contexts.getAllContexts().get(folder);
    var document = server.getDocument(Absolute.uri(file.toUri()));
    assertThat(document.isSnapshotDeferred()).isTrue();
    var weakTree = (WeakReference<?>) ReflectionTestUtils.getField(document, "snapshotTree");
    assertThat(weakTree).isNotNull();
    weakTree.clear();

    try (var ignored = WorkspaceContextHolder.forUri(folder)) {
      var ref = registry.resolve("Поставщик", FileType.BSL).orElseThrow();
      var number = registry.resolve("Число", FileType.BSL).orElseThrow();
      try (var tokenizers = mockConstruction(BSLTokenizer.class)) {
        registry.invalidateMembers(ref);
        var member = registry.findMember(ref, MemberKind.METHOD, "значениедлязаписи", FileType.BSL).orElseThrow();
        assertThat(member.hasSourceMethod()).isTrue();
        assertThat(member.returnType()).isEqualTo(number);
        assertThat(member.description()).contains("Возвращает значение.");
        assertThat(member.signatures().getFirst().parameters()).singleElement().satisfies(parameter -> {
          assertThat(parameter.name()).isEqualTo("Значение");
          assertThat(parameter.optional()).isTrue();
          assertThat(parameter.types().refs()).containsExactly(number);
        });
        assertThat(registry.findMember(ref, MemberKind.PROPERTY, "Счетчик", FileType.BSL).orElseThrow().returnType())
          .isEqualTo(number);
        assertThat(tokenizers.constructed()).isEmpty();
      }

      var original = registry.findMember(ref, MemberKind.METHOD, "ЗначениеДляЗаписи", FileType.BSL).orElseThrow();
      server.openDocument(document, "Процедура ИзБуфера() Экспорт\nКонецПроцедуры", 1);
      assertThat(registry.findMember(ref, MemberKind.METHOD, "ЗначениеДляЗаписи", FileType.BSL)).isEmpty();
      assertThat(original.getSourceSymbol()).isEmpty();
      var edited = registry.findMember(ref, MemberKind.METHOD, "ИзБуфера", FileType.BSL).orElseThrow();
      assertThat(edited.getSourceSymbol()).containsSame(document.getSymbolTree().getMethodSymbol("ИзБуфера").orElseThrow());

      server.closeDocument(document);
      assertThat(registry.findMember(ref, MemberKind.METHOD, "ИзБуфера", FileType.BSL)).isEmpty();
      assertThat(registry.findMember(ref, MemberKind.METHOD, "ЗначениеДляЗаписи", FileType.BSL)).isPresent();

      server.removeDocument(document.getUri());
      assertThat(registry.findMember(ref, MemberKind.METHOD, "ЗначениеДляЗаписи", FileType.BSL)).isEmpty();
    }
  }

  @Test
  void registeringRestoredModuleMembersDoesNotConstructDocuments() throws Exception {
    var workspace = Path.of("src/test/resources/metadata/moduleVariableCells").toRealPath();
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var expected = typeInfo.typeInfo("Поставщик", FileType.BSL, folder.toString(), null);
    assertThat(expected.methods()).extracting("name").contains("НовыйСостав");
    unregister.unregisterWorkspaceFolder(folder.toString());
    register.registerWorkspaceFolder(workspace.toString(), null);

    var server = contexts.getAllContexts().get(folder);
    try (var documents = mockConstruction(DocumentContext.class);
         var parser = mockConstruction(BSLTokenizer.class)) {
      server.prepareSnapshotServices();
      assertThat(documents.constructed()).isEmpty();
      assertThat(parser.constructed()).isEmpty();
    }
    assertThat(typeInfo.typeInfo("Поставщик", FileType.BSL, folder.toString(), null)).isEqualTo(expected);
  }

  @Test
  void firstTypeInfoAfterRestoreDoesNotScanBslSources() throws Exception {
    var workspace = Path.of("src/test/resources/metadata/moduleVariableCells").toRealPath();
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var expected = typeInfo.typeInfo("Поставщик", FileType.BSL, folder.toString(), null);
    assertThat(expected.methods()).extracting("name").contains("НовыйСостав");
    unregister.unregisterWorkspaceFolder(folder.toString());
    register.registerWorkspaceFolder(workspace.toString(), null);

    var server = contexts.getAllContexts().get(folder);
    var otherUri = Absolute.uri(workspace.resolve("CommonModules/Потребитель/Ext/Module.bsl").toUri());
    var otherModule = server.getDocument(otherUri);
    assertThat(otherModule.isSnapshotDeferred()).isTrue();
    clearInvocations(libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class)) {
      assertThat(typeInfo.typeInfo("Поставщик", FileType.BSL, folder.toString(), null)).isEqualTo(expected);
      scanner.verifyNoInteractions();
      verifyNoInteractions(libraryScanner);
      assertThat(otherModule.isSnapshotDeferred()).isTrue();
    }
  }

  @Test
  void namedMethodTextUsesOnlyTheMatchingFileAfterRestore() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("text")).toRealPath();
    var file = workspace.resolve("Text.bsl");
    var body = "Процедура Проверка() Экспорт\r\n    Сообщить(1);\r\nКонецПроцедуры";
    Files.writeString(file, " // Описание.\r\n    // Вторая строка.\r\n" + body);
    Files.writeString(workspace.resolve("Other.bsl"), "Процедура Другая()\nКонецПроцедуры");
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var path = file.toString();
    // Positional lookup uses the ordinary symbol tree and serves as the reference response.
    var ordinary = text.symbolText(path, null, null, 2, 12);
    assertThat(ordinary.matches()).singleElement().satisfies(match -> {
      assertThat(match.text()).isEqualTo(body.replace("\r\n", "\n"));
      assertThat(match.description()).isEqualTo("// Описание.\n// Вторая строка.");
    });
    unregister.unregisterWorkspaceFolder(folder.toString());
    clearInvocations(metadataExecutor);
    register.registerWorkspaceFolder(workspace.toString(), null);
    var server = contexts.getAllContexts().get(folder);
    assertThat(server.getDocument(Absolute.uri(file.toFile())).isSnapshotDeferred()).isTrue();
    try (var documents = mockConstruction(DocumentContext.class)) {
      assertThat(text.symbolText(path, "пРОВЕРКа", "$module", null, null)).isEqualTo(ordinary);
      assertThat(text.symbolText(path, "Отсутствует", null, null, null).matches()).isEmpty();
      assertThat(documents.constructed()).isEmpty();
      verifyNoInteractions(metadataExecutor);
    }
    Files.writeString(file, body.replace("Сообщить(1)", "Сообщить(2)")
      + "\nПроцедура Отсутствует()\nКонецПроцедуры");
    assertThatThrownBy(() -> text.symbolText(path, "Отсутствует", null, null, null))
      .isInstanceOf(DocumentContentUnavailableException.class);
    doAnswer(invocation -> {
      invocation.getArgument(0, Runnable.class).run();
      return null;
    }).when(workspaceExecutor).execute(any(Runnable.class));
    notifyFileChange(Absolute.uri(file.toFile()), FileChangeType.Changed);
    assertThat(text.symbolText(path, "Отсутствует", null, null, null).matches()).hasSize(1);
    assertThat(text.symbolText(path, "Проверка", null, null, null).matches()).singleElement()
      .satisfies(match -> {
        assertThat(match.description()).isNull();
        assertThat(match.text()).contains("Сообщить(2)");
      });
  }

  @Test
  void unregisterAfterRestoreDoesNotMaterializeDocuments() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("unregister")).toRealPath();
    Files.writeString(workspace.resolve("Example.bsl"), "Процедура Проверка()\nКонецПроцедуры");
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    unregister.unregisterWorkspaceFolder(folder.toString());
    register.registerWorkspaceFolder(workspace.toString(), null);

    try (var documents = mockConstruction(DocumentContext.class)) {
      var result = unregister.unregisterWorkspaceFolder(folder.toString());
      assertThat(result.workspaceFolder().uri()).isEqualTo(folder);
      assertThat(documents.constructed()).isEmpty();
    }
  }

  @Test
  void trustedRestoreAnswersFromSnapshotWithoutReadingSource() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("workspace")).toRealPath();
    var file = workspace.resolve("Example.bsl");
    Files.writeString(file, """
      Функция Сумма(Значение) Экспорт
          Возврат Значение + 1;
      КонецФункции

      Процедура Проверка() Экспорт
          Число = Сумма(2);
      КонецПроцедуры
      """);

    var registered = register.registerWorkspaceFolder(workspace.toString(), null);
    var expectedSymbols = symbols.documentSymbols(file.toString());
    var expectedDefinition = definition.definition(file.toString(), 5, 14);
    var expectedReferences = references.findReferences(file.toString(), 0, 9);
    assertThat(expectedSymbols.symbols()).hasSize(2);
    assertThat(expectedDefinition.definitions()).hasSize(1);
    assertThat(expectedReferences.referencesCount()).isEqualTo(2);
    unregister.unregisterWorkspaceFolder(registered.workspaceFolder().uri().toString());

    // The revision is deliberately trusted; a rebuild or parse cannot use this deleted source.
    Files.delete(file);
    clearInvocations(libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class); var parser = mockConstruction(BSLTokenizer.class)) {
      try (var documents = mockConstruction(DocumentContext.class)) {
        register.registerWorkspaceFolder(workspace.toString(), null);
        assertThat(documents.constructed()).isEmpty();
      }
      var uri = Absolute.uri(file.toFile());
      var server = contexts.getServerContext(uri).orElseThrow();
      var document = server.getDocument(uri);
      assertThat(document).isNotNull();
      assertThat(document.isSnapshotDeferred()).isTrue();
      assertThat(symbols.documentSymbols(file.toString())).isEqualTo(expectedSymbols);
      assertThat(definition.definition(file.toString(), 5, 14)).isEqualTo(expectedDefinition);
      assertThat(references.findReferences(file.toString(), 0, 9)).isEqualTo(expectedReferences);
      var id = new TextDocumentIdentifier(uri.toString());
      assertThat(lsp.documentSymbol(new DocumentSymbolParams(id)).join()).hasSize(2);
      var target = lsp.definition(new DefinitionParams(id, new Position(5, 14))).join();
      assertThat(target.isLeft() ? target.getLeft() : target.getRight()).hasSize(1);
      assertThat(lsp.references(new ReferenceParams(id, new Position(0, 9), new ReferenceContext(true))).join())
        .hasSize(2);
      assertThat(document.isSnapshotDeferred()).isTrue();
      scanner.verifyNoInteractions();
      verifyNoInteractions(libraryScanner);
      assertThat(parser.constructed()).isEmpty();
    }
  }

  @Test
  void firstCallHierarchyUsesOnlyDeclarationsAndOccurrencesFromSnapshot() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("call-hierarchy")).toRealPath();
    var fixture = Path.of("src/test/resources/metadata/moduleVariableCells");
    try (var files = Files.walk(fixture)) {
      for (var xml : files.filter(file -> file.toString().endsWith(".xml")).toList()) {
        var copy = workspace.resolve(fixture.relativize(xml));
        Files.createDirectories(copy.getParent());
        Files.copy(xml, copy);
      }
    }
    var file = workspace.resolve("CommonModules/Поставщик/Ext/Module.bsl");
    var caller = workspace.resolve("CommonModules/Потребитель/Ext/Module.bsl");
    Files.createDirectories(file.getParent());
    Files.createDirectories(caller.getParent());
    Files.writeString(file, """
      #Область ПубличныйИнтерфейс
      Процедура НачальныйВызов()
          ПромежуточныйВызов();
          ПромежуточныйВызов();
      КонецПроцедуры

      Процедура ПромежуточныйВызов() Экспорт
          КонечныйВызов();
          Потребитель.ПринятьДанные();
          Потребитель.ЗакрытыйМетод();
          Потребитель.МетодОтсутствует();
      КонецПроцедуры
      #КонецОбласти

      Процедура КонечныйВызов()
      КонецПроцедуры
      """);
    Files.writeString(caller, """
      Процедура ПринятьДанные() Экспорт
          Поставщик.ПромежуточныйВызов();
      КонецПроцедуры

      Процедура ЗакрытыйМетод()
      КонецПроцедуры
      """);

    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var cold = hierarchy.callHierarchy(file.toString(), 2, 5);
    assertThat(cold.target()).extracting(CallHierarchyItemDto::name).isEqualTo("ПромежуточныйВызов");
    assertThat(cold.target().kind()).isEqualTo("Function");
    assertThat(cold.incoming()).extracting(call -> call.item().name())
      .containsExactly("НачальныйВызов", "ПринятьДанные");
    assertThat(cold.incoming().getFirst().ranges()).hasSize(2);
    assertThat(cold.outgoing()).extracting(call -> call.item().name())
      .containsExactly("КонечныйВызов", "ПринятьДанные");
    var externalCall = hierarchy.callHierarchy(caller.toString(), 1, 15);
    assertThat(externalCall.target()).isEqualTo(cold.target());
    assertThat(externalCall.incoming()).isEmpty();
    assertThat(externalCall.outgoing()).isEmpty();
    var noTarget = hierarchy.callHierarchy(file.toString(), 3, 0);
    assertThat(noTarget.target()).isNull();
    unregister.unregisterWorkspaceFolder(folder.toString());

    // In the trusted-revision test, both files must be dispensable to the cached query.
    Files.delete(file);
    Files.delete(caller);
    clearInvocations(metadataExecutor, libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class); var parser = mockConstruction(BSLTokenizer.class)) {
      register.registerWorkspaceFolder(workspace.toString(), null);
      assertThat(hierarchy.callHierarchy(file.toString(), 2, 5)).isEqualTo(cold);
      var selection = cold.target().range();
      assertThat(hierarchy.callHierarchy(file.toString(), selection.startLine(), selection.startCharacter()))
        .isEqualTo(cold);
      assertThat(hierarchy.callHierarchy(caller.toString(), 1, 15)).isEqualTo(externalCall);
      assertThat(hierarchy.callHierarchy(file.toString(), 3, 0)).isEqualTo(noTarget);
      verifyNoInteractions(metadataExecutor, libraryScanner);
      scanner.verifyNoInteractions();
      assertThat(parser.constructed()).isEmpty();
    }
  }

  @Test
  void createdAndChangedFilesUpdateRestoredIndexWithoutRebuildingOtherDocuments() throws Exception {
    // Run the file notifications in the thread that observes index and scanner calls.
    doAnswer(invocation -> {
      invocation.getArgument(0, Runnable.class).run();
      return null;
    }).when(workspaceExecutor).execute(any(Runnable.class));

    var workspace = Files.createDirectory(temp.resolve("created-file")).toRealPath();
    var oldFile = workspace.resolve("Old.bsl");
    Files.writeString(oldFile, "Процедура Старая() Экспорт\nКонецПроцедуры");
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var oldSymbols = symbols.documentSymbols(oldFile.toString());
    var oldReferences = references.findReferences(oldFile.toString(), 0, 12);
    unregister.unregisterWorkspaceFolder(folder.toString());
    register.registerWorkspaceFolder(workspace.toString(), null);

    var server = contexts.getAllContexts().get(folder);
    var oldDocument = server.getDocument(Absolute.uri(oldFile.toFile()));
    assertThat(oldDocument.isSnapshotDeferred()).isTrue();
    // A rebuild cannot silently parse the existing source after this point.
    Files.delete(oldFile);
    var newFile = workspace.resolve("New.bsl");
    var source = """
      Функция Новая(Значение) Экспорт
          Возврат Значение + 1;
      КонецФункции
      Процедура Вызов()
          Итог = Новая(2);
      КонецПроцедуры
      """;
    Files.writeString(newFile, source);
    var newUri = Absolute.uri(newFile.toFile()).toString();
    var created = new DidChangeWatchedFilesParams(List.of(new FileEvent(newUri, FileChangeType.Created)));
    clearInvocations(libraryScanner);
    try (var scanner = mockStatic(BSLFiles.class)) {
      workspaceService.didChangeWatchedFiles(created);
      var newSymbols = symbols.documentSymbols(newFile.toString());
      var newReferences = references.findReferences(newFile.toString(), 0, 9);
      assertThat(newSymbols.symbols()).extracting("name").containsExactly("Новая", "Вызов");
      assertThat(newReferences.referencesCount()).isEqualTo(2);
      workspaceService.didChangeWatchedFiles(created);
      assertThat(symbols.documentSymbols(newFile.toString())).isEqualTo(newSymbols);
      assertThat(references.findReferences(newFile.toString(), 0, 9)).isEqualTo(newReferences);

      Files.writeString(newFile, source.replace("Новая", "Обновлённая"));
      workspaceService.didChangeWatchedFiles(
        new DidChangeWatchedFilesParams(List.of(new FileEvent(newUri, FileChangeType.Changed))));
      assertThat(symbols.documentSymbols(newFile.toString()).symbols()).extracting("name")
        .containsExactly("Обновлённая", "Вызов");
      assertThat(references.findReferences(newFile.toString(), 0, 9).referencesCount()).isEqualTo(2);
      assertThat(symbols.documentSymbols(oldFile.toString())).isEqualTo(oldSymbols);
      assertThat(references.findReferences(oldFile.toString(), 0, 12)).isEqualTo(oldReferences);
      assertThat(oldDocument.isSnapshotDeferred()).isTrue();
      scanner.verifyNoInteractions();
      verifyNoInteractions(libraryScanner);
    }
  }

  @Test
  void closingAnEditedBufferRestoresTheOnDiskSymbols() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("editor")).toRealPath();
    var file = workspace.resolve("Example.bsl");
    var original = "Процедура Исходная() Экспорт\nКонецПроцедуры";
    Files.writeString(file, original);
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    unregister.unregisterWorkspaceFolder(folder.toString());
    register.registerWorkspaceFolder(workspace.toString(), null);
    var server = contexts.getAllContexts().get(folder);
    var uri = Absolute.uri(file.toFile());
    try (var ignored = WorkspaceContextHolder.forUri(folder)) {
      var document = server.addDocument(uri);
      server.openDocument(document, original.replace("Исходная", "Правка"), 1);
      assertThat(symbols.documentSymbols(file.toString()).symbols()).extracting("name").containsExactly("Правка");
      assertThat(hierarchy.callHierarchy(file.toString(), 0, 12).target().name()).isEqualTo("Правка");
      server.closeDocument(document);
      assertThat(document.isSnapshotDeferred()).isTrue();
      assertThat(symbols.documentSymbols(file.toString()).symbols()).extracting("name").containsExactly("Исходная");
      assertThat(hierarchy.callHierarchy(file.toString(), 0, 12).target().name()).isEqualTo("Исходная");
      var hover = lsp.hover(new HoverParams(new TextDocumentIdentifier(uri.toString()), new Position(0, 12))).join();
      assertThat(hover).isNotNull();
      assertThat(document.isSnapshotDeferred()).isTrue();
      server.openDocument(document, original, 2);
      Files.delete(file);
      server.closeDocument(document);
      assertThat(server.getDocument(uri)).isNull();
      assertThat(server.getReferenceDatabase().outline(uri)).isEmpty();
    }
  }

  @Test
  void openingBeforeColdPopulationKeepsTheBufferAndDoesNotPublishIt() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("early-editor")).toRealPath();
    var file = workspace.resolve("Buffer.bsl");
    var original = "Процедура Исходная() Экспорт\nКонецПроцедуры";
    Files.writeString(file, original);
    var folder = workspace.toUri();
    var server = contexts.addWorkspace(folder);
    try (var ignored = WorkspaceContextHolder.forUri(folder)) {
      try (var scanner = mockStatic(BSLFiles.class)) {
        server.preparePersistentEditor();
        scanner.verifyNoInteractions();
      }
      var document = server.addDocument(Absolute.uri(file.toFile()));
      server.openDocument(document, original.replace("Исходная", "Правка"), 1);
      server.populateContext();
      assertThat(symbols.documentSymbols(file.toString()).symbols()).extracting("name").containsExactly("Правка");
    }
    contexts.clear();
    clearInvocations(libraryScanner);
    register.registerWorkspaceFolder(workspace.toString(), null);
    assertThat(symbols.documentSymbols(file.toString()).symbols()).extracting("name").containsExactly("Исходная");
    verify(libraryScanner).scan(any(), eq(workspace));
  }

  @Test
  void cachedSourceMemberResolvesItsRevisionAndKeepsOneScriptDefinedAt() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("cached-member")).toRealPath();
    var source = """
      // Возвращает число.
      Функция Прочитать(Значение = 1) Экспорт
          Возврат Значение;
      КонецФункции
      """;
    var file = Files.writeString(workspace.resolve("Module.os"), source);
    var uri = Absolute.uri(file.toFile());
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var server = contexts.getAllContexts().get(folder);
    try (var ignored = WorkspaceContextHolder.forUri(folder)) {
      var document = server.getDocument(uri);
      var ref = registry.resolve("Module", FileType.OS).orElseThrow();
      var member = registry.findMember(ref, MemberKind.METHOD, "Прочитать", FileType.OS).orElseThrow();
      var declaration = (SourceDefinedSymbol) member.getSourceSymbol().orElseThrow();
      var start = declaration.getSelectionRange().getStart();
      var resolved = document.memberSourceRevision().resolve(null, declaration.getName(),
        declaration.getSymbolKind(), start.getLine(), start.getCharacter());
      assertThat(resolved.getSelectionRange()).isEqualTo(declaration.getSelectionRange());
      assertThat(member.getSymbolDescription().getPurposeDescription()).contains("Возвращает число");
      assertThat(member.displayName(Language.EN)).isEqualTo("Прочитать");
      assertThat(typeInfo.typeInfo("Module", FileType.OS, folder.toString(), Language.EN).definedAt())
        .isEqualTo(uri.toString());

      server.openDocument(document, source.replace("Прочитать", "ПрочитатьИзРедактора"), 1);
      assertThat(member.getSourceSymbol()).isEmpty();
      var updated = registry.findMember(ref, MemberKind.METHOD, "ПрочитатьИзРедактора", FileType.OS).orElseThrow();
      assertThat(updated.getSourceSymbol()).containsSame(
        document.getSymbolTree().getMethodSymbol("ПрочитатьИзРедактора").orElseThrow());
    }
  }

  @Test
  @Timeout(30)
  void recursiveLibraryReturnTypeSurvivesTrustedRestore() throws Exception {
    var workspace = Files.createDirectory(temp.resolve("library")).toRealPath();
    var one = workspace.resolve("a.os");
    Files.writeString(workspace.resolve("lib.config"), """
      <package-def>
        <module name="Первый" file="a.os"/>
        <module name="Второй" file="b.os"/>
      </package-def>
      """);
    Files.writeString(one, """
      Функция Расчет(Флаг) Экспорт
          Если Флаг Тогда
              Возврат 1;
          КонецЕсли;
          Возврат Второй.Расчет(Истина);
      КонецФункции
      Процедура Проба()
          Итог = Расчет(Ложь);
      КонецПроцедуры
      """);
    Files.writeString(workspace.resolve("b.os"), """
      Функция Расчет(Флаг) Экспорт
          Возврат Первый.Расчет(Флаг);
      КонецФункции
      """);
    var folder = register.registerWorkspaceFolder(workspace.toString(), null).workspaceFolder().uri();
    var expected = types.typeAtPosition(one.toString(), 7, 6);
    assertThat(expected.types()).contains("Число");
    var library = globalInfo.globalMemberInfo("Первый", FileType.OS, folder.toString(), null);
    assertThat(library.kind()).isEqualTo("PROPERTY");
    unregister.unregisterWorkspaceFolder(folder.toString());
    clearInvocations(metadataExecutor, libraryScanner);
    Files.delete(workspace.resolve("lib.config"));
    register.registerWorkspaceFolder(workspace.toString(), null);
    assertThat(types.typeAtPosition(one.toString(), 7, 6)).isEqualTo(expected);
    assertThat(globalInfo.globalMemberInfo("Первый", FileType.OS, folder.toString(), null)).isEqualTo(library);
    verifyNoInteractions(metadataExecutor, libraryScanner);
  }
}
