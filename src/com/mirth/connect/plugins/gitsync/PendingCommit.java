/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.plugins.gitsync.model.PendingChange.Action;
import com.mirth.connect.plugins.gitsync.model.PendingChange.Type;
import com.mirth.connect.plugins.gitsync.model.PendingChangeList;
import com.mirth.connect.plugins.gitsync.model.SyncRecord;
import com.mirth.connect.server.controllers.ControllerFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Takes the pending changes of one user to the working tree for one commit. It checks them against
 * the server twice: before any Git operation, and again as it copies them, because the commit can
 * wait long for the Git lock and the remote.
 *
 * <p>Takes the locks in the order Git, engine, tracker, as an import and the save hooks do. The
 * engine saves an artefact and calls the hooks under the lock of its controller, so whoever holds
 * that lock never sees a save that is half done.
 */
final class PendingCommit {

  /** Where failures go. */
  interface Failures {
    /** Records the failure of one artefact, and shows it as the last error. */
    void record(SyncRecord failure);

    /** Records why the commit was refused, with the artefacts that caused it, if any. */
    void refuse(String message, List<SyncRecord> causes);
  }

  private static final Logger logger = LogManager.getLogger(PendingCommit.class);

  private final PendingChangeTracker tracker;
  private final String username;
  private final Predicate<String> recordsSaves;
  private final Failures failures;
  private PendingChangeList pending;

  /** Deletions of something that the target branch does not have. */
  private final List<PendingChange> absent = new ArrayList<>();

  /** Changes that another user took over during this commit. */
  private final List<PendingChange> skipped = new ArrayList<>();

  /**
   * @param recordsSaves whether a save of the channel with this ID becomes a pending change now
   */
  PendingCommit(
      PendingChangeTracker tracker,
      String username,
      Predicate<String> recordsSaves,
      Failures failures) {
    this.tracker = tracker;
    this.username = username;
    this.recordsSaves = recordsSaves;
    this.failures = failures;
  }

  List<PendingChange> absent() {
    return absent;
  }

  List<PendingChange> skipped() {
    return skipped;
  }

  /** Returns the pending changes, or throws if they no longer match the server. */
  PendingChangeList take() throws IOException {
    try {
      pending = tracker.getPending(username);
      List<SyncRecord> outdated = new ArrayList<>();
      for (Type type : Type.values()) {
        if (pending.getChanges().stream()
            .anyMatch(c -> c.getType() == type && ServerMatch.applies(c))) {
          synchronized (controllerOf(type)) {
            pending = tracker.getPending(username);
            outdated.addAll(
                ServerMatch.findOutdated(type, ofType(type, pending.getChanges()), recordsSaves));
          }
        }
      }
      refuseIfAny(outdated);
    } catch (IOException e) {
      if (!(e instanceof Outdated)) {
        failures.refuse(e.getMessage(), List.of());
      }
      throw e;
    }
    for (PendingChange change : pending.getChanges()) {
      if (change.getType() == Type.CODE_TEMPLATE_LIBRARY && change.getAction() == Action.MODIFY) {
        reloadLibrary(change);
      }
    }
    return pending;
  }

  /**
   * Replaces the artefacts in the working tree with the pending copies. Throws, and so stops the
   * commit, if the server changed since {@link #take()} without a matching pending change.
   */
  void apply(Path workingTree) throws IOException {
    for (Type type : Type.values()) {
      List<PendingChange> taken = ofType(type, pending.getChanges());
      if (!taken.isEmpty()) {
        synchronized (controllerOf(type)) {
          applyType(type, taken, workingTree);
        }
      }
    }
  }

  private void applyType(Type type, List<PendingChange> taken, Path workingTree)
      throws IOException {
    List<PendingChange> now = ofType(type, tracker.getPending(username).getChanges());
    List<PendingChange> applied = new ArrayList<>();
    List<SyncRecord> outdated = new ArrayList<>();
    for (PendingChange change : taken) {
      PendingChange current =
          now.stream().filter(c -> c.getId().equals(change.getId())).findFirst().orElse(null);
      if (change.getAction() == Action.DELETE) {
        if (current == null) {
          outdated.add(
              ServerMatch.failure(
                  change,
                  "its deletion stopped being pending for this user during the commit. Another"
                      + " commit may have included it, or someone may have discarded it, or another"
                      + " user may have saved or deleted it since. If you still have pending"
                      + " changes, commit again."));
        } else if (current.getAction() != Action.DELETE) {
          outdated.add(
              ServerMatch.failure(change, "it was saved again during the commit. Commit again."));
        }
        delete(change, workingTree);
        applied.add(change);
      } else if (current == null || current.getAction() == Action.DELETE) {
        logger.info(
            "{} {} is no longer pending for this user, so the commit leaves it out",
            change.getType(),
            LogSanitiser.clean(change.getId()));
        skipped.add(change);
      } else {
        // The newest pending version, if someone saved it again since.
        copy(current, workingTree);
        applied.add(current);
      }
    }
    if (outdated.isEmpty()) {
      try {
        outdated.addAll(ServerMatch.findOutdated(type, applied, recordsSaves));
      } catch (IOException e) {
        failures.refuse(e.getMessage(), List.of());
        throw e;
      }
    }
    refuseIfAny(outdated);
  }

