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
package com.github._1c_syntax.bsl.languageserver.references;

import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.ServerContext;
import com.github._1c_syntax.bsl.languageserver.context.ServerContextProvider;
import com.github._1c_syntax.bsl.languageserver.context.symbol.MethodSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.ModuleSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SourceDefinedSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SymbolTree;
import com.github._1c_syntax.bsl.languageserver.references.model.LocationRepository;
import com.github._1c_syntax.bsl.languageserver.references.model.Reference;
import com.github._1c_syntax.bsl.languageserver.references.model.Symbol;
import com.github._1c_syntax.bsl.languageserver.references.model.SymbolOccurrence;
import com.github._1c_syntax.bsl.languageserver.references.model.SymbolOccurrenceRepository;
import com.github._1c_syntax.bsl.types.ModuleType;
import com.github._1c_syntax.utils.StringInterner;
import lombok.RequiredArgsConstructor;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SymbolKind;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Индекс ссылок на символы в проекте.
 * <p>
 * Управляет индексацией и поиском ссылок на символы (методы, переменные)
 * во всех документах workspace.
 */
@Component
@RequiredArgsConstructor
public class ReferenceIndex {

  /**
   * Маркер {@code scopeName} для вхождений неквалифицированных self-членов
   * (реквизитов/платформенных методов self-типа модуля). По нему
   * {@link #buildReference} реконструирует {@code PlatformMemberSymbol} через
   * {@link SelfMemberResolver}, а не ищет source-defined символ в дереве.
   * Не пересекается с реальными именами методов (у source-символов scopeName — имя
   * охватывающего метода либо пусто).
   */
  public static final String SELF_MEMBER_SCOPE = "$self";

  private final ServerContextProvider serverContextProvider;
  private final StringInterner stringInterner;
  private final LocationRepository locationRepository;
  private final SymbolOccurrenceRepository symbolOccurrenceRepository;
  private final SelfMemberResolver selfMemberResolver;

  /**
   * Получить ссылки на символ.
   *
   * @param symbol Символ, для которого необходимо осуществить поиск ссылок.
   * @return Список ссылок на символ.
   */
  public List<Reference> getReferencesTo(SourceDefinedSymbol symbol) {
    var mdoRef = symbol.getOwner().getMdoRef();
    var moduleType = symbol.getOwner().getModuleType();
    var symbolName = symbol.getName().toLowerCase(Locale.ENGLISH);
    var scopeName = "";

    if (symbol.getSymbolKind() == SymbolKind.Variable) {
      scopeName = symbol.getRootParent(MethodSymbol.class)
        .map(SourceDefinedSymbol::getName)
        .map(name -> name.toLowerCase(Locale.ENGLISH))
        .orElse("");
    }

    var symbolDto = Symbol.builder()
      .mdoRef(mdoRef)
      .moduleType(moduleType)
      .scopeName(scopeName)
      .symbolKind(indexedKindOf(symbol.getSymbolKind()))
      .symbolName(symbolName)
      .build();

    return symbolOccurrenceRepository.getAllBySymbol(symbolDto)
      .stream()
      .map(this::buildReference)
      .flatMap(Optional::stream)
      .collect(Collectors.toList());
  }

  /**
   * Поиск символа по позиции курсора.
   *
   * @param uri      URI документа, в котором необходимо осуществить поиск.
   * @param position позиция курсора.
   * @return данные ссылки.
   */
  public Optional<Reference> getReference(URI uri, Position position) {
    return locationRepository.findByPosition(uri, position).flatMap(this::buildReference);
  }

  /**
   * Цель ссылки без данных места обращения.
   *
   * @param uri URI документа.
   * @param position позиция обращения.
   * @return доступный символ по тем же правилам, что и {@link #getReference}.
   */
  public Optional<com.github._1c_syntax.bsl.languageserver.context.symbol.Symbol> getTargetSymbol(
    URI uri, Position position) {
    return locationRepository.findByPosition(uri, position).flatMap(this::targetSymbolOf);
  }

