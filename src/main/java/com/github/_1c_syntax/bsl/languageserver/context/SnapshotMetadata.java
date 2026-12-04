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

import com.github._1c_syntax.bsl.languageserver.configuration.Language;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedMetadataCatalog.MetadataObject;
import com.github._1c_syntax.bsl.languageserver.references.model.CachedMetadataCatalog.ObjectLookup;
import com.github._1c_syntax.bsl.languageserver.references.model.ReferenceDatabase;
import com.github._1c_syntax.bsl.mdclasses.Configuration;
import com.github._1c_syntax.bsl.mdo.ChildrenOwner;
import com.github._1c_syntax.bsl.mdo.MD;
import com.github._1c_syntax.bsl.mdo.ModuleOwner;
import com.github._1c_syntax.bsl.types.MDOType;
import com.github._1c_syntax.bsl.types.MdoReference;
import com.github._1c_syntax.bsl.types.ModuleType;
import com.github._1c_syntax.utils.Absolute;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Resolves metadata through the catalog of a restored snapshot and reads details from a confirmed source. */
final class SnapshotMetadata {
  private static final List<ModuleType> CONFIGURATION_MODULES = List.of(ModuleType.ManagedApplicationModule,
    ModuleType.OrdinaryApplicationModule, ModuleType.SessionModule, ModuleType.ExternalConnectionModule);
  static final Binding UNBOUND = new Binding(null, ModuleType.UNKNOWN);

  record Lookup(@Nullable MD object) {
    Optional<MD> value() {
      return Optional.ofNullable(object);
    }
  }

  record Binding(@Nullable MD object, ModuleType module) {
  }

  private record OwnerKey(MDOType kind, String name) {
  }

  private record Target(MdoReference reference, boolean topLevel, @Nullable MetadataObject owner) {
  }

  private volatile ReferenceDatabase database;
  private final @Nullable ConfigurationMetadataSource source;
  private final Cache<MetadataObject, MD> details = Caffeine.newBuilder().softValues().build();
  private final Cache<OwnerKey, Optional<ObjectLookup>> owners = Caffeine.newBuilder().maximumSize(16_384).build();

  SnapshotMetadata(ReferenceDatabase database, @Nullable URI source) {
    this.database = database;
    this.source = source == null ? null : new ConfigurationMetadataSource(source);
  }

  void rebind(ReferenceDatabase next) {
    this.database = next;
  }

  Optional<ConfigurationMetadataSource> source() {
    return Optional.ofNullable(source);
  }

  Optional<Configuration> settings() {
    return source().flatMap(ConfigurationMetadataSource::settings);
  }

  Optional<Language> scriptLanguage() {
    return source().flatMap(ConfigurationMetadataSource::scriptLanguage);
  }

  <T extends MD> Optional<List<T>> objects(MDOType kind, Class<T> type) {
    if (source == null) {
      return Optional.empty();
    }
    var objects = new ArrayList<T>();
    for (var entry : database.metadataObjects(kind)) {
      var object = readOwner(entry);
      if (!type.isInstance(object)) {
        return Optional.empty();
      }
      objects.add(type.cast(object));
    }
    return Optional.of(List.copyOf(objects));
  }

