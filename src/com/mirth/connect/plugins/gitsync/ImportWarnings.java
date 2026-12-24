/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.model.ChannelDependency;
import com.mirth.connect.plugins.gitsync.model.PromotionResult;
import com.mirth.connect.server.controllers.ConfigurationController;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/** Adds the warnings about what an import leaves for later. */
final class ImportWarnings {

  private ImportWarnings() {}

  /** The engine builds the templates into a channel's scripts only when it deploys the channel. */
  static void addOldTemplates(
      Set<String> usingChangedTemplates, Set<String> deployedNow, PromotionResult result) {
    Set<String> ids = new TreeSet<>(usingChangedTemplates);
    ids.removeAll(deployedNow);
    if (!ids.isEmpty()) {
      result.addWarning(
          "The import changed code templates that these deployed channels may use, and they run the"
              + " old code until you deploy them again: "
              + String.join(", ", ids));
    }
  }

  static void addUnfinished(
      ImportState state, Set<String> covered, Set<String> triedNow, PromotionResult result) {
    Set<String> toDeploy = new TreeSet<>(state.toDeploy());
    Set<String> toRetry = new TreeSet<>(state.toRetry(ImportState.Kind.CHANNEL));
    toRetry.removeAll(covered);
    toDeploy.removeAll(triedNow);
    toDeploy.removeAll(toRetry);
    addLeftOut(toRetry, result);
    if (!toDeploy.isEmpty()) {
      result.addWarning(
          "An earlier import saved these channels to deploy, but this server does not run the saved"
              + " version: "
              + String.join(", ", toDeploy)
              + ". Deploy them yourself, or import again without channelIds and with deployment"
              + " on.");
    }
  }

  static void addLeftOut(Set<String> channelIds, PromotionResult result) {
    if (!channelIds.isEmpty()) {
      result.addWarning(
          "This import left out these unfinished channels: "
              + String.join(", ", channelIds)
              + ". To finish them, import again without channelIds and without fresh.");
    }
  }

  /** The engine undeploys every channel first, and then skips a disabled one. */
  static void addUndeployed(Set<String> channelIds, PromotionResult result) {
    if (!channelIds.isEmpty()) {
      result.addWarning(
          "The import undeployed these channels, because they are disabled or not valid on this"
              + " server: "
              + String.join(", ", channelIds));
    }
  }

  static void addOtherRepository(String known, Set<String> dropped, PromotionResult result) {
    result.addWarning(
        "This server last imported commit "
            + known
            + ", which is missing from the repository or shares no history with the commit to"
            + " import. The import treats Git as a new repository: it covers everything there and"
            + " removes nothing from this server."
            + (dropped.isEmpty()
                ? ""
                : " It no longer tracks these unfinished channels: "
                    + String.join(", ", dropped)
                    + "."));
  }

  /** Names what an import with fresh leaves behind. Its channels are in another warning. */
  static void addNotRemoved(Map<ImportState.Kind, Set<String>> leftOut, PromotionResult result) {
    Set<String> ids = new TreeSet<>(leftOut.get(ImportState.Kind.LIBRARY));
    ids.addAll(leftOut.get(ImportState.Kind.GROUP));
    if (!ids.isEmpty()) {
      result.addWarning(
          "Git no longer has these code template libraries and channel groups, but an import with"
              + " fresh removes nothing: "
              + String.join(", ", ids)
              + ". The next import without fresh removes them.");
    }
  }

  /** Saves a change to the state, and warns if the server did not confirm that it stored it. */
  static void update(
      ImportState.Store store, Consumer<ImportState> change, PromotionResult result) {
    String warning =
        "The server could not confirm that it stored what this import did. After a restart, it may"
            + " no longer know what is unfinished. Check the server log and the database, then"
            + " import again.";
    if (!store.update(change) && !result.getWarnings().contains(warning)) {
      result.addWarning(warning);
    }
  }

  static void addUnsafeIds(Set<String> unsafeIds, PromotionResult result) {
    if (!unsafeIds.isEmpty()) {
      result.addWarning(
          "The import skipped these folders or files in Git, because their names are not valid IDs:"
              + " "
              + LogSanitiser.clean(String.join(", ", unsafeIds)));
    }
  }

  /** The engine deploys a channel without a check on those it depends on but was not given. */
  static void addDependents(Set<String> deployChannelIds, PromotionResult result) {
    if (result.getKeptChannelIds().isEmpty()) {
      return;
    }
    for (ChannelDependency dependency :
        ConfigurationController.getInstance().getChannelDependencies()) {
      if (deployChannelIds.contains(dependency.getDependentId())
          && result.getKeptChannelIds().contains(dependency.getDependencyId())) {
        result.addWarning(
            "Channel "
                + dependency.getDependentId()
                + " depends on channel "
                + dependency.getDependencyId()
                + ", which the import kept as it is. Check that the two still work together.");
      }
    }
  }
}
