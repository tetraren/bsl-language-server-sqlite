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
 * You should have received a copy of the GNU Lesser General Public
 * License along with BSL Language Server.
 */
package com.github._1c_syntax.bsl.languageserver.context;

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedMetadataCatalog;
import com.github._1c_syntax.bsl.languageserver.references.model.ReferenceDatabase;
import com.github._1c_syntax.bsl.mdclasses.MDCReadSettings;
import com.github._1c_syntax.bsl.mdclasses.MDClasses;
import com.github._1c_syntax.bsl.mdo.Role;
import com.github._1c_syntax.bsl.mdo.storage.RoleData;
import com.github._1c_syntax.bsl.reader.edt.EDTReader;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.MdoReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConfigurationMetadataSourceTest {

  @Test
  void emptyMetadataReferenceDoesNotLoadTheCatalog() {
    var database = mock(ReferenceDatabase.class);
    var snapshot = new SnapshotMetadata(database, null);

    assertThat(snapshot.find(MdoReference.EMPTY)).hasValueSatisfying(result -> assertThat(result.value()).isEmpty());
    assertThat(snapshot.contains(MdoReference.EMPTY)).contains(false);
    verifyNoInteractions(database);
  }

  @Test
  void twoOwnersOfOneSnapshotUseTheSameEdtReader(@TempDir Path root) throws Exception {
    var descriptor = Files.createFile(Files.createDirectories(root.resolve("src/Configuration"))
      .resolve("Configuration.mdo"));
    var source = descriptor.toUri();
    var database = mock(ReferenceDatabase.class);
    var kind = MDOType.ROLE;
    var references = Map.of("First", "first-uuid", "Second", "second-uuid");
    var roles = new java.util.HashMap<String, Role>();
    for (var entry : references.entrySet()) {
      var reference = MdoReference.create(kind, entry.getKey());
      var canonical = reference.getMdoRefRu();
      var role = mock(Role.class);
      when(role.getUuid()).thenReturn(entry.getValue());
      when(role.getMdoReference()).thenReturn(reference);
      roles.put(canonical, role);
      var owner = new CachedMetadataCatalog.MetadataObject(canonical, null, entry.getValue(), kind, source);
      when(database.lookupMetadataObject(kind, entry.getKey().toLowerCase(Locale.ROOT)))
        .thenReturn(Optional.of(new CachedMetadataCatalog.ObjectLookup(owner)));
    }
    var snapshot = new SnapshotMetadata(database, source);
    try (var readers = mockConstruction(EDTReader.class, (reader, context) ->
      roles.forEach((name, role) -> when(reader.read(name)).thenReturn(role)))) {
      for (var name : references.keySet()) {
        var reference = MdoReference.create(kind, name);
        assertThat(snapshot.find(reference).flatMap(SnapshotMetadata.Lookup::value))
          .containsSame(roles.get(reference.getMdoRefRu()));
      }
      assertThat(readers.constructed()).hasSize(1);
    }
  }

  @Test
  void readsRoleDetailsByIdentityAfterSimplifiedDesignerLoad() throws Exception {
    var root = Path.of("src/test/resources/metadata/designer").toRealPath();
    var compact = MDClasses.createSolution(root, MDCReadSettings.builder().skipRoleData(true).build());
    var role = compact.getRoles().stream().filter(item -> item.getName().equals("Роль1")).findFirst().orElseThrow();
    assertThat(role.getData()).isEqualTo(RoleData.EMPTY);
    var source = ConfigurationMetadataSource.base(root, compact).map(ConfigurationMetadataSource::new).orElseThrow();
    assertThat(source.settings()).hasValueSatisfying(settings -> {
      assertThat(settings.getCompatibilityMode()).isEqualTo(compact.getCompatibilityMode());
      assertThat(settings.getDefaultRunMode()).isEqualTo(compact.getDefaultRunMode());
      assertThat(settings.getUsePurposes()).isEqualTo(compact.getUsePurposes());
    });
    assertThat(source.read(role.getMdoRef(), role.getUuid()))
      .hasValueSatisfying(metadata -> assertThat(metadata).isInstanceOfSatisfying(Role.class,
        detailedRole -> assertThat(detailedRole.getData().setForNewObjects()).isTrue()));
    assertThat(source.read(role.getMdoRef(), "wrong-uuid")).isEmpty();
  }

  @Test
  void followsTheEdtConfigurationToOneRole(@TempDir Path root) throws Exception {
    var roleFolder = Files.createDirectories(root.resolve("src/Roles/Checked"));
    Files.writeString(Files.createDirectories(root.resolve("src/Configuration")).resolve("Configuration.mdo"), """
      <mdclass:Configuration xmlns:mdclass="http://g5.1c.ru/v8/dt/metadata/mdclass"
                             uuid="1c427002-7d75-4fb9-acf6-292a650d7c03">
        <name>Example</name>
        <scriptVariant>English</scriptVariant>
        <roles>Role.Checked</roles>
      </mdclass:Configuration>
      """);
    Files.writeString(roleFolder.resolve("Checked.mdo"), """
      <mdclass:Role xmlns:mdclass="http://g5.1c.ru/v8/dt/metadata/mdclass"
                    uuid="50e48999-160d-427b-9fe2-9ee5ce767af9">
        <name>Checked</name>
      </mdclass:Role>
      """);
    Files.writeString(roleFolder.resolve("Rights.rights"), """
      <Rights xmlns="http://v8.1c.ru/8.2/roles"><setForNewObjects>true</setForNewObjects></Rights>
      """);

    var compact = MDClasses.createSolution(root, MDCReadSettings.builder().skipRoleData(true).build());
    var role = compact.getRoles().getFirst();
    assertThat(role.getData()).isEqualTo(RoleData.EMPTY);
    var source = ConfigurationMetadataSource.base(root, compact).map(ConfigurationMetadataSource::new).orElseThrow();
    assertThat(source.scriptLanguage()).contains(Language.EN);
    assertThat(source.read(role.getMdoRef(), role.getUuid()))
      .hasValueSatisfying(metadata -> assertThat(metadata).isInstanceOfSatisfying(Role.class,
        detailedRole -> assertThat(detailedRole.getData().setForNewObjects()).isTrue()));
  }
}
