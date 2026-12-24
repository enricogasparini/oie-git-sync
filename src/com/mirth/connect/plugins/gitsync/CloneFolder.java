/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.errors.ConfigInvalidException;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;

/**
 * The folder that holds the plugin's clone. A new clone goes into a subfolder first, and replaces
 * the repository only once it is complete. The caller holds the repository lock.
 */
final class CloneFolder {

  private static final Logger logger = LogManager.getLogger(CloneFolder.class);

  /** Everything that the plugin keeps beside the repository has a name that starts like this. */
  private static final String OWN_PREFIX = ".gitsync-";

  private final Path root;
  private final Path repository;
  private final Path staging;
  private final Path replaced;

  CloneFolder(Path root) {
    this.root = root;
    this.repository = root.resolve(".git");
    this.staging = root.resolve(OWN_PREFIX + "clone");
    this.replaced = root.resolve(OWN_PREFIX + "old");
  }

  boolean hasRepository() {
    return Files.isDirectory(repository) || Files.isDirectory(replaced);
  }

  /** Puts right what a stopped server left behind, so that Git can work in the folder again. */
  void recover() throws IOException {
    if (!Files.isDirectory(repository) && Files.isDirectory(replaced)) {
      Files.move(replaced, repository);
      logger.warn("Put the earlier repository back, because a reset did not finish");
    }
    // Only the plugin works in this folder, so a lock from before this server started is left over.
    // A newer one can belong to the clean-up that Git runs in the background.
    long serverStart = ManagementFactory.getRuntimeMXBean().getStartTime();
    Files.walkFileTree(
        repository,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
              throws IOException {
            if (file.toString().endsWith(".lock")
                && attributes.lastModifiedTime().toMillis() < serverStart
                && Files.deleteIfExists(file)) {
              logger.warn("Removed {}, which a stopped Git operation left behind", file);
            }
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFileFailed(Path file, IOException e) {
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path dir, IOException e) {
            return FileVisitResult.CONTINUE;
          }
        });
  }

  /** Refuses a folder that holds files that are not the plugin's. */
  void requireUnused() throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> files = Files.list(root)) {
      if (files.anyMatch(file -> !file.getFileName().toString().startsWith(OWN_PREFIX))) {
        throw new IOException(
            "The folder "
                + root
                + " holds files but no Git repository. Set the local repository path to a new or"
                + " empty folder");
      }
    }
  }

  /** Refuses a folder that holds anything but the plugin's clone of this remote. */
  void requireCloneOf(String remoteName, String remoteUrl) throws IOException {
    if (!hasRepository()) {
      requireUnused();
      return;
    }
    recover();
    FileBasedConfig config =
        new FileBasedConfig(repository.resolve("config").toFile(), FS.DETECTED);
    String url = null;
    try {
      config.load();
      url = config.getString("remote", remoteName, "url");
    } catch (ConfigInvalidException e) {
      logger.warn("Could not read the Git settings in {}", repository, e);
    }
    if (url == null
        || !GitRepoManager.sanitiseUrl(url).equals(GitRepoManager.sanitiseUrl(remoteUrl))) {
      throw new IOException(
          "The Git repository in "
              + root
              + " is not a clone of the configured remote, so the plugin did not delete it. Move"
              + " the folder away, then save the settings to clone again");
    }
  }

  /** Returns an empty folder to clone into. */
  File prepareStaging() throws IOException {
    FileUtils.deleteRecursively(staging);
    return Files.createDirectories(staging).toFile();
  }

  void discardStaging() {
    FileUtils.deleteRecursivelyQuietly(staging);
  }

  /** Moves the finished clone into place. If that fails, the earlier repository stays. */
  void install() throws IOException {
    FileUtils.deleteRecursively(replaced);
    boolean replaces = Files.isDirectory(repository);
    if (replaces) {
      Files.move(repository, replaced);
    }
    try {
      Files.move(staging.resolve(".git"), repository);
    } catch (IOException e) {
      if (replaces) {
        Files.move(replaced, repository);
      }
      throw e;
    }
    FileUtils.deleteRecursively(staging);
  }

  /** Deletes everything except the repository. */
  void deleteFiles() throws IOException {
    List<Path> files;
    try (Stream<Path> list = Files.list(root)) {
      files = list.filter(file -> !file.equals(repository)).toList();
    }
    for (Path file : files) {
      FileUtils.deleteRecursively(file);
    }
  }
}
