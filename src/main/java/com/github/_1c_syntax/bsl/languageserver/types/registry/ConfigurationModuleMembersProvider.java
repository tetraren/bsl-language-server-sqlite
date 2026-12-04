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
package com.github._1c_syntax.bsl.languageserver.types.registry;

import com.github._1c_syntax.bsl.context.api.ContextNames;
import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.FileType;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.context.events.DocumentContextConfigurationBindingChangedEvent;
import com.github._1c_syntax.bsl.languageserver.context.events.DocumentContextContentChangedEvent;
import com.github._1c_syntax.bsl.languageserver.context.events.ServerContextDocumentRemovedEvent;
import com.github._1c_syntax.bsl.languageserver.context.symbol.MethodSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.ModuleSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.ParameterDefinition;
import com.github._1c_syntax.bsl.languageserver.context.symbol.Symbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.VariableSymbol;
import com.github._1c_syntax.bsl.languageserver.infrastructure.WorkspaceScope;
import com.github._1c_syntax.bsl.languageserver.types.CommentTypeResolver;
import com.github._1c_syntax.bsl.languageserver.types.model.MemberDescriptor;
import com.github._1c_syntax.bsl.languageserver.types.model.ParameterDescriptor;
import com.github._1c_syntax.bsl.languageserver.types.model.SignatureDescriptor;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeRef;
import com.github._1c_syntax.bsl.languageserver.types.model.TypeSet;
import com.github._1c_syntax.bsl.mdo.Form;
import com.github._1c_syntax.bsl.mdo.MD;
import com.github._1c_syntax.bsl.parser.description.MethodDescription;
import com.github._1c_syntax.bsl.parser.description.VariableDescription;
import com.github._1c_syntax.bsl.types.ModuleType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Расширяет платформенные типы менеджеров/объектов/наборов записей
 * (например, {@code СправочникМенеджер.Контрагенты},
 * {@code СправочникОбъект.Контрагенты}) методами, экспортированными из
 * соответствующих модулей конфигурации (ManagerModule.bsl, ObjectModule.bsl,
 * RecordSetModule.bsl).
 * <p>
 * Члены берутся из объявлений актуальной редакции. Для постоянного индекса объявление
 * экспорта переживает освобождение текста и дерева, а типы из комментариев разрешаются
 * через текущий реестр при запросе членов.
 */
@Component
@WorkspaceScope
@RequiredArgsConstructor
@Slf4j
public class ConfigurationModuleMembersProvider {

  /** ModuleType → префикс qualifiedName платформенного типа-обёртки. */
  private static final Map<ModuleType, String> MODULE_TYPE_TO_WRAPPER_RU = Map.of(
    ModuleType.ManagerModule, "Менеджер",
    ModuleType.ObjectModule, "Объект",
    ModuleType.RecordSetModule, "НаборЗаписей",
    ModuleType.ValueManagerModule, "МенеджерЗначения"
  );

  /**
   * Платформенный тип общего модуля синтакс-помощника — единственный,
   * неспециализируемый по имени (в отличие от {@code СправочникОбъект.<Имя>}
   * и т.п.): все общие модули структурно одинаковы, различаются только
   * значением.
   */
  private static final String COMMON_MODULE_PLATFORM_TYPE_NAME = "ОбщийМодуль";

  private static final Map<ModuleType, String> MODULE_TYPE_TO_WRAPPER_EN = Map.of(
    ModuleType.ManagerModule, "Manager",
    ModuleType.ObjectModule, "Object",
    ModuleType.RecordSetModule, "RecordSet",
    ModuleType.ValueManagerModule, "ValueManager"
  );

  private final TypeRegistry typeRegistry;
  private final GlobalScopeProvider globalScopeProvider;
  private final CommentTypeResolver commentTypeResolver;
  private final DescribedTypeResolver describedTypeResolver;
  @Autowired(required = false)
  private @Nullable ObjectProvider<FormTypesProvider> formTypesProvider;

  private final Map<URI, ModuleSource> registeredByUri = new ConcurrentHashMap<>();
  private final Map<TypeRef, URI> formUriByType = new ConcurrentHashMap<>();

  private record ModuleSource(TypeRef type, @Nullable Supplier<DocumentContext> document,
                              @Nullable ModuleExports exports) {
  }

