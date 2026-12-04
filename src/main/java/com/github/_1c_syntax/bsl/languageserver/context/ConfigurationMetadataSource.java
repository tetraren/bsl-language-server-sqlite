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

import com.github._1c_syntax.bsl.languageserver.utils.WorkspaceInput;

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.mdclasses.Configuration;
import com.github._1c_syntax.bsl.mdclasses.MDCReadSettings;
import com.github._1c_syntax.bsl.mdclasses.Solution;
import com.github._1c_syntax.bsl.mdo.MD;
import com.github._1c_syntax.bsl.mdo.support.ApplicationRunMode;
import com.github._1c_syntax.bsl.mdo.support.InterfaceCompatibilityMode;
import com.github._1c_syntax.bsl.mdo.support.UseMode;
import com.github._1c_syntax.bsl.mdo.support.UsePurposes;
import com.github._1c_syntax.bsl.reader.MDReader;
import com.github._1c_syntax.bsl.reader.designer.DesignerReader;
import com.github._1c_syntax.bsl.reader.edt.EDTReader;
import com.github._1c_syntax.bsl.support.CompatibilityMode;
import com.github._1c_syntax.bsl.types.ScriptVariant;
import com.github._1c_syntax.utils.Lazy;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static com.github._1c_syntax.bsl.languageserver.context.MdoRefBuilder.parseMetadataReference;

/** Reads one metadata object through the format reader for its confirmed configuration. */
@Slf4j
final class ConfigurationMetadataSource {
  static final MDCReadSettings DETAILS = MDCReadSettings.builder()
    .skipDataCompositionSchema(true)
    .skipXdtoPackage(true)
    .build();

  private final URI uri;
  private final Lazy<MDReader> reader = new Lazy<>(this::createReader);
  private final Lazy<Optional<Configuration>> settings = new Lazy<>(this::readSettings);

  ConfigurationMetadataSource(URI uri) {
    this.uri = uri;
  }

  URI uri() {
    return uri;
  }

  Optional<MD> read(String reference, String uuid) {
    try {
      var sourceReader = reader.getOrCompute();
      Object value;
      synchronized (sourceReader) {
        value = sourceReader.read(reference);
      }
      if (value instanceof MD metadata && uuid.equals(metadata.getUuid())
          && parseMetadataReference(reference).filter(metadata.getMdoReference()::equals).isPresent()) {
        return Optional.of(metadata);
      }
    } catch (RuntimeException failure) {
      LOGGER.debug("Cannot read {} from {}", reference, uri, failure);
    }
    return Optional.empty();
  }

  private MDReader createReader() {
    var path = Path.of(uri);
    var scope = WorkspaceInput.forWorkspace(path);
    if (scope == null ? Files.isRegularFile(path) : scope.isRegularFile(path)) {
      var name = path.getFileName().toString();
      if (EDTReader.CONFIGURATION_MDO_FILE_NAME.equals(name)) {
        return new EDTReader(path, DETAILS);
      }
      if (DesignerReader.CONFIGURATION_MDO_FILE_NAME.equals(name)) {
        return new DesignerReader(path, DETAILS);
      }
    }
    throw new IllegalArgumentException("Metadata descriptor is unavailable: " + uri);
  }

  static Optional<URI> base(@Nullable Path root, Solution solution) {
    if (root == null || solution.isEmpty() || !solution.getExtensions().isEmpty()) {
      return Optional.empty();
    }
    var relative = switch (solution.getConfigurationSource()) {
      case DESIGNER -> Path.of(DesignerReader.CONFIGURATION_MDO_FILE_NAME);
      case EDT -> Path.of("Configuration", EDTReader.CONFIGURATION_MDO_FILE_NAME);
      default -> null;
    };
    if (relative == null) {
      return Optional.empty();
    }
    URI found = null;
    var scope = WorkspaceInput.forWorkspace(root);
    for (var folder : List.of(root, root.resolve("src"))) {
      var source = folder.resolve(relative);
      if ((scope == null ? Files.isRegularFile(source) : scope.isRegularFile(source))
        && matchesConfigurationUuid(source, solution.getBaseConfiguration().getUuid())) {
        if (found != null) {
          return Optional.empty();
        }
        found = source.toUri();
      }
    }
    return Optional.ofNullable(found);
  }

  Optional<Configuration> settings() {
    return settings.getOrCompute();
  }

  Optional<Language> scriptLanguage() {
    return settings().flatMap(value -> switch (value.getScriptVariant()) {
      case RUSSIAN -> Optional.of(Language.RU);
      case ENGLISH -> Optional.of(Language.EN);
      default -> Optional.empty();
    });
  }

  private Optional<Configuration> readSettings() {
    var path = Path.of(uri);
    try (var input = WorkspaceInput.open(path, path)) {
      var xml = xmlFactory().createXMLStreamReader(input);
      try {
        return readSettings(xml);
      } finally {
        xml.close();
      }
    } catch (IOException | XMLStreamException | IllegalArgumentException failure) {
      LOGGER.debug("Cannot read configuration settings from {}", uri, failure);
      return Optional.empty();
    }
  }

