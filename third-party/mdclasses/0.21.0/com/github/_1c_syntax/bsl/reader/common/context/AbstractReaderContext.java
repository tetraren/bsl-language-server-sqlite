/*
 * This file is a part of MDClasses.
 *
 * Copyright (c) 2019 - 2026
 * Tymko Oleg <olegtymko@yandex.ru>, Maximov Valery <maximovvalery@gmail.com> and contributors
 *
 * SPDX-License-Identifier: LGPL-3.0-or-later
 * Modified for BSL Language Server on 2026-11-28 to reuse unpublished cache lists.
 * Modified on 2026-12-02 to scope module lookup in local workspaces.
 *
 * MDClasses is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3.0 of the License, or (at your option) any later version.
 *
 * MDClasses is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with MDClasses.
 */
package com.github._1c_syntax.bsl.reader.common.context;

import com.github._1c_syntax.bsl.mdo.Module;
import com.github._1c_syntax.bsl.mdo.children.ObjectModule;
import com.github._1c_syntax.bsl.reader.MDReader;
import com.github._1c_syntax.bsl.reader.common.MetadataInput;
import com.github._1c_syntax.bsl.reader.common.TransformationUtils;
import com.github._1c_syntax.bsl.reader.common.converter.ProtectedModuleInfo;
import com.github._1c_syntax.bsl.reader.common.xstream.ExtendXStream;
import com.github._1c_syntax.bsl.support.SupportVariant;
import com.github._1c_syntax.bsl.types.ConfigurationSource;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.MdoReference;
import com.github._1c_syntax.bsl.types.ModuleType;
import com.thoughtworks.xstream.io.HierarchicalStreamReader;
import lombok.Getter;
import lombok.Setter;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Сохраняемый контекст при чтении файла
 */
public abstract class AbstractReaderContext {

  protected static final String MODULES_FIELD_NAME = "modules";
  private static final int MAX_CACHED_KEYS = 256;
  private static final Map<String, String> CACHE_KEYS = new ConcurrentHashMap<>();

  /**
   * Путь к текущему, читаемому файлу
   */
  @Getter
  protected final Path currentPath;

  /**
   * Ридер файла
   */
  @Getter
  protected final MDReader mdReader;

  /**
   * Класс будущего объекта
   */
  @Getter
  protected Class<?> realClass;

  /**
   * Билдер объекта
   */
  @Getter
  protected Object builder;

  /**
   * Режим поддержки
   */
  @Getter
  protected SupportVariant supportVariant;

  /**
   * Тип объекта ссылки
   */
  @Getter
  protected MDOType mdoType;

  /**
   * Ссылка на текущий объект
   */
  @Getter
  protected MdoReference mdoReference = MdoReference.EMPTY;

  /**
   * Имя прочитанного объекта
   */
  @Setter
  @Getter
  protected String name;

  /**
   * Последнее прочитанное поле
   */
  @Setter
  @Getter
  @Nullable
  private String lastName;

  /**
   * Значение последнего прочитанного поля
   */
  @Setter
  @Getter
  @Nullable
  private Object lastValue;

  /**
   * Всякие прочитанные атрибуты
   */
  private final Map<String, Object> cache;
  private final Object cacheListLock = new Object();
  private boolean cacheExposed;

  protected AbstractReaderContext(HierarchicalStreamReader reader) {
    currentPath = ExtendXStream.getCurrentPath(reader);
    mdReader = ExtendXStream.getCurrentMDReader(reader);

    cache = new ConcurrentHashMap<>();
    mdoType = MDOType.UNKNOWN;
    supportVariant = SupportVariant.NONE;
    realClass = String.class; // заглушка
    builder = ""; // заглушка
    name = ""; // заглушка
  }

  protected AbstractReaderContext(Path currentPath, MDReader mdReader) {
    this.currentPath = currentPath;
    this.mdReader = mdReader;

    cache = new ConcurrentHashMap<>();
    mdoType = MDOType.UNKNOWN;
    supportVariant = SupportVariant.NONE;
    realClass = String.class; // заглушка
    builder = ""; // заглушка
    name = ""; // заглушка
  }

  /**
   * Для установки значения поля собираемого объекта
   *
   * @param methodName Имя поля\метода
   * @param value      устанавливаемое значение
   */
  public void setValue(String methodName, @Nullable Object value) {
    if (value != null) {
      TransformationUtils.setValue(builder, methodName, value);
      var key = cacheKey(methodName);
      cache.compute(key, (ignored, existing) -> accumulate(existing, value));
    }
  }