  private record ModuleExports(DocumentContext.SourceRevision revision, List<ExportedMethod> methods,
                               List<ExportedVariable> variables) {
  }

  private record ExportedMethod(Symbol source, String description, List<ParameterDefinition> parameters,
                                String returnTypeName) {
  }

  private record ExportedVariable(Symbol source, @Nullable VariableDescription description) {
  }

  // Раньше ReferenceIndexFiller (@Order 200): register() наполняет moduleTypeRefByUri,
  // от которого зависит self-member проход индексатора. Без явного порядка filler мог
  // отработать раньше и пропустить self-члены (см. ReferenceIndexFiller).
  @Order(100)
  @EventListener
  public void handleEvent(DocumentContextContentChangedEvent event) {
    var documentContext = event.getSource();
    if (!event.isContentChanged() && refreshCommonModule(documentContext)) {
      return;
    }
    register(documentContext);
  }

  // Привязка к метаданным определяет, членами какого типа становятся методы модуля, и
  // порядок тот же, что у правки: индексатор ссылок и индекс типов идут следом.
  @Order(100)
  @EventListener
  public void handleEvent(DocumentContextConfigurationBindingChangedEvent event) {
    register(event.getSource());
  }

  @EventListener
  public void handleEvent(ServerContextDocumentRemovedEvent event) {
    var source = registeredByUri.computeIfPresent(event.getUri(),
      (uri, existing) -> new ModuleSource(existing.type(), null, null));
    if (source != null) {
      formUriByType.remove(source.type(), event.getUri());
      if (!event.getSource().isClearing()) {
        typeRegistry.invalidateMembers(source.type());
      }
    }
  }

  /**
   * Освежает общий модуль, перечитанный с тем же текстом: имя и члены у него прежние, а символы
   * из нового дерева. Члены самого модуля пересобираются по новому дереву, а член глобального
   * контекста только получает новый символ-источник — пересобирать ради него все члены
   * глобального контекста и индекс глобальных имён незачем.
   *
   * @param documentContext документ.
   * @return {@code true}, если это уже зарегистрированный общий модуль и он освежён.
   */
  private boolean refreshCommonModule(DocumentContext documentContext) {
    if (documentContext.getModuleType() != ModuleType.CommonModule) {
      return false;
    }
    var registered = registeredByUri.get(documentContext.getUri());
    if (registered == null || registered.document() == null) {
      return false;
    }
    var declaration = documentContext.getServerContext().isDocumentOpened(documentContext)
      ? documentContext.getSymbolTree().getModule()
      : commonModuleDeclaration(documentContext);
    typeRegistry.refreshGlobalPropertyDeclaration(registered.type(), declaration);
    typeRegistry.invalidateMembers(registered.type());
    return true;
  }

  /**
   * Объявляет тип общего модуля, не дожидаясь разбора его файла.
   * <p>
   * Имя общего модуля известно из метаданных, а разбор нужен только его членам. Без этого
   * объявления имя модуля до разбора его файла не разрешается ни во что: обращение
   * {@code ОбщийМодуль.Метод()} из чужого документа не находит даже получателя, тип
   * результата выходит пустым — и сообщить о пропуске некому, потому что и метода-то не
   * нашлось. Документы разбираются параллельно, поэтому кому не повезло, решает порядок,
   * разный от запуска к запуску.
   * <p>
   * Члены остаются за разбором: здесь объявляется только сам тип и его видимость как
   * глобального имени. Символ-источник для навигации доложит {@link #register}, когда
   * дойдёт очередь до файла модуля.
   *
   * @param name имя общего модуля.
   */
  public void declareCommonModuleType(String name) {
    if (name.isBlank()) {
      return;
    }
    typeRegistry.registerGlobalPropertyType(typeRegistry.registerConfigurationType(name), FileType.BSL);
  }