  private Optional<com.github._1c_syntax.bsl.languageserver.context.symbol.Symbol> targetSymbolOf(
    SymbolOccurrence occurrence) {
    var server = serverContextProvider.getServerContext(occurrence.uri()).orElse(null);
    if (server == null) {
      return Optional.empty();
    }
    var fromOwner = server.getDocumentNoLock(occurrence.uri());
    if (fromOwner == null) {
      return Optional.empty();
    }
    if (SELF_MEMBER_SCOPE.equals(occurrence.symbol().scopeName())) {
      return selfMemberResolver.resolveSelfMember(fromOwner, occurrence.symbol().symbolKind(),
        occurrence.symbol().symbolName());
    }
    return getSourceDefinedSymbol(server, occurrence.symbol())
      .filter(target -> ReferenceAccessibility.isAccessible(fromOwner, target))
      .map(target -> target);
  }

  /**
   * Поиск ссылок на символы в документе.
   *
   * @param uri URI документа, в котором нужно найти ссылки на другие символы.
   * @return Список ссылок на символы.
   */
  public List<Reference> getReferencesFrom(URI uri) {
    return locationRepository.getSymbolOccurrencesByLocationUri(uri)
      .map(this::buildReference)
      .flatMap(Optional::stream)
      .collect(Collectors.toList());
  }

  /**
   * Поиск ссылок на символы в документе.
   *
   * @param uri URI документа, в котором нужно найти ссылки на другие символы.
   * @return Список ссылок на символы.
   */
  public List<Reference> getReferencesFrom(URI uri, SymbolKind kind) {
    return getReferencesFrom(uri, kind, symbol -> true);
  }

  public List<Reference> getReferencesFrom(URI uri, SymbolKind kind, Predicate<Symbol> target) {
    return locationRepository.getSymbolOccurrencesByLocationUri(uri)
      .filter(s -> s.symbol().symbolKind() == kind)
      .filter(s -> target.test(s.symbol()))
      .map(this::buildReference)
      .flatMap(Optional::stream)
      .collect(Collectors.toList());
  }

  /**
   * Поиск ссылок на символы в символе.
   *
   * @param symbol Символ, в котором нужно найти ссылки на другие символы.
   * @return Список ссылок на символы.
   */
  public List<Reference> getReferencesFrom(SourceDefinedSymbol symbol) {
    return locationRepository.getSymbolOccurrencesByLocationUri(symbol.getOwner().getUri())
      .map(this::buildReference)
      .flatMap(Optional::stream)
      .filter(reference -> reference.from().equals(symbol))
      .collect(Collectors.toList());
  }

  /**
   * Очистить ссылки из/на текущий документ.
   *
   * @param uri URI документа.
   */
  public void clearReferences(URI uri) {
    var symbolOccurrences = locationRepository.getSymbolOccurrencesByLocationUri(uri);
    symbolOccurrenceRepository.deleteAll(symbolOccurrences.collect(Collectors.toSet()));
    locationRepository.delete(uri);
  }

  /**
   * Очистить ссылки во всех документах разом.
   * <p>
   * Ссылки одного документа удаляются пересборкой массивов обращений его символов, и для
   * символа, на который ссылаются тысячи документов, удаление их всех по одному квадратично.
   */
  public void clear() {
    symbolOccurrenceRepository.clear();
    locationRepository.clear();
  }

  /**
   * Атомарно заменить все обращения к символам, расположенные в документе, на новый набор.
   * <p>
   * В отличие от пары {@code clearReferences + addXxx} не оставляет окна, в котором
   * индекс документа пуст: сначала добавляются недостающие вхождения, затем удаляются
   * устаревшие (разность старого и нового наборов). Конкурентные читатели в любой момент
   * видят как минимум пересечение старого и нового наборов — «пропажа» ссылок на
   * существующие символы (и, как следствие, ложные срабатывания диагностик
   * неиспользуемых переменных/методов) исключена.
   *
   * @param uri            URI документа, чьи вхождения заменяются.
   * @param newOccurrences Новый набор вхождений (дубликаты допускаются:
   *                       повторная запись вхождения — идемпотентный no-op).
   */
  public void replaceReferences(URI uri, Iterable<SymbolOccurrence> newOccurrences) {
    var stale = locationRepository.getSymbolOccurrencesByLocationUri(uri)
      .collect(Collectors.toCollection(HashSet::new));
    var replacement = new LinkedHashSet<SymbolOccurrence>();
    var newBySymbol = new HashMap<Symbol, List<SymbolOccurrence>>();
    for (var occurrence : newOccurrences) {
      if (!replacement.add(occurrence)) {
        continue; // дубликат в пачке документа — обрабатываем ровно один раз
      }
      // Успешное удаление из stale означает, что вхождение уже есть в индексе —
      // недостающие группируем по символу и добавляем пачкой (одно копирование
      // массива символа на документ вместо копирования на каждое обращение).
      if (!stale.remove(occurrence)) {
        newBySymbol.computeIfAbsent(occurrence.symbol(), symbol -> new ArrayList<>()).add(occurrence);
      }
    }
    newBySymbol.forEach(symbolOccurrenceRepository::saveAll);
    if (!stale.isEmpty()) {
      symbolOccurrenceRepository.deleteAll(stale);
    }
    // Сторона расположений заменяется целиком одним атомарным swap-ом полного
    // набора вхождений документа — плотнее (массив вместо concurrent-множества)
    // и без «пустого окна» для читателей.
    locationRepository.replaceOccurrences(uri, replacement);
  }

