/*
 * This file is a part of BSL Language Server.
 *
 * Copyright (c) 2018-2026 BSL Language Server contributors
 *
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.context.events;

import com.github._1c_syntax.bsl.languageserver.context.ServerContext;

/** The LSP workspace can now use its persistent index. */
public record PersistentIndexReadyEvent(ServerContext server) {
}
