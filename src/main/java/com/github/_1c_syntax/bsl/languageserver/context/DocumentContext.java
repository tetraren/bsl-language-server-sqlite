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
package com.github._1c_syntax.bsl.languageserver.context;

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.configuration.LanguageServerConfiguration;
import com.github._1c_syntax.bsl.languageserver.context.computer.CognitiveComplexityComputer;
import com.github._1c_syntax.bsl.languageserver.context.computer.ComplexityData;
import com.github._1c_syntax.bsl.languageserver.context.computer.Computer;
import com.github._1c_syntax.bsl.languageserver.context.computer.CyclomaticComplexityComputer;
import com.github._1c_syntax.bsl.languageserver.context.computer.DiagnosticComputer;
import com.github._1c_syntax.bsl.languageserver.context.computer.DiagnosticIgnoranceComputer;
import com.github._1c_syntax.bsl.languageserver.context.computer.QueryComputer;
import com.github._1c_syntax.bsl.languageserver.context.computer.SymbolTreeComputer;
import com.github._1c_syntax.bsl.languageserver.context.symbol.EventHandlerClassifier;
import com.github._1c_syntax.bsl.languageserver.context.symbol.MethodSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SelfMemberClassifier;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SourceDefinedSymbol;
import com.github._1c_syntax.bsl.languageserver.context.symbol.SymbolTree;
import com.github._1c_syntax.bsl.languageserver.utils.Trees;
import com.github._1c_syntax.bsl.languageserver.utils.WorkspaceInput;
import com.github._1c_syntax.bsl.mdo.MD;
import com.github._1c_syntax.bsl.parser.BSLLexer;
import com.github._1c_syntax.bsl.parser.BSLParser;
import com.github._1c_syntax.bsl.parser.BSLTokenizer;
import com.github._1c_syntax.bsl.parser.SDBLTokenizer;
import com.github._1c_syntax.bsl.support.SupportVariant;
import com.github._1c_syntax.bsl.types.ModuleType;
import com.github._1c_syntax.utils.Lazy;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Locked;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.antlr.v4.runtime.Token;
import org.apache.commons.io.FilenameUtils;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.SymbolKind;
import com.github._1c_syntax.bsl.languageserver.references.model.ManagedSnapshotDelta;
import org.eclipse.lsp4j.Range;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.antlr.v4.runtime.Token.DEFAULT_CHANNEL;

/**
 * Контекст документа - содержит полную информацию об анализируемом файле.
 * <p>
 * Управляет синтаксическим деревом, токенизацией, символьной таблицей,
 * метриками сложности, диагностиками и другими аспектами анализа кода BSL.
 * Является центральным объектом для работы с отдельным файлом модуля.
 */
@Component
@Scope("prototype")
@Slf4j
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
//@NullUnmarked
public class DocumentContext implements Comparable<DocumentContext> {

  private static final Pattern CONTENT_SPLIT_PATTERN = Pattern.compile("\r?\n|\r");
  private static final int FINGERPRINT_CHUNK = 4096;

  @Getter
  @EqualsAndHashCode.Include
  private final URI uri;

  @Nullable
  private volatile String content;

  /**
   * Отпечаток последнего разобранного содержимого; {@code null}, пока документ не
   * разбирался ни разу. В отличие от самого содержимого переживает освобождение
   * вторичных данных: по нему повторный разбор отличает перечитывание того же текста
   * от настоящей правки.
   */
  private byte @Nullable [] contentFingerprint;

  @Getter
  private byte @Nullable [] managedSourceDigest;
  private volatile @Nullable SourceRevision sourceRevision;

  /**
   * Отличалось ли содержимое, с которым документ разобран последний раз, от того,
   * с которым он был разобран до этого. У документа, разбираемого впервые, — {@code true}.
   */
  @Getter
  private boolean contentChangedOnLastRebuild = true;

  @Getter
  private int version;

  private final ServerContext context;
  @SuppressWarnings("NullAway.Init")
  @Setter(onMethod_ = {@Autowired})
  private DiagnosticComputer diagnosticComputer;

  @SuppressWarnings("NullAway.Init")
  @Setter(onMethod_ = {@Autowired})
  private ObjectProvider<CognitiveComplexityComputer> cognitiveComplexityComputerProvider;
  @SuppressWarnings("NullAway.Init")
  @Setter(onMethod_ = {@Autowired})
  private ObjectProvider<CyclomaticComplexityComputer> cyclomaticComplexityComputerProvider;

  @SuppressWarnings("NullAway.Init")
  @Setter(onMethod_ = {@Autowired})
  private OScriptModuleTypeResolver oScriptModuleTypeResolver;

  @SuppressWarnings("NullAway.Init")
  @Setter(onMethod_ = {@Autowired})
  private SelfMemberClassifier selfMemberClassifier;

  @SuppressWarnings("NullAway.Init")
  @Setter(onMethod_ = {@Autowired})
  private EventHandlerClassifier eventHandlerClassifier;

  @Nullable
  private BSLTokenizer tokenizer;