  private Object accumulate(@Nullable Object existing, Object value) {
    if (existing instanceof CachedList list) {
      synchronized (cacheListLock) {
        if (!cacheExposed && !list.exposed) {
          return list.append(value);
        }
      }
    }
    if (existing instanceof List<?> values) {
      int additional = value instanceof List<?> elements ? elements.size() : 1;
      return new CachedList(values, additional).append(value);
    }
    if (existing != null && !existing.equals(value)) {
      var list = new CachedList();
      list.add(existing);
      return list.append(value);
    }
    return value instanceof List<?> values ? new CachedList(values, 0) : value;
  }

  /**
   * После выдачи живой карты список мог стать доступен читателю через любой её ключ.
   */
  public Map<String, Object> getCache() {
    synchronized (cacheListLock) {
      cacheExposed = true;
      return cache;
    }
  }

  /**
   * Получение класса типа поля
   *
   * @param fieldName Имя поля\метода
   * @return Определенный класс, если не найден, тогда null
   */
  public @Nullable Class<?> fieldType(String fieldName) {
    return (Class<?>) TransformationUtils.fieldType(builder, fieldName);
  }

  /**
   * Сборка контекста в объект
   */
  public Object build() {
    var result = TransformationUtils.build(builder, currentPath);
    assert result != null;
    return result;
  }

  @SuppressWarnings("unchecked")
  public <T> T getFromCache(String key, T defaultValue) {
    var value = readCachedValue(key);
    return value == null ? defaultValue : (T) value;
  }

  @SuppressWarnings("unchecked")
  @Nullable
  public <T> T getFromCache(String key) {
    return (T) readCachedValue(key);
  }

  private @Nullable Object readCachedValue(String key) {
    var value = cache.get(cacheKey(key));
    if (value instanceof CachedList list) {
      synchronized (cacheListLock) {
        list.exposed = true;
      }
    }
    return value;
  }

  private static String cacheKey(String name) {
    var known = CACHE_KEYS.get(name);
    if (known != null) {
      return known;
    }
    var normalized = name.toLowerCase(Locale.ROOT);
    if (CACHE_KEYS.size() < MAX_CACHED_KEYS) {
      CACHE_KEYS.putIfAbsent(name, normalized);
    }
    return normalized;
  }

  // Последующие записи копируют список, переданный читателю, и продолжают накопление в новой копии.
  private static final class CachedList extends ArrayList<Object> {
    private boolean exposed;

    private CachedList() {
    }

    private CachedList(List<?> values, int additional) {
      super(values.size() + additional);
      append(values);
    }

    private CachedList append(Object value) {
      if (value instanceof List<?> values) {
        ensureCapacity(size() + values.size());
        for (var item : values) {
          add(item);
        }
      } else {
        add(value);
      }
      return this;
    }
  }

  protected void setValueModules() {
    var modules = readModules();
    if (!modules.isEmpty()) {
      setValue(MODULES_FIELD_NAME, modules);
    }
  }

  private List<Module> readModules() {
    var folder = mdReader.moduleFolder(currentPath, mdoType);
    var workspaceInput = mdReader.getWorkspaceInput();
    if (!MetadataInput.exists(folder, workspaceInput)) {
      return Collections.emptyList();
    }

    var moduleTypes = ModuleType.byMDOType(mdoType);
    if (moduleTypes.isEmpty()) {
      return Collections.emptyList();
    }

    var isDesigner = mdReader.getConfigurationSource() == ConfigurationSource.DESIGNER;
    List<Module> modules = new ArrayList<>();
    moduleTypes.forEach((ModuleType moduleType) -> {
        var protectedModuleInfo = new ProtectedModuleInfo(mdReader.modulePath(folder, name, moduleType),
          isDesigner, workspaceInput);
        if (protectedModuleInfo.isExist()) {
          modules.add(ObjectModule.builder()
            .moduleType(moduleType)
            .uri(protectedModuleInfo.getModulePath().toUri())
            .owner(mdoReference)
            .supportVariant(supportVariant)
            .isProtected(protectedModuleInfo.isProtected())
            .build());
        }
      }
    );
    modules.sort(Comparator.comparing(Module::toString));
    return modules;
  }
}
