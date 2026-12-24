/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.plugins.gitsync.model.PendingChangeList;
import com.mirth.connect.plugins.gitsync.model.SyncRecord;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.Action;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.ArtifactType;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Compares pending changes of channels with what the server holds. They differ if a save hook
 * failed, or if a channel changed without the hook, as in an import. A commit would then put a
 * version in Git that is not on the server.
 */
final class ChannelRevisions {

  private ChannelRevisions() {}

  static boolean hasChannels(PendingChangeList pending) {
    return pending.getChanges().stream().anyMatch(c -> c.getType() == PendingChange.Type.CHANNEL);
  }

  /**
   * Returns a failure, with the reason, for each pending channel that does not match the server.
   */
  static List<SyncRecord> findOutdated(PendingChangeList pending) throws IOException {
    Map<String, Integer> revisions;
    try {
      revisions = EngineRecords.revisions(EngineRecords.CHANNELS);
    } catch (RuntimeException e) {
      throw new IOException(
          "Nothing was committed, because the plugin could not read from the OIE database which"
              + " version of each channel this server holds. Check the server log, then commit"
              + " again",
          e);
    }
    List<SyncRecord> outdated = new ArrayList<>();
    for (PendingChange change : pending.getChanges()) {
      if (change.getType() == PendingChange.Type.CHANNEL) {
        String reason = whyOutdated(change, revisions.get(change.getId()));
        if (reason != null) {
          outdated.add(
              SyncRecord.failure(
                  ArtifactType.CHANNEL,
                  change.getAction() == PendingChange.Action.DELETE ? Action.REMOVE : Action.SAVE,
                  change.getId(),
                  change.getName(),
                  "channel '" + change.getName() + "': " + reason));
        }
      }
    }
    return outdated;
  }

  /** Explains why a commit stopped, and what to do. */
  static String explain(List<SyncRecord> outdated) {
    return "Nothing was committed, because pending changes no longer match this server. "
        + outdated.stream().map(SyncRecord::getError).collect(Collectors.joining(" "))
        + " To drop the pending version instead, click Discard All, which clears all your pending"
        + " changes, then use Snapshot to Git, which exports what the server holds.";
  }

  /**
   * Says why a pending change does not match the server, and what to do.
   *
   * @param held the revision that the server holds, or null if it does not have the channel
   * @return null if they match
   */
  private static String whyOutdated(PendingChange change, Integer held) {
    if (change.getAction() == PendingChange.Action.DELETE) {
      return held == null
          ? null
          : "its deletion is pending, but the server has the channel. Delete it again, or edit and"
              + " save it to keep it.";
    }
    if (held == null) {
      return "the server no longer has this channel.";
    }
    return held == change.getRevision()
        ? null
        : "the pending copy is revision "
            + change.getRevision()
            + ", but the server holds revision "
            + held
            + ". Check the channel, then edit and save it again.";
  }
}
