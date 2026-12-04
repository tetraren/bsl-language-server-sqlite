/*
 * This file is a part of MDClasses.
 *
 * Copyright (c) 2019 - 2026
 * Tymko Oleg <olegtymko@yandex.ru>, Maximov Valery <maximovvalery@gmail.com> and contributors
 *
 * SPDX-License-Identifier: LGPL-3.0-or-later
 * Modified for BSL Language Server on 2026-12-02 to bound form string interning.
 */
package com.github._1c_syntax.bsl.reader.common.context;

import com.github._1c_syntax.bsl.mdo.storage.ManagedFormData;
import com.github._1c_syntax.bsl.mdo.storage.form.FormAddition;
import com.github._1c_syntax.bsl.mdo.storage.form.FormButton;
import com.github._1c_syntax.bsl.mdo.storage.form.FormCommand;
import com.github._1c_syntax.bsl.mdo.storage.form.FormContextMenu;
import com.github._1c_syntax.bsl.mdo.storage.form.FormDecoration;
import com.github._1c_syntax.bsl.mdo.storage.form.FormElementType;
import com.github._1c_syntax.bsl.mdo.storage.form.FormExtendedTooltip;
import com.github._1c_syntax.bsl.mdo.storage.form.FormField;
import com.github._1c_syntax.bsl.mdo.storage.form.FormGroup;
import com.github._1c_syntax.bsl.mdo.storage.form.FormParameter;
import com.github._1c_syntax.bsl.mdo.storage.form.FormTable;
import com.github._1c_syntax.bsl.mdo.storage.form.FormUnknown;
import com.github._1c_syntax.bsl.reader.common.TransformationUtils;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.thoughtworks.xstream.io.HierarchicalStreamReader;
import lombok.EqualsAndHashCode;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Контекст чтения элементов формы с ограниченным кэшем коротких строк.
 */
@Slf4j
@EqualsAndHashCode(callSuper = true)
public class FormElementReaderContext extends AbstractReaderContext {

  private static final Class<?> DEFAULT_CLASS_FORM_ELEMENT = FormUnknown.class;
  private static final Map<String, Class<?>> CLASSES = fillClassesMap();
  private static final Map<FormElementType, Class<?>> ELEMENT_CLASSES = fillElementClasses();
  private static final int MAX_INTERNED_LENGTH = 48;
  private static final Cache<String, String> INTERNED_STRINGS = Caffeine.newBuilder()
    .maximumSize(4_096)
    .build();

  private final String nodeName;

  public FormElementReaderContext(String nodeName, HierarchicalStreamReader reader) {
    super(reader);
    this.nodeName = nodeName;
    this.name = nodeName;
    this.realClass = CLASSES.get(nodeName.toLowerCase(Locale.ROOT));
    this.builder = TransformationUtils.builder(realClass);
  }

  public FormElementReaderContext(FormElementType elementType, String nodeName, HierarchicalStreamReader reader) {
    super(reader);
    this.nodeName = nodeName;
    this.name = nodeName;
    this.realClass = CLASSES.getOrDefault(nodeName.toLowerCase(Locale.ROOT), DEFAULT_CLASS_FORM_ELEMENT);
    if (this.realClass == DEFAULT_CLASS_FORM_ELEMENT) {
      var elementClass = ELEMENT_CLASSES.getOrDefault(elementType, FormUnknown.class);
      if (elementClass != this.realClass) {
        this.realClass = elementClass;
      }
    }
    this.builder = TransformationUtils.builder(realClass);
    setValue("type", elementType);
  }

  @Override
  public Object build() {
    if (realClass == FormAttributeWrapper.class) {
      var wrapper = (FormAttributeWrapper) super.build();
      if (isTopLevelAttribute(nodeName)) {
        return wrapper.toFormAttribute();
      }
      return wrapper;
    }
    if (realClass == FormExtendedTooltip.class) {
      setValue("type", FormElementType.EXTENDED_TOOLTIP);
    }
    return super.build();
  }

  private static boolean isTopLevelAttribute(String nodeName) {
    return "Attribute".equals(nodeName) || "attributes".equals(nodeName);
  }

