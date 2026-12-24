/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.plugins.gitsync.model.PendingChange.Type;
import com.mirth.connect.plugins.gitsync.model.SyncRecord;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.Action;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Compares pending changes with what the server holds. They differ if a save hook failed, or if
 * something changed without the hook, as in an import. A commit would then put a version in Git
 * that is not on the server, or delete something that the server has.
 *
 * <p>Compares the revision of a channel, not its content. For a library it checks only a deletion,
 * because a commit loads every other pending library from the engine again.
 */
final class ServerMatch {

  private ServerMatch() {}

  /** Returns true if this change must be compared with the server. */
  static boolean applies(PendingChange change) {
    return change.getType() == Type.CHANNEL || change.getAction() == PendingChange.Action.DELETE;
  }

  /**
   * Returns a failure, with the reason, for each change that does not match the server. The caller
   * holds the lock under which the engine saves this type.
   *
   * @param type the type of all the changes
   * @param recordsSaves whether a save of the channel with this ID becomes a pending change now
   */
  static List<SyncRecord> findOutdated(
      Type type, List<PendingChange> changes, Predicate<String> recordsSaves) throws IOException {
    if (changes.stream().noneMatch(ServerMatch::applies)) {
      return List.of();
    }
    Map<String, Integer> revisions;
    try {
      revisions =
          EngineRecords.revisions(
              type == Type.CHANNEL ? EngineRecords.CHANNELS : EngineRecords.LIBRARIES);
    } catch (RuntimeException e) {
      throw new IOException(
          "Nothing was committed, because the plugin could not read from the OIE database which"
              + " version of each channel or library this server holds. Check the server log, then"
              + " commit again",
          e);
    }
    List<SyncRecord> outdated = new ArrayList<>();
    for (PendingChange change : changes) {
      if (applies(change)) {
        String reason = whyOutdated(change, revisions.get(change.getId()), recordsSaves);
        if (reason != null) {
          outdated.add(failure(change, reason));
        }
      }
    }
    return outdated;
  }

  static SyncRecord failure(PendingChange change, String reason) {
    return SyncRecord.failure(
        GitSyncPlugin.artifactType(change),
        change.getAction() == PendingChange.Action.DELETE ? Action.REMOVE : Action.SAVE,
        change.getId(),
        change.getName(),
        GitSyncPlugin.describe(GitSyncPlugin.artifactType(change), change.getName())
            + ": "
            + reason);
  }

  /** Explains why a commit stopped, and what to do. */
  static String explain(List<SyncRecord> outdated) {
    return "Nothing was committed, because pending changes no longer match this server. "
        + outdated.stream().map(SyncRecord::getError).collect(Collectors.joining(" "))
        + " To drop the pending versions, click Discard All, which clears all your pending"
        + " changes, then use Snapshot to Git, which exports what the server holds.";
  }

  /**
   * Says why a pending change does not match the server, and what to do.
   *
   * @param held the revision that the server holds, or null if it does not have the artefact
   * @return null if they match
   */
  private static String whyOutdated(
      PendingChange change, Integer held, Predicate<String> recordsSaves) {
    boolean recorded = change.getType() != Type.CHANNEL || recordsSaves.test(change.getId());
    if (change.getAction() == PendingChange.Action.DELETE) {
      return held == null
          ? null
          : "its deletion is pending, but the server has it. Delete it again"
              + (recorded ? ", or edit and save it to keep it." : ".");
    }
    if (held == null) {
      return "the server no longer has this channel.";
    }
    if (held == change.getRevision()) {
      return null;
    }
    return "the pending copy is revision "
        + change.getRevision()
        + ", but the server holds revision "
        + held
        + (recorded
            ? ". Check the channel, then edit and save it again."
            : ". Saving it again does not help, because .gitsync-ignore or the settings now keep"
                + " this channel out of the pending changes.");
  }
}