  @Getter
  private volatile boolean snapshotDeferred;
  private volatile java.lang.ref.WeakReference<SymbolTree> snapshotTree;
  private volatile @Nullable RestoredContent restoredContent;

  private final AtomicReference<@Nullable SymbolTree> symbolTree = new AtomicReference<>();
  private static final ThreadLocal<java.util.Set<URI>> loadingSymbolTrees =
    ThreadLocal.withInitial(java.util.HashSet::new);

  private SymbolTree currentTree() {
    var current = symbolTree.get();
    if (current != null) {
      return current;
    }
    var empty = SymbolTreeComputer.empty(this);
    var installed = symbolTree.compareAndExchange(null, empty);
    return installed == null ? empty : installed;
  }

  @Getter
  private final FileType fileType;

  @Getter
  private boolean isComputedDataFrozen;

  private final ReentrantLock computeLock = new ReentrantLock();
  private final ReentrantLock diagnosticsLock = new ReentrantLock();

  private final Lazy<String[]> contentList = new Lazy<>(this::computeContentList, computeLock);
  private final Lazy<ModuleType> moduleType = new Lazy<>(this::computeModuleType, computeLock);
  // MD-объект и mdoRef документа зависят только от его URI и конфигурации (не от содержимого),
  // а конфигурация после прочтения инвариантна на всё время жизни DocumentContext (её
  // перезагрузка в ServerContext.clear() выбрасывает все документы). Поэтому намеренно НЕ
  // сбрасываются в clearSecondaryData. Пересчитываются, только если документ заведён до
  // прочтения конфигурации (rebindToConfiguration).
  private final Lazy<Optional<MD>> mdObject = new Lazy<>(this::computeMdObject, computeLock);
  private final Lazy<String> mdoRef = new Lazy<>(this::computeMdoRef, computeLock);
  private final Lazy<ComplexityData> cognitiveComplexityData
    = new Lazy<>(this::computeCognitiveComplexity, computeLock);
  private final Lazy<ComplexityData> cyclomaticComplexityData
    = new Lazy<>(this::computeCyclomaticComplexity, computeLock);
  private final Lazy<DiagnosticIgnoranceComputer.Data> diagnosticIgnoranceData
    = new Lazy<>(this::computeDiagnosticIgnorance, computeLock);
  private final Lazy<MetricStorage> metrics = new Lazy<>(this::computeMetrics, computeLock);
  private final Lazy<List<Diagnostic>> diagnostics = new Lazy<>(this::computeDiagnostics, diagnosticsLock);

  private final Lazy<List<SDBLTokenizer>> queries = new Lazy<>(this::computeQueries, computeLock);

  public DocumentContext(URI uri, ServerContext context) {
    this.uri = uri;
    this.context = context;
    this.fileType = computeFileType(uri);
  }

  public ServerContext getServerContext() {
    return context;
  }

  public boolean hasSnapshotContent() {
    var restored = restoredContent;
    return restored == null ? tokenizer != null : restored.syntax != null;
  }

  public boolean retainsSnapshotContent() {
    return restoredContent != null;
  }

  public boolean hasPersistentIndex() {
    return context.getReferenceDatabase() != null;
  }

  public byte[] getContentFingerprint() {
    return java.util.Objects.requireNonNull(contentFingerprint).clone();
  }

  void restoreSnapshot(byte[] fingerprint) {
    contentFingerprint = fingerprint;
    sourceRevision = new SourceRevision(this, fingerprint);
    snapshotDeferred = true;
    restoredContent = new RestoredContent(fingerprint);
    freezeComputedData();
  }

  boolean matchesFingerprint(byte[] fingerprint) {
    return Arrays.equals(contentFingerprint, fingerprint);
  }

  /**
   * The canonical revision that a cached member may refer to. A temporary parse can only
   * supply a member of that revision when its content matches the registered document.
   */
  public @Nullable SourceRevision memberSourceRevision() {
    if (!hasPersistentIndex()) {
      return null;
    }
    var canonical = context.getDocumentNoLock(uri);
    var revision = canonical == null ? null : canonical.sourceRevision;
    return revision != null && matchesFingerprint(revision.fingerprint) ? revision : null;
  }

  public static final class SourceRevision {
    private final java.lang.ref.WeakReference<DocumentContext> owner;
    private final URI uri;
    private final byte[] fingerprint;

    private SourceRevision(DocumentContext document, byte[] fingerprint) {
      owner = new java.lang.ref.WeakReference<>(document);
      uri = document.uri;
      this.fingerprint = fingerprint;
    }

    public @Nullable SourceDefinedSymbol resolve(
      @Nullable SourceDefinedSymbol known, String name, SymbolKind kind, int line, int column
    ) {
      var document = owner.get();
      if (document == null || !isCurrent(document)) {
        return null;
      }
      boolean open = document.context.isDocumentOpened(document);
      if (known != null && !open) {
        return known;
      }
      try {
        var tree = open ? document.getSymbolTreeNoLock() : document.getSymbolTree(fingerprint);
        var symbol = tree.findSymbolBySelectionRange(new Position(line, column))
          .filter(candidate -> candidate.getSymbolKind() == kind && candidate.getName().equals(name))
          .orElse(null);
        return isCurrent(document) ? symbol : null;
      } catch (DocumentContentUnavailableException | java.io.UncheckedIOException unavailable) {
        return null;
      }
    }

