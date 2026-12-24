/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.server.controllers.CodeTemplateController;
import com.mirth.connect.server.controllers.ControllerFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Finds the code template libraries that an import changes, and the channels that use them. */
final class LibraryChanges {

  private LibraryChanges() {}

  /**
   * Returns each library that the import changes, as it was and as it will be. That includes a
   * library on this server that loses a template to another one.
   */
  static List<CodeTemplateLibrary> changed(
      List<CodeTemplateLibrary> existing,
      Map<String, CodeTemplateLibrary> updated,
      Set<String> removedIds,
      Map<String, Set<String>> gitTemplateIdsByLibrary)
      throws Exception {
    Set<String> inGit = new HashSet<>();
    gitTemplateIdsByLibrary.values().forEach(inGit::addAll);
    Map<String, CodeTemplateLibrary> added = new HashMap<>(updated);
    List<CodeTemplateLibrary> changed = new ArrayList<>();
    for (CodeTemplateLibrary before : existing) {
      CodeTemplateLibrary after = added.remove(before.getId());
      if (after != null) {
        if (!runsTheSame(before, after)) {
          changed.add(before);
          changed.add(after);
        }
      } else if (removedIds.contains(before.getId())
          || !Collections.disjoint(CodeTemplateContent.listedIds(before), inGit)) {
        changed.add(before);
      }
    }
    changed.addAll(added.values());
    return changed;
  }

  /** Returns true if the import changes nothing that the engine builds into a channel's scripts. */
  private static boolean runsTheSame(CodeTemplateLibrary before, CodeTemplateLibrary after)
      throws Exception {
    if (before.isIncludeNewChannels() != after.isIncludeNewChannels()
        || !before.getEnabledChannelIds().equals(after.getEnabledChannelIds())
        || !before.getDisabledChannelIds().equals(after.getDisabledChannelIds())
        || !CodeTemplateContent.listedIds(before).equals(CodeTemplateContent.listedIds(after))) {
      return false;
    }
    CodeTemplateController controller =
        ControllerFactory.getFactory().createCodeTemplateController();
    for (CodeTemplate template : after.getCodeTemplates()) {
      CodeTemplate stored = controller.getCodeTemplateById(template.getId());
      // The import leaves a template alone if Git has no code for it.
      if (CodeTemplateContent.hasContent(template)
          && (stored == null
              || !Objects.equals(stored.getProperties(), template.getProperties())
              || !Objects.equals(stored.getContextSet(), template.getContextSet()))) {
        return false;
      }
    }
    return true;
  }

  /** Returns the deployed channels that any of the libraries applies to. */
  static Set<String> deployedChannels(List<CodeTemplateLibrary> libraries) {
    Set<String> ids =
        new HashSet<>(ControllerFactory.getFactory().createEngineController().getDeployedIds());
    ids.removeIf(id -> libraries.stream().noneMatch(library -> appliesTo(library, id)));
    return ids;
  }

  /** The same rule as the engine uses when it builds the scripts of a channel. */
  private static boolean appliesTo(CodeTemplateLibrary library, String channelId) {
    return library.getEnabledChannelIds().contains(channelId)
        || library.isIncludeNewChannels() && !library.getDisabledChannelIds().contains(channelId);
  }

  /**
   * Takes each template that a changed library holds in Git out of the unchanged libraries on the
   * target. The engine refuses a template that is in two libraries, which happens if Git has only
   * one side of a move.
   */
  static void takeMovedTemplates(
      List<CodeTemplateLibrary> libraries, Map<String, Set<String>> gitTemplateIdsByLibrary) {
    Set<String> inGit = new HashSet<>();
    gitTemplateIdsByLibrary.values().forEach(inGit::addAll);
    for (CodeTemplateLibrary library : libraries) {
      if (!gitTemplateIdsByLibrary.containsKey(library.getId())) {
        library.setCodeTemplates(
            new ArrayList<>(
                library.getCodeTemplates().stream()
                    .filter(t -> !inGit.contains(t.getId()))
                    .toList()));
      }
    }
  }
}