  /**
   * Канонический вид callable-символа для построения/поиска ключа индекса вхождений
   * ({@code Symbol.symbolKind}), в отличие от display-{@link SymbolKind}, возвращаемого
   * {@link com.github._1c_syntax.bsl.languageserver.context.symbol.Symbol#getSymbolKind()}.
   * <p>
   * На месте вызова (например, {@code Новый ИмяКласса(...)}) неизвестно без резолва
   * документа-получателя, является ли цель обычным методом или конструктором OneScript-класса
   * ({@link com.github._1c_syntax.bsl.languageserver.context.symbol.ConstructorSymbol}) —
   * поэтому все callable-вхождения индексируются {@link #methodKey} под единым
   * {@link SymbolKind#Method} независимо от истинного вида цели (см. и
   * {@code ReferenceIndexFiller#tryRegisterLibraryClassReference}, который знает, что вызывает
   * именно конструктор, но всё равно идёт тем же общим путём индексации). Читающая сторона
   * ({@link #getReferencesTo}) обязана канонизировать так же — иначе ключ, построенный по
   * настоящему {@code getSymbolKind()} символа-цели ({@code Constructor}), никогда не совпадёт с
   * реально сохранённым ({@code Method}), и Find References/Rename/Call Hierarchy incoming
   * молча не находят ни одной ссылки на конструктор.
   * <p>
   * Так же канонизируется {@link SymbolKind#Event}: объявленные обработчики платформенных
   * событий попадают в дерево символов как {@code EventMethodSymbol} (display-вид {@code Event}),
   * но их прямые вызовы индексируются {@link #methodKey} под {@code Method} — без
   * канонизации Find References/Call Hierarchy не нашли бы ни одного прямого вызова обработчика.
   * И так же — {@link SymbolKind#Function}: методы модулей без состояния (общих модулей BSL и
   * модулей OneScript) отдаются в дереве символов как {@code Function}
   * (см. {@code RegularMethodSymbol#getSymbolKind()}), но их вызовы индексируются под {@code Method}.
   * Точка расширения при появлении новых callable-{@link SymbolKind} — сюда достаточно добавить
   * очередной случай.
   *
   * @param symbolKind реальный (display) вид искомого/индексируемого символа.
   * @return канонический вид для ключа индекса.
   */
  private static SymbolKind indexedKindOf(SymbolKind symbolKind) {
    if (symbolKind == SymbolKind.Constructor
      || symbolKind == SymbolKind.Event
      || symbolKind == SymbolKind.Function) {
      return SymbolKind.Method;
    }
    return symbolKind;
  }

  /**
   * Ключ вызова метода или конструктора под каноническим видом {@link SymbolKind#Method}.
   */
  Symbol methodKey(String mdoRef, ModuleType moduleType, String name) {
    return new Symbol(mdoRef, moduleType, "", SymbolKind.Method, canonicalName(name));
  }

  /**
   * Имя модуля формируется по тем же правилам, что и в {@link ModuleSymbol}.
   */
  Symbol moduleKey(String mdoRef, ModuleType moduleType) {
    return new Symbol(mdoRef, moduleType, "", SymbolKind.Module,
      canonicalName(ModuleSymbol.nameOf(mdoRef, moduleType)));
  }

  /**
   * Имя метода задаёт область видимости локальной переменной. Для переменной модуля оно пустое.
   */
  Symbol variableKey(String mdoRef, ModuleType moduleType, String methodName, String variableName) {
    return new Symbol(mdoRef, moduleType, canonicalName(methodName), SymbolKind.Variable, canonicalName(variableName));
  }