    private boolean isCurrent(DocumentContext document) {
      return document.sourceRevision == this && document.context.getDocumentNoLock(uri) == document;
    }
  }

  boolean attachSnapshotBuffer(String text, int editorVersion) {
    if (!snapshotDeferred || content != null || !matchesFingerprint(contentFingerprint(text))) {
      return false;
    }
    var restored = restoredContent;
    if (restored != null) {
      restored.seedText(text);
    }
    content = text;
    version = editorVersion;
    return true;
  }

  boolean closeUnchangedSnapshotBuffer() {
    if (content == null || !isUnchangedSnapshotFile()) {
      return false;
    }
    if (retainsSnapshotContent()) {
      content = null;
    } else {
      clearSecondaryData();
    }
    version = 0;
    return true;
  }

  public boolean isUnchangedSnapshotFile() {
    if (!snapshotDeferred) {
      return false;
    }
    try {
      var restored = restoredContent;
      if (restored != null) {
        restored.verifyDisk();
        return true;
      }
      return matchesFingerprint(contentFingerprint(readSourceFile()));
    } catch (IOException | IllegalArgumentException | DocumentContentUnavailableException failure) {
      return false;
    }
  }

  public SymbolTree getSymbolTree() {
    return getSymbolTree(null);
  }

  private SymbolTree getSymbolTree(byte @Nullable [] fingerprint) {
    var restored = restoredContent;
    if (restored != null) {
      return restored.tree(true);
    }
    if (snapshotDeferred) {
      var weak = snapshotTree;
      var known = weak == null ? null : weak.get();
      if (known != null) {
        return known;
      }
      var loading = loadingSymbolTrees.get();
      if (!loading.add(uri)) {
        return currentTree();
      }
      try {
        var tree = withSnapshotContent(document -> {
          if (fingerprint != null && !document.matchesFingerprint(fingerprint)) {
            throw new DocumentContentUnavailableException(uri);
          }
          return document.getSymbolTree();
        });
        if (snapshotDeferred) {
          snapshotTree = new java.lang.ref.WeakReference<>(tree);
          return tree;
        }
      } finally {
        loading.remove(uri);
        if (loading.isEmpty()) {
          loadingSymbolTrees.remove();
        }
      }
    }
    computeLock.lock();
    try {
      return currentTree();
    } finally {
      computeLock.unlock();
    }
  }

  /** Access the indexed revision without changing the editor state. */
  public <T> T withSnapshotContent(Function<DocumentContext, T> action) {
    if (retainsSnapshotContent()) {
      return withRestoredContent(action);
    }
    context.prepareDocumentServices(uri);
    var document = context.detachedDocument(uri);
    try {
      var parse = new DetachedDocumentParseEvent();
      boolean recording = parse.isEnabled();
      if (recording) {
        parse.begin();
      }
      var text = content;
      if (text == null) {
        text = readSourceFile();
      }
      document.applyContent(text, 0, false);
      if (recording) {
        parse.uri = uri.toString();
        parse.commit();
      }
      return action.apply(document);
    } catch (IOException failure) {
      throw new java.io.UncheckedIOException(failure);
    } finally {
      context.releaseDetachedDocument(document);
    }
  }

  @Name("bsl.DetachedDocumentParse")
  @Label("Read and parse a released document")
  @Category("BSL Language Server")
  @StackTrace(false)
  private static final class DetachedDocumentParseEvent extends Event {
    @Label("Document URI")
    String uri;
  }

  <T> T withRestoredContent(Function<DocumentContext, T> action) {
    var restored = restoredContent;
    if (restored == null || context.getDocumentNoLock(uri) != this) {
      throw new DocumentContentUnavailableException(uri);
    }
    restored.verifyBackingFile();
    restored.syntax();
    restored.tree(true);
    var result = action.apply(this);
    restored.checkCurrent();
    if (context.getDocumentNoLock(uri) != this) {
      throw new DocumentContentUnavailableException(uri);
    }
    return result;
  }

  void releaseRestoredContent() {
    restoredContent = null;
  }

  /**
   * Дерево символов, не дожидаясь идущего перестроения документа: пока оно идёт, отдаётся
   * дерево прежнего содержимого.
   * <p>
   * Дерево строится под блокировкой документа, поэтому ждать его из вычисления, которое
   * держит блокировку другого документа, значит рисковать встречным ожиданием: два
   * документа, перестраиваемые одновременно, будут ждать друг друга бесконечно.
   *
   * @return последнее построенное дерево символов.
   */
  public SymbolTree getSymbolTreeNoLock() {
    var restored = restoredContent;
    if (restored != null) {
      return restored.tree(false);
    }
    return snapshotDeferred ? getSymbolTree() : currentTree();
  }

