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
package com.github._1c_syntax.bsl.languageserver.mcp;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("hub-managed")
@RequestMapping(HubWorkspaceController.PREFIX)
@RequiredArgsConstructor
class HubWorkspaceController {
  static final String PREFIX = "/_hub/v1";
  private static final String WORKSPACE = "/workspaces/{owner}/{project}/{instance}";
  private final HubWorkspaceService workspaces;

  @GetMapping("/capabilities")
  HubWorkspaceService.Capabilities capabilities() {
    return workspaces.capabilities();
  }

  @GetMapping(WORKSPACE)
  HubWorkspaceService.State status(@PathVariable String owner, @PathVariable String project,
                                   @PathVariable String instance) {
    return workspaces.status(key(owner, project, instance));
  }

  @PostMapping(WORKSPACE + "/prepare")
  HubWorkspaceService.State prepare(@PathVariable String owner, @PathVariable String project,
                                    @PathVariable String instance, @RequestBody HubWorkspaceService.Prepare request) {
    return workspaces.prepare(key(owner, project, instance), request);
  }

  @PostMapping(WORKSPACE + "/release")
  HubWorkspaceService.State release(@PathVariable String owner, @PathVariable String project,
                                    @PathVariable String instance, @RequestBody HubWorkspaceService.Release request) {
    return workspaces.release(key(owner, project, instance), request);
  }

  private static HubWorkspaceService.Key key(String owner, String project, String instance) {
    return new HubWorkspaceService.Key(new HubWorkspaceService.Project(owner, project), instance);
  }
}
