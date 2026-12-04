/*
 * This file is a part of bsl-common-library.
 *
 * Copyright (c) 2021 - 2026
 * Alexey Sosnoviy <labotamy@gmail.com>, Nikita Fedkin <nixel2007@gmail.com>,
 * Oleg Tymko <olegtymko@yandex.ru> and contributors
 *
 * SPDX-License-Identifier: LGPL-3.0-or-later
 * Modified for BSL Language Server on 2026-12-02 to bound static interners.
 */
package com.github._1c_syntax.bsl.types;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Многоязычная строка с ограниченным кэшированием коротких повторяющихся значений.
 */
public final class MultiLanguageString implements Comparable<MultiLanguageString> {

  public static final MultiLanguageString EMPTY = new MultiLanguageString();

  private static final int MAX_INTERNED_LENGTH = 48;
  private static final Cache<MultiLanguageString, MultiLanguageString> INTERNER = Caffeine.newBuilder()
    .maximumSize(8_192)
    .build();

  private final Set<Entry> content;

  private MultiLanguageString() {
    this.content = Collections.emptySet();
  }

  private MultiLanguageString(String langKey, String value) {
    this(Set.of(Entry.create(langKey, value)));
  }

  private MultiLanguageString(MultiLanguageString first, MultiLanguageString second) {
    var merged = new HashSet<>(first.getContent());
    merged.addAll(second.getContent());
    this.content = Collections.unmodifiableSet(merged);
  }

  private MultiLanguageString(Set<Entry> content) {
    this.content = Set.copyOf(content);
  }

  public static MultiLanguageString create(List<MultiLanguageString> strings) {
    if (strings.isEmpty()) {
      return EMPTY;
    }
    if (strings.size() == 1) {
      return strings.getFirst();
    }
    var merged = new HashSet<Entry>();
    strings.forEach(item -> merged.addAll(item.getContent()));
    return merged.isEmpty() ? EMPTY : new MultiLanguageString(merged).intern();
  }

  public static MultiLanguageString create(Set<Entry> content) {
    if (content.isEmpty()) {
      return EMPTY;
    }
    return new MultiLanguageString(content).intern();
  }

  public static MultiLanguageString create(MultiLanguageString first, MultiLanguageString second) {
    if (first.isEmpty()) {
      return second;
    }
    if (second.isEmpty()) {
      return first;
    }
    return new MultiLanguageString(first, second).intern();
  }

  public static MultiLanguageString create(String langKey, String value) {
    return new MultiLanguageString(langKey, value).intern();
  }

  public String get(String langKey) {
    for (var entry : content) {
      if (entry.getLangKey().equalsIgnoreCase(langKey)) {
        return entry.getValue();
      }
    }
    return "";
  }

  public String getAny() {
    if (content.isEmpty()) {
      return "";
    }
    return content.iterator().next().getValue();
  }

  public boolean isEmpty() {
    return content.isEmpty();
  }

  public Set<Entry> getContent() {
    return content;
  }

  @Override
  public int compareTo(MultiLanguageString other) {
    if (other == null) {
      return 1;
    }
    var thisSorted = content.stream().sorted().toList();
    var otherSorted = other.content.stream().sorted().toList();
    var sizeCompare = Integer.compare(thisSorted.size(), otherSorted.size());
    if (sizeCompare != 0) {
      return sizeCompare;
    }
    for (int i = 0; i < thisSorted.size(); i++) {
      var cmp = thisSorted.get(i).compareTo(otherSorted.get(i));
      if (cmp != 0) {
        return cmp;
      }
    }
    return 0;
  }

  @Override
  public String toString() {
    if (isEmpty()) {
      return "empty";
    }
    return content.stream()
      .map(entry -> entry.langKey + ": " + entry.value)
      .collect(Collectors.joining(", "));
  }

  private MultiLanguageString intern() {
    if (content.isEmpty()) {
      return EMPTY;
    }
    if (content.size() == 1) {
      var only = content.iterator().next();
      if (only.value != null && only.value.length() <= MAX_INTERNED_LENGTH) {
        return INTERNER.get(this, key -> key);
      }
    }
    return this;
  }

  @Override
  public boolean equals(Object other) {
    if (other == this) {
      return true;
    }
    if (!(other instanceof MultiLanguageString that)) {
      return false;
    }
    return Objects.equals(this.content, that.content);
  }

  @Override
  public int hashCode() {
    return 59 + (content == null ? 43 : content.hashCode());
  }

  public static final class Entry implements Comparable<Entry> {

    private static final ConcurrentHashMap<String, String> LANG_INTERNER = new ConcurrentHashMap<>(8);
    private static final Cache<Entry, Entry> ENTRY_INTERNER = Caffeine.newBuilder()
      .maximumSize(8_192)
      .build();

    private final String langKey;
    private final String value;

    private Entry(String langKey, String value) {
      this.langKey = langKey == null ? null : LANG_INTERNER.computeIfAbsent(langKey, key -> key);
      this.value = value;
    }

    public static Entry create(String langKey, String value) {
      var entry = new Entry(langKey, value);
      if (value != null && value.length() <= MAX_INTERNED_LENGTH) {
        return ENTRY_INTERNER.get(entry, key -> key);
      }
      return entry;
    }

    public String getLangKey() {
      return langKey;
    }

    public String getValue() {
      return value;
    }

    @Override
    public int compareTo(Entry other) {
      if (other == null) {
        return 1;
      }
      if (this.equals(other)) {
        return 0;
      }
      var cmp = this.langKey.compareTo(other.langKey);
      if (cmp != 0) {
        return cmp;
      }
      return this.value.compareTo(other.value);
    }

    @Override
    public boolean equals(Object other) {
      if (other == this) {
        return true;
      }
      if (!(other instanceof Entry that)) {
        return false;
      }
      return Objects.equals(this.langKey, that.langKey) && Objects.equals(this.value, that.value);
    }

    @Override
    public int hashCode() {
      int result = 59 + (langKey == null ? 43 : langKey.hashCode());
      return result * 59 + (value == null ? 43 : value.hashCode());
    }
  }
}