  @Override
  public void setValue(String methodName, @Nullable Object value) {
    if (value instanceof String text && text.length() <= MAX_INTERNED_LENGTH) {
      super.setValue(methodName, INTERNED_STRINGS.get(text, key -> key));
      return;
    }
    super.setValue(methodName, value);
  }

  @Override
  public @Nullable Class<?> fieldType(String fieldName) {
    var clazz = CLASSES.get(fieldName.toLowerCase(Locale.ROOT));
    if (clazz == null) {
      clazz = super.fieldType(fieldName);
    }
    return clazz;
  }

  private static Map<FormElementType, Class<?>> fillElementClasses() {
    Map<FormElementType, Class<?>> map = new HashMap<>();
    map.put(FormElementType.TABLE, FormTable.class);
    map.put(FormElementType.CONTEXT_MENU, FormContextMenu.class);
    map.put(FormElementType.EXTENDED_TOOLTIP, FormExtendedTooltip.class);

    List.of(
      FormElementType.INPUT_FIELD,
      FormElementType.CHECK_BOX_FIELD,
      FormElementType.CALENDAR_FIELD,
      FormElementType.HTML_DOCUMENT_FIELD,
      FormElementType.TEXT_DOCUMENT_FIELD,
      FormElementType.SPREAD_SHEET_DOCUMENT_FIELD,
      FormElementType.FORMATTED_DOCUMENT_FIELD,
      FormElementType.PDF_DOCUMENT_FIELD,
      FormElementType.RADIO_BUTTON_FIELD,
      FormElementType.TRACK_BAR_FIELD,
      FormElementType.PROGRESS_BAR_FIELD,
      FormElementType.PICTURE_FIELD,
      FormElementType.LABEL_FIELD,
      FormElementType.PERIOD_FIELD,
      FormElementType.PLANNER_FIELD
    ).forEach(type -> map.put(type, FormField.class));

    List.of(
      FormElementType.GRAPHICAL_SCHEMA_FIELD,
      FormElementType.CHART_FIELD,
      FormElementType.GANTT_CHART_FIELD,
      FormElementType.GEOGRAPHICAL_SCHEMA_FIELD,
      FormElementType.DENDROGRAM_FIELD
    ).forEach(type -> map.put(type, FormField.class));

    List.of(
      FormElementType.USUAL_GROUP,
      FormElementType.PAGE,
      FormElementType.PAGES,
      FormElementType.BUTTON_GROUP,
      FormElementType.COLUMN_GROUP,
      FormElementType.COMMAND_BAR,
      FormElementType.POPUP
    ).forEach(type -> map.put(type, FormGroup.class));

    List.of(
      FormElementType.USUAL_BUTTON,
      FormElementType.COMMAND_BAR_BUTTON,
      FormElementType.COMMAND_BAR_HYPERLINK,
      FormElementType.HYPERLINK
    ).forEach(type -> map.put(type, FormButton.class));

    List.of(
      FormElementType.LABEL_DECORATION,
      FormElementType.PICTURE_DECORATION
    ).forEach(type -> map.put(type, FormDecoration.class));

    List.of(
      FormElementType.SEARCH_STRING_ADDITION,
      FormElementType.SEARCH_CONTROL_ADDITION,
      FormElementType.VIEW_STATUS_ADDITION
    ).forEach(type -> map.put(type, FormAddition.class));

    map.put(FormElementType.UNKNOWN, FormUnknown.class);
    return Collections.unmodifiableMap(map);
  }

  private static Map<String, Class<?>> fillClassesMap() {
    return Map.ofEntries(
      Map.entry("formcommands", FormCommand.class),
      Map.entry("commands", FormCommand.class),
      Map.entry("command", FormCommand.class),
      Map.entry("parameters", FormParameter.class),
      Map.entry("parameter", FormParameter.class),
      Map.entry("form", ManagedFormData.class),
      Map.entry("attributes", FormAttributeWrapper.class),
      Map.entry("columns", FormAttributeWrapper.class),
      Map.entry("autocommandbar", FormGroup.class),
      Map.entry("additionalcolumns", FormAttributeWrapper.class),
      Map.entry("attribute", FormAttributeWrapper.class),
      Map.entry("column", FormAttributeWrapper.class),
      Map.entry(ManagedFormData.class.getName().toLowerCase(Locale.ROOT), ManagedFormData.class)
    );
  }
}