  private static Optional<Configuration> readSettings(XMLStreamReader xml) throws XMLStreamException {
    var settings = Configuration.builder();
    var purposes = new ArrayList<UsePurposes>();
    int depth = 0;
    int configurationDepth = 0;
    int propertiesDepth = 0;
    while (xml.hasNext()) {
      var event = xml.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        depth++;
        var name = xml.getLocalName();
        if (configurationDepth == 0 && depth <= 2 && name.equals("Configuration")) {
          configurationDepth = depth;
          var uuid = xml.getAttributeValue(null, "uuid");
          if (uuid != null) {
            settings.uuid(uuid);
          }
        } else if (configurationDepth > 0 && depth == configurationDepth + 1 && name.equals("Properties")) {
          propertiesDepth = depth;
        } else if (configurationDepth > 0 && depth == (propertiesDepth > 0 ? propertiesDepth : configurationDepth) + 1
            && readSetting(xml, name.toLowerCase(Locale.ROOT), settings, purposes)) {
          depth--;
        }
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        if (depth == configurationDepth || propertiesDepth != 0 && depth == propertiesDepth) {
          return Optional.of(settings.usePurposes(purposes).build());
        }
        depth--;
      }
    }
    return Optional.empty();
  }

  private static boolean readSetting(XMLStreamReader xml, String name, Configuration.ConfigurationBuilder settings,
                                     List<UsePurposes> purposes) throws XMLStreamException {
    switch (name) {
      case "name" -> settings.name(text(xml));
      case "scriptvariant" -> settings.scriptVariant(ScriptVariant.valueByName(text(xml)));
      case "compatibilitymode" -> settings.compatibilityMode(new CompatibilityMode(text(xml)));
      case "interfacecompatibilitymode" -> settings.interfaceCompatibilityMode(InterfaceCompatibilityMode.valueByName(text(xml)));
      case "defaultrunmode" -> settings.defaultRunMode(ApplicationRunMode.valueByName(text(xml)));
      case "modalityusemode" -> settings.modalityUseMode(UseMode.valueByName(text(xml)));
      case "synchronousextensionandaddincallusemode" ->
        settings.synchronousExtensionAndAddInCallUseMode(UseMode.valueByName(text(xml)));
      case "synchronousplatformextensionandaddincallusemode" ->
        settings.synchronousPlatformExtensionAndAddInCallUseMode(UseMode.valueByName(text(xml)));
      case "usemanagedforminordinaryapplication" -> settings.useManagedFormInOrdinaryApplication(Boolean.parseBoolean(text(xml)));
      case "useordinaryforminmanagedapplication" -> settings.useOrdinaryFormInManagedApplication(Boolean.parseBoolean(text(xml)));
      case "usepurposes" -> readPurposes(xml, purposes);
      case "defaultconstantsform" -> parseMetadataReference(text(xml)).ifPresent(settings::defaultConstantsForm);
      case "defaultreportform" -> parseMetadataReference(text(xml)).ifPresent(settings::defaultReportForm);
      case "defaultreportvariantform" -> parseMetadataReference(text(xml)).ifPresent(settings::defaultReportVariantForm);
      case "defaultreportsettingsform" -> parseMetadataReference(text(xml)).ifPresent(settings::defaultReportSettingsForm);
      case "defaultdynamiclistsettingsform" ->
        parseMetadataReference(text(xml)).ifPresent(settings::defaultDynamicListSettingsForm);
      case "defaultsearchform" -> parseMetadataReference(text(xml)).ifPresent(settings::defaultSearchForm);
      case "defaultdatahistorychangehistoryform" ->
        parseMetadataReference(text(xml)).ifPresent(settings::defaultDataHistoryChangeHistoryForm);
      case "defaultdatahistoryversiondataform" ->
        parseMetadataReference(text(xml)).ifPresent(settings::defaultDataHistoryVersionDataForm);
      case "defaultdatahistoryversiondifferencesform" ->
        parseMetadataReference(text(xml)).ifPresent(settings::defaultDataHistoryVersionDifferencesForm);
      case "defaultcollaborationsystemuserschoiceform" ->
        parseMetadataReference(text(xml)).ifPresent(settings::defaultCollaborationSystemUsersChoiceForm);
      default -> {
        return false;
      }
    }
    return true;
  }

  private static void readPurposes(XMLStreamReader xml, List<UsePurposes> purposes) throws XMLStreamException {
    while (xml.hasNext()) {
      switch (xml.next()) {
        case XMLStreamConstants.START_ELEMENT -> purposes.add(UsePurposes.valueByName(text(xml)));
        case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
          if (!xml.isWhiteSpace()) {
            purposes.add(UsePurposes.valueByName(xml.getText().strip()));
          }
        }
        case XMLStreamConstants.END_ELEMENT -> {
          return;
        }
        default -> {
          // Nothing to extract from comments or processing instructions.
        }
      }
    }
  }

  private static String text(XMLStreamReader xml) throws XMLStreamException {
    return xml.getElementText().strip();
  }

  private static XMLInputFactory xmlFactory() {
    var factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    factory.setProperty(XMLInputFactory.IS_COALESCING, true);
    return factory;
  }

  private static boolean matchesConfigurationUuid(Path source, String uuid) {
    try (var input = WorkspaceInput.open(source, source)) {
      var xml = xmlFactory().createXMLStreamReader(input);
      try {
        int elements = 0;
        while (elements < 2 && xml.hasNext()) {
          if (xml.next() == XMLStreamConstants.START_ELEMENT) {
            elements++;
            if (xml.getLocalName().equals("Configuration")) {
              return uuid.equals(xml.getAttributeValue(null, "uuid"));
            }
          }
        }
      } finally {
        xml.close();
      }
    } catch (IOException | XMLStreamException failure) {
      LOGGER.debug("Cannot identify metadata source {}", source, failure);
    }
    return false;
  }
}
