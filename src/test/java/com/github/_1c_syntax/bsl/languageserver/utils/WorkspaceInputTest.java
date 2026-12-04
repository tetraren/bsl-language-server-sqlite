/*
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.utils;

import com.github._1c_syntax.bsl.languageserver.configuration.LanguageServerConfiguration;
import com.github._1c_syntax.bsl.languageserver.references.model.SnapshotIdentity;
import com.github._1c_syntax.bsl.mdclasses.MDCReadSettings;
import com.github._1c_syntax.bsl.reader.designer.DesignerReader;
import com.github._1c_syntax.bsl.types.MDOType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.charset.StandardCharsets.UTF_8;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@EnabledOnOs(OS.WINDOWS)
class WorkspaceInputTest {
  @TempDir
  Path temporary;

  @Test
  void readsOnlyTheRegisteredDirectoryIdentity() throws Exception {
    var base = temporary.toRealPath();
    var root = Files.createDirectory(base.resolve("Рабочий проект"));
    var data = Files.createDirectory(base.resolve("service"));
    var module = Files.writeString(root.resolve("Module.bsl"), "Procedure Local()\nEndProcedure");
    var outside = Files.writeString(temporary.resolve("Other.bsl"), "outside");

    try (var input = WorkspaceInput.bind(root, data)) {
      try (var stream = input.open(module)) {
        assertEquals("Procedure Local()\nEndProcedure", new String(stream.readAllBytes(), UTF_8));
      }
      assertThrows(AccessDeniedException.class, () -> input.open(outside));
      Files.move(root, temporary.resolve("old-workspace"));
      Files.createDirectory(root);
      assertThrows(AccessDeniedException.class, input::verifyRoot);
    }
  }

  @Test
  void parallelHashTreeMatchesSequentialSnapshotIdentity() throws Exception {
    var base = temporary.toRealPath();
    var root = Files.createDirectory(base.resolve("Проект Параллель"));
    var data = Files.createDirectory(base.resolve("cache"));
    var src = Files.createDirectory(root.resolve("src"));
    for (int i = 0; i < 8; i++) {
      var cat = Files.createDirectories(src.resolve("Catalogs").resolve("Item" + i).resolve("Ext"));
      Files.writeString(cat.resolve("ObjectModule.bsl"), "Procedure P" + i + "()\nEndProcedure\n");
      Files.writeString(cat.resolve("Metadata.xml"), "<meta id=\"" + i + "\"/>");
    }
    var config = new LanguageServerConfiguration();
    var expectedWithoutInput = SnapshotIdentity.compute(root, root, config, "", data);

    try (var ignored = WorkspaceInput.bind(root, data)) {
      var actualWithInput = SnapshotIdentity.compute(root, root, config, "", data);
      assertEquals(expectedWithoutInput, actualWithInput);
    }
  }

  @Test
  void designerReaderReadsManagedFormDataThroughWorkspaceInput() throws Exception {
    var base = temporary.toRealPath();
    var root = Files.createDirectory(base.resolve("CFConfig"));
    var data = Files.createDirectory(base.resolve("service"));
    var formDir = Files.createDirectories(root.resolve("CommonForms").resolve("TestForm").resolve("Ext"));
    var formMeta = root.resolve("CommonForms").resolve("TestForm.xml");
    Files.writeString(formMeta, "<MetaDataObject/>");
    Files.writeString(formDir.resolve("Form.xml"), """
      <?xml version="1.0" encoding="UTF-8"?>
      <Form xmlns="http://v8.1c.ru/8.3/xcf/logform" version="2.18">
        <Attributes>
          <Attribute name="Реквизит1" id="1">
            <Type/>
          </Attribute>
        </Attributes>
      </Form>
      """);

    try (var input = WorkspaceInput.bind(root, data)) {
      var reader = new DesignerReader(root, MDCReadSettings.DEFAULT, input);
      var formData = reader.readFormData(formMeta, "TestForm", MDOType.COMMON_FORM);
      assertNotNull(formData);
      assertFalse(formData.isEmpty());
      assertEquals(1, formData.getAttributes().size());
      assertEquals("Реквизит1", formData.getAttributes().getFirst().getName());
    }
  }
}
