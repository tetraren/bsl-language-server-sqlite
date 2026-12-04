package com.github._1c_syntax.bsl.languageserver.cli;

import picocli.CommandLine.Option;

/** Общие параметры постоянного индекса для серверных режимов. */
public class PersistentCacheOptions {
  @Option(names = "--persistent-cache", description = "Enable the persistent index cache")
  private boolean enabled;

  @Option(names = "--cache-revision", paramLabel = "<id>", description = "Revision of the persistent index cache")
  private String revision;
}
