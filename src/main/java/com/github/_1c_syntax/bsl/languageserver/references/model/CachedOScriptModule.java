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
package com.github._1c_syntax.bsl.languageserver.references.model;

import com.github._1c_syntax.bsl.languageserver.context.DocumentContext;
import com.github._1c_syntax.bsl.languageserver.context.FileType;
import com.github._1c_syntax.bsl.languageserver.types.oscript.OScriptIterable;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Данные регистрации OneScript-типа, не требующие восстановления дерева символов. */
final class CachedOScriptModule {
  private CachedOScriptModule() {
  }

  static void create(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS oscript_modules (doc INTEGER PRIMARY KEY "
      + "REFERENCES documents(id) ON DELETE CASCADE, iterable INTEGER NOT NULL)");
  }

  static @Nullable Boolean prepare(DocumentContext context) {
    return context.getFileType() == FileType.OS ? new OScriptIterable().isIterable(context) : null;
  }

  static void write(Connection db, long doc, @Nullable Boolean iterable) throws SQLException {
    if (iterable == null) {
      return;
    }
    try (var sql = db.prepareStatement("INSERT INTO oscript_modules(doc,iterable) VALUES(?,?)")) {
      sql.setLong(1, doc);
      sql.setBoolean(2, iterable);
      sql.executeUpdate();
    }
  }

}
