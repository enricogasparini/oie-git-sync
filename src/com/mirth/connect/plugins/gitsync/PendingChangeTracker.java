/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.plugins.gitsync.model.PendingChange.Action;
import com.mirth.connect.plugins.gitsync.model.PendingChange.Type;
import com.mirth.connect.plugins.gitsync.model.PendingChangeList;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Tracks per-user pending changes in the local Git repo.
 *
 * <p>Each user has their own directory at <repoRoot>/.gitsync-pending/<username>/ containing a
 * manifest.json and copies of the serialised artefacts they've touched.
 *
 * <p>Save hooks write here instead of committing to Git directly. The "Commit to Git" action reads
 * a user's manifest, copies files into the main working tree, commits to their feature branch, and
 * clears the pending directory.
 */
public class PendingChangeTracker {

  private static final Logger logger = LogManager.getLogger(PendingChangeTracker.class);
  private static final String PENDING_DIR = ".gitsync-pending";
  private static final String MANIFEST_FILE = "manifest.json";
  private static final String STAGING_DIR = ".staging";

  /** ObjectMapper configured once — thread-safe for serialise/parse after construction. */
  private static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new JavaTimeModule())
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

  private static final ObjectWriter PRETTY_WRITER = MAPPER.writerWithDefaultPrettyPrinter();

  private final Path repoPath;
  private final ReentrantLock lock = new ReentrantLock(true);

  public PendingChangeTracker(Path repoPath) {
    this.repoPath = repoPath;
  }

  /**
   * Records a MODIFY change for the given user without a copy of the artefact. A commit needs the
   * copy, so use the variant with a writer for a real save.
   *
   * <p>Also removes any existing entry for the same artefact from other users' manifests (OIE's
   * last-save-wins semantics).
   */
  public void recordModify(String username, PendingChange change) throws IOException {
    recordModify(username, change, null);
  }

  /**
   * Records a MODIFY change, optionally writing the artefact files first via the given writer. The
   * writer runs inside the tracker lock so a concurrent {@link #removeFromAllUsers} or {@link
   * #clearPending} cannot delete the files between the write and the manifest update.
   */
  public void recordModify(String username, PendingChange change, ArtefactWriter writer)
      throws IOException {
    lock.lock();
    try {
      // First, so that a manifest that cannot be read leaves the copies as they are.
      PendingChangeList list = loadManifest(username);
      if (writer != null) {
        writeArtefact(userDir(username), change, writer);
      }

      final boolean listed = upsert(list, change);
      try {
        saveManifest(username, list);
      } catch (IOException e) {
        if (!listed) {
          // Nothing lists the new copy, and loadManifest refuses a folder with only such copies.
          deleteUnlisted(username, change);
        }
        throw e;
      }

      // Last, so that a write that fails leaves the other user's copy.
      removeFromAllUsers(change.getType(), change.getId(), username);

      logger.debug(
          "Recorded pending {} {} for user {}", change.getType(), change.getAction(), username);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Replaces the artefact's pending folder with what the writer produces, so files from an earlier
   * save, such as a template since deleted, do not stay. Writes to a separate folder first: a
   * writer that fails leaves the earlier copy whole.
   */
  private void writeArtefact(Path userDir, PendingChange change, ArtefactWriter writer)
      throws IOException {
    Path staging = userDir.resolve(STAGING_DIR);
    FileUtils.deleteRecursively(staging);
    Files.createDirectories(staging);
    try {
      writer.write(staging);
      Path written = artefactDir(staging, change.getType(), change.getId());
      if (Files.exists(written)) {
        Path target = artefactDir(userDir, change.getType(), change.getId());
        Files.createDirectories(target);
        Path earlier = staging.resolve(".earlier");
        Files.move(target, earlier);
        try {
          Files.move(written, target);
        } catch (IOException e) {
          Files.move(earlier, target);
          throw e;
        }
      }
    } finally {
      FileUtils.deleteRecursivelyQuietly(staging);
    }
  }

  /** Reads the templates in the user's pending copy of a library, or none if it is unreadable. */
  public List<CodeTemplate> getPendingTemplates(String username, String libraryId) {
    lock.lock();
    try {
      return CodeTemplateContent.readTemplates(
          artefactDir(userDir(username), Type.CODE_TEMPLATE_LIBRARY, libraryId));
    } catch (Exception e) {
      logger.warn("Could not read the pending copy of library {}", LogSanitiser.clean(libraryId));
      return List.of();
    } finally {
      lock.unlock();
    }
  }

  /** Returns true if the user still has a pending change that writes this artefact. */
  public boolean isPendingModify(String username, Type type, String id) throws IOException {
    lock.lock();
    try {
      return loadManifest(username).getChanges().stream()
          .anyMatch(
              c -> c.getType() == type && c.getAction() == Action.MODIFY && id.equals(c.getId()));
    } finally {
      lock.unlock();
    }
  }

  /**
   * Writes the pending copy of a recorded change again. Does nothing if the change is no longer
   * pending or the artefact was saved again since, because that save wrote a newer copy.
   */
  public void rewriteArtefact(String username, PendingChange change, ArtefactWriter writer)
      throws IOException {
    lock.lock();
    try {
      if (loadManifest(username).getChanges().stream().anyMatch(c -> isSameChange(c, change))) {
        writeArtefact(userDir(username), change, writer);
      }
    } finally {
      lock.unlock();
    }
  }

  private static boolean isSameChange(PendingChange a, PendingChange b) {
    return a.getType() == b.getType()
        && b.getId().equals(a.getId())
        && a.getAction() == b.getAction()
        && a.getRevision() == b.getRevision()
        && Objects.equals(a.getRecordedAt(), b.getRecordedAt());
  }

  /**
   * Replaces the artefact's folder under {@code targetRoot} with the user's pending copy. Holds the
   * tracker lock, so a save cannot change the copy part-way. If there is no complete pending copy,
   * leaves the target alone.
   *
   * @return true if the folder was replaced
   */
  public boolean copyPendingTo(String username, Type type, String id, Path targetRoot)
      throws IOException {
    lock.lock();
    try {
      Path source = artefactDir(userDir(username), type, id);
      String mainFile =
          switch (type) {
            case CHANNEL -> "channel.xml";
            case CODE_TEMPLATE_LIBRARY -> "library.xml";
          };
      if (!Files.isRegularFile(source.resolve(mainFile))) {
        return false;
      }
      Path target = artefactDir(targetRoot, type, id);
      FileUtils.deleteRecursively(target);
      List<Path> paths;
      try (Stream<Path> stream = Files.walk(source)) {
        paths = stream.toList();
      }
      for (Path path : paths) {
        Path copy = target.resolve(source.relativize(path));
        if (Files.isDirectory(path)) {
          Files.createDirectories(copy);
        } else {
          Files.copy(path, copy);
        }
      }
      return true;
    } finally {
      lock.unlock();
    }
  }

  /** Callback that writes artefact files into the user's pending directory under the lock. */
  @FunctionalInterface
  public interface ArtefactWriter {
    void write(Path userDir) throws IOException;
  }

  /**
   * Records a DELETE change. If the artefact was only in the user's pending directory (never
   * committed), this just removes the pending entry and files. Otherwise it marks it as a pending
   * deletion so the next commit removes it from the working tree.
   *
   * @param wasCommitted true if the artefact existed in a previous committed state
   */
  public void recordDelete(String username, Type type, String id, String name, boolean wasCommitted)
      throws IOException {
    lock.lock();
    try {
      Path userDir = userDir(username);
      PendingChangeList list = loadManifest(username);

      // Remove any pending MODIFY for this artefact (cancels out)
      list.getChanges().removeIf(c -> c.getType() == type && id.equals(c.getId()));

      // Delete any pending artefact files for it
      deleteArtefactFiles(userDir, type, id);

      if (wasCommitted) {
        // Need to record a DELETE so the commit does a git rm
        PendingChange deleteChange = new PendingChange(type, id, name, Action.DELETE, 0);
        list.getChanges().add(deleteChange);
      }

      saveManifest(username, list);

      // Also remove from other users' pending (can't edit something that's been deleted)
      removeFromAllUsers(type, id, username);

      logger.debug(
          "Recorded pending DELETE of {} {} for user {} (wasCommitted={})",
          type,
          id,
          username,
          wasCommitted);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Returns the pending change list for a user.
   *
   * @throws IOException if the user has a manifest that cannot be read. The pending copies stay.
   */
  public PendingChangeList getPending(String username) throws IOException {
    lock.lock();
    try {
      return loadManifest(username);
    } finally {
      lock.unlock();
    }
  }

  /** Clears a user's entire pending directory and manifest. Used by "Discard All". */
  public void clearPending(String username) throws IOException {
    lock.lock();
    try {
      Path userDir = userDir(username);
      if (Files.exists(userDir)) {
        FileUtils.deleteRecursively(userDir);
      }
      logger.debug("Cleared pending directory for user {}", LogSanitiser.clean(username));
    } finally {
      lock.unlock();
    }
  }

  /**
   * Clears only the given committed changes from a user's pending set. Called after a successful
   * commit with the snapshot of changes that were actually committed — any change recorded while
   * the (potentially slow) Git operation was in flight is preserved rather than silently wiped,
   * including a later save of an artefact that was in the snapshot.
   */
  public void clearPending(String username, List<PendingChange> committed) throws IOException {
    lock.lock();
    try {
      Path userDir = userDir(username);
      PendingChangeList list = loadManifest(username);

      for (PendingChange done : committed) {
        boolean removed = list.getChanges().removeIf(c -> isSameChange(c, done));
        if (removed && done.getAction() != Action.DELETE) {
          deleteArtefactFiles(userDir, done.getType(), done.getId());
        }
      }

      if (list.isEmpty()) {
        if (Files.exists(userDir)) {
          FileUtils.deleteRecursively(userDir);
        }
      } else {
        saveManifest(username, list);
        logger.info(
            "{} pending change(s) recorded during the commit were preserved for user {}",
            list.size(),
            LogSanitiser.clean(username));
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Returns the filesystem path to a user's pending directory. Pass a writer to recordModify to put
   * a copy there: a copy that nothing lists stops the next commit.
   */
  public Path getUserDir(String username) {
    return userDir(username);
  }

  /** Returns the list of users that currently have pending changes. */
  public List<String> getUsersWithPending() throws IOException {
    lock.lock();
    try {
      Path pendingDir = repoPath.resolve(PENDING_DIR);
      if (!Files.exists(pendingDir)) {
        return Collections.emptyList();
      }
      List<String> users = new ArrayList<>();
      try (Stream<Path> stream = Files.list(pendingDir)) {
        stream.filter(Files::isDirectory).forEach(p -> users.add(p.getFileName().toString()));
      }
      return users;
    } finally {
      lock.unlock();
    }
  }

  /** Counts the pending changes of all users, without any whose manifest cannot be read. */
  public int countPending() throws IOException {
    int count = 0;
    for (String user : getUsersWithPending()) {
      try {
        count += getPending(user).size();
      } catch (IOException e) {
        logger.warn("The count of pending changes leaves out a user", e);
      }
    }
    return count;
  }

  // -----------------------------------------------------------------------
  // Internal helpers
  // -----------------------------------------------------------------------

  private Path userDir(String username) {
    Path pendingDir = repoPath.resolve(PENDING_DIR).normalize();
    Path dir = pendingDir.resolve(sanitiseUsername(username)).normalize();
    // Belt-and-braces: the sanitiser should make traversal impossible, but never hand out a path
    // outside the pending directory regardless.
    if (dir.equals(pendingDir) || !dir.startsWith(pendingDir)) {
      throw new IllegalArgumentException("Invalid username for pending directory");
    }
    return dir;
  }

  static String sanitiseUsername(String username) {
    if (username == null || username.isBlank()) {
      return "unknown";
    }
    String sanitised = username.replaceAll("[^a-zA-Z0-9._-]", "_");
    // "." and ".." survive the character filter but resolve to the pending dir itself or the repo
    // root — a username of ".." would otherwise let pending operations escape the pending dir.
    if (sanitised.replace(".", "").isEmpty()) {
      return "unknown";
    }
    return sanitised;
  }

  private PendingChangeList loadManifest(String username) throws IOException {
    Path userDir = userDir(username);
    Path manifestPath = userDir.resolve(MANIFEST_FILE);
    PendingChangeList list = new PendingChangeList(username);
    if (Files.exists(manifestPath)) {
      try {
        list = parseManifest(manifestPath);
      } catch (IOException e) {
        throw unusable(username, "it is damaged", e);
      }
    }
    if (list.isEmpty() && holdsCopies(userDir)) {
      throw unusable(username, "it is missing or lists nothing, but there are copies", null);
    }
    if (list.getUsername() == null || list.getUsername().isBlank()) {
      list.setUsername(username);
    }
    return list;
  }

  private static PendingChangeList parseManifest(Path manifestPath) throws IOException {
    JsonNode json = MAPPER.readTree(Files.readString(manifestPath, StandardCharsets.UTF_8));
    if (!json.path("changes").isArray()) {
      throw new IOException("It holds no list of changes");
    }
    PendingChangeList list = MAPPER.treeToValue(json, PendingChangeList.class);
    for (PendingChange change : list.getChanges()) {
      if (change == null
          || change.getType() == null
          || change.getAction() == null
          || change.getId() == null) {
        throw new IOException("It holds an incomplete change");
      }
    }
    return list;
  }

  /**
   * Explains that the manifest cannot be used. An empty list instead would let the next commit
   * leave out these changes and then delete their copies.
   */
  private static IOException unusable(String username, String reason, IOException cause) {
    Path folder = Path.of(PENDING_DIR, sanitiseUsername(username));
    return new IOException(
        "Cannot use "
            + folder.resolve(MANIFEST_FILE)
            + " in the local clone, which lists the pending changes of this user: "
            + reason
            + ". The plugin kept the copies beside it, but can neither commit them nor record new"
            + " changes. Restore the file from a backup, or move the folder "
            + folder
            + " out of the clone and use Snapshot to Git, which exports what the server holds",
        cause);
  }

  private void saveManifest(String username, PendingChangeList list) throws IOException {
    Files.createDirectories(userDir(username));
    list.setUsername(username);
    list.setUpdated(Instant.now().toString());
    // Sort changes by type then id for stable output
    list.getChanges()
        .sort(
            Comparator.comparing((PendingChange c) -> c.getType().toString())
                .thenComparing(PendingChange::getId));
    String json = PRETTY_WRITER.writeValueAsString(list);
    Path target = userDir(username).resolve(MANIFEST_FILE);
    Path tmp = target.resolveSibling(MANIFEST_FILE + ".tmp");
    Files.writeString(tmp, json + "\n", StandardCharsets.UTF_8);
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  /** Returns true if the list already had a change of the same artefact. */
  private boolean upsert(PendingChangeList list, PendingChange change) {
    boolean listed =
        list.getChanges()
            .removeIf(c -> c.getType() == change.getType() && change.getId().equals(c.getId()));
    list.getChanges().add(change);
    return listed;
  }

  private void deleteUnlisted(String username, PendingChange change) throws IOException {
    FileUtils.deleteRecursivelyQuietly(
        artefactDir(userDir(username), change.getType(), change.getId()));
  }

  /** Returns true if the folder holds a file of any pending copy. */
  private static boolean holdsCopies(Path userDir) throws IOException {
    for (String copies : List.of("channels", "code-templates")) {
      Path folder = userDir.resolve(copies);
      if (Files.isDirectory(folder)) {
        try (Stream<Path> files = Files.walk(folder)) {
          if (files.anyMatch(Files::isRegularFile)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private void removeFromAllUsers(Type type, String id, String exceptUsername) throws IOException {
    Path pendingDir = repoPath.resolve(PENDING_DIR);
    if (!Files.exists(pendingDir)) {
      return;
    }
    try (Stream<Path> stream = Files.list(pendingDir)) {
      List<Path> userDirs = stream.filter(Files::isDirectory).toList();
      for (Path dir : userDirs) {
        String username = dir.getFileName().toString();
        if (username.equals(sanitiseUsername(exceptUsername))) {
          continue;
        }
        PendingChangeList list;
        try {
          list = loadManifest(username);
        } catch (IOException e) {
          // That user cannot commit until someone repairs the file. By then the change is out of
          // date, and the commit checks for that.
          logger.warn("Could not take {} {} from another user's pending changes", type, id, e);
          continue;
        }
        boolean removed =
            list.getChanges().removeIf(c -> c.getType() == type && id.equals(c.getId()));
        if (removed) {
          deleteArtefactFiles(dir, type, id);
          saveManifest(username, list);
          logger.debug("Removed {} {} from user {}'s pending (reassigned)", type, id, username);
        }
      }
    }
  }

  private void deleteArtefactFiles(Path userDir, Type type, String id) throws IOException {
    FileUtils.deleteRecursively(artefactDir(userDir, type, id));
  }

  private static Path artefactDir(Path root, Type type, String id) throws IOException {
    String safeId = ArtifactSerializer.requireSafeId(id);
    return switch (type) {
      case CHANNEL -> root.resolve("channels").resolve(safeId);
      case CODE_TEMPLATE_LIBRARY -> root.resolve("code-templates").resolve(safeId);
    };
  }
}