  /**
   * Текст документа.
   *
   * @return текст документа.
   * @throws DocumentContentUnavailableException если текста у документа нет.
   */
  public String getContent() {
    var restored = restoredContent;
    return restored == null ? getLoadedContent() : restored.text();
  }

  @Locked("computeLock")
  private String getLoadedContent() {
    if (content == null) {
      throw new DocumentContentUnavailableException(uri);
    }
    return content;
  }

  /**
   * Строки текста документа.
   *
   * @return строки текста документа.
   * @throws DocumentContentUnavailableException если текста у документа нет.
   */
  @Locked("computeLock")
  public String[] getContentList() {
    return contentList.getOrCompute();
  }

  /**
   * Дерево разбора документа.
   *
   * @return дерево разбора документа.
   * @throws DocumentContentUnavailableException если текста у документа нет.
   */
  public BSLParser.FileContext getAst() {
    return withTokenizer(BSLTokenizer::getAst);
  }

  /**
   * Токены документа.
   *
   * @return токены документа.
   * @throws DocumentContentUnavailableException если текста у документа нет.
   */
  public List<Token> getTokens() {
    return withTokenizer(BSLTokenizer::getTokens);
  }

  public List<Token> getTokensFromDefaultChannel() {
    return getTokens().stream().filter(token -> token.getChannel() == DEFAULT_CHANNEL).toList();
  }

  public List<Token> getComments() {
    return getTokens().stream()
      .filter(token -> token.getType() == BSLLexer.LINE_COMMENT)
      .toList();
  }

  @Locked("computeLock")
  public String getText(Range range) {
    return getText(getContentList(), range);
  }

  public static String getText(String[] contentListUnboxed, Range range) {
    Position start = range.getStart();
    Position end = range.getEnd();

    if (start.getLine() > contentListUnboxed.length || end.getLine() > contentListUnboxed.length) {
      throw new ArrayIndexOutOfBoundsException("Range goes beyond the boundaries of the parsed document");
    }

    var startString = contentListUnboxed[start.getLine()];
    var sb = new StringBuilder();

    if (start.getLine() == end.getLine()) {
      sb.append(startString, start.getCharacter(), end.getCharacter());
    } else {
      sb.append(startString.substring(start.getCharacter())).append("\n");
    }

    for (int i = start.getLine() + 1; i <= end.getLine() - 1; i++) {
      sb.append(contentListUnboxed[i]).append("\n");
    }

    if (start.getLine() != end.getLine()) {
      sb.append(contentListUnboxed[end.getLine()], 0, end.getCharacter());
    }

    return sb.toString();
  }

  public Locale getScriptVariantLocale() {
    return getScriptVariantLanguage().getLocale();
  }

  /**
   * Язык исходников проекта: для конфигурации с заданным {@code ScriptVariant} —
   * именно он (русский/английский); для OS-файлов и проектов без mdclasses-конфы —
   * {@link LanguageServerConfiguration#getLanguage()}.
   * <p>
   * Этот язык — преобладающий в коде. Completion/format/canonicalization keyword'ов
   * пишут именно в нём, чтобы соответствовать стилю проекта (а не персональным
   * настройкам интерфейса).
   */
  public Language getScriptVariantLanguage() {
    if (fileType == FileType.OS) {
      // Единственная поправка документа к языку проекта: OneScript-файл к конфигурации
      // не относится, и её ScriptVariant про него ничего не говорит.
      return getServerContext().getLanguageServerConfiguration().getLanguage();
    }
    return getServerContext().getScriptVariantLanguage();
  }

  public MetricStorage getMetrics() {
    prepareRestoredTree();
    return metrics.getOrCompute();
  }

  public ComplexityData getCognitiveComplexityData() {
    prepareRestoredTree();
    return cognitiveComplexityData.getOrCompute();
  }

  public ComplexityData getCyclomaticComplexityData() {
    prepareRestoredTree();
    return cyclomaticComplexityData.getOrCompute();
  }

  public DiagnosticIgnoranceComputer.Data getDiagnosticIgnorance() {
    prepareRestoredTree();
    return diagnosticIgnoranceData.getOrCompute();
  }

  public ModuleType getModuleType() {
    return moduleType.getOrCompute();
  }

  public SupportVariant getSupportVariant() {
    return getMdObject().map(MD::getSupportVariant).orElse(SupportVariant.NONE);
  }

  public Optional<MD> getMdObject() {
    return mdObject.getOrCompute();
  }

  /**
   * Возвращает строковое представление ссылки связанного с объектом объекта метаданных 1С либо строку URI для
   * остальных случаев
   *
   * @return Строковое представление ссылки
   */
  public String getMdoRef() {
    return mdoRef.getOrCompute();
  }

  public List<SDBLTokenizer> getQueries() {
    return queries.getOrCompute();
  }

  public List<Diagnostic> getDiagnostics() {
    prepareRestoredTree();
    return diagnostics.getOrCompute();
  }

  private void prepareRestoredTree() {
    if (retainsSnapshotContent()) {
      getSymbolTree();
    }
  }

