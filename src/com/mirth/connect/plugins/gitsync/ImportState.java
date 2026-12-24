/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.server.controllers.ControllerFactory;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.lib.ObjectId;

/**
 * What this server has imported from Git, and what it still has to finish.
 *
 * <p>The server matches the last clean commit, except for the artefacts listed here. An artefact is
 * on the list if an import that included it failed or kept its local edits. A channel is also on it
 * if an import left its change out, or if it waits for the deployment that an import asked for.
 * Only an import of that artefact takes it off again, or for a channel also a check that the engine
 * runs it, so an import of something else never loses it.
 */
final class ImportState {

  private static final Logger logger = LogManager.getLogger(ImportState.class);

  enum Kind {
    CHANNEL,
    LIBRARY,
    GROUP,
    SCRIPTS
  }

  /** Where the state is kept between imports. */
  interface Store {
    ImportState load();

    /**
     * Applies a change to the latest state, as one step, and saves it.
     *
     * @return false if the server could not confirm that it stored the new state
     */
    boolean update(Consumer<ImportState> change);
  }

  /** What one import did. It is clean if nothing failed, even if it kept channels with edits. */
  record Outcome(
      String commit,
      boolean clean,
      boolean deploy,
      Map<Kind, Set<String>> covered,
      Set<String> savedChannels,
      Set<String> notDeployable,
      Set<String> channelsToTryAgain,
      Map<Kind, Set<String>> leftOut) {}

  private static final class Entry {
    /** The commit that the server's copy of the channel came from, or an empty string. */
    private String commit = "";

    /** The last import that included the artefact failed, there or elsewhere, or kept it. */
    private boolean retry;

    /** That import saved the channel, so the server's copy came from the commit above. */
    private boolean saved;

    /** The channel waits for deployment. */
    private boolean deploy;
  }

  private String lastCommit = "";
  private final Map<Kind, Map<String, Entry>> unfinished = new TreeMap<>();

  ImportState() {
    for (Kind kind : Kind.values()) {
      unfinished.put(kind, new TreeMap<>());
    }
  }

