/*
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.mcp;

import com.github._1c_syntax.bsl.languageserver.MainApplication;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.DocumentSymbolsTool;
import com.github._1c_syntax.bsl.languageserver.references.model.ManagedSnapshotDelta;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledOnOs(OS.WINDOWS)
@SpringBootTest(classes = MainApplication.class, properties = {
  "spring.main.web-application-type=servlet",
  "logging.level.com.github._1c_syntax.bsl.languageserver.mcp.HubWorkspaceService=DEBUG"
})
@ActiveProfiles({"mcp", "mcp-streamable", "hub-managed"})
class HubExternalWorkspaceServiceTest {
  private static final String OWNER = UUID.randomUUID().toString();
  private static final String TOKEN = UUID.randomUUID().toString();
  private static final Path ROOT = fixtureRoot();

  @MockitoBean
  private ServerEndpointExporter serverEndpointExporter;

  @Autowired
  private HubWorkspaceService service;
  @Autowired
  private DocumentSymbolsTool symbols;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("BSL_HUB_EXTERNAL_ROOTS", () -> "1");
    registry.add("BSL_HUB_WORKSPACE_ROOT", () -> ROOT.resolve("data").resolve("managed").toString());
    registry.add("BSL_HUB_CACHE_ROOT", () -> ROOT.resolve("data").resolve("snapshots").toString());
    registry.add("BSL_HUB_CONTROL_TOKEN_FILE", () -> ROOT.resolve("data").resolve("token").toString());
    registry.add("bsl.index.enabled", () -> "true");
  }

  private static Path fixtureRoot() {
    try {
      var root = Files.createTempDirectory("hub-external-#-").toRealPath();
      var data = Files.createDirectory(root.resolve("data"));
      Files.createDirectory(data.resolve("managed"));
      Files.createDirectory(data.resolve("snapshots"));
      Files.writeString(data.resolve("token"), TOKEN);
      return root;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  @AfterAll
  static void removeFixture() throws IOException {
    FileSystemUtils.deleteRecursively(ROOT);
  }

  @Test
  @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
  void externalRootCanonicalizesFileUriForLookupAndDelta() throws Exception {
    var projectRoot = Files.createDirectories(ROOT.resolve("Проект #1").resolve("Documents").resolve("Поступление").resolve("Ext"));
    var externalDir = ROOT.resolve("Проект #1");
    var source = Files.writeString(projectRoot.resolve("ManagerModule.bsl"),
      "Процедура Записать()\n    Значение = 1;\nКонецПроцедуры");

    var key = new HubWorkspaceService.Key(new HubWorkspaceService.Project(OWNER, "external-test"), UUID.randomUUID().toString());
    var v1 = digest("v1");
    var initialRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), v1, false, null, false);
    service.prepare(key, initialRequest);
    var ready = await(() -> service.status(key), "building");
    assertThat(ready.phase()).isEqualTo("ready");
    assertThat(ready.mode()).isEqualTo("full");

    var scope = new HubWorkspaceService.ReadScope(OWNER, null, null);
    var exactPath = source.toString();
    var result = service.read(scope, Map.of("file", exactPath), false, () -> symbols.documentSymbols(exactPath));
    assertThat(result.symbols()).hasSize(1);

    // Lowercase drive letter on Windows must also resolve to the canonical indexed URI.
    var lowerDrive = Character.toLowerCase(exactPath.charAt(0)) + exactPath.substring(1);
    var lowerResult = service.read(scope, Map.of("file", lowerDrive), false, () -> symbols.documentSymbols(lowerDrive));
    assertThat(lowerResult.symbols()).hasSize(1);

    // Private procedure delta on external root must also find the canonical URI in managed_sources.
    service.release(key, new HubWorkspaceService.Release(initialRequest.generation(), initialRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var before = ManagedSnapshotDelta.hash(source);
    Files.writeString(source, "Процедура Записать()\n    Значение = 2;\nКонецПроцедуры");
    var delta = new ManagedSnapshotDelta(v1, ready.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Documents/Поступление/Ext/ManagerModule.bsl", "modify", before, ManagedSnapshotDelta.hash(source))));
    var deltaRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v2"), false, delta, false);
    service.prepare(key, deltaRequest);
    var updated = await(() -> service.status(key), "building");
    assertThat(updated.phase()).isEqualTo("ready");
    assertThat(updated.mode()).isEqualTo("delta");
    assertThat(updated.documentsRead()).isEqualTo(1);

    var afterDelta = service.read(scope, Map.of("file", exactPath), false, () -> symbols.documentSymbols(exactPath));
    assertThat(afterDelta.symbols()).hasSize(1);

    // Adding a single new .bsl file via delta must be incremental (mode=delta, read=1, docs=2).
    service.release(key, new HubWorkspaceService.Release(deltaRequest.generation(), deltaRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var addedFile = Files.writeString(externalDir.resolve("NewCopy.bsl"), "Процедура Новая()\nКонецПроцедуры");
    var addDelta = new ManagedSnapshotDelta(deltaRequest.publishedVersion(), updated.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("NewCopy.bsl", "add", null, ManagedSnapshotDelta.hash(addedFile))));
    var addRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v3"), false, addDelta, false);
    service.prepare(key, addRequest);
    var afterAdd = await(() -> service.status(key), "building");
    assertThat(afterAdd.phase()).isEqualTo("ready");
    assertThat(afterAdd.mode()).isEqualTo("delta");
    assertThat(afterAdd.documents()).isEqualTo(2);
    assertThat(afterAdd.documentsRead()).isEqualTo(1);

    // Adding an unreferenced stray XML file (delta=null) must reuse previous verified snapshot (read=0).
    service.release(key, new HubWorkspaceService.Release(addRequest.generation(), addRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    Files.writeString(externalDir.resolve("Configuration - Copy.xml"), "<Unreferenced/>");
    var strayXmlRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v4"), false, null, false);
    service.prepare(key, strayXmlRequest);
    var afterStrayXml = await(() -> service.status(key), "building");
    assertThat(afterStrayXml.phase()).isEqualTo("ready");
    assertThat(afterStrayXml.mode()).isEqualTo("delta");
    assertThat(afterStrayXml.documents()).isEqualTo(2);
    assertThat(afterStrayXml.documentsRead()).isEqualTo(0);

    // Deleting the added .bsl file via delta must also be incremental (mode=delta, read=0, docs=1).
    service.release(key, new HubWorkspaceService.Release(strayXmlRequest.generation(), strayXmlRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var deletedHash = ManagedSnapshotDelta.hash(addedFile);
    Files.delete(addedFile);
    var delDelta = new ManagedSnapshotDelta(strayXmlRequest.publishedVersion(), afterStrayXml.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("NewCopy.bsl", "delete", deletedHash, null)));
    var delRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v5"), false, delDelta, false);
    service.prepare(key, delRequest);
    var afterDelete = await(() -> service.status(key), "building");
    assertThat(afterDelete.phase()).isEqualTo("ready");
    assertThat(afterDelete.mode()).isEqualTo("delta");
    assertThat(afterDelete.documents()).isEqualTo(1);
    assertThat(afterDelete.documentsRead()).isEqualTo(0);

    // Fast startup (trustExistingSnapshot=true) restores the verified snapshot without walking the tree,
    // and a subsequent upsert/delete delta without previousSha256 still works incrementally.
    service.release(key, new HubWorkspaceService.Release(delRequest.generation(), delRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var fastRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v6"), false, null, true);
    service.prepare(key, fastRequest);
    var fastReady = await(() -> service.status(key), "building");
    assertThat(fastReady.phase()).isEqualTo("ready");
    assertThat(fastReady.mode()).isEqualTo("restore");
    assertThat(fastReady.documents()).isEqualTo(1);
    assertThat(fastReady.documentsRead()).isEqualTo(0);
    assertThat(fastReady.snapshot()).isEqualTo(afterDelete.snapshot());

    service.release(key, new HubWorkspaceService.Release(fastRequest.generation(), fastRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var fastAdded = Files.writeString(externalDir.resolve("FastAdded.bsl"), "Процедура Быстрая()\nКонецПроцедуры");
    var upsertDelta = new ManagedSnapshotDelta(fastRequest.publishedVersion(), fastReady.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("FastAdded.bsl", "upsert", null, ManagedSnapshotDelta.hash(fastAdded))));
    var upsertRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v7"), false, upsertDelta, false);
    service.prepare(key, upsertRequest);
    var afterUpsert = await(() -> service.status(key), "building");
    assertThat(afterUpsert.phase()).isEqualTo("ready");
    assertThat(afterUpsert.mode()).isEqualTo("delta");
    assertThat(afterUpsert.documents()).isEqualTo(2);
    assertThat(afterUpsert.documentsRead()).isEqualTo(1);
    // In-place move must keep a single verified snapshot directory and immediately serve the newly added file.
    var cacheDir = service.instanceCache(key, false);
    try (var dirs = Files.list(cacheDir)) {
      assertThat(dirs.toList()).containsExactly(cacheDir.resolve(ManagedSnapshotDelta.snapshotDirectory(afterUpsert.snapshot())));
    }
    assertThat(cacheDir.resolve(ManagedSnapshotDelta.snapshotDirectory(afterUpsert.snapshot())).resolve("index.sqlite.verified"))
      .isRegularFile();
    assertThat(service.read(scope, Map.of("file", fastAdded.toString()), false,
      () -> symbols.documentSymbols(fastAdded.toString())).symbols()).hasSize(1);

    // Adding a private procedure to an existing module must still apply as an incremental delta.
    service.release(key, new HubWorkspaceService.Release(upsertRequest.generation(), upsertRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    Files.writeString(source,
      "Процедура Записать()\n    Значение = 3;\nКонецПроцедуры\n\nПроцедура НоваяПриватная()\nКонецПроцедуры");
    var privateAddDelta = new ManagedSnapshotDelta(upsertRequest.publishedVersion(), afterUpsert.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Documents/Поступление/Ext/ManagerModule.bsl", "upsert", null, ManagedSnapshotDelta.hash(source))));
    var privateAddRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v7b"), false, privateAddDelta, false);
    service.prepare(key, privateAddRequest);
    var afterPrivateAdd = await(() -> service.status(key), "building");
    assertThat(afterPrivateAdd.phase()).isEqualTo("ready");
    assertThat(afterPrivateAdd.mode()).isEqualTo("delta");
    assertThat(afterPrivateAdd.documentsRead()).isEqualTo(1);
    assertThat(service.read(scope, Map.of("file", exactPath), false, () -> symbols.documentSymbols(exactPath)).symbols()).hasSize(2);

    // Adding an Export procedure changes the external interface -> atomic delta must roll back cleanly and rebuild full.
    service.release(key, new HubWorkspaceService.Release(privateAddRequest.generation(), privateAddRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    Files.writeString(source,
      "Процедура Записать()\n    Значение = 3;\nКонецПроцедуры\n\nПроцедура НоваяПриватная()\nКонецПроцедуры\n\nПроцедура Экспортная() Экспорт\nКонецПроцедуры");
    var exportAddDelta = new ManagedSnapshotDelta(privateAddRequest.publishedVersion(), afterPrivateAdd.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Documents/Поступление/Ext/ManagerModule.bsl", "upsert", null, ManagedSnapshotDelta.hash(source))));
    var exportAddRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v7c"), false, exportAddDelta, false);
    service.prepare(key, exportAddRequest);
    var afterExportAdd = await(() -> service.status(key), "building");
    assertThat(afterExportAdd.phase()).isEqualTo("ready");
    assertThat(afterExportAdd.mode()).isEqualTo("full");
    assertThat(service.read(scope, Map.of("file", exactPath), false, () -> symbols.documentSymbols(exactPath)).symbols()).hasSize(3);

    service.release(key, new HubWorkspaceService.Release(exportAddRequest.generation(), exportAddRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    Files.delete(fastAdded);
    var bareDelDelta = new ManagedSnapshotDelta(exportAddRequest.publishedVersion(), afterExportAdd.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("FastAdded.bsl", "delete", null, null)));
    var bareDelRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v8"), false, bareDelDelta, false);
    service.prepare(key, bareDelRequest);
    var afterBareDelete = await(() -> service.status(key), "building");
    assertThat(afterBareDelete.phase()).isEqualTo("ready");
    assertThat(afterBareDelete.mode()).isEqualTo("delta");
    assertThat(afterBareDelete.documents()).isEqualTo(1);
    assertThat(afterBareDelete.documentsRead()).isEqualTo(0);

    service.release(key, new HubWorkspaceService.Release(bareDelRequest.generation(), bareDelRequest.operationId(), true));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");
  }

  @Test
  @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
  void externalRootUnreferencedXmlUpsertAndDeleteInsideDelta() throws Exception {
    var externalDir = ROOT.resolve("ProjektXml1");
    FileSystemUtils.copyRecursively(Path.of("src/test/resources/metadata/commonModuleCalls"), externalDir);

    var key = new HubWorkspaceService.Key(new HubWorkspaceService.Project(OWNER, "external-test-xml"), UUID.randomUUID().toString());
    var v1 = digest("v1");
    var initialRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), v1, false, null, false);
    service.prepare(key, initialRequest);
    var ready = await(() -> service.status(key), "building");
    assertThat(ready.phase()).isEqualTo("ready");
    assertThat(ready.mode()).isEqualTo("full");
    int initialDocs = ready.documents();
    assertThat(initialDocs).isGreaterThan(1);

    // Upsert of top-level unreferenced XML (Configuration - Copy.xml) and unreferenced MDO XML
    // inside a real 1C metadata group folder -> fast O(1) delta (read=0).
    service.release(key, new HubWorkspaceService.Release(initialRequest.generation(), initialRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var copyXml = Files.writeString(externalDir.resolve("Configuration - Copy.xml"), "<Unref/>");
    var strayMdoXml = Files.writeString(
      externalDir.resolve("CommonModules").resolve("НеподключенныйМодуль.xml"), "<UnrefMdo/>");
    var delta1 = new ManagedSnapshotDelta(v1, ready.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Configuration - Copy.xml", "upsert", null, ManagedSnapshotDelta.hash(copyXml)),
      new ManagedSnapshotDelta.Change("CommonModules/НеподключенныйМодуль.xml", "upsert", null, ManagedSnapshotDelta.hash(strayMdoXml))));
    var deltaRequest1 = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v2"), false, delta1, false);
    service.prepare(key, deltaRequest1);
    var afterUpsert = await(() -> service.status(key), "building");
    assertThat(afterUpsert.phase()).isEqualTo("ready");
    assertThat(afterUpsert.mode()).isEqualTo("delta");
    assertThat(afterUpsert.documents()).isEqualTo(initialDocs);
    assertThat(afterUpsert.documentsRead()).isEqualTo(0);

    // Delete of both unreferenced XMLs inside delta -> fast O(1) delta (read=0).
    service.release(key, new HubWorkspaceService.Release(deltaRequest1.generation(), deltaRequest1.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    Files.delete(copyXml);
    Files.delete(strayMdoXml);
    var delta2 = new ManagedSnapshotDelta(deltaRequest1.publishedVersion(), afterUpsert.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Configuration - Copy.xml", "delete", null, null),
      new ManagedSnapshotDelta.Change("CommonModules/НеподключенныйМодуль.xml", "delete", null, null)));
    var deltaRequest2 = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v3"), false, delta2, false);
    service.prepare(key, deltaRequest2);
    var afterDelete = await(() -> service.status(key), "building");
    assertThat(afterDelete.phase()).isEqualTo("ready");
    assertThat(afterDelete.mode()).isEqualTo("delta");
    assertThat(afterDelete.documents()).isEqualTo(initialDocs);
    assertThat(afterDelete.documentsRead()).isEqualTo(0);

    // Mixed delta: adding a .bsl + upserting an unreferenced .xml -> fast delta (read=1, docs=+1).
    service.release(key, new HubWorkspaceService.Release(deltaRequest2.generation(), deltaRequest2.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var copyXml2 = Files.writeString(externalDir.resolve("ConfigDumpInfo.xml"), "<Dump/>");
    var newBsl = Files.writeString(externalDir.resolve("NewModule.bsl"), "Процедура Новая()\nКонецПроцедуры");
    var mixedDelta = new ManagedSnapshotDelta(deltaRequest2.publishedVersion(), afterDelete.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("ConfigDumpInfo.xml", "upsert", null, ManagedSnapshotDelta.hash(copyXml2)),
      new ManagedSnapshotDelta.Change("NewModule.bsl", "upsert", null, ManagedSnapshotDelta.hash(newBsl))));
    var mixedRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v4"), false, mixedDelta, false);
    service.prepare(key, mixedRequest);
    var afterMixed = await(() -> service.status(key), "building");
    assertThat(afterMixed.phase()).isEqualTo("ready");
    assertThat(afterMixed.mode()).isEqualTo("delta");
    assertThat(afterMixed.documents()).isEqualTo(initialDocs + 1);
    assertThat(afterMixed.documentsRead()).isEqualTo(1);

    // Editing a referenced MDO XML (CommonModules/СерверныйМодуль.xml) must NOT take the fast shortcut
    // and must fall back cleanly to a full metadata reload.
    service.release(key, new HubWorkspaceService.Release(mixedRequest.generation(), mixedRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var mdoXml = externalDir.resolve("CommonModules").resolve("СерверныйМодуль.xml");
    var mdoContent = Files.readString(mdoXml, StandardCharsets.UTF_8)
      .replace("05308b11-5c87-40d3-aa45-17a0b4e36ccc", "05308b11-5c87-40d3-aa45-17a0b4e36ccd");
    Files.writeString(mdoXml, mdoContent, StandardCharsets.UTF_8);
    var mdoDelta = new ManagedSnapshotDelta(mixedRequest.publishedVersion(), afterMixed.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("CommonModules/СерверныйМодуль.xml", "upsert", null, ManagedSnapshotDelta.hash(mdoXml))));
    var mdoRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v5"), false, mdoDelta, false);
    service.prepare(key, mdoRequest);
    var afterMdo = await(() -> service.status(key), "building");
    assertThat(afterMdo.phase()).isEqualTo("ready");
    assertThat(afterMdo.mode()).isEqualTo("full");
    assertThat(afterMdo.documents()).isEqualTo(initialDocs + 1);

    // Editing Configuration.xml must also reject the fast shortcut and reload metadata cleanly.
    service.release(key, new HubWorkspaceService.Release(mdoRequest.generation(), mdoRequest.operationId(), false));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");

    var cfgXml = externalDir.resolve("Configuration.xml");
    var cfgContent = Files.readString(cfgXml, StandardCharsets.UTF_8)
      .replace("<CommonForm>Тест</CommonForm>", "");
    Files.writeString(cfgXml, cfgContent, StandardCharsets.UTF_8);
    var cfgDelta = new ManagedSnapshotDelta(mdoRequest.publishedVersion(), afterMdo.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Configuration.xml", "upsert", null, ManagedSnapshotDelta.hash(cfgXml))));
    var cfgRequest = new HubWorkspaceService.Prepare(
      service.capabilities().generation(), UUID.randomUUID().toString(), externalDir.toString(), digest("v6"), false, cfgDelta, false);
    service.prepare(key, cfgRequest);
    var afterCfg = await(() -> service.status(key), "building");
    assertThat(afterCfg.phase()).isEqualTo("ready");
    assertThat(afterCfg.mode()).isEqualTo("full");
    assertThat(afterCfg.documents()).isEqualTo(initialDocs + 1);

    service.release(key, new HubWorkspaceService.Release(cfgRequest.generation(), cfgRequest.operationId(), true));
    assertThat(await(() -> service.status(key), "releasing").phase()).isEqualTo("absent");
  }

  @Test
  void prepareDeserializesWithAndWithoutTrustExistingSnapshot() {
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var omitted = mapper.readValue(
      "{\"generation\":\"g\",\"operationId\":\"op\",\"path\":\"C:/x\",\"publishedVersion\":\"" + digest("v") + "\",\"sealedTree\":false}",
      HubWorkspaceService.Prepare.class);
    assertThat(omitted.trustExisting()).isFalse();
    var explicit = mapper.readValue(
      "{\"generation\":\"g\",\"operationId\":\"op\",\"path\":\"C:/x\",\"publishedVersion\":\"" + digest("v") + "\",\"sealedTree\":false,\"trustExistingSnapshot\":true}",
      HubWorkspaceService.Prepare.class);
    assertThat(explicit.trustExisting()).isTrue();
  }

  @Test
  void hubManagedCliFlagsBindWithoutEnvironmentVariables() {
    var prevExt = System.getProperty("BSL_HUB_EXTERNAL_ROOTS");
    var prevWs = System.getProperty("BSL_HUB_WORKSPACE_ROOT");
    var prevCache = System.getProperty("BSL_HUB_CACHE_ROOT");
    var prevTok = System.getProperty("BSL_HUB_CONTROL_TOKEN_FILE");
    var prevPlatform = System.getProperty("app.platform-context.enabled");
    try {
      com.github._1c_syntax.bsl.languageserver.MainApplication.applyHubManagedOptions(new String[]{
        "mcp", "--protocol", "streamable", "--hub-managed",
        "--hub-external-roots",
        "--hub-workspace-root", "C:\\tmp\\ws",
        "--hub-cache-root", "C:\\tmp\\cache",
        "--hub-control-token-file", "C:\\tmp\\token"
      });
      assertThat(System.getProperty("BSL_HUB_EXTERNAL_ROOTS")).isEqualTo("true");
      assertThat(System.getProperty("BSL_HUB_WORKSPACE_ROOT")).isEqualTo("C:\\tmp\\ws");
      assertThat(System.getProperty("BSL_HUB_CACHE_ROOT")).isEqualTo("C:\\tmp\\cache");
      assertThat(System.getProperty("BSL_HUB_CONTROL_TOKEN_FILE")).isEqualTo("C:\\tmp\\token");
      assertThat(System.getProperty("app.platform-context.enabled")).isEqualTo("false");
    } finally {
      restoreProperty("BSL_HUB_EXTERNAL_ROOTS", prevExt);
      restoreProperty("BSL_HUB_WORKSPACE_ROOT", prevWs);
      restoreProperty("BSL_HUB_CACHE_ROOT", prevCache);
      restoreProperty("BSL_HUB_CONTROL_TOKEN_FILE", prevTok);
      restoreProperty("app.platform-context.enabled", prevPlatform);
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static HubWorkspaceService.State await(Supplier<HubWorkspaceService.State> load, String pending)
    throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    var state = load.get();
    while (state.phase().equals(pending) && System.nanoTime() < deadline) {
      Thread.sleep(25);
      state = load.get();
    }
    return state;
  }

  private static String digest(String value) {
    return HexFormat.of().formatHex(ManagedSnapshotDelta.digest(value.getBytes(StandardCharsets.UTF_8)));
  }
}