  /**
   * Сбрасывает закэшированные диагностики. Нужно, когда внешний триггер
   * (например, регистрация конфигурационных типов) меняет результат
   * вычисления диагностик, а содержимое документа не поменялось.
   */
  public void clearDiagnostics() {
    diagnosticsLock.lock();
    try {
      diagnostics.clear();
    } finally {
      diagnosticsLock.unlock();
    }
  }

  public List<Diagnostic> getComputedDiagnostics() {
    return Optional
      .ofNullable(diagnostics.get())
      .orElseGet(Collections::emptyList);
  }

  public void freezeComputedData() {
    isComputedDataFrozen = true;
  }

  public void unfreezeComputedData() {
    isComputedDataFrozen = false;
  }

  protected void rebuild(String content, int version) {
    applyContent(content, version, true);
  }

  private void applyContent(String content, int version, boolean indexed) {
    acquireLocks();

    try {

      var fingerprint = contentFingerprint(content);
      var contentChanged = !Arrays.equals(fingerprint, contentFingerprint);

      var restored = restoredContent;
      if (restored != null && !contentChanged) {
        restored.seedText(content);
        this.content = version == 0 ? null : content;
        this.version = version;
        contentChangedOnLastRebuild = false;
        return;
      }

      boolean versionMatches = version == this.version && version != 0;

      if (versionMatches && this.content != null && !snapshotDeferred) {
        // Содержимое не применяется — дерево остаётся прежним. Значит и отпечаток обязан
        // описывать его, а не то, что пришло: иначе следующий разбор того же текста счёл бы
        // документ неизменившимся, и записи, построенные по прежнему дереву, остались бы жить.
        contentChangedOnLastRebuild = false;
        clearDependantData();
        return;
      }

      var database = context.getReferenceDatabase();
      if (contentChanged) {
        sourceRevision = null;
      }
      if (indexed && contentChanged && database != null) {
        database.invalidateDiagnosticKey();
      }

      // Заморозка — политика («этот документ не редактируют, его вторичные данные держим»),
      // а изменение содержимого — факт. Факт сильнее: замороженным остаётся документ, который
      // после наполнения области перечитали из-за правки файла на диске, и его прежние
      // диагностики с метриками посчитаны уже по другому тексту.
      if (!isComputedDataFrozen || contentChanged) {
        clearSecondaryData();
      }

      this.content = content;
      if (tokenizer != null) {
        tokenizer.rebuild(content);
      } else {
        tokenizer = new BSLTokenizer(content);
      }
      this.version = version;
      // Перечитывание того же текста — документ освобождали, а теперь он снова нужен проходу
      // доразрешения или пакетному анализу — дерева не меняет, пока оно годно: строить его
      // заново значило бы повторить заметную долю всего разбора ради того же результата.
      boolean wasDeferred = snapshotDeferred;
      snapshotDeferred = false;
      snapshotTree = null;
      if (wasDeferred || contentChanged || !isSymbolTreeUpToDate()) {
        symbolTree.set(computeSymbolTree());
      }

      // Отпечаток запоминается последним, когда содержимое уже применено и дерево построено:
      // сорвавшийся разбор не должен выглядеть состоявшимся, иначе повторная попытка сочтёт
      // текст прежним и работу не переделает.
      contentFingerprint = fingerprint;
      if (sourceRevision == null && database != null) {
        sourceRevision = new SourceRevision(this, fingerprint);
      }
      contentChangedOnLastRebuild = contentChanged;

    } finally {
      releaseLocks();
    }

  }