  static ImportState from(Properties properties) {
    ImportState state = new ImportState();
    state.lastCommit = properties.getProperty(GitSyncProperties.LAST_PROMOTED_COMMIT, "").trim();
    for (String item :
        properties.getProperty(GitSyncProperties.UNFINISHED_IMPORTS, "").split(",")) {
      if (item.isBlank()) {
        continue;
      }
      String[] parts = item.trim().split(":", -1);
      try {
        Entry entry = new Entry();
        entry.commit = parts[2];
        entry.retry = parts[3].contains("r");
        entry.saved = parts[3].contains("s");
        entry.deploy = parts[3].contains("d");
        state
            .unfinished
            .get(Kind.valueOf(parts[0]))
            .put(URLDecoder.decode(parts[1], StandardCharsets.UTF_8), entry);
      } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
        logger.warn(
            "Ignored an entry of {} that is not valid: {}",
            GitSyncProperties.UNFINISHED_IMPORTS,
            LogSanitiser.clean(item));
      }
    }
    return state;
  }

  void writeTo(Properties properties) {
    List<String> items = new ArrayList<>();
    unfinished.forEach(
        (kind, entries) ->
            entries.forEach(
                (id, entry) ->
                    items.add(
                        kind
                            + ":"
                            + URLEncoder.encode(id, StandardCharsets.UTF_8)
                            + ":"
                            + entry.commit
                            + ":"
                            + (entry.retry ? "r" : "")
                            + (entry.saved ? "s" : "")
                            + (entry.deploy ? "d" : ""))));
    if (items.isEmpty()) {
      properties.remove(GitSyncProperties.UNFINISHED_IMPORTS);
    } else {
      properties.setProperty(GitSyncProperties.UNFINISHED_IMPORTS, String.join(",", items));
    }
    if (lastCommit.isEmpty()) {
      properties.remove(GitSyncProperties.LAST_PROMOTED_COMMIT);
    } else {
      properties.setProperty(GitSyncProperties.LAST_PROMOTED_COMMIT, lastCommit);
    }
  }

  /** Forgets everything, because the state belongs to another repository. */
  void startOver() {
    lastCommit = "";
    unfinished.values().forEach(Map::clear);
  }

  /** Returns a commit that this server imported from, or null if it knows none. */
  String anyCommit() {
    if (!lastCommit.isEmpty()) {
      return ObjectId.isId(lastCommit) ? lastCommit : null;
    }
    return savedCopies().values().stream().findFirst().orElse(null);
  }

  /** Returns the last commit that imported without a failure, or null. */
  String lastCommit() {
    return lastCommit.isEmpty() ? null : lastCommit;
  }

  /** Returns the commit that the server's copy of a channel last came from, or null. */
  String commitOf(String channelId) {
    Entry entry = unfinished.get(Kind.CHANNEL).get(channelId);
    String commit = entry == null ? lastCommit : entry.commit;
    return ObjectId.isId(commit) ? commit : null;
  }

  /** Returns the artefacts whose last import failed, kept them or left them out. */
  Set<String> toRetry(Kind kind) {
    Set<String> ids = new HashSet<>();
    unfinished
        .get(kind)
        .forEach(
            (id, entry) -> {
              if (entry.retry) {
                ids.add(id);
              }
            });
    return ids;
  }

  /** Returns the commit of each listed channel that the last import of it saved. */
  Map<String, String> savedCopies() {
    Map<String, String> commits = new TreeMap<>();
    unfinished
        .get(Kind.CHANNEL)
        .forEach(
            (id, entry) -> {
              if (entry.saved && ObjectId.isId(entry.commit)) {
                commits.put(id, entry.commit);
              }
            });
    return commits;
  }

  /** Returns the channels that an import saved to deploy, and that nobody has seen running. */
  Set<String> toDeploy() {
    Set<String> ids = new HashSet<>();
    unfinished
        .get(Kind.CHANNEL)
        .forEach(
            (id, entry) -> {
              if (entry.deploy) {
                ids.add(id);
              }
            });
    return ids;
  }

  /** Records an import, before its deployment starts. */
  void imported(Outcome outcome) {
    outcome.covered().forEach((kind, ids) -> ids.forEach(id -> record(kind, id, outcome)));
    // The last commit moves past these changes, so only the list can bring them back.
    outcome
        .leftOut()
        .forEach(
            (kind, ids) ->
                ids.forEach(
                    id ->
                        unfinished.get(kind).computeIfAbsent(id, key -> newEntry(kind)).retry =
                            true));
    if (outcome.clean()) {
      lastCommit = outcome.commit();
    }
  }

  private void record(Kind kind, String id, Outcome outcome) {
    Entry entry = unfinished.get(kind).get(id);
    if (entry == null) {
      entry = newEntry(kind);
    }
    // After an error, every artefact of that import stays on the list, even if it was saved. Git
    // may go back to the version of the last clean import, which no comparison would then show.
    entry.retry = !outcome.clean();
    if (kind == Kind.CHANNEL) {
      entry.retry |= outcome.channelsToTryAgain().contains(id);
      entry.saved = outcome.savedChannels().contains(id);
      if (entry.saved) {
        entry.commit = outcome.commit();
      }
      if (outcome.notDeployable().contains(id)) {
        entry.deploy = false;
      } else if (entry.saved && outcome.deploy()) {
        entry.deploy = true;
      }
    }
    unfinished.get(kind).put(id, entry);
    dropIfFinished(kind, id);
  }

  private Entry newEntry(Kind kind) {
    Entry entry = new Entry();
    entry.commit = kind == Kind.CHANNEL ? lastCommit : "";
    return entry;
  }

  /** Records that channels no longer wait for deployment. */
  void deployed(Collection<String> channelIds) {
    for (String id : channelIds) {
      Entry entry = unfinished.get(Kind.CHANNEL).get(id);
      if (entry != null) {
        entry.deploy = false;
        dropIfFinished(Kind.CHANNEL, id);
      }
    }
  }

  private void dropIfFinished(Kind kind, String id) {
    Entry entry = unfinished.get(kind).get(id);
    if (!entry.retry && !entry.deploy) {
      unfinished.get(kind).remove(id);
    }
  }

  /**
   * Saves the state in the plugin's properties.
   *
   * @return false if the server could not confirm that it stored it
   */
  static boolean persist(Properties props) {
    // The list goes first: if the server stops in between, the next import does too much rather
    // than too little.
    persist(GitSyncProperties.UNFINISHED_IMPORTS, props);
    persist(GitSyncProperties.LAST_PROMOTED_COMMIT, props);
    return isStored(props);
  }

  /**
   * Reads the state back, because the engine only logs a failed write. A read-only database replica
   * can lag a little behind.
   */
  private static boolean isStored(Properties props) {
    Set<String> keys =
        Set.of(GitSyncProperties.UNFINISHED_IMPORTS, GitSyncProperties.LAST_PROMOTED_COMMIT);
    try {
      for (int attempt = 0; attempt < 3; attempt++) {
        if (attempt > 0) {
          Thread.sleep(200);
        }
        Properties found =
            ControllerFactory.getFactory()
                .createExtensionController()
                .getPluginProperties(GitSyncServletInterface.PLUGIN_POINT, keys);
        if (keys.stream()
            .allMatch(key -> props.getProperty(key, "").equals(found.getProperty(key, "")))) {
          return true;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      logger.warn("Could not read back what the import did", e);
    }
    return false;
  }

  /** Saves one value. The engine deletes all settings first if it saves the whole set. */
  private static void persist(String key, Properties props) {
    Properties one = new Properties();
    one.setProperty(key, props.getProperty(key, ""));
    try {
      ControllerFactory.getFactory()
          .createExtensionController()
          .setPluginProperties(GitSyncServletInterface.PLUGIN_POINT, one, true);
    } catch (Exception e) {
      logger.warn("Failed to persist what the import did", e);
    }
  }
}