  private void delete(PendingChange change, Path workingTree) throws IOException {
    Path target = workingTree.resolve(GitSyncPlugin.pathOf(change));
    if (Files.exists(target)) {
      FileUtils.deleteRecursively(target);
    } else {
      absent.add(change);
    }
  }

  /**
   * Replaces the whole folder, so a template deleted from a library goes from Git too.
   * commitToBranch stages the deletions.
   */
  private void copy(PendingChange change, Path workingTree) throws IOException {
    if (change.getType() == Type.CODE_TEMPLATE_LIBRARY) {
      reloadLibrary(change);
    }
    boolean copied = tracker.copyPendingTo(username, change.getType(), change.getId(), workingTree);
    if (!copied) {
      String refusal =
          "Cannot commit "
              + GitSyncPlugin.describe(GitSyncPlugin.artifactType(change), change.getName())
              + ", because its pending copy is missing or incomplete. Nothing was committed. Edit"
              + " and save it again, or click Discard All, which clears all your pending changes.";
      failures.record(
          SyncRecord.failure(
              GitSyncPlugin.artifactType(change),
              SyncRecord.Action.SAVE,
              change.getId(),
              change.getName(),
              refusal));
      throw new IOException(refusal);
    }
    if (change.getType() == Type.CODE_TEMPLATE_LIBRARY
        && !CodeTemplateContent.isComplete(workingTree.resolve(GitSyncPlugin.pathOf(change)))) {
      throw new IOException(
          "Code template library '"
              + change.getName()
              + "' was saved during the commit. Nothing was committed. Commit again.");
    }
  }

  /**
   * Loads a pending library from the engine again. A pending copy can lack the code of a new
   * template, or hold older code, because the engine calls the save hooks before it has saved
   * everything. An older version of the plugin wrote copies with no code at all. Refuses the commit
   * if the engine cannot give the full library, or gives an older one than was saved.
   */
  private void reloadLibrary(PendingChange change) {
    try {
      ArtifactSerializer.requireSafeId(change.getId());
      CodeTemplateLibrary library =
          ControllerFactory.getFactory()
              .createCodeTemplateController()
              .getLibraryById(change.getId());
      if (library == null) {
        throw new IllegalStateException("This server no longer has the library");
      }
      if (CodeTemplateContent.isOlder(library.getRevision(), change.getRevision())) {
        throw new IllegalStateException(
            "This server returned an older version of the library than the one saved");
      }
      CodeTemplateLibrary loaded = CodeTemplateContent.load(library, null);
      CodeTemplateContent.requireCurrent(
          loaded, tracker.getPendingTemplates(username, change.getId()));
      tracker.rewriteArtefact(
          username,
          change,
          userDir -> new ArtifactSerializer(userDir).serializeCodeTemplateLibrary(loaded));
    } catch (Exception e) {
      String refusal =
          "Cannot commit code template library '"
              + change.getName()
              + "', because the plugin could not load it in full: "
              + e.getMessage()
              + ". Nothing was committed. Check the server log first: if the server could not"
              + " read a template, saving the library again could drop it. Otherwise save the"
              + " library again and retry, or discard the pending changes.";
      failures.record(
          SyncRecord.failure(
              SyncRecord.ArtifactType.CODE_TEMPLATE_LIBRARY,
              SyncRecord.Action.SAVE,
              change.getId(),
              change.getName(),
              refusal));
      throw new IllegalStateException(refusal, e);
    }
  }

  private void refuseIfAny(List<SyncRecord> outdated) throws Outdated {
    if (!outdated.isEmpty()) {
      Outdated refusal = new Outdated(ServerMatch.explain(outdated));
      failures.refuse(refusal.getMessage(), outdated);
      throw refusal;
    }
  }

  private static List<PendingChange> ofType(Type type, List<PendingChange> changes) {
    return changes.stream().filter(c -> c.getType() == type).toList();
  }

  /** Returns the engine's controller for this type, whose lock guards the saves of that type. */
  private static Object controllerOf(Type type) {
    return switch (type) {
      case CHANNEL -> ControllerFactory.getFactory().createChannelController();
      case CODE_TEMPLATE_LIBRARY -> ControllerFactory.getFactory().createCodeTemplateController();
    };
  }

  /** The pending changes do not match the server. */
  private static final class Outdated extends IOException {
    private static final long serialVersionUID = 1L;

    Outdated(String message) {
      super(message);
    }
  }
}