  /**
   * Отпечаток содержимого — криптографическая свёртка текста.
   * <p>
   * Разрядность здесь важна: по совпадению отпечатков документ считается неизменившимся
   * и сохраняет посчитанные по нему записи. У {@code String.hashCode()} всего 32 бита, и
   * совпадения у него не редкость, а конструируемое свойство — {@code "Aa"} и {@code "BB"}
   * равны по нему при равной длине. Ошибка в эту сторону тихая: правку не заметят, и
   * записи останутся от прежнего текста.
   *
   * @param content содержимое документа.
   * @return отпечаток.
   */
  private static byte[] contentFingerprint(String content) {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      // SHA-256 обязателен для любой реализации Java, поэтому сюда попасть нельзя.
      throw new IllegalStateException(e);
    }
    // Свёртываются сами кодовые единицы UTF-16, кусками: перекодирование всего текста
    // в UTF-8 обходилось дороже самой свёртки.
    var length = content.length();
    var chunk = Math.min(FINGERPRINT_CHUNK, length);
    var chars = new char[chunk];
    var bytes = new byte[chunk * Character.BYTES];
    for (var from = 0; from < length; from += FINGERPRINT_CHUNK) {
      var count = Math.min(chunk, length - from);
      content.getChars(from, from + count, chars, 0);
      for (var i = 0; i < count; i++) {
        bytes[Character.BYTES * i] = (byte) (chars[i] >> Byte.SIZE);
        bytes[Character.BYTES * i + 1] = (byte) chars[i];
      }
      digest.update(bytes, 0, Character.BYTES * count);
    }
    return digest.digest();
  }

  /**
   * Перестроить документ по содержимому его файла.
   *
   * @return {@code true}, если файл прочитан; {@code false}, если прочитать его не удалось
   *     и документ не изменился.
   */
  protected boolean rebuildFromFileSystem() {
    try {
      // Не Files.readString: тот бросает на байтах, недопустимых в UTF-8, и модуль в другой
      // кодировке не загрузился бы вовсе. Конструктор строки заменяет их символом-заменителем.
      if (context.isManagedSnapshot()) {
        rebuildManagedSource(readSourceBytes());
      } else {
        rebuild(readSourceFile(), 0);
      }
      return true;
    } catch (NoSuchFileException e) {
      // Файл удалили раньше, чем до него дошло чтение: временный файл, удалённый каталог.
      // Это не сбой сервера — документ просто остаётся без текста.
      LOGGER.debug("Can't rebuild content from uri, file is gone: {}", uri, e);
      return false;
    } catch (IOException | IllegalArgumentException e) {
      LOGGER.error("Can't rebuild content from uri", e);
      return false;
    }
  }

  void rebuildManagedSource(byte[] bytes) {
    managedSourceDigest = ManagedSnapshotDelta.digest(bytes);
    rebuild(new String(bytes, StandardCharsets.UTF_8), 0);
  }

  protected void clearSecondaryData() {
    acquireLocks();

    try {

      content = null;
      releaseRestoredContent();
      contentList.clear();
      tokenizer = null;
      if (context.getReferenceDatabase() != null && contentFingerprint != null && isComputedDataFrozen) {
        var previous = symbolTree.getAndSet(null);
        if (!snapshotDeferred && previous != null) {
          snapshotTree = new java.lang.ref.WeakReference<>(previous);
        }
        snapshotDeferred = true;
      }
      queries.clear();
      moduleType.clear();
      clearDependantData();

      if (!isComputedDataFrozen || snapshotDeferred) {
        cognitiveComplexityData.clear();
        cyclomaticComplexityData.clear();
        metrics.clear();
        diagnosticIgnoranceData.clear();
      }
    } finally {
      releaseLocks();
    }
  }

  /**
   * Пересчитать привязку документа к метаданным конфигурации — тип модуля, объект метаданных и
   * ссылку на него — и то, что от неё зависит, не разбирая текст заново.
   * <p>
   * Дерево символов строится заново по уже разобранному тексту: от привязки зависят имя модуля
   * и вид методов. Вместе с ним забываются диагностики и сложности, посчитанные по прежним
   * символам. Если текста у документа нет, дерево не перестроить — тогда забывается отпечаток
   * содержимого, и следующий разбор даже того же текста считается правкой.
   *
   * @return {@code true}, если дерево символов построено заново.
   */
  protected boolean rebindToConfiguration() {
    acquireLocks();

    try {
      sourceRevision = null;
      moduleType.clear();
      mdObject.clear();
      mdoRef.clear();
      clearDependantData();
      cognitiveComplexityData.clear();
      cyclomaticComplexityData.clear();
      var restored = restoredContent;
      if (restored != null) {
        var rebound = new RestoredContent(restored.fingerprint);
        rebound.text = restored.text;
        rebound.syntax = restored.syntax;
        rebound.diskRevision = restored.diskRevision;
        restoredContent = rebound;
        if (restored.syntax != null) {
          rebound.tree(true);
          refreshSourceRevision();
          return true;
        }
        refreshSourceRevision();
        return false;
      }
      if (tokenizer == null) {
        contentFingerprint = null;
        return false;
      }
      symbolTree.set(computeSymbolTree());
      refreshSourceRevision();
      return true;
    } finally {
      releaseLocks();
    }
  }

  private void refreshSourceRevision() {
    var fingerprint = contentFingerprint;
    if (fingerprint != null && hasPersistentIndex()) {
      sourceRevision = new SourceRevision(this, fingerprint);
    }
  }

  /**
   * Убедитесь, что локи установлены корректно перед вызовом метода.
   */
  private void clearDependantData() {
    diagnostics.clear();
  }

  private void acquireLocks() {
    diagnosticsLock.lock();
    computeLock.lock();
  }

  private void releaseLocks() {
    computeLock.unlock();
    diagnosticsLock.unlock();
  }

  public static FileType computeFileType(URI uri) {
    var path = uri.getPath();
    return path != null && "os".equalsIgnoreCase(FilenameUtils.getExtension(path)) ? FileType.OS : FileType.BSL;
  }

  private String[] computeContentList() {
    return CONTENT_SPLIT_PATTERN.split(getContent(), -1);
  }

  /** Read exactly the revision whose ranges are in SQLite. Caller holds the document read lock. */
  public Optional<String[]> readSnapshotLines() {
    return readSnapshotText().map(text -> CONTENT_SPLIT_PATTERN.split(text, -1));
  }

  /** Reads the indexed AST without preparing semantic services. */
  public Optional<BSLParser.FileContext> readSnapshotAst() {
    var restored = restoredContent;
    if (restored == null) {
      return readSnapshotText().map(text -> new BSLTokenizer(text).getAst());
    }
    try {
      restored.verifyBackingFile();
      return Optional.of(restored.syntax().getAst());
    } catch (DocumentContentUnavailableException unavailable) {
      return Optional.empty();
    }
  }

  /** Reads the indexed text without building a symbol tree or preparing workspace metadata. */
  public Optional<String> readSnapshotText() {
    if (!snapshotDeferred) {
      return Optional.empty();
    }
    try {
      var restored = restoredContent;
      if (restored != null) {
        restored.verifyBackingFile();
        return Optional.of(restored.text());
      }
      var text = content;
      if (text == null) {
        text = readSourceFile();
      }
      return Arrays.equals(contentFingerprint, contentFingerprint(text)) ? Optional.of(text) : Optional.empty();
    } catch (IOException | IllegalArgumentException | DocumentContentUnavailableException unavailable) {
      return Optional.empty();
    }
  }

  private String readSourceFile() throws IOException {
    return new String(readSourceBytes(), StandardCharsets.UTF_8);
  }

  private byte[] readSourceBytes() throws IOException {
    var file = Path.of(uri);
    var workspace = context.getWorkspaceUri();
    if (workspace == null || !"file".equalsIgnoreCase(workspace.getScheme())) {
      return Files.readAllBytes(file);
    }
    return WorkspaceInput.readAllBytes(Path.of(workspace), file);
  }

  private <T> T withTokenizer(Function<BSLTokenizer, T> action) {
    var restored = restoredContent;
    return restored == null ? withLoadedTokenizer(action) : action.apply(restored.syntax());
  }

  @Locked("computeLock")
  private <T> T withLoadedTokenizer(Function<BSLTokenizer, T> action) {
    if (tokenizer == null) {
      throw new DocumentContentUnavailableException(uri);
    }
    return action.apply(tokenizer);
  }

  private SymbolTree computeSymbolTree() {
    return new SymbolTreeComputer(this, selfMemberClassifier, eventHandlerClassifier).compute();
  }

  private boolean isSymbolTreeUpToDate() {
    return new SymbolTreeComputer(this, selfMemberClassifier, eventHandlerClassifier).isUpToDate(currentTree());
  }


  private ModuleType computeModuleType() {
    var restored = context.snapshotModuleType(uri).orElse(null);
    if (restored != null) {
      return restored;
    }
    if (context.hasSnapshotMetadataSource() || fileType == FileType.OS && context.isCatalogRestored()) {
      return oScriptModuleTypeResolver.resolve(uri).orElse(ModuleType.UNKNOWN);
    }
    var fromConfiguration = context.getConfiguration().getModuleTypeByURI(uri);
    if (fromConfiguration != ModuleType.UNKNOWN) {
      return fromConfiguration;
    }
    return oScriptModuleTypeResolver.resolve(uri).orElse(fromConfiguration);
  }

  private Optional<MD> computeMdObject() {
    return context.findDocumentMetadata(uri);
  }

  private String computeMdoRef() {
    return context.snapshotMdoRef(uri).orElseGet(() -> MdoRefBuilder.getMdoRef(this));
  }

  private ComplexityData computeCognitiveComplexity() {
    Computer<ComplexityData> cognitiveComplexityComputer = cognitiveComplexityComputerProvider.getObject(this);
    return cognitiveComplexityComputer.compute();
  }

  private ComplexityData computeCyclomaticComplexity() {
    Computer<ComplexityData> cyclomaticComplexityComputer = cyclomaticComplexityComputerProvider.getObject(this);
    return cyclomaticComplexityComputer.compute();
  }

  private MetricStorage computeMetrics() {
    var metricsTemp = new MetricStorage();
    final List<MethodSymbol> methodsUnboxed = getSymbolTree().getMethods();

    metricsTemp.setFunctions(Math.toIntExact(methodsUnboxed.stream().filter(MethodSymbol::isFunction).count()));
    metricsTemp.setProcedures(methodsUnboxed.size() - metricsTemp.getFunctions());

    int[] nclocData = getTokensFromDefaultChannel().stream()
      .mapToInt(Token::getLine)
      .distinct().toArray();
    metricsTemp.setNclocData(nclocData);
    metricsTemp.setNcloc(nclocData.length);

    int lines;
    final List<Token> tokensUnboxed = getTokens();
    if (tokensUnboxed.isEmpty()) {
      lines = 0;
    } else {
      lines = tokensUnboxed.getLast().getLine();
    }
    metricsTemp.setLines(lines);

    int comments = (int) getComments()
      .stream()
      .map(Token::getLine)
      .distinct()
      .count();
    metricsTemp.setComments(comments);

    int statements = Trees.findAllRuleNodes(getAst(), BSLParser.RULE_statement).size();
    metricsTemp.setStatements(statements);

    metricsTemp.setCognitiveComplexity(getCognitiveComplexityData().fileComplexity());
    metricsTemp.setCyclomaticComplexity(getCyclomaticComplexityData().fileComplexity());

    return metricsTemp;
  }

  private DiagnosticIgnoranceComputer.Data computeDiagnosticIgnorance() {
    Computer<DiagnosticIgnoranceComputer.Data> diagnosticIgnoranceComputer = new DiagnosticIgnoranceComputer(this);
    return diagnosticIgnoranceComputer.compute();
  }

  private List<Diagnostic> computeDiagnostics() {
    return diagnosticComputer.compute(this);
  }

  private List<SDBLTokenizer> computeQueries() {
    return (new QueryComputer(this)).compute();
  }

  private record DiskRevision(long size, FileTime modified, FileTime created, @Nullable Object key) {
    static DiskRevision read(Path path, @Nullable WorkspaceInput scope) throws IOException {
      var attributes = scope == null ? Files.readAttributes(path, BasicFileAttributes.class) : scope.attributes(path);
      return new DiskRevision(attributes.size(), attributes.lastModifiedTime(), attributes.creationTime(),
        attributes.fileKey());
    }
  }

  /** One confirmed revision, owned by this document. Loading source and parser state has no dependencies. */
  private final class RestoredContent {
    private final byte[] fingerprint;
    private final ReentrantLock treeLock = new ReentrantLock();
    private volatile @Nullable String text;
    private volatile @Nullable BSLTokenizer syntax;
    private volatile @Nullable SymbolTree tree;
    private volatile @Nullable DiskRevision diskRevision;

    private RestoredContent(byte[] fingerprint) {
      this.fingerprint = fingerprint;
    }

    private void checkCurrent() {
      if (Thread.currentThread().isInterrupted()) {
        throw new CancellationException();
      }
      if (restoredContent != this) {
        throw new DocumentContentUnavailableException(uri);
      }
    }

    private synchronized void seedText(String buffer) {
      if (text == null) {
        text = buffer;
      }
    }

    private String text() {
      var cached = text;
      return cached == null ? loadText() : cached;
    }

    private synchronized String loadText() {
      if (text == null) {
        verifyDisk();
      }
      return Objects.requireNonNull(text);
    }

    private void verifyBackingFile() {
      if (content == null) {
        verifyDisk();
      }
    }

    private void verifyDisk() {
      try {
        var path = Path.of(uri);
        var scope = WorkspaceInput.forWorkspace(context.getWorkspaceUri());
        var current = DiskRevision.read(path, scope);
        if (!current.equals(diskRevision)) {
          loadDiskText(path, current, scope);
        }
      } catch (IOException | IllegalArgumentException failure) {
        LOGGER.debug("Cannot read indexed source {}", uri, failure);
        throw new DocumentContentUnavailableException(uri);
      }
    }

    private synchronized void loadDiskText(Path path, DiskRevision current, @Nullable WorkspaceInput scope) throws IOException {
      if (!current.equals(diskRevision)) {
        checkCurrent();
        var loaded = readSourceFile();
        if (!Arrays.equals(fingerprint, contentFingerprint(loaded)) || !current.equals(DiskRevision.read(path, scope))) {
          throw new DocumentContentUnavailableException(uri);
        }
        checkCurrent();
        text = loaded;
        diskRevision = current;
      }
    }

    private BSLTokenizer syntax() {
      var cached = syntax;
      return cached == null ? loadSyntax() : cached;
    }

    private synchronized BSLTokenizer loadSyntax() {
      if (syntax != null) {
        return syntax;
      }
      checkCurrent();
      var parser = new BSLTokenizer(text());
      parser.getAst();
      checkCurrent();
      syntax = parser;
      return parser;
    }

    private SymbolTree tree(boolean wait) {
      var cached = tree;
      if (cached != null) {
        return cached;
      }
      var loading = loadingSymbolTrees.get();
      if (loading.contains(uri)) {
        return SymbolTreeComputer.empty(DocumentContext.this);
      }
      context.prepareDocumentServices(uri);
      // A classifier can ask for another document. Only a top-level consumer may wait for its tree.
      if (wait && loading.isEmpty() && !computeLock.isHeldByCurrentThread()) {
        try {
          treeLock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new CancellationException();
        }
      } else if (!treeLock.tryLock()) {
        if (loading.isEmpty()) {
          loadingSymbolTrees.remove();
        }
        return SymbolTreeComputer.empty(DocumentContext.this);
      }
      loading.add(uri);
      try {
        if (tree != null) {
          return tree;
        }
        checkCurrent();
        syntax();
        var computed = computeSymbolTree();
        checkCurrent();
        tree = computed;
        return computed;
      } finally {
        loading.remove(uri);
        if (loading.isEmpty()) {
          loadingSymbolTrees.remove();
        }
        treeLock.unlock();
      }
    }
  }

  @Override
  public int compareTo(DocumentContext other) {
    return Comparator.comparing(DocumentContext::getUri)
      .thenComparing(DocumentContext::getVersion)
      .compare(this, other);
  }
}