  /**
   * RU-qualifiedName self-типа модуля по его метаданным — та же специализация, что
   * регистрирует {@link #register} ({@code СправочникОбъект.Контрагенты},
   * {@code ДокументНаборЗаписей.…}; для общего модуля — имя модуля). Чистая функция
   * без побочных эффектов и без опоры на {@code moduleTypeRefByUri}.
   * <p>
   * Нужна, чтобы резолвить self-тип <b>из метаданных напрямую</b> на первой сборке
   * дерева символов — до того как {@link #register} (слушатель
   * {@code DocumentContextContentChangedEvent}) наполнит {@code moduleTypeRefByUri}:
   * дерево строится внутри {@code DocumentContext.rebuild}, а событие публикуется
   * AOP уже после возврата из него, поэтому кэш на момент классификации self-членов
   * ещё пуст (см. {@code TypeService#findSelfMember}, аналогично
   * {@code EventHandlerResolver#resolveOwnerType}).
   *
   * @param moduleType вид модуля документа.
   * @param mdObject   MD-объект документа.
   * @return RU-qualifiedName self-типа; empty, если модуль не несёт self-тип или
   *   части имени не заполнены.
   */
  public static Optional<String> selfTypeQualifiedName(ModuleType moduleType, MD mdObject) {
    if (moduleType == ModuleType.CommonModule) {
      var name = mdObject.getName();
      return name.isBlank() ? Optional.empty() : Optional.of(name);
    }
    if (moduleType == ModuleType.FormModule) {
      // Форма — не обёртка над MD-объектом, а самостоятельный тип с реквизитами и
      // элементами; его имя строит FormTypesProvider (см. его javadoc).
      return mdObject instanceof Form form
        ? Optional.of(FormTypesProvider.moduleTypeQualifiedName(form))
        : Optional.empty();
    }
    var wrapperSuffix = MODULE_TYPE_TO_WRAPPER_RU.get(moduleType);
    if (wrapperSuffix == null) {
      return Optional.empty();
    }
    var groupName = mdObject.getMdoType().fullName();
    if (groupName == null) {
      return Optional.empty();
    }
    var groupNameRu = groupName.getRu();
    var name = mdObject.getName();
    if (groupNameRu.isBlank() || name.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(groupNameRu + wrapperSuffix + "." + name);
  }

  public void registerSnapshot(URI uri, ModuleType type, ServerContext server, Supplier<DocumentContext> document) {
    if (!supportsMembers(type)) {
      return;
    }
    server.findDocumentMetadata(uri).ifPresent(md -> {
      var module = type == ModuleType.CommonModule ? Objects.requireNonNull(server.getReferenceDatabase())
        .moduleDeclaration(uri, document).orElseThrow().module() : null;
      // Keep the detached declaration reachable for global navigation, even after a GC.
      register(uri, type, md, module == null ? document : module::getOwner, module, null);
    });
  }

  private static boolean supportsMembers(ModuleType type) {
    return type == ModuleType.CommonModule || type == ModuleType.FormModule || MODULE_TYPE_TO_WRAPPER_RU.containsKey(type);
  }

  private void register(DocumentContext document) {
    var type = document.getModuleType();
    if (supportsMembers(type)) {
      document.getMdObject().ifPresent(md -> {
        var module = type == ModuleType.CommonModule ? commonModuleDeclaration(document) : null;
        register(document.getUri(), type, md, () -> document, module, document);
      });
    }
  }

  private static ModuleSymbol commonModuleDeclaration(DocumentContext document) {
    if (document.isSnapshotDeferred()) {
      return Objects.requireNonNull(document.getServerContext().getReferenceDatabase())
        .moduleDeclaration(document.getUri(), () -> document).orElseThrow().module();
    }
    var module = document.getSymbolTree().getModule();
    return document.hasPersistentIndex() ? module.declaration() : module;
  }

  private void register(URI uri, ModuleType type, MD md, Supplier<DocumentContext> document,
                        @Nullable ModuleSymbol declaration, @Nullable DocumentContext current) {
    var name = selfTypeQualifiedName(type, md);
    if (name.isEmpty()) {
      return;
    }
    if (type == ModuleType.FormModule && md instanceof Form form && formTypesProvider != null) {
      var forms = formTypesProvider.getObject();
      forms.useOnFormRegistered(this::reattachFormModuleMembers);
      forms.ensureRegistered(form);
    }
    var ref = typeRegistry.registerConfigurationType(name.get());
    if (type == ModuleType.FormModule) {
      formUriByType.put(ref, uri);
    }
    if (MODULE_TYPE_TO_WRAPPER_EN.containsKey(type)) {
      var group = md.getMdoType().fullName();
      var prefix = group.getEn();
      if (prefix != null) {
        typeRegistry.registerConfigurationTypeAlias(prefix + MODULE_TYPE_TO_WRAPPER_EN.get(type) + "." + md.getName(), ref);
      }
    }

    boolean skipFormExports = type == ModuleType.FormModule && current != null
      && current.getServerContext().getReferenceDatabase() != null
      && current.getServerContext().getReferenceDatabase().isBuilding();
    var exports = current == null || skipFormExports ? null : captureExports(current);
    var previous = registeredByUri.put(uri, new ModuleSource(ref, document, exports));
    globalScopeProvider.indexModuleType(uri, ref);
    boolean common = declaration != null;
    if (common) {
      typeRegistry.registerGlobalPropertyType(ref, FileType.BSL, declaration);
    }
    if (previous != null && ref.equals(previous.type())) {
      typeRegistry.invalidateMembers(ref);
      if (common) {
        typeRegistry.invalidateMembers(TypeRegistry.GLOBAL_CONTEXT);
      }
      return;
    }
    typeRegistry.registerOwnMemberSource(ref, () -> collectModuleMembers(uri, ref), FileType.BSL);
    if (common) {
      typeRegistry.registerOwnMemberSource(ref, () -> commonModulePlatformMembers(ref), FileType.BSL);
    }
    LOGGER.debug("Registered module as member source for {} -> {}", uri, ref.qualifiedName());
  }

  private void reattachFormModuleMembers(TypeRef ref) {
    var uri = formUriByType.get(ref);
    if (uri == null) {
      return;
    }
    var source = registeredByUri.get(uri);
    if (source != null && source.document() != null && ref.equals(source.type())) {
      typeRegistry.registerOwnMemberSource(ref, () -> collectModuleMembers(uri, ref), FileType.BSL);
    }
  }

  /**
   * Платформенные члены общего модуля (сейчас — только {@code ЭтотОбъект}) из
   * реального типа {@value #COMMON_MODULE_PLATFORM_TYPE_NAME} синтакс-помощника
   * (HBK либо JSON-фолбек — обычный {@link TypeRegistry#getMembers}). Если тип
   * не зарегистрирован ни там, ни там — возвращает пусто.
   * <p>
   * {@code ЭтотОбъект} специализируется на {@code selfRef} (тип конкретного
   * общего модуля), а не остаётся с обобщённым возвращаемым типом
   * {@code ОбщийМодуль}: иначе dot-completion после {@code ЭтотОбъект.} не
   * показывал бы собственные экспортные методы этого модуля (их даёт
   * {@link #collectModuleMembers}, зарегистрированный на тот же {@code selfRef}).
   * <p>
   * Generic-плейсхолдер {@code <Имя процедуры или функции>} отфильтровывается
   * по тексту имени, а не по флагу {@code generic} — bsl-context его методам
   * не проставляет (в отличие от свойств).
   */
  private List<MemberDescriptor> commonModulePlatformMembers(TypeRef selfRef) {
    var genericRefOpt = typeRegistry.resolve(COMMON_MODULE_PLATFORM_TYPE_NAME, FileType.BSL);
    if (genericRefOpt.isEmpty()) {
      return List.of();
    }
    var genericRef = genericRefOpt.get();
    // Общий модуль, буквально названный "ОбщийМодуль", резолвится в сам платформенный
    // generic-тип: selfRef == genericRef. Специализировать тип на самом себе нельзя, а
    // getMembers(genericRef) здесь ушёл бы обратно в этот же источник → бесконечная
    // рекурсия (StackOverflowError). Платформенные члены у него и так уже есть — выходим.
    if (genericRef.equals(selfRef)) {
      return List.of();
    }
    var members = typeRegistry.getMembers(genericRef, FileType.BSL);
    var result = new ArrayList<MemberDescriptor>(members.size());
    for (var member : members) {
      if (!ContextNames.placeholders(member.name()).isEmpty()) {
        continue;
      }
      if (member.returnTypes().refs().contains(genericRef)) {
        member = member.withReturnTypes(TypeSet.of(selfRef));
      }
      result.add(member);
    }
    return result;
  }

  /**
   * Члены типа-обёртки из модуля: экспортные методы и экспортные переменные.
   * Экспортные {@code Перем X Экспорт} модулей объекта/набора записей и т.п.
   * становятся свойствами соответствующего типа ({@code СправочникОбъект.X}),
   * тип свойства выводится из висячего комментария декларации через общий
   * {@link CommentTypeResolver}.
   */
  private List<MemberDescriptor> collectModuleMembers(URI uri, TypeRef ref) {
    var source = registeredByUri.get(uri);
    if (source == null || !ref.equals(source.type())) {
      return List.of();
    }
    var supplier = source.document();
    if (supplier == null) {
      return List.of();
    }
    var document = supplier.get();
    var exports = source.exports();
    if (exports != null && exports.revision() == document.memberSourceRevision()) {
      if (exports.methods().isEmpty() && exports.variables().isEmpty()) {
        return List.of();
      }
      var members = new ArrayList<MemberDescriptor>(exports.methods().size() + exports.variables().size());
      for (var method : exports.methods()) {
        members.add(toMethodMember(method.source(), method.parameters(), method.description(), method.returnTypeName()));
      }
      for (var variable : exports.variables()) {
        members.add(toVariableMember(variable.source(), variable.description(), document));
      }
      return members;
    }
    var tree = document.getSymbolTree();
    var methodMembers = tree.getMethods().stream()
      .filter(MethodSymbol::isExport)
      .map(this::toMethodMember);
    var variableMembers = tree.getVariables().stream()
      .filter(VariableSymbol::isExport)
      .map(variable -> toVariableMember(variable, variable.getDescription().orElse(null), variable.getOwner()));
    return Stream.concat(methodMembers, variableMembers).toList();
  }

  private static @Nullable ModuleExports captureExports(DocumentContext document) {
    var revision = document.memberSourceRevision();
    if (revision == null || document.isSnapshotDeferred()) {
      return null;
    }
    var methods = new ArrayList<ExportedMethod>();
    var variables = new ArrayList<ExportedVariable>();
    for (var symbol : document.getSymbolTree().getChildrenFlat()) {
      if (symbol instanceof MethodSymbol method && method.isExport()) {
        var description = method.getDescription().orElse(null);
        methods.add(new ExportedMethod(MemberDescriptor.sourceLocation(method, revision), purpose(description),
          method.getParameters(), returnTypeName(description)));
      } else if (symbol instanceof VariableSymbol variable && variable.isExport()) {
        variables.add(new ExportedVariable(MemberDescriptor.sourceLocation(variable, revision),
          variable.getDescription().orElse(null)));
      }
    }
    return new ModuleExports(revision, List.copyOf(methods), List.copyOf(variables));
  }

  private MemberDescriptor toVariableMember(Symbol source, @Nullable VariableDescription description,
                                            DocumentContext document) {
    var types = description == null ? TypeSet.EMPTY : commentTypeResolver.resolve(description, document, FileType.BSL);
    var purpose = description == null || description.getDescription() == null
      ? "" : description.getDescription().trim();
    return MemberDescriptor.property(source.getName(), types, purpose).withSourceSymbol(source);
  }

  private MemberDescriptor toMethodMember(MethodSymbol method) {
    var description = method.getDescription().orElse(null);
    return toMethodMember(method, method.getParameters(), purpose(description), returnTypeName(description));
  }

  private MemberDescriptor toMethodMember(Symbol source, List<ParameterDefinition> parameterDefinitions,
                                          String description, String returnTypeName) {
    var parameters = parameterDefinitions.stream()
      .map(parameter -> new ParameterDescriptor(parameter.getName(), describedTypeResolver.parameterTypes(parameter),
        parameter.isOptional(), ""))
      .toList();
    var signature = new SignatureDescriptor(parameters, describedTypeResolver.returnType(returnTypeName), description);
    return MemberDescriptor
      .method(source.getName(), description, List.of(signature))
      .withSourceSymbol(source);
  }

  private static String purpose(@Nullable MethodDescription description) {
    return description == null || description.getDescription() == null ? "" : description.getDescription().trim();
  }

  private static String returnTypeName(@Nullable MethodDescription description) {
    if (description == null) {
      return "";
    }
    var returned = description.getReturnedValue();
    return returned.isEmpty() ? "" : returned.getFirst().name();
  }
}
