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
package com.github._1c_syntax.bsl.languageserver.mcp.tools;

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.context.FileType;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceContextHolder;
import com.github._1c_syntax.bsl.languageserver.mcp.McpWorkspaceResolver;
import com.github._1c_syntax.bsl.languageserver.mcp.dto.ApiMetadataDto;
import com.github._1c_syntax.bsl.languageserver.mcp.dto.TypeMemberDto;
import com.github._1c_syntax.bsl.languageserver.mcp.dto.TypeSignatureDto;
import com.github._1c_syntax.bsl.languageserver.types.TypeService;
import com.github._1c_syntax.bsl.languageserver.types.DocumentTypeSnapshot;
import com.github._1c_syntax.bsl.languageserver.types.MetadataCatalogSnapshot;
import com.github._1c_syntax.bsl.languageserver.types.model.MemberDescriptor;
import com.github._1c_syntax.bsl.languageserver.types.model.MemberKind;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeDetails;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * MCP-инструмент {@code type_info}: по имени типа 1С/BSL (например, {@code Массив}) возвращает его
 * методы, свойства, события, конструкторы — из системы типов {@link TypeService}.
 * <p>
 * Тип ищется в реестре рабочей папки, указанной клиентом через обязательный параметр
 * {@code workspaceFolder}.
 * Имена и описания — по запрошенной локали (по умолчанию русский).
 */
@Component
@Profile("mcp")
@RequiredArgsConstructor
public class TypeInfoTool {

  private static final Comparator<TypeMemberDto> BY_NAME =
    Comparator.comparing(TypeMemberDto::name, String.CASE_INSENSITIVE_ORDER);

  private final McpWorkspaceResolver workspaceResolver;
  private final TypeService typeService;
  private final DocumentTypeSnapshot snapshotTypes;
  private final MetadataCatalogSnapshot metadataCatalog;

  /**
   * Описание типа.
   *
   * @param name Полное имя типа.
   * @param kind Вид типа ({@code PLATFORM}, {@code PRIMITIVE}, {@code CONFIGURATION}, ...).
   * @param description Описание типа; {@code null}, если отсутствует.
   * @param properties Свойства типа.
   * @param methods Методы типа.
   * @param events События типа (для платформенных типов с событиями).
   * @param constructors Сигнатуры конструкторов ({@code Новый ...}); пустой список, если конструкторов нет.
   * @param definedAt URI исходного файла-объявления (для конфигурационных и пользовательских типов);
   *   {@code null} для платформенных/примитивных типов.
   * @param metadata Метаинформация самого типа (доступность по видам клиента,
   *   версии появления/устаревания, «Замечание», примеры, «См. также»); {@code null},
   *   если метаинформация отсутствует.
   */
  public record Result(
    String name,
    String kind,
    @Nullable String description,
    List<TypeMemberDto> properties,
    List<TypeMemberDto> methods,
    List<TypeMemberDto> events,
    List<TypeSignatureDto> constructors,
    @Nullable String definedAt,
    @Nullable ApiMetadataDto metadata
  ) {
  }

  @McpTool(
    name = "type_info",
    description = "Look up a 1C/BSL type by name (e.g. `Массив`/`Array`) and return its properties, "
      + "methods, events and constructors with signatures, parameters, return types and platform "
      + "metadata of both the type itself and its members (since/deprecated versions, execution "
      + "contexts, notes, examples, see-also).",
    // Output schema disabled: Spring AI generates a non-nullable schema that rejects null DTO fields
    // (here — nullable description/defaultValue). Known upstream bug, open as of 2.0.0-M6.
    generateOutputSchema = false,
    // Read-only: only inspects 1C/OneScript code, never mutates anything. Hint clients so the
    // tool is not treated as destructive.
    annotations = @McpTool.McpAnnotations(
      readOnlyHint = true,
      destructiveHint = false,
      idempotentHint = true,
      openWorldHint = false))
  public Result typeInfo(
    @McpToolParam(required = true, description = McpToolParams.TYPE_NAME)
    String typeName,
    @McpToolParam(required = true, description = McpToolParams.FILE_TYPE)
    FileType fileType,
    @McpToolParam(required = true, description = McpToolParams.WORKSPACE_FOLDER)
    String workspaceFolder,
    @McpToolParam(required = false, description = McpToolParams.LANGUAGE)
    @Nullable Language language
  ) {
    var effectiveLanguage = language == null ? Language.RU : language;
    var workspace = workspaceResolver.registeredContext(workspaceFolder);
    try (var ignored = WorkspaceContextHolder.forUri(workspace.getWorkspaceUri())) {
      var cached = snapshotTypes.find(workspace, typeName, fileType)
        .or(() -> metadataCatalog.find(workspace, typeName, fileType)).orElse(null);
      if (cached != null) {
        var details = cached.details();
        if (details == null) {
          throw unknownType(typeName);
        }
        return toResult(details, effectiveLanguage);
      }

      workspace.prepareTypeServices(fileType);
      var typeRef = typeService.resolve(typeName, fileType)
        .or(() -> typeName.indexOf('.') < 0 ? typeService.resolveGenericByPrefix(typeName, fileType) : Optional.empty())
        .orElse(null);
      if (typeRef == null) {
        snapshotTypes.rememberMissing(workspace, typeName, fileType);
        throw unknownType(typeName);
      }
      return toResult(typeService.typeDetails(typeRef, fileType), effectiveLanguage);
    }
  }

  private static IllegalArgumentException unknownType(String name) {
    return new IllegalArgumentException("Type is not found: " + name);
  }

  private static Result toResult(TypeDetails details, Language language) {
    var description = details.description().forLanguage(language);
    var metadata = ApiMetadataDto.from(details.metadata(), language);
    return new Result(
      details.ref().qualifiedName(),
      details.ref().kind().name(),
      description.isBlank() ? null : description,
      membersOfKind(details.members(), MemberKind.PROPERTY, language),
      membersOfKind(details.members(), MemberKind.METHOD, language),
      membersOfKind(details.members(), MemberKind.EVENT, language),
      details.constructors().stream().map(signature -> TypeSignatureDto.from(signature, language)).toList(),
      Optional.ofNullable(details.definingUri()).map(URI::toString).orElse(null),
      metadata.isEmpty() ? null : metadata
    );
  }

  private static List<TypeMemberDto> membersOfKind(
    Collection<MemberDescriptor> members, MemberKind kind, Language language
  ) {
    return members.stream()
      .filter(member -> !member.generic() && member.kind() == kind && member.appliesTo(language))
      .map(member -> TypeMemberDto.from(member, language))
      .sorted(BY_NAME)
      .toList();
  }
}
