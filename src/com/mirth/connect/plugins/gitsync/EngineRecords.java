/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.server.util.SqlConfig;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import org.apache.ibatis.session.SqlSessionManager;

/**
 * Compares what the engine loaded with what its database lists. The engine's controllers only log
 * an artefact that they cannot load, and leave it out of the list that they return.
 */
final class EngineRecords {

  static final String CHANNELS = "Channel.getChannelRevision";
  static final String CHANNEL_GROUPS = "Channel.getChannelGroupRevision";
  static final String LIBRARIES = "CodeTemplate.getLibraryRevision";

  private EngineRecords() {}

  /**
   * Returns the revision of every artefact of the type, by ID. Asks the primary database, because a
   * replica can lag behind a save.
   *
   * @param query the engine's query for the ID and revision of every artefact of the type
   */
  static Map<String, Integer> revisions(String query) {
    Map<String, Integer> revisions = new HashMap<>();
    for (Map<String, Object> row :
        SqlConfig.getInstance().getSqlSessionManager().<Map<String, Object>>selectList(query)) {
      revisions.put(((String) row.get("id")).trim(), ((Number) row.get("revision")).intValue());
    }
    return revisions;
  }

  /**
   * Throws if the database lists an artefact that is neither among the loaded ones nor excluded.
   *
   * @param query the engine's query for the ID and revision of every artefact of the type
   */
  static <T> void requireAllLoaded(
      String query, List<T> loaded, Function<T, String> id, Predicate<String> excluded)
      throws IOException {
    SqlConfig config = SqlConfig.getInstance();
    // The engine's own caches choose the database in the same way.
    SqlSessionManager database =
        config.isSplitReadWrite() && !config.isWritePoolCache()
            ? config.getReadOnlySqlSessionManager()
            : config.getSqlSessionManager();
    TreeSet<String> missing = new TreeSet<>();
    for (Map<String, Object> row : database.<Map<String, Object>>selectList(query)) {
      missing.add((String) row.get("id"));
    }
    loaded.forEach(artefact -> missing.remove(id.apply(artefact)));
    missing.removeIf(excluded);
    if (!missing.isEmpty()) {
      throw new IOException(
          "The server could not load " + String.join(", ", missing) + ". Its log says why");
    }
  }
}
