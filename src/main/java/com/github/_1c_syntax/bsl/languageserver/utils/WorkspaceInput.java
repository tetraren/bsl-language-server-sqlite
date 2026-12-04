/*
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package com.github._1c_syntax.bsl.languageserver.utils;

import com.sun.jna.Memory;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import org.jspecify.annotations.Nullable;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static com.sun.jna.platform.win32.WinError.ERROR_FILE_NOT_FOUND;
import static com.sun.jna.platform.win32.WinError.ERROR_PATH_NOT_FOUND;

/**
 * Read access for one externally registered Windows workspace. Hold the
 * non-reparse entries of the absolute path while the JVM opens or reads it.
 */
public final class WorkspaceInput implements AutoCloseable {
  private static final int OPEN_REPARSE_POINT = 0x00200000;
  private static final int BACKUP_SEMANTICS = 0x02000000;
  private static final int FILE_ATTRIBUTE_TAG_INFO = 9;
  private static final int FILE_ID_INFO = 18;

  private static final Map<Path, WorkspaceInput> REGISTERED = new ConcurrentHashMap<>();
  private final Path root;
  private final byte[] rootIdentity;

  private WorkspaceInput(Path root) throws IOException {
    this.root = root;
    try (var lease = lease(root, null)) {
      rootIdentity = identity(lease.handles.getLast(), root);
      if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
        throw new FileSystemException(root.toString(), null, "Workspace root must be a directory");
      }
    }
  }

  public static synchronized WorkspaceInput bind(Path folder, Path dataRoot) throws IOException {
    if (!Platform.isWindows() || !folder.isAbsolute() || folder.getRoot() == null
      || folder.getNameCount() == 0 || folder.getRoot().toString().length() != 3 || !folder.equals(folder.normalize())) {
      throw new AccessDeniedException("An absolute local Windows directory is required");
    }
    var real = folder.toRealPath();
    if (real.startsWith(dataRoot) || dataRoot.startsWith(real)
      || REGISTERED.keySet().stream().anyMatch(path -> path.startsWith(real) || real.startsWith(path))) {
      throw new AccessDeniedException("Workspace root overlaps another workspace or the service directory");
    }
    var input = new WorkspaceInput(real);
    REGISTERED.put(real, input);
    return input;
  }

  public static @Nullable WorkspaceInput forWorkspace(Path anchor) {
    if (REGISTERED.isEmpty()) {
      return null;
    }
    var absolute = anchor.toAbsolutePath().normalize();
    return REGISTERED.values().stream().filter(input -> absolute.startsWith(input.root)).findFirst().orElse(null);
  }

  public static @Nullable WorkspaceInput forWorkspace(@Nullable URI uri) {
    if (REGISTERED.isEmpty() || uri == null || !"file".equalsIgnoreCase(uri.getScheme())) {
      return null;
    }
    return forWorkspace(Path.of(uri));
  }

  public Path root() {
    return root;
  }

  public void verifyRoot() throws IOException {
    try (var ignored = lease(root, rootIdentity)) {
      // The pinned directory identity is checked before any project access.
    }
  }

  public static InputStream open(Path anchor, Path file) throws IOException {
    var input = forWorkspace(anchor);
    return input == null ? Files.newInputStream(file) : input.open(file);
  }

  public InputStream open(Path file) throws IOException {
    var lease = lease(file, rootIdentity);
    try {
      InputStream stream = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
      return new FilterInputStream(stream) {
        @Override
        public void close() throws IOException {
          try {
            super.close();
          } finally {
            lease.close();
          }
        }
      };
    } catch (IOException | RuntimeException | Error failure) {
      lease.close();
      throw failure;
    }
  }

  public static byte[] readAllBytes(Path anchor, Path file) throws IOException {
    var input = forWorkspace(anchor);
    if (input == null) {
      return Files.readAllBytes(file);
    }
    try (var stream = input.open(file)) {
      return stream.readAllBytes();
    }
  }

  public BasicFileAttributes attributes(Path path) throws IOException {
    return read(path, () -> Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
  }

  public boolean isDirectory(Path path) {
    return isType(path, true);
  }

  public boolean isRegularFile(Path path) {
    return isType(path, false);
  }

  private boolean isType(Path path, boolean directory) {
    try {
      var file = attributes(path);
      return directory ? file.isDirectory() : file.isRegularFile();
    } catch (NoSuchFileException absent) {
      return false;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  public List<Path> children(Path directory) throws IOException {
    return read(directory, () -> {
      try (var entries = Files.newDirectoryStream(directory)) {
        var result = new ArrayList<Path>();
        entries.forEach(result::add);
        return result;
      }
    });
  }

  public List<Map.Entry<Path, BasicFileAttributes>> listDirectory(Path directory) throws IOException {
    return read(directory, () -> {
      var result = new ArrayList<Map.Entry<Path, BasicFileAttributes>>();
      try (var entries = Files.newDirectoryStream(directory)) {
        for (Path entry : entries) {
          if (!entry.equals(root) && ".git".equalsIgnoreCase(entry.getFileName().toString())) {
            continue;
          }
          var attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
          if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new AccessDeniedException(entry.toString(), null, "Workspace input crosses a reparse point");
          }
          result.add(Map.entry(entry, attrs));
        }
      }
      return result;
    });
  }

  public void walk(Path start, int depth, FileVisitor<Path> visitor) throws IOException {
    var normalized = start.toAbsolutePath().normalize();
    try (var lease = lease(normalized, rootIdentity)) {
      var attrs = Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attrs.isSymbolicLink() || attrs.isOther()) {
        throw new AccessDeniedException(normalized.toString(), null, "Workspace input crosses a reparse point");
      }
      walkEntry(lease, normalized, attrs, depth, visitor);
    }
  }

  private FileVisitResult walkEntry(Lease lease, Path entry, BasicFileAttributes attributes,
                                    int depth, FileVisitor<Path> visitor) throws IOException {
    if (!attributes.isDirectory() || depth == 0) {
      return visitor.visitFile(entry, attributes);
    }
    var visit = visitor.preVisitDirectory(entry, attributes);
    if (visit == FileVisitResult.SKIP_SUBTREE) {
      return FileVisitResult.CONTINUE;
    }
    if (visit != FileVisitResult.CONTINUE) {
      return visit;
    }
    List<Path> entries = new ArrayList<>();
    try (var stream = Files.newDirectoryStream(entry)) {
      stream.forEach(entries::add);
    }
    for (Path child : entries) {
      if (!child.equals(root) && child.getFileName().toString().equalsIgnoreCase(".git")) {
        continue;
      }
      var childAttrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (childAttrs.isSymbolicLink() || childAttrs.isOther()) {
        throw new AccessDeniedException(child.toString(), null, "Workspace input crosses a reparse point");
      }
      FileVisitResult result;
      if (childAttrs.isDirectory() && depth > 1) {
        lease.add(child);
        try {
          result = walkEntry(lease, child, childAttrs, depth - 1, visitor);
        } finally {
          lease.pop();
        }
      } else {
        result = visitor.visitFile(child, childAttrs);
      }
      if (result == FileVisitResult.TERMINATE) {
        return result;
      }
      if (result == FileVisitResult.SKIP_SIBLINGS) {
        break;
      }
    }
    return visitor.postVisitDirectory(entry, null);
  }

  public record HashedEntry(Path file, byte[] sha256) {
  }

  /**
   * Walks and hashes a subtree under a single pinned root lease, fanning out top directories across
   * worker threads while holding per-directory relative leases and rejecting reparse points.
   */
  public List<HashedEntry> hashTree(Path start, Path cache, boolean rejectLinks, boolean allFiles,
                                    Predicate<Path> relevance, Map<Path, byte[]> previousDigests) throws IOException {
    var normalized = start.toAbsolutePath().normalize();
    try (var ignoredRootLease = lease(normalized, rootIdentity)) {
      var attrs = Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attrs.isSymbolicLink() || attrs.isOther()) {
        throw new AccessDeniedException(normalized.toString(), null, "Workspace input crosses a reparse point");
      }
      var results = new ConcurrentLinkedQueue<HashedEntry>();
      if (!attrs.isDirectory()) {
        if (!normalized.startsWith(cache) && attrs.isRegularFile() && (allFiles || relevance.test(normalized))) {
          results.add(new HashedEntry(normalized, hashFile(normalized, previousDigests, new HashScratch())));
        }
        return new ArrayList<>(results);
      }

      var failure = new AtomicReference<Throwable>();
      var scratch = ThreadLocal.withInitial(HashScratch::new);
      int workers = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
      final int maxSplitDepth = 3;

      class HashDirTask extends RecursiveAction {
        private final Path dir;
        private final int splitDepth;

        HashDirTask(Path dir, int splitDepth) {
          this.dir = dir;
          this.splitDepth = splitDepth;
        }

        @Override
        protected void compute() {
          if (failure.get() != null) {
            return;
          }
          if (dir.startsWith(cache) || (!dir.equals(root) && dir.getFileName() != null
            && ".git".equalsIgnoreCase(dir.getFileName().toString()))) {
            return;
          }
          try {
            List<Path> toFork = null;
            try (var subLease = leaseBelow(normalized, dir)) {
              toFork = processDirectory(subLease, dir, splitDepth);
            }
            if (toFork != null && !toFork.isEmpty() && failure.get() == null) {
              var tasks = new ArrayList<HashDirTask>(toFork.size());
              for (Path sub : toFork) {
                tasks.add(new HashDirTask(sub, splitDepth - 1));
              }
              ForkJoinTask.invokeAll(tasks);
            }
          } catch (Throwable error) {
            failure.compareAndSet(null, error);
          }
        }

        private @Nullable List<Path> processDirectory(Lease subLease, Path current, int remainingSplit)
          throws IOException {
          if (failure.get() != null) {
            return null;
          }
          List<Path> subDirs = null;
          var localScratch = scratch.get();
          try (var stream = Files.newDirectoryStream(current)) {
            for (Path child : stream) {
              if (failure.get() != null) {
                return null;
              }
              if (child.startsWith(cache) || (!child.equals(root) && child.getFileName() != null
                && ".git".equalsIgnoreCase(child.getFileName().toString()))) {
                continue;
              }
              var childAttrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
              if (childAttrs.isSymbolicLink() || childAttrs.isOther()) {
                if (rejectLinks) {
                  throw new AccessDeniedException(child.toString(), null, "Workspace input crosses a reparse point");
                }
                throw new AccessDeniedException(child.toString(), null, "Workspace input crosses a reparse point");
              }
              if (childAttrs.isDirectory()) {
                if (subDirs == null) {
                  subDirs = new ArrayList<>();
                }
                subDirs.add(child);
              } else if (childAttrs.isRegularFile() && (allFiles || relevance.test(child))) {
                results.add(new HashedEntry(child, hashFile(child, previousDigests, localScratch)));
              }
            }
          }
          if (subDirs == null || subDirs.isEmpty()) {
            return null;
          }
          if (workers > 1 && remainingSplit > 0 && (subDirs.size() > 1 || current.equals(normalized))) {
            return subDirs;
          }
          for (Path sub : subDirs) {
            if (failure.get() != null) {
              return null;
            }
            subLease.add(sub);
            try {
              processDirectory(subLease, sub, 0);
            } finally {
              subLease.pop();
            }
          }
          return null;
        }
      }

      if (workers == 1) {
        new HashDirTask(normalized, 0).compute();
      } else {
        var pool = new ForkJoinPool(workers);
        try {
          pool.invoke(new HashDirTask(normalized, maxSplitDepth));
        } finally {
          pool.shutdownNow();
        }
      }
      var err = failure.get();
      if (err != null) {
        if (err instanceof IOException io) {
          throw io;
        }
        if (err instanceof RuntimeException runtime) {
          throw runtime;
        }
        if (err instanceof Error error) {
          throw error;
        }
        throw new IOException(err);
      }
      return new ArrayList<>(results);
    }
  }

  private static byte[] hashFile(Path file, Map<Path, byte[]> previousDigests, HashScratch scratch) throws IOException {
    var previous = previousDigests.get(file);
    if (previous != null) {
      return previous;
    }
    var md = scratch.sha256;
    md.reset();
    try (var stream = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      int read;
      while ((read = stream.read(scratch.buffer)) != -1) {
        md.update(scratch.buffer, 0, read);
      }
    }
    return md.digest();
  }

  private static final class HashScratch {
    final byte[] buffer = new byte[65536];
    final MessageDigest sha256;

    HashScratch() {
      try {
        this.sha256 = MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  public <T> T read(Path file, ReadAction<T> action) throws IOException {
    try (var ignored = lease(file, rootIdentity)) {
      return action.run();
    }
  }

  public Path resolve(Path base, Path child) {
    var resolved = (child.isAbsolute() ? child : base.resolve(child)).normalize();
    if (!resolved.startsWith(root)) {
      throw new UncheckedIOException(new AccessDeniedException("Path is outside the registered workspace"));
    }
    return resolved;
  }

  @Override
  public synchronized void close() {
    REGISTERED.remove(root, this);
  }

  @FunctionalInterface
  public interface ReadAction<T> {
    T run() throws IOException;
  }

  private Lease leaseBelow(Path base, Path target) throws IOException {
    var lease = new Lease();
    if (target.equals(base)) {
      return lease;
    }
    if (!target.startsWith(base)) {
      throw new AccessDeniedException("Path is outside the registered workspace");
    }
    try {
      var current = base;
      for (Path segment : base.relativize(target)) {
        current = current.resolve(segment);
        lease.add(current);
      }
      return lease;
    } catch (IOException | RuntimeException | Error failure) {
      lease.close();
      throw failure;
    }
  }

  private Lease lease(Path path, byte @Nullable [] expectedIdentity) throws IOException {
    if (!path.isAbsolute() || !path.equals(path.normalize()) || !path.startsWith(root)) {
      throw new AccessDeniedException("Path is outside the registered workspace");
    }
    var lease = new Lease();
    try {
      var current = path.getRoot();
      lease.add(current);
      for (Path name : path) {
        current = current.resolve(name);
        var handle = lease.add(current);
        if (expectedIdentity != null && current.equals(root) && !Arrays.equals(expectedIdentity, identity(handle, root))) {
          throw new AccessDeniedException(root.toString(), null, "Workspace directory was replaced");
        }
      }
      return lease;
    } catch (IOException | RuntimeException | Error failure) {
      lease.close();
      throw failure;
    }
  }

  private static byte[] identity(HANDLE handle, Path path) throws IOException {
    try (var info = new Memory(24)) {
      if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, FILE_ID_INFO, info, new DWORD(info.size()))) {
        throw windowsError(path, Kernel32.INSTANCE.GetLastError());
      }
      return info.getByteArray(0, (int) info.size());
    }
  }

  private static IOException windowsError(Path path, int code) {
    if (code == ERROR_FILE_NOT_FOUND || code == ERROR_PATH_NOT_FOUND) {
      return new NoSuchFileException(path.toString());
    }
    return new FileSystemException(path.toString(), null, "Windows file access error " + code);
  }

  private static final class Lease implements AutoCloseable {
    private final List<HANDLE> handles = new ArrayList<>();

    private HANDLE add(Path path) throws IOException {
      // Denying write and delete sharing prevents a path component being changed
      // into a junction or replaced while a reader uses it by name.
      var kernel = Kernel32.INSTANCE;
      var handle = kernel.CreateFile("\\\\?\\" + path, WinNT.GENERIC_READ, WinNT.FILE_SHARE_READ,
        null, WinNT.OPEN_EXISTING, OPEN_REPARSE_POINT | BACKUP_SEMANTICS, null);
      if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
        throw windowsError(path, kernel.GetLastError());
      }
      handles.add(handle);
      try (var info = new Memory(8)) {
        if (!kernel.GetFileInformationByHandleEx(handle, FILE_ATTRIBUTE_TAG_INFO, info, new DWORD(info.size()))) {
          throw windowsError(path, kernel.GetLastError());
        }
        if ((info.getInt(0) & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
          throw new AccessDeniedException(path.toString(), null, "Workspace input crosses a reparse point");
        }
      }
      return handle;
    }

    private synchronized void pop() {
      if (!handles.isEmpty()) {
        Kernel32.INSTANCE.CloseHandle(handles.removeLast());
      }
    }

    @Override
    public synchronized void close() {
      for (var handle : handles.reversed()) {
        Kernel32.INSTANCE.CloseHandle(handle);
      }
      handles.clear();
    }
  }
}