  /**
   * Маркер области видимости позволяет восстановить self-член через {@link SelfMemberResolver}.
   */
  Symbol selfMemberKey(String mdoRef, ModuleType moduleType, SymbolKind kind, String name) {
    return new Symbol(mdoRef, moduleType, SELF_MEMBER_SCOPE, kind, canonicalName(name));
  }

  private String canonicalName(String name) {
    return stringInterner.intern(name.toLowerCase(Locale.ENGLISH));
  }

  private Optional<Reference> buildReference(
    SymbolOccurrence symbolOccurrence
  ) {

    var uri = symbolOccurrence.uri();

    var serverContextOpt = serverContextProvider.getServerContext(uri);
    if (serverContextOpt.isEmpty()) {
      return Optional.empty();
    }
    var serverContext = serverContextOpt.get();

    if (SELF_MEMBER_SCOPE.equals(symbolOccurrence.symbol().scopeName())) {
      return buildSelfMemberReference(serverContext, symbolOccurrence);
    }

    return getSourceDefinedSymbol(serverContext, symbolOccurrence.symbol())
      .map((SourceDefinedSymbol symbol) -> {
        var from = getFromSymbol(serverContext, symbolOccurrence);
        var range = symbolOccurrence.range();
        var occurrenceType = symbolOccurrence.occurrenceType();
        return new Reference(from, symbol, uri, range, occurrenceType);
      })
      .filter(ReferenceAccessibility::isAccessible);
  }

  /**
   * Реконструировать {@code Reference} для вхождения self-члена: цель — синтетический
   * {@code PlatformMemberSymbol}, собранный {@link SelfMemberResolver} по
   * self-типу документа и имени/виду члена. Если self-типа нет или член не найден
   * (конфигурационные типы ещё не зарегистрированы) — empty; корректная подсветка/
   * резолв восстановятся при переиндексации на {@code ConfigurationTypesRegisteredEvent}.
   */
  private Optional<Reference> buildSelfMemberReference(ServerContext serverContext, SymbolOccurrence occurrence) {
    var document = serverContext.getDocumentNoLock(occurrence.uri());
    if (document == null) {
      return Optional.empty();
    }
    return selfMemberResolver
      .resolveSelfMember(document, occurrence.symbol().symbolKind(), occurrence.symbol().symbolName())
      .map(memberSymbol -> new Reference(
        getFromSymbol(serverContext, occurrence),
        memberSymbol,
        occurrence.uri(),
        occurrence.range(),
        occurrence.occurrenceType()));
  }

  private static Optional<SourceDefinedSymbol> getSourceDefinedSymbol(ServerContext serverContext, Symbol symbolEntity) {
    var mdoRef = symbolEntity.mdoRef();
    var moduleType = symbolEntity.moduleType();
    var symbolName = symbolEntity.symbolName();

    var maybeDocument = serverContext.getDocument(mdoRef, moduleType);

    if (symbolEntity.symbolKind() == SymbolKind.Variable) {
      return maybeDocument
        .map(DocumentContext::getSymbolTree)
        .flatMap(symbolTree -> symbolTree.getMethodSymbol(symbolEntity.scopeName())
          // Из метода видны не все переменные модуля: созданная присваиванием в теле модуля
          // живёт в нём одном.
          .map(method -> symbolTree.getVariableSymbol(symbolName, method)
            .or(() -> symbolTree.getModuleVariableVisibleFromMethods(symbolName)))
          .orElseGet(() -> symbolTree.getVariableSymbol(symbolName, symbolTree.getModule())));
    }

    if (symbolEntity.symbolKind() == SymbolKind.Module) {
      return maybeDocument
        .map(DocumentContext::getSymbolTree)
        .map(SymbolTree::getModule);
    }

    return maybeDocument
      .map(DocumentContext::getSymbolTree)
      .flatMap(symbolTree -> symbolTree.getMethodSymbol(symbolName));
  }

  private static SourceDefinedSymbol getFromSymbol(ServerContext serverContext, SymbolOccurrence symbolOccurrence) {
    var uri = symbolOccurrence.uri();
    var position = symbolOccurrence.startPosition();

    return Optional.ofNullable(serverContext.getDocumentNoLock(uri))
      .map(DocumentContext::getSymbolTree)
      .map(symbolTree -> symbolTree.getSymbolAtPosition(position))
      .orElseThrow();
  }

}
