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

import com.github._1c_syntax.bsl.languageserver.MainApplication;
import com.github._1c_syntax.bsl.languageserver.mcp.tools.DocumentSymbolsTool;
import com.github._1c_syntax.bsl.languageserver.references.model.ManagedSnapshotDelta;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = MainApplication.class, properties = {
  "spring.main.web-application-type=servlet",
  "logging.level.com.github._1c_syntax.bsl.languageserver.mcp.HubWorkspaceService=DEBUG"
})
@ActiveProfiles({"mcp", "mcp-streamable", "hub-managed"})
class HubWorkspaceServiceTest {
  private static final String OWNER = UUID.randomUUID().toString();
  private static final String OTHER = UUID.randomUUID().toString();
  private static final String TOKEN = UUID.randomUUID().toString();
  private static final Path ROOT = fixtureRoot();
  private static @Nullable ShutdownWorkspace shutdownWorkspace;

  private record ShutdownWorkspace(HubWorkspaceService service, HubWorkspaceService.Key key, Path snapshot) {
  }

  @MockitoBean
  private ServerEndpointExporter serverEndpointExporter;

  @Autowired
  private HubWorkspaceService service;
  @Autowired
  private HubMcpConfiguration.HubAuthenticationFilter authentication;
  @Autowired
  private WebApplicationContext context;
  @Autowired
  private DocumentSymbolsTool symbols;
  @Autowired
  private JsonMapper json;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("BSL_HUB_WORKSPACE_ROOT", () -> ROOT.resolve("workspaces").toString());
    registry.add("BSL_HUB_CACHE_ROOT", () -> ROOT.resolve("snapshots").toString());
    registry.add("BSL_HUB_CONTROL_TOKEN_FILE", () -> ROOT.resolve("token").toString());
    registry.add("bsl.index.enabled", () -> "true");
  }

  private static Path fixtureRoot() {
    try {
      var root = Files.createTempDirectory("hub-workspaces-").toRealPath();
      Files.createDirectory(root.resolve("workspaces"));
      Files.createDirectory(root.resolve("snapshots"));
      Files.writeString(root.resolve("token"), TOKEN);
      return root;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  @AfterAll
  static void removeFixture() throws IOException {
    try {
      var workspace = shutdownWorkspace;
      if (workspace != null) {
        assertThat(workspace.service().status(workspace.key()).phase()).isEqualTo("absent");
        assertThat(workspace.snapshot().resolve("index.sqlite.verified")).isRegularFile();
        try (var lease = FileChannel.open(workspace.snapshot().resolve("index.lock"), StandardOpenOption.WRITE);
             var lock = lease.tryLock()) {
          assertThat(lock).isNotNull();
        }
      }
    } finally {
      FileSystemUtils.deleteRecursively(ROOT);
    }
  }

  @Test
  @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
  void protectsControlRouteAndSignsReadyForAnExactRevision() throws Exception {
    var mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(authentication).build();
    mvc.perform(get("/_hub/v1/capabilities")).andExpect(status().isUnauthorized());
    mvc.perform(get("/_hub/v1/capabilities").header("X-BSL-Hub-Token", TOKEN))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.protocolVersion").value(1))
      .andExpect(jsonPath("$.indexModes").value(org.hamcrest.Matchers.hasItem("fast-restore")))
      .andExpect(jsonPath("$.indexModes").value(org.hamcrest.Matchers.hasItem("platform-help")));

    var first = key(OWNER, "testbsl");
    var second = key(OTHER, "testbsl");
    var source = write(first, "Процедура Записать()\n    Значение = 1;\nКонецПроцедуры");
    var secondSource = write(second, "Процедура Вторая()\nКонецПроцедуры");
    var version = digest("v1");
    var request = request(source, version, null);
    var uri = "/_hub/v1/workspaces/" + OWNER + "/testbsl/" + first.instance();
    mvc.perform(post(uri + "/prepare").header("X-BSL-Hub-Token", TOKEN)
      .contentType("application/json").content(json.writeValueAsString(request)))
      .andExpect(status().isOk()).andExpect(jsonPath("$.operationId").value(request.operationId()));
    var initial = ready(first);

    assertThat(initial.mode()).isEqualTo("full");
    assertThat(initial.publishedVersion()).isEqualTo(version);
    assertThat(service.prepare(first, request)).isEqualTo(initial);
    assertThatThrownBy(() -> service.prepare(first, new HubWorkspaceService.Prepare(
      request.generation(), request.operationId(), request.path(), digest("another"), true, null, false)))
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
    assertThatThrownBy(() -> service.prepare(first, new HubWorkspaceService.Prepare(
      UUID.randomUUID().toString(), "stale", request.path(), version, true, null, false)))
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

    var secondRequest = request(secondSource, version, null);
    var independent = prepare(second, secondRequest);
    assertThat(independent.phase()).isEqualTo("ready");
    var own = new HubWorkspaceService.ReadScope(OWNER, null, null);
    assertThat(service.read(own, Map.of(), true, service::visibleFolders)).hasSize(1);
    assertThatThrownBy(() -> analyze(own, secondSource))
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("403");
    assertThat(analyze(own, source).symbols()).hasSize(1);
    checkMcp(mvc);

    release(first, request, false);
    var fastReload = new HubWorkspaceService.Prepare(service.capabilities().generation(), UUID.randomUUID().toString(),
      source.getParent().toString(), version, true, null, true, initial.snapshot());
    var restored = prepare(first, fastReload);
    assertThat(restored.mode()).isEqualTo("restore");
    assertThat(restored.documentsRead()).isEqualTo(0);
    assertThat(restored.snapshot()).isEqualTo(initial.snapshot());

    release(first, fastReload, false);
    var before = ManagedSnapshotDelta.hash(source);
    Files.writeString(source, "Процедура Записать()\n    Значение = 2;\nКонецПроцедуры");
    var delta = new ManagedSnapshotDelta(version, restored.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Module.bsl", "modify", before, ManagedSnapshotDelta.hash(source))));
    var editedRequest = request(source, digest("v2"), delta);
    var edited = prepare(first, editedRequest);
    assertThat(edited.mode()).isEqualTo("delta");
    assertThat(edited.documentsRead()).isEqualTo(1);
    var firstCache = service.instanceCache(first, false);
    try (var dirs = Files.list(firstCache)) {
      assertThat(dirs.filter(Files::isDirectory).toList())
        .containsExactly(firstCache.resolve(ManagedSnapshotDelta.snapshotDirectory(edited.snapshot())));
    }

    // Unreferenced XML add + delete via server in-place WAL delta (read=0).
    release(first, editedRequest, false);
    var strayXml = Files.writeString(source.getParent().resolve("Configuration - Copy.xml"), "<Unref/>");
    var strayHash = ManagedSnapshotDelta.hash(strayXml);
    var xmlAddDelta = new ManagedSnapshotDelta(digest("v2"), edited.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Configuration - Copy.xml", "add", null, strayHash)));
    var xmlAddRequest = request(source, digest("v3"), xmlAddDelta);
    var afterXmlAdd = prepare(first, xmlAddRequest);
    assertThat(afterXmlAdd.mode()).isEqualTo("delta");
    assertThat(afterXmlAdd.documentsRead()).isEqualTo(0);

    release(first, xmlAddRequest, false);
    Files.delete(strayXml);
    var xmlDelDelta = new ManagedSnapshotDelta(digest("v3"), afterXmlAdd.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Configuration - Copy.xml", "delete", strayHash, null)));
    var xmlDelRequest = request(source, digest("v4"), xmlDelDelta);
    var afterXmlDel = prepare(first, xmlDelRequest);
    assertThat(afterXmlDel.mode()).isEqualTo("delta");
    assertThat(afterXmlDel.documentsRead()).isEqualTo(0);
    editedRequest = xmlDelRequest;

    var cold = key(OWNER, "cold");
    var coldSource = write(cold, Files.readString(source));
    var coldRequest = request(coldSource, digest("v2"), null);
    assertThat(prepare(cold, coldRequest).mode()).isEqualTo("full");
    assertThat(analyze(own, source).symbols()).isEqualTo(analyze(own, coldSource).symbols());
    release(cold, coldRequest, true);

    Files.writeString(source, "Процедура ИзменилиВОбходHub()\nКонецПроцедуры");
    assertThatThrownBy(() -> analyze(own, source))
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("503");
    assertThat(service.status(first).reason()).isEqualTo("input_mismatch");

    Files.move(source.getParent(), ROOT.resolve("missing-project"));
    release(first, editedRequest, true);
    assertThat(service.instanceCache(first, false)).doesNotExist();
    assertThat(service.status(second)).isEqualTo(independent);
    var other = new HubWorkspaceService.ReadScope(OTHER, null, null);
    service.read(other, Map.of("file", secondSource.toString()), false, () -> {
      var pending = service.release(second,
        new HubWorkspaceService.Release(secondRequest.generation(), secondRequest.operationId(), true));
      assertThat(pending.phase()).isEqualTo("releasing");
      assertThat(service.visibleFolders()).isEmpty();
      return null;
    });
    assertThat(await(() -> service.status(second), "releasing").phase()).isEqualTo("absent");

    var shutdown = key(OTHER, "shutdown");
    var shutdownSource = write(shutdown, "Процедура Завершить()\nКонецПроцедуры");
    var readyAtShutdown = prepare(shutdown, request(shutdownSource, version, null));
    var snapshotDirectory = service.instanceCache(shutdown, false)
      .resolve(ManagedSnapshotDelta.snapshotDirectory(readyAtShutdown.snapshot()));
    assertThat(snapshotDirectory.resolve("index.sqlite.verified")).isRegularFile();
    shutdownWorkspace = new ShutdownWorkspace(service, shutdown, snapshotDirectory);
  }

  @Test
  @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
  void registerTypeInfoWorksAfterInPlaceDeltaAndPreservesNotFoundError() throws Exception {
    var mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(authentication).build();
    var projectKey = key(OWNER, "regs");
    var projectRoot = ROOT.resolve("workspaces").resolve(OWNER).resolve("regs");
    var fixture = Path.of("src/test/resources/metadata/registerRecorders");
    try (var files = Files.walk(fixture)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        var target = projectRoot.resolve(fixture.relativize(file));
        Files.createDirectories(target.getParent());
        Files.copy(file, target);
      }
    }
    var module = projectRoot.resolve("Documents/Документ1/Ext/ObjectModule.bsl");
    Files.createDirectories(module.getParent());
    Files.writeString(module, "Процедура Первая()\nКонецПроцедуры\n");

    var v1 = digest("regs-v1");
    var initialReq = new HubWorkspaceService.Prepare(service.capabilities().generation(), UUID.randomUUID().toString(),
      projectRoot.toString(), v1, true, null, false);
    var initial = prepare(projectKey, initialReq);
    assertThat(initial.mode()).isEqualTo("full");

    // Apply a 1-file in-place delta so snapshot services are initialized before commitInPlaceDelta rebinds SQLite.
    release(projectKey, initialReq, false);
    var before = ManagedSnapshotDelta.hash(module);
    Files.writeString(module, "Процедура Первая()\n    А = 1;\nКонецПроцедуры\n");
    var delta = new ManagedSnapshotDelta(v1, initial.snapshot(), List.of(
      new ManagedSnapshotDelta.Change("Documents/Документ1/Ext/ObjectModule.bsl", "modify", before,
        ManagedSnapshotDelta.hash(module))));
    var deltaReq = new HubWorkspaceService.Prepare(service.capabilities().generation(), UUID.randomUUID().toString(),
      projectRoot.toString(), digest("regs-v2"), true, delta, false);
    var afterDelta = prepare(projectKey, deltaReq);
    assertThat(afterDelta.mode()).isEqualTo("delta");
    assertThat(afterDelta.documentsRead()).isEqualTo(1);

    var initialize = mvc.perform(post("/mcp").servletPath("/mcp").header("X-BSL-Hub-Token", TOKEN)
      .header("X-BSL-Hub-Owner", OWNER).contentType("application/json")
      .accept("application/json", "text/event-stream").content("""
        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
          "capabilities":{},"clientInfo":{"name":"fixture","version":"1"}}}
        """)).andExpect(status().isOk()).andReturn().getResponse();
    String session = initialize.getHeader("Mcp-Session-Id");
    assertThat(session).isNotBlank();
    String folderUri = projectRoot.toUri().toString();

    for (var typeName : List.of(
      "РегистрСведенийЗапись.РегистрСведений1",
      "РегистрСведенийМенеджерЗаписи.РегистрСведений1",
      "РегистрСведенийНаборЗаписей.РегистрСведений1",
      "РегистрСведенийМенеджер.РегистрСведений1",
      "РегистрСведенийВыборка.РегистрСведений1",
      "InformationRegisterRecord.РегистрСведений1",
      "РегистрСведенийЗапись"
    )) {
      var body = callMcpTypeInfo(mvc, session, typeName, folderUri);
      assertThat(body).as("type_info for %s", typeName)
        .doesNotContain("\"isError\":true")
        .doesNotContain("BSL tool failed");
    }
    var recordBody = callMcpTypeInfo(mvc, session, "РегистрСведенийЗапись.РегистрСведений1", folderUri);
    assertThat(recordBody).contains("Справочник1").contains("Регистратор");

    var missingBody = callMcpTypeInfo(mvc, session, "РегистрСведенийЗапись.НесуществующийРегистр", folderUri);
    assertThat(missingBody)
      .contains("\"isError\":true")
      .contains("Type is not found: РегистрСведенийЗапись.НесуществующийРегистр")
      .doesNotContain("BSL tool failed");

    release(projectKey, deltaReq, true);
  }

  @Test
  void resolvePlatformHelpEnforcesOwnerScopeAndRequiredHbk() throws Exception {
    var ownerKey = key(OWNER, "app");
    var validHelp = ROOT.resolve("workspaces").resolve(OWNER).resolve("platform-help");
    Files.createDirectories(validHelp);
    Files.writeString(validHelp.resolve("shcntx_ru.hbk"), "stub");
    var emptyHelp = ROOT.resolve("workspaces").resolve(OWNER).resolve("platform-help-empty");
    Files.createDirectories(emptyHelp);
    var otherHelp = ROOT.resolve("workspaces").resolve(OTHER).resolve("platform-help");
    Files.createDirectories(otherHelp);
    Files.writeString(otherHelp.resolve("shcntx_ru.hbk"), "stub");

    assertThat(service.resolvePlatformHelp(validHelp.toString(), ownerKey)).isEqualTo(validHelp);
    assertThat(service.resolvePlatformHelp(emptyHelp.toString(), ownerKey)).isNull();
    assertThat(service.resolvePlatformHelp(otherHelp.toString(), ownerKey)).isNull();
    assertThat(service.resolvePlatformHelp(null, ownerKey)).isNull();
  }

  private String callMcpTypeInfo(MockMvc mvc, String session, String typeName, String workspaceFolder) throws Exception {
    var payload = json.writeValueAsString(Map.of(
      "jsonrpc", "2.0",
      "id", 10,
      "method", "tools/call",
      "params", Map.of(
        "name", "type_info",
        "arguments", Map.of(
          "typeName", typeName,
          "fileType", "BSL",
          "workspaceFolder", workspaceFolder
        )
      )
    ));
    var result = mvc.perform(post("/mcp").servletPath("/mcp").header("X-BSL-Hub-Token", TOKEN)
      .header("X-BSL-Hub-Owner", OWNER).header("Mcp-Session-Id", session)
      .header("MCP-Protocol-Version", "2025-11-25").contentType("application/json")
      .accept("application/json", "text/event-stream").content(payload))
      .andExpect(status().isOk()).andReturn();
    if (result.getRequest().isAsyncStarted()) {
      result.getAsyncResult(5000);
    }
    return result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
  }

  private void checkMcp(MockMvc mvc) throws Exception {
    var initialize = mvc.perform(post("/mcp").servletPath("/mcp").header("X-BSL-Hub-Token", TOKEN)
      .header("X-BSL-Hub-Owner", OWNER).contentType("application/json")
      .accept("application/json", "text/event-stream").content("""
        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
          "capabilities":{},"clientInfo":{"name":"fixture","version":"1"}}}
        """)).andExpect(status().isOk()).andReturn().getResponse();
    String session = initialize.getHeader("Mcp-Session-Id");
    assertThat(session).isNotBlank();
    var tool = mvc.perform(post("/mcp").servletPath("/mcp").header("X-BSL-Hub-Token", TOKEN)
      .header("X-BSL-Hub-Owner", OWNER).header("Mcp-Session-Id", session)
      .header("MCP-Protocol-Version", "2025-11-25").contentType("application/json")
      .accept("application/json", "text/event-stream").content("""
        {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_workspace_folders","arguments":{}}}
        """)).andExpect(status().isOk()).andReturn();
    if (tool.getRequest().isAsyncStarted()) {
      tool.getAsyncResult(5000);
    }
    assertThat(tool.getResponse().getContentAsString()).contains(OWNER).doesNotContain(OTHER);
  }

  private DocumentSymbolsTool.Result analyze(HubWorkspaceService.ReadScope scope, Path file) {
    return service.read(scope, Map.of("file", file.toString()), false, () -> symbols.documentSymbols(file.toString()));
  }

  private HubWorkspaceService.State prepare(HubWorkspaceService.Key key, HubWorkspaceService.Prepare request)
    throws InterruptedException {
    service.prepare(key, request);
    return ready(key);
  }

  private HubWorkspaceService.State ready(HubWorkspaceService.Key key) throws InterruptedException {
    var state = await(() -> service.status(key), "building");
    assertThat(state.phase()).as("index state %s", state).isEqualTo("ready");
    return state;
  }

  private void release(HubWorkspaceService.Key key, HubWorkspaceService.Prepare request, boolean delete)
    throws InterruptedException {
    service.release(key, new HubWorkspaceService.Release(request.generation(), request.operationId(), delete));
    var state = await(() -> service.status(key), "releasing");
    assertThat(state.phase()).as("release state %s", state).isEqualTo("absent");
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

  private static HubWorkspaceService.Key key(String owner, String project) {
    return new HubWorkspaceService.Key(new HubWorkspaceService.Project(owner, project), UUID.randomUUID().toString());
  }

  private static Path write(HubWorkspaceService.Key key, String content) throws IOException {
    var project = ROOT.resolve("workspaces").resolve(key.project().owner()).resolve(key.project().project());
    Files.createDirectories(project);
    return Files.writeString(project.resolve("Module.bsl"), content);
  }

  private HubWorkspaceService.Prepare request(Path source, String version, ManagedSnapshotDelta delta) {
    return new HubWorkspaceService.Prepare(service.capabilities().generation(), UUID.randomUUID().toString(),
      source.getParent().toString(), version, true, delta, false);
  }

  private static String digest(String value) {
    return HexFormat.of().formatHex(ManagedSnapshotDelta.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }
}
