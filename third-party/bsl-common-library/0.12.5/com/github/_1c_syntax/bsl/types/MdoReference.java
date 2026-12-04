/*
 * This file is a part of bsl-common-library.
 *
 * Copyright (c) 2021 - 2026
 * Alexey Sosnoviy <labotamy@gmail.com>, Nikita Fedkin <nixel2007@gmail.com>,
 * Oleg Tymko <olegtymko@yandex.ru> and contributors
 *
 * SPDX-License-Identifier: LGPL-3.0-or-later
 * Modified for BSL Language Server on 2026-12-02 to eliminate duplicate lowercase string copies.
 */
package com.github._1c_syntax.bsl.types;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Ссылка на объект метаданных. Регистронезависимые ключи индекса ссылаются на
 * исходные строки без создания их копий в нижнем регистре и без дублирующего StringInterner.
 */
public final class MdoReference implements Comparable<MdoReference> {

  public static final MdoReference EMPTY = new MdoReference(MDOType.UNKNOWN, "", "");

  private static final String REF_SPLIT_REGEX = "\\.";
  private static final Pattern REF_SPLIT_PATTERN = Pattern.compile(REF_SPLIT_REGEX);
  private static final Map<NameKey, MdoReference> REFERENCES = new ConcurrentHashMap<>();

  private final MDOType type;
  private final String mdoRef;
  private final String mdoRefRu;

  private MdoReference(MDOType type, String mdoRef, String mdoRefRu) {
    this.type = type;
    this.mdoRef = mdoRef;
    this.mdoRefRu = mdoRefRu;
  }

  public MDOType getType() {
    return type;
  }

  public String getMdoRef() {
    return mdoRef;
  }

  public String getMdoRefRu() {
    return mdoRefRu;
  }

  public String getMdoRef(ScriptVariant scriptVariant) {
    if (scriptVariant == ScriptVariant.ENGLISH) {
      return getMdoRef();
    }
    return getMdoRefRu();
  }

  public boolean isEmpty() {
    return this == EMPTY;
  }

  public static MdoReference create(MDOType type, String mdoRef, String mdoRefRu) {
    return getOrCompute(type, mdoRef, mdoRefRu);
  }

  public static MdoReference create(MDOType type, String name) {
    var mdoRef = type.nameEn() + "." + name;
    var nameRu = name;
    if (type == MDOType.STANDARD_ATTRIBUTE) {
      nameRu = StdAttributeNames.get(name).getRu();
    }
    var mdoRefRu = type.nameRu() + "." + nameRu;
    return getOrCompute(type, mdoRef, mdoRefRu);
  }

  public static MdoReference create(MdoReference owner, MDOType type, String name) {
    var nameRu = name;
    if (type == MDOType.STANDARD_ATTRIBUTE) {
      nameRu = StdAttributeNames.get(name).getRu();
    }
    return create(owner, type, name, nameRu);
  }

  public static MdoReference create(MdoReference owner, MDOType type, String name, String nameRu) {
    if (owner == null || owner.isEmpty()) {
      return create(type, name);
    }
    var mdoRef = owner.getMdoRef() + "." + type.nameEn() + "." + name;
    var mdoRefRu = owner.getMdoRefRu() + "." + type.nameRu() + "." + nameRu;
    return getOrCompute(type, mdoRef, mdoRefRu);
  }

  public static MdoReference create(String mdoRef) {
    var parts = REF_SPLIT_PATTERN.split(mdoRef);
    if (parts.length <= 1) {
      throw new IllegalArgumentException("Incorrect full name " + mdoRef);
    }
    MdoReference ref = null;
    for (int i = 0; i < parts.length; i += 2) {
      var mdoTypeOpt = MDOType.fromValue(parts[i]);
      if (mdoTypeOpt.isEmpty()) {
        continue;
      }
      var mdoType = mdoTypeOpt.get();
      var name = parts[i + 1];
      if (ref == null) {
        ref = create(mdoType, name);
      } else if (mdoType == MDOType.STANDARD_ATTRIBUTE) {
        var nameRu = StdAttributeNames.get(name).getRu();
        ref = create(ref, mdoType, name, nameRu);
      } else {
        ref = create(ref, mdoType, name);
      }
    }
    if (ref == null) {
      throw new IllegalArgumentException("Incorrect full name " + mdoRef);
    }
    return ref;
  }

  public static Optional<MdoReference> find(String mdoRef) {
    return Optional.ofNullable(REFERENCES.get(new NameKey(mdoRef)));
  }

  public static MdoReference get(String mdoRef) {
    return REFERENCES.getOrDefault(new NameKey(mdoRef), EMPTY);
  }

  @Override
  public int compareTo(MdoReference other) {
    if (other == null) {
      return 1;
    }
    if (this.equals(other)) {
      return 0;
    }
    var cmp = this.type.compareTo(other.getType());
    if (cmp != 0) {
      return cmp;
    }
    cmp = this.mdoRef.compareTo(other.getMdoRef());
    if (cmp != 0) {
      return cmp;
    }
    return this.mdoRefRu.compareTo(other.getMdoRefRu());
  }

  private static MdoReference getOrCompute(MDOType type, String mdoRef, String mdoRefRu) {
    var enKey = new NameKey(mdoRef);
    var ref = REFERENCES.get(enKey);
    if (ref != null) {
      return ref;
    }
    ref = REFERENCES.computeIfAbsent(enKey, ignored -> new MdoReference(type, mdoRef, mdoRefRu));
    if (!ref.mdoRefRu.equalsIgnoreCase(ref.mdoRef)) {
      REFERENCES.putIfAbsent(new NameKey(ref.mdoRefRu), ref);
    }
    return ref;
  }

  @Override
  public boolean equals(Object other) {
    if (other == this) {
      return true;
    }
    if (!(other instanceof MdoReference that)) {
      return false;
    }
    return Objects.equals(this.getMdoRef(), that.getMdoRef());
  }

  @Override
  public int hashCode() {
    return 59 + (mdoRef == null ? 43 : mdoRef.hashCode());
  }

  @Override
  public String toString() {
    return "MdoReference(mdoRef=" + getMdoRef() + ")";
  }

  private record NameKey(String name) {
    @Override
    public boolean equals(Object other) {
      return other instanceof NameKey(var otherName) && name.equalsIgnoreCase(otherName);
    }

    @Override
    public int hashCode() {
      var hash = 0;
      for (int i = 0; i < name.length(); i++) {
        hash = 31 * hash + Character.toLowerCase(Character.toUpperCase(name.charAt(i)));
      }
      return hash;
    }
  }
}