  /** Resolves the owner of a new BSL file by its export path and confirms the module URI with MDClasses. */
  Optional<Binding> bindNewDocument(URI uri) {
    var origin = source;
    if (origin == null || !"file".equals(uri.getScheme())) {
      return Optional.empty();
    }
    var descriptor = Path.of(origin.uri());
    var edt = descriptor.getFileName().toString().endsWith(".mdo");
    var root = edt ? descriptor.getParent().getParent() : descriptor.getParent();
    var document = Path.of(uri);
    if (!document.startsWith(root)) {
      return Optional.of(UNBOUND);
    }
    var path = root.relativize(document);
    var directory = path.getName(0).toString();
    if (directory.equalsIgnoreCase(edt ? "Configuration" : "Ext") && path.getNameCount() == 2) {
      for (var type : CONFIGURATION_MODULES) {
        if (type.getFileName().equalsIgnoreCase(document.getFileName().toString())) {
          return settings().map(value -> new Binding(value, type));
        }
      }
    }
    var kind = MDOType.fromValue(directory).orElse(null);
    if (kind == null || path.getNameCount() < 3) {
      return Optional.of(UNBOUND);
    }
    var name = path.getName(1).toString();
    return find(MdoReference.create(kind, name)).map(lookup -> {
      var owner = lookup.object();
      if (owner == null) {
        return UNBOUND;
      }
      var binding = findModule(owner, uri);
      if (binding != null) {
        return binding;
      }
      if (owner instanceof ChildrenOwner children) {
        for (var child : children.getPlainChildren()) {
          binding = findModule(child, uri);
          if (binding != null) {
            return binding;
          }
        }
      }
      return UNBOUND;
    });
  }

  private static @Nullable Binding findModule(MD object, URI uri) {
    if (object instanceof ModuleOwner owner) {
      for (var module : owner.getModules()) {
        if (uri.equals(Absolute.uri(module.getUri()))) {
          return new Binding(object, module.getModuleType());
        }
      }
    }
    return null;
  }

  /** An empty outer Optional means the catalog or source could not answer this lookup. */
  Optional<Lookup> find(MdoReference reference) {
    if (MdoReference.EMPTY.equals(reference) || reference.getType() == MDOType.UNKNOWN) {
      return Optional.of(new Lookup(null));
    }
    if (reference.getType() == MDOType.CONFIGURATION) {
      return settings().map(configuration -> new Lookup(
        configuration.getMdoReference().equals(reference) ? configuration : null));
    }
    return target(reference).flatMap(this::read);
  }

  Optional<Boolean> contains(MdoReference reference) {
    if (MdoReference.EMPTY.equals(reference) || reference.getType() == MDOType.UNKNOWN
      || reference.getType() == MDOType.CONFIGURATION) {
      return find(reference).map(lookup -> lookup.object() != null);
    }
    return target(reference).flatMap(target -> {
      if (target.topLevel() || target.owner() == null) {
        return Optional.of(target.owner() != null);
      }
      return read(target).map(lookup -> lookup.object() != null);
    });
  }

  private Optional<Target> target(MdoReference reference) {
    var canonicalName = reference.getMdoRefRu();
    var typeEnd = canonicalName.indexOf('.');
    if (typeEnd <= 0) {
      return Optional.empty();
    }
    var kind = MDOType.fromValue(canonicalName.substring(0, typeEnd)).orElse(null);
    // The catalog holds the children of the configuration, not the configuration object itself.
    if (kind == null || kind == MDOType.CONFIGURATION || kind == MDOType.UNKNOWN) {
      return Optional.empty();
    }
    var ownerEnd = canonicalName.indexOf('.', typeEnd + 1);
    var topLevel = ownerEnd < 0;
    var ownerName = topLevel ? canonicalName.substring(typeEnd + 1) : canonicalName.substring(typeEnd + 1, ownerEnd);
    var key = new OwnerKey(kind, ownerName.toLowerCase(Locale.ROOT));
    return owners.get(key, value -> database.lookupMetadataObject(value.kind(), value.name()))
      .map(lookup -> new Target(reference, topLevel, lookup.object()));
  }

  private Optional<Lookup> read(Target target) {
    var owner = target.owner();
    if (owner == null) {
      return Optional.of(new Lookup(null));
    }
    var metadata = readOwner(owner);
    if (metadata == null) {
      return Optional.empty();
    }
    if (target.topLevel()) {
      return Optional.of(new Lookup(metadata));
    }
    var child = metadata instanceof ChildrenOwner children ? children.findChild(target.reference()).orElse(null) : null;
    return Optional.of(new Lookup(child));
  }

  private @Nullable MD readOwner(MetadataObject owner) {
    var origin = source;
    return origin == null ? null
      : details.get(owner, key -> origin.read(key.name(), key.uuid()).orElse(null));
  }
}
