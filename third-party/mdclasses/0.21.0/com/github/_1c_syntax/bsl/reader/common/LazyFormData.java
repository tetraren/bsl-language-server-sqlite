/*
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.reader.common;

import com.github._1c_syntax.bsl.mdo.storage.EmptyFormData;
import com.github._1c_syntax.bsl.mdo.storage.FormData;
import com.github._1c_syntax.bsl.mdo.storage.form.FormAttribute;
import com.github._1c_syntax.bsl.mdo.storage.form.FormCommand;
import com.github._1c_syntax.bsl.mdo.storage.form.FormElement;
import com.github._1c_syntax.bsl.mdo.storage.form.FormEventHandler;
import com.github._1c_syntax.bsl.mdo.storage.form.FormParameter;
import com.github._1c_syntax.bsl.types.MultiLanguageString;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Lazily reads {@link FormData} on demand through a bounded reader cache so
 * large configurations do not parse or retain thousands of unused form trees up front.
 */
public final class LazyFormData implements FormData {

  private final Path path;
  private final Function<Path, FormData> loader;

  public LazyFormData(Path path, Function<Path, FormData> loader) {
    this.path = Objects.requireNonNull(path);
    this.loader = Objects.requireNonNull(loader);
  }

  private FormData resolve() {
    var loaded = loader.apply(path);
    return loaded == null ? EmptyFormData.EMPTY : loaded;
  }

  @Override
  public boolean isEmpty() {
    return resolve().isEmpty();
  }

  @Override
  public MultiLanguageString getTitle() {
    return resolve().getTitle();
  }

  @Override
  public List<FormEventHandler> getEventHandlers() {
    return resolve().getEventHandlers();
  }

  @Override
  public List<FormElement> getElements() {
    return resolve().getElements();
  }

  @Override
  public List<FormElement> getPlainElements() {
    return resolve().getPlainElements();
  }

  @Override
  public List<FormAttribute> getAttributes() {
    return resolve().getAttributes();
  }

  @Override
  public Map<String, FormAttribute> getPlainAttributes() {
    return resolve().getPlainAttributes();
  }

  @Override
  public List<String> getConditionalAppearanceFields() {
    return resolve().getConditionalAppearanceFields();
  }

  @Override
  public Map<String, FormEventHandler> getPlainEventHandlers() {
    return resolve().getPlainEventHandlers();
  }

  @Override
  public List<FormCommand> getCommands() {
    return resolve().getCommands();
  }

  @Override
  public List<FormParameter> getParameters() {
    return resolve().getParameters();
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (other instanceof LazyFormData that && path.equals(that.path)) {
      return true;
    }
    return resolve().equals(other);
  }

  @Override
  public int hashCode() {
    return resolve().hashCode();
  }

  @Override
  public String toString() {
    return "LazyFormData(" + path + ")";
  }
}
