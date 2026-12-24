/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mirth.connect.donkey.util.DonkeyElement;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.ChannelGroup;
import com.mirth.connect.model.ChannelMetadata;
import com.mirth.connect.model.ChannelTag;
import com.mirth.connect.model.InvalidChannel;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrarySaveResult;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrarySaveResult.CodeTemplateUpdateResult;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.plugins.gitsync.model.PromotionRequest;
import com.mirth.connect.plugins.gitsync.model.PromotionResult;
import com.mirth.connect.plugins.gitsync.model.SyncRecord;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.Action;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.ArtifactType;
import com.mirth.connect.server.controllers.ChannelController;
import com.mirth.connect.server.controllers.CodeTemplateController;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.EngineController;
import com.mirth.connect.server.controllers.ScriptController;
import com.mirth.connect.util.ConfigurationProperty;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.errors.MissingObjectException;
import org.w3c.dom.Node;

/**
 * Encapsulates the Direction B (Git to OIE) promotion flow, extracted from GitSyncPlugin to keep
 * the facade class lean and each per-artefact-type handler independently testable.
 */
class PromotionService {

  private static final Logger logger = LogManager.getLogger(PromotionService.class);

  private static final String REVISION_DIFFERS =
      "the revision number of a changed item differs on the target, which is normal between"
          + " servers. To replace the target's copy, send overwrite as true";

  private final GitRepoManager repoManager;
  private final ArtifactSerializer serializer;

  PromotionService(GitRepoManager repoManager, ArtifactSerializer serializer) {
    this.repoManager = repoManager;
    this.serializer = serializer;
  }

  /**
   * Runs the full promotion flow: fetch, detect changes, preview or apply per-artefact-type, and
   * optionally deploy.
   *
   * <p>The fetch, change detection, and apply phases run under the repository lock so a concurrent
   * "Commit to Git" cannot switch the working tree to a feature branch while promotion is reading
   * files from it. Deployment happens after the lock is released — it operates on the database, not
   * the working tree.
   *
   * @param request the promotion parameters
   * @param lastPromotedCommit the commit hash from the previous promotion (empty or null for first
   *     run)
   * @param importedCommits every commit that this server has imported in full or in part, from the
   *     last clean import onwards
   * @return the result including per-artefact records, warnings, and errors
   */
  PromotionResult promote(
      PromotionRequest request, String lastPromotedCommit, List<String> importedCommits)
      throws Exception {
    PromotionResult result = new PromotionResult();
    result.setDryRun(request.isDryRun());

    Set<String> deployChannelIds =
        repoManager.withRepoLock(
            () -> promoteUnderLock(request, lastPromotedCommit, importedCommits, result));

    if (!request.isDryRun() && request.isDeploy()) {
      if (!result.getErrors().isEmpty()) {
        result.addWarning(
            "Deployment skipped: no channel was deployed, because part of the import failed. Fix"
                + " the errors and run the same import again. It also deploys the channels that"
                + " imported this time.");
      } else if (!deployChannelIds.isEmpty()) {
        deployChannels(deployChannelIds, result);
      }
    }

    result.setSuccess(result.getErrors().isEmpty());
    return result;
  }

  /**
   * The lock-held portion of the promotion flow. Resets the working tree to the requested commit
   * (or the remote tip of the base branch), detects changes, and previews or applies them. Returns
   * the IDs of the channels that were actually imported and are eligible for deployment.
   */
  private Set<String> promoteUnderLock(
      PromotionRequest request,
      String lastPromotedCommit,
      List<String> importedCommits,
      PromotionResult result)
      throws Exception {
    // Fetch and reset the working tree to the commit being promoted, so every file read below
    // belongs to that commit — not to whatever HEAD has since moved to.
    String targetCommit = repoManager.fetchAndReset(request.getCommitHash());
    result.setCommitHash(targetCommit);

    // Detect what changed
    String fromCommit =
        (lastPromotedCommit == null || lastPromotedCommit.isBlank()) ? null : lastPromotedCommit;
    ChangedArtifacts changed = detectChanges(fromCommit, targetCommit);
    if (!request.isFresh()) {
      addChangesSincePartImports(changed, fromCommit, importedCommits, targetCommit, result);
    }

    // Filter to requested channel IDs if specified. The filter applies to channels only; changed
    // libraries, groups, global scripts, and the config map are still imported in full.
    if (request.getChannelIds() != null && !request.getChannelIds().isEmpty()) {
      changed.channelIds.retainAll(request.getChannelIds());
    }

    if (changed.isEmpty()) {
      result.setSuccess(true);
      result.addWarning("No changes detected since last promotion.");
      return Collections.emptySet();
    }

    logger.info(
        "Promotion: {} channels, {} libraries, {} groups, globalScripts={} (dryRun={})",
        changed.channelIds.size(),
        changed.libraryIds.size(),
        changed.channelGroupIds.size(),
        changed.globalScriptsChanged,
        request.isDryRun());

    if (request.isDryRun()) {
      buildPreview(changed, request, importedCommits, targetCommit, result);
      return Collections.emptySet();
    }
    return applyChanges(changed, request, importedCommits, targetCommit, result);
  }

  // ---------------------------------------------------------------------------
  // Change detection
  // ---------------------------------------------------------------------------

  ChangedArtifacts detectChanges(String fromCommit, String targetCommit) throws Exception {
    List<String> channelPaths = repoManager.getChangedPaths(fromCommit, targetCommit, "channels/");
    List<String> codeTmplPaths =
        repoManager.getChangedPaths(fromCommit, targetCommit, "code-templates/");
    List<String> globalScriptPaths =
        repoManager.getChangedPaths(fromCommit, targetCommit, "global-scripts/");
    List<String> channelGroupPaths =
        repoManager.getChangedPaths(fromCommit, targetCommit, "channel-groups/");

    Set<String> channelIds = extractIds(channelPaths, "channels", false);
    Set<String> libraryIds = extractIds(codeTmplPaths, "code-templates", false);
    Set<String> groupIds = extractIds(channelGroupPaths, "channel-groups", true);

    return new ChangedArtifacts(channelIds, libraryIds, groupIds, !globalScriptPaths.isEmpty());
  }

  /**
   * Adds what changed since each import that had errors. If Git has since gone back to the version
   * of the last clean import, a comparison with that import alone would not see the difference.
   */
  private void addChangesSincePartImports(
      ChangedArtifacts changed,
      String fromCommit,
      List<String> importedCommits,
      String targetCommit,
      PromotionResult result)
      throws Exception {
    for (String commit : importedCommits) {
      if (commit.equals(fromCommit)) {
        continue;
      }
      try {
        changed.addAll(detectChanges(commit, targetCommit));
      } catch (MissingObjectException e) {
        String warning =
            "An earlier import of commit "
                + commit
                + " had errors, and the local clone no longer has that commit. This import cannot"
                + " tell what the earlier one changed. To import everything, use Restore from Main"
                + " or send fresh as true.";
        logger.warn(LogSanitiser.clean(warning));
        result.addWarning(warning);
      }
    }
  }

  private Set<String> extractIds(List<String> paths, String prefix, boolean stripXmlSuffix) {
    Set<String> ids = new HashSet<>();
    for (String path : paths) {
      String[] parts = path.split("/");
      if (parts.length >= 2 && prefix.equals(parts[0])) {
        String id = parts[1];
        if (stripXmlSuffix && id.endsWith(".xml")) {
          id = id.replace(".xml", "");
        }
        try {
          ids.add(ArtifactSerializer.requireSafeId(id));
        } catch (IOException e) {
          // A hostile or corrupt repository could carry IDs like ".." that would resolve outside
          // the artefact directories when used as path segments below.
          logger.warn("Skipping artefact with unsafe ID in Git path '{}'", path);
        }
      }
    }
    return ids;
  }

  // ---------------------------------------------------------------------------
  // Dry-run preview
  // ---------------------------------------------------------------------------

  private void buildPreview(
      ChangedArtifacts changed,
      PromotionRequest request,
      List<String> importedCommits,
      String targetCommit,
      PromotionResult result) {
    previewChannels(changed.channelIds, request, importedCommits, targetCommit, result);
    previewCodeTemplateLibraries(changed.libraryIds, targetCommit, result);
    previewChannelGroups(changed.channelGroupIds, targetCommit, result);
    previewGlobalScripts(changed.globalScriptsChanged, targetCommit, result);
    result.setChannelsImported(changed.channelIds.size());
  }

  private void previewChannels(
      Set<String> channelIds,
      PromotionRequest request,
      List<String> importedCommits,
      String commit,
      PromotionResult result) {
    ChannelController channelController = ControllerFactory.getFactory().createChannelController();
    for (String channelId : channelIds) {
      try {
        if (isGone(channelDir(channelId))) {
          Channel existing = channelController.getChannelById(channelId);
          if (!request.isOverwrite() && mayHoldEdits(existing, null, importedCommits)) {
            refuse(Action.REMOVE, existing, result);
            continue;
          }
          result.addRecord(
              SyncRecord.success(
                  ArtifactType.CHANNEL, Action.REMOVE, channelId, channelId, commit));
        } else {
          Channel channel = readChannel(channelId, result);
          if (!request.isOverwrite()
              && mayHoldEdits(
                  channelController.getChannelById(channelId), channel, importedCommits)) {
            refuse(Action.PROMOTE, channel, result);
            continue;
          }
          result.addRecord(
              SyncRecord.success(
                  ArtifactType.CHANNEL, Action.PROMOTE, channelId, channel.getName(), commit));
        }
      } catch (Exception e) {
        addUnreadable(ArtifactType.CHANNEL, "Channel", channelId, e, result);
      }
    }
  }

  private void previewCodeTemplateLibraries(
      Set<String> libraryIds, String commit, PromotionResult result) {
    for (String libraryId : libraryIds) {
      try {
        if (isGone(libraryDir(libraryId))) {
          result.addRecord(
              SyncRecord.success(
                  ArtifactType.CODE_TEMPLATE_LIBRARY, Action.REMOVE, libraryId, libraryId, commit));
          continue;
        }
        CodeTemplateLibrary library = readLibrary(libraryId);
        for (CodeTemplate template : library.getCodeTemplates()) {
          if (!CodeTemplateContent.hasContent(template)) {
            warnNoContent(libraryId, template, result);
          }
        }
        result.addRecord(
            SyncRecord.success(
                ArtifactType.CODE_TEMPLATE_LIBRARY,
                Action.PROMOTE,
                libraryId,
                library.getName(),
                commit));
      } catch (Exception e) {
        addUnreadable(
            ArtifactType.CODE_TEMPLATE_LIBRARY, "Code template library", libraryId, e, result);
      }
    }
  }

  private static void warnNoContent(
      String libraryId, CodeTemplate template, PromotionResult result) {
    String warning =
        "Code template "
            + template.getId()
            + " in library "
            + libraryId
            + " has no code in Git, so the import skips it and leaves any copy on this server as it"
            + " is. Take a full snapshot on the source server, merge it, then import again.";
    logger.warn(LogSanitiser.clean(warning));
    result.addWarning(warning);
  }

  private void previewChannelGroups(Set<String> groupIds, String commit, PromotionResult result) {
    for (String groupId : groupIds) {
      try {
        boolean gone = !Files.exists(groupFile(groupId));
        result.addRecord(
            SyncRecord.success(
                ArtifactType.CHANNEL_GROUP,
                gone ? Action.REMOVE : Action.PROMOTE,
                groupId,
                gone ? groupId : readGroup(groupId).getName(),
                commit));
      } catch (Exception e) {
        addUnreadable(ArtifactType.CHANNEL_GROUP, "Channel group", groupId, e, result);
      }
    }
  }

  private void previewGlobalScripts(
      boolean globalScriptsChanged, String commit, PromotionResult result) {
    if (globalScriptsChanged) {
      result.addRecord(
          SyncRecord.success(
              ArtifactType.GLOBAL_SCRIPT, Action.PROMOTE, "global", "Global Scripts", commit));
    }
  }

  // ---------------------------------------------------------------------------
  // Reading from Git. A file that is missing or unreadable must never pass for a deletion.
  // ---------------------------------------------------------------------------

  private Path channelDir(String channelId) {
    return repoManager.getRepoPath().resolve("channels").resolve(channelId);
  }

  private Path libraryDir(String libraryId) {
    return repoManager.getRepoPath().resolve("code-templates").resolve(libraryId);
  }

  private Path groupFile(String groupId) {
    return repoManager.getRepoPath().resolve("channel-groups").resolve(groupId + ".xml");
  }

  /** Returns true if Git no longer has any file of the artefact, which means someone deleted it. */
  private static boolean isGone(Path artefactDir) throws IOException {
    if (!Files.isDirectory(artefactDir)) {
      return true;
    }
    try (Stream<Path> files = Files.walk(artefactDir)) {
      return files.noneMatch(Files::isRegularFile);
    }
  }

  private Channel readChannel(String channelId, PromotionResult result) throws IOException {
    Path channelXml = channelDir(channelId).resolve("channel.xml");
    if (!Files.isRegularFile(channelXml)) {
      throw new IOException("its folder in Git has no channel.xml");
    }
    Channel channel = serializer.deserializeChannel(channelXml);
    // The engine's serialiser returns this instead of an error. The engine can store it, and it
    // works once the server has what it needs.
    if (channel instanceof InvalidChannel) {
      Channel onTarget =
          ControllerFactory.getFactory().createChannelController().getChannelById(channelId);
      if (onTarget != null && !(onTarget instanceof InvalidChannel)) {
        throw new IOException(
            "channel.xml in Git is not valid on this server, which may lack an extension, and the"
                + " server already has a working copy of the channel");
      }
      result.addWarning(
          "Channel "
              + channelId
              + " ('"
              + channel.getName()
              + "') is not valid on this server, which may lack an extension. The import stores it"
              + " but does not deploy it. Check the server log.");
    }
    return channel;
  }

  /** Reads a library with all its templates, including any that hold only an ID. */
  private CodeTemplateLibrary readLibrary(String libraryId) throws IOException {
    Path libraryXml = libraryDir(libraryId).resolve("library.xml");
    if (!Files.isRegularFile(libraryXml)) {
      throw new IOException("its folder in Git has no library.xml");
    }
    CodeTemplateLibrary library =
        ObjectXMLSerializer.getInstance()
            .deserialize(
                Files.readString(libraryXml, StandardCharsets.UTF_8), CodeTemplateLibrary.class);
    if (!libraryId.equals(library.getId())) {
      throw new IOException("library.xml in Git has the ID of another library");
    }
    Set<String> missing = CodeTemplateContent.listedIds(library);
    // Older versions left the files of moved and deleted templates behind, so ignore the rest.
    List<CodeTemplate> templates = CodeTemplateContent.readTemplates(libraryDir(libraryId));
    templates.removeIf(template -> !missing.contains(template.getId()));
    library.setCodeTemplates(templates);
    missing.removeAll(CodeTemplateContent.listedIds(library));
    if (!missing.isEmpty()) {
      throw new IOException("Git has no file for its code template " + String.join(", ", missing));
    }
    return library;
  }

  private ChannelGroup readGroup(String groupId) throws IOException {
    ChannelGroup group =
        ObjectXMLSerializer.getInstance()
            .deserialize(
                Files.readString(groupFile(groupId), StandardCharsets.UTF_8), ChannelGroup.class);
    if (!groupId.equals(group.getId())) {
      throw new IOException("its file in Git has the ID of another group");
    }
    return group;
  }

  private static void addUnreadable(
      ArtifactType type, String label, String id, Exception e, PromotionResult result) {
    logger.error("Could not read {} {} from Git", label, LogSanitiser.clean(id), e);
    String reason = "could not be read from Git: " + e.getMessage();
    result.addRecord(SyncRecord.failure(type, Action.PROMOTE, id, id, reason));
    result.addError(label + " " + id + " " + reason);
  }

  // ---------------------------------------------------------------------------
  // Apply changes
  // ---------------------------------------------------------------------------

  private Set<String> applyChanges(
      ChangedArtifacts changed,
      PromotionRequest request,
      List<String> importedCommits,
      String targetCommit,
      PromotionResult result)
      throws Exception {

    Set<String> deployChannelIds = new HashSet<>();

    SyncGuard.runSuppressed(
        () -> {
          importChannels(
              changed.channelIds, request, importedCommits, targetCommit, result, deployChannelIds);
          importCodeTemplateLibraries(changed.libraryIds, request, targetCommit, result);
          importChannelGroups(changed.channelGroupIds, request, targetCommit, result);
          importGlobalScripts(changed.globalScriptsChanged, targetCommit, result);
          mergeConfigMap(targetCommit, result);
          return null;
        });

    result.setChannelsImported(deployChannelIds.size());
    return deployChannelIds;
  }

  private void importChannels(
      Set<String> channelIds,
      PromotionRequest request,
      List<String> importedCommits,
      String commit,
      PromotionResult result,
      Set<String> deployChannelIds) {

    ChannelController channelController = ControllerFactory.getFactory().createChannelController();
    ConfigurationController configController = ConfigurationController.getInstance();

    // Read everything first: remove no channel unless Git is readable throughout.
    Map<String, Channel> channels = new LinkedHashMap<>();
    List<String> removedIds = new ArrayList<>();
    boolean unreadable = false;
    for (String channelId : channelIds) {
      try {
        if (isGone(channelDir(channelId))) {
          removedIds.add(channelId);
        } else {
          channels.put(channelId, readChannel(channelId, result));
        }
      } catch (Exception e) {
        unreadable = true;
        addUnreadable(ArtifactType.CHANNEL, "Channel", channelId, e, result);
      }
    }

    for (String channelId : removedIds) {
      if (unreadable) {
        String reason = "Not removed, because another channel could not be read from Git";
        result.addRecord(
            SyncRecord.failure(ArtifactType.CHANNEL, Action.REMOVE, channelId, channelId, reason));
        result.addError("Channel " + channelId + ": " + reason);
      } else {
        removeChannel(channelController, channelId, request, importedCommits, commit, result);
      }
    }

    for (Map.Entry<String, Channel> entry : channels.entrySet()) {
      String channelId = entry.getKey();
      Channel channel = entry.getValue();
      try {
        boolean updated;
        // The engine's controller saves under this lock, so nobody can save an edit in between.
        synchronized (channelController) {
          if (!request.isOverwrite()
              && mayHoldEdits(
                  channelController.getChannelById(channelId), channel, importedCommits)) {
            refuse(Action.PROMOTE, channel, result);
            continue;
          }
          preserveTargetMetadata(channel, configController);
          // The engine's own check compares the last edit with the time a user opened the channel,
          // which an import does not have.
          updated =
              channelController.updateChannel(
                  channel, ServerEventContext.SYSTEM_USER_EVENT_CONTEXT, true, null);
        }
        if (updated) {
          result.addRecord(
              SyncRecord.success(
                  ArtifactType.CHANNEL, Action.PROMOTE, channelId, channel.getName(), commit));
          if (!(channel instanceof InvalidChannel)) {
            deployChannelIds.add(channelId);
          }
        } else {
          String reason = "the server did not accept it";
          result.addRecord(
              SyncRecord.failure(
                  ArtifactType.CHANNEL, Action.PROMOTE, channelId, channel.getName(), reason));
          result.addError("Channel " + channelId + ": " + reason);
        }
      } catch (Exception e) {
        logger.error("Failed to import channel {} during promotion", channelId, e);
        result.addRecord(
            SyncRecord.failure(
                ArtifactType.CHANNEL, Action.PROMOTE, channelId, channelId, e.getMessage()));
        result.addError("Channel " + channelId + ": " + e.getMessage());
      }
    }
  }

  /**
   * Returns true unless the target's channel is certainly free of local edits. That is so if there
   * is no channel, or if its content is the same as in the new version or in a commit that this
   * server has imported. Revision numbers and dates prove nothing: each server counts its own
   * revisions, and the engine can change a channel without changing its date.
   *
   * @param existing the target's channel, or null if it has none
   * @param incoming the version to import, or null if Git no longer has the channel
   */
  private boolean mayHoldEdits(Channel existing, Channel incoming, List<String> importedCommits)
      throws Exception {
    if (existing == null) {
      return false;
    }
    String held = comparableXml(existing);
    if (incoming != null && held.equals(comparableXml(incoming))) {
      return false;
    }
    for (String commit : importedCommits) {
      try {
        String xml = repoManager.readFile(commit, "channels/" + existing.getId() + "/channel.xml");
        if (xml != null
            && held.equals(
                comparableXml(ObjectXMLSerializer.getInstance().deserialize(xml, Channel.class)))) {
          return false;
        }
      } catch (IOException e) {
        logger.warn("Could not read commit {} to look for local edits: {}", commit, e.getMessage());
      }
    }
    return true;
  }

  /**
   * Returns the channel's XML without what differs between servers: the revision, the counter for
   * new connector IDs, which the engine only ever raises, and the metadata, which imports keep.
   */
  private static String comparableXml(Channel channel) throws Exception {
    DonkeyElement root = new DonkeyElement(ObjectXMLSerializer.getInstance().serialize(channel));
    for (String name : List.of("revision", "nextMetaDataId", "exportData")) {
      root.removeChildren(name);
    }
    // Drop the line breaks that surrounded them.
    for (Node node = root.getFirstChild(); node != null; ) {
      Node next = node.getNextSibling();
      if (node.getNodeType() == Node.TEXT_NODE && node.getTextContent().isBlank()) {
        root.removeChild(node);
      }
      node = next;
    }
    return root.toXml();
  }

  private static void refuse(Action action, Channel channel, PromotionResult result) {
    String reason =
        (action == Action.REMOVE ? "Not removed" : "Not imported")
            + ", because overwrite is false and this server's copy may have local edits. It matches"
            + " no version that this server has a record of importing. To replace or remove it"
            + " anyway, send overwrite as true";
    result.addRecord(
        SyncRecord.failure(
            ArtifactType.CHANNEL, action, channel.getId(), channel.getName(), reason));
    result.addError("Channel " + channel.getId() + " ('" + channel.getName() + "'): " + reason);
  }

  /**
   * Carries the target's existing channel metadata and tags onto the imported channel. The channel
   * XML in Git deliberately excludes exportData, so without this {@code updateChannel} would
   * replace the target's metadata with defaults — re-enabling deliberately disabled channels,
   * resetting pruning settings, and stripping the channel from every tag.
   */
  private void preserveTargetMetadata(Channel channel, ConfigurationController configController) {
    ChannelMetadata existing = configController.getChannelMetadata().get(channel.getId());
    if (existing != null) {
      channel.getExportData().setMetadata(existing);
    }
    List<ChannelTag> existingTags = new ArrayList<>();
    for (ChannelTag tag : configController.getChannelTags()) {
      if (tag.getChannelIds().contains(channel.getId())) {
        existingTags.add(tag);
      }
    }
    channel.getExportData().setChannelTags(existingTags);
  }

  private void removeChannel(
      ChannelController channelController,
      String channelId,
      PromotionRequest request,
      List<String> importedCommits,
      String commit,
      PromotionResult result) {
    // As for updates, nobody can save an edit between the check and the removal.
    synchronized (channelController) {
      removeChannelUnderLock(
          channelController, channelId, request, importedCommits, commit, result);
    }
  }

  private void removeChannelUnderLock(
      ChannelController channelController,
      String channelId,
      PromotionRequest request,
      List<String> importedCommits,
      String commit,
      PromotionResult result) {
    try {
      Channel existing = channelController.getChannelById(channelId);
      if (!request.isOverwrite() && mayHoldEdits(existing, null, importedCommits)) {
        refuse(Action.REMOVE, existing, result);
      } else if (existing != null
          && ControllerFactory.getFactory().createEngineController().isDeployed(channelId)) {
        // The engine only logs a warning and keeps the channel.
        result.addWarning(
            "Channel "
                + channelId
                + " ('"
                + existing.getName()
                + "') is deployed, so the import did not remove it. Undeploy it and delete it"
                + " yourself, because later imports do not try again.");
      } else if (existing != null) {
        channelController.removeChannel(existing, ServerEventContext.SYSTEM_USER_EVENT_CONTEXT);
        result.addRecord(
            SyncRecord.success(
                ArtifactType.CHANNEL, Action.REMOVE, channelId, existing.getName(), commit));
      }
    } catch (Exception e) {
      logger.error("Failed to remove channel {} during promotion", channelId, e);
      result.addRecord(
          SyncRecord.failure(
              ArtifactType.CHANNEL, Action.REMOVE, channelId, channelId, e.getMessage()));
      result.addError("Remove channel " + channelId + ": " + e.getMessage());
    }
  }

  private void importCodeTemplateLibraries(
      Set<String> libraryIds, PromotionRequest request, String commit, PromotionResult result) {
    if (libraryIds.isEmpty()) {
      return;
    }

    try {
      CodeTemplateController ctController =
          ControllerFactory.getFactory().createCodeTemplateController();
      Map<String, CodeTemplateLibrary> updatedLibraries = new LinkedHashMap<>();
      Set<String> removedLibraryIds = new HashSet<>();
      boolean unreadable = false;
      for (String libraryId : libraryIds) {
        try {
          if (isGone(libraryDir(libraryId))) {
            removedLibraryIds.add(libraryId);
          } else {
            updatedLibraries.put(libraryId, readLibrary(libraryId));
          }
        } catch (Exception e) {
          unreadable = true;
          addUnreadable(
              ArtifactType.CODE_TEMPLATE_LIBRARY, "Code template library", libraryId, e, result);
        }
      }
      if (unreadable) {
        // A template missing from one library may have moved to the one that cannot be read.
        result.addError(
            "Code templates: imported and removed none, because Git could not be read in full");
        return;
      }

      List<CodeTemplate> updatedTemplates = new ArrayList<>();
      Map<String, Set<String>> gitTemplateIdsByLibrary = new LinkedHashMap<>();
      for (Map.Entry<String, CodeTemplateLibrary> entry : updatedLibraries.entrySet()) {
        CodeTemplateLibrary library = entry.getValue();
        // These include templates without content, so the target keeps its copy of them.
        gitTemplateIdsByLibrary.put(entry.getKey(), CodeTemplateContent.listedIds(library));
        List<CodeTemplate> listed = new ArrayList<>();
        for (CodeTemplate template : library.getCodeTemplates()) {
          if (CodeTemplateContent.hasContent(template)) {
            updatedTemplates.add(template);
            listed.add(template);
          } else {
            // The engine would store it as it is, which removes the code and then stops the build
            // of every script that uses the library.
            warnNoContent(entry.getKey(), template, result);
            if (ctController.getCodeTemplateById(template.getId()) != null) {
              listed.add(template);
            }
          }
        }
        library.setCodeTemplates(listed);
      }

      // The engine treats the library list as the COMPLETE set and deletes any library not in
      // it, so the changed libraries must be merged with the unchanged existing ones. Template
      // content is only persisted from the updatedCodeTemplates parameter; the bodies set on
      // the library objects are replaced with ID stubs by the engine.
      List<CodeTemplateLibrary> existing = new ArrayList<>();
      for (CodeTemplateLibrary summary : ctController.getLibraries(null, false)) {
        // getLibraries leaves out templates that the engine cannot read. Saving that list would
        // drop them from their library.
        CodeTemplateLibrary stored = ctController.getLibraryById(summary.getId());
        existing.add(stored != null ? stored : summary);
      }
      Set<String> removedTemplateIds =
          computeRemovedTemplateIds(existing, removedLibraryIds, gitTemplateIdsByLibrary);
      List<CodeTemplateLibrary> completeLibraries =
          mergeLibraries(existing, new ArrayList<>(updatedLibraries.values()), removedLibraryIds);
      takeMovedTemplates(completeLibraries, gitTemplateIdsByLibrary);

      CodeTemplateLibrarySaveResult saved =
          ctController.updateLibrariesAndTemplates(
              completeLibraries,
              removedLibraryIds,
              updatedTemplates,
              removedTemplateIds,
              ServerEventContext.SYSTEM_USER_EVENT_CONTEXT,
              request.isOverwrite());
      recordLibraryResults(
          updatedLibraries, removedLibraryIds, gitTemplateIdsByLibrary, saved, commit, result);
    } catch (Exception e) {
      logger.error("Failed to import code template libraries during promotion", e);
      result.addError("Code templates: " + e.getMessage());
    }
  }

  /**
   * Takes each template that a changed library holds in Git out of the unchanged libraries on the
   * target. The engine refuses a template that is in two libraries, which happens if Git has only
   * one side of a move.
   */
  private static void takeMovedTemplates(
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

  /** Records what the engine did. It reports a refusal in its result, not as an exception. */
  private static void recordLibraryResults(
      Map<String, CodeTemplateLibrary> updated,
      Set<String> removedLibraryIds,
      Map<String, Set<String>> gitTemplateIdsByLibrary,
      CodeTemplateLibrarySaveResult saved,
      String commit,
      PromotionResult result) {
    String refusal = null;
    if (saved.isOverrideNeeded()) {
      refusal = REVISION_DIFFERS;
    } else if (!saved.isLibrariesSuccess()) {
      refusal = "the engine refused the libraries: " + reason(saved.getLibrariesCause());
    }
    if (refusal != null) {
      result.addError("Code templates: imported none, because " + refusal);
    }

    Set<String> failed = new HashSet<>();
    for (Map.Entry<String, CodeTemplateUpdateResult> entry :
        saved.getCodeTemplateResults().entrySet()) {
      if (!entry.getValue().isSuccess()) {
        failed.add(entry.getKey());
        result.addError(
            "Code template " + entry.getKey() + ": " + reason(entry.getValue().getCause()));
      }
    }

    for (Map.Entry<String, CodeTemplateLibrary> entry : updated.entrySet()) {
      String failure = refusal;
      if (failure == null
          && !Collections.disjoint(failed, gitTemplateIdsByLibrary.get(entry.getKey()))) {
        failure = "A code template in the library was not imported";
      }
      result.addRecord(
          libraryRecord(
              Action.PROMOTE, entry.getKey(), entry.getValue().getName(), commit, failure));
    }
    for (String libraryId : removedLibraryIds) {
      result.addRecord(libraryRecord(Action.REMOVE, libraryId, libraryId, commit, refusal));
    }
  }

  private static SyncRecord libraryRecord(
      Action action, String id, String name, String commit, String failure) {
    return failure == null
        ? SyncRecord.success(ArtifactType.CODE_TEMPLATE_LIBRARY, action, id, name, commit)
        : SyncRecord.failure(ArtifactType.CODE_TEMPLATE_LIBRARY, action, id, name, failure);
  }

  private static String reason(Throwable cause) {
    return cause != null && cause.getMessage() != null
        ? cause.getMessage()
        : "no reason given, see the server log";
  }

  /**
   * Merges the libraries changed in Git with the unchanged existing libraries into the complete set
   * the engine expects. Removed libraries are excluded; updated ones replace their existing
   * counterparts. Package-private for testability.
   */
  static List<CodeTemplateLibrary> mergeLibraries(
      List<CodeTemplateLibrary> existing,
      List<CodeTemplateLibrary> updated,
      Set<String> removedIds) {
    Map<String, CodeTemplateLibrary> byId = new LinkedHashMap<>();
    for (CodeTemplateLibrary library : existing) {
      if (!removedIds.contains(library.getId())) {
        byId.put(library.getId(), library);
      }
    }
    for (CodeTemplateLibrary library : updated) {
      byId.put(library.getId(), library);
    }
    return new ArrayList<>(byId.values());
  }

  /**
   * Computes the IDs of code templates that must be removed on the target: every template of a
   * removed library, plus templates of an updated library that no longer have a file in Git. Keeps
   * a template that another updated library has in Git, because it moved there. Package-private for
   * testability.
   *
   * @param existing the target's current libraries with template ID stubs
   * @param removedLibraryIds libraries whose directory is gone from Git
   * @param gitTemplateIdsByLibrary per updated library, the template IDs present in Git
   */
  static Set<String> computeRemovedTemplateIds(
      List<CodeTemplateLibrary> existing,
      Set<String> removedLibraryIds,
      Map<String, Set<String>> gitTemplateIdsByLibrary) {
    Set<String> removed = new HashSet<>();
    for (CodeTemplateLibrary library : existing) {
      List<CodeTemplate> templates = library.getCodeTemplates();
      if (templates == null) {
        continue;
      }
      if (removedLibraryIds.contains(library.getId())) {
        for (CodeTemplate template : templates) {
          removed.add(template.getId());
        }
      } else {
        Set<String> gitIds = gitTemplateIdsByLibrary.get(library.getId());
        if (gitIds != null) {
          for (CodeTemplate template : templates) {
            if (!gitIds.contains(template.getId())) {
              removed.add(template.getId());
            }
          }
        }
      }
    }
    gitTemplateIdsByLibrary.values().forEach(removed::removeAll);
    return removed;
  }

  private void importChannelGroups(
      Set<String> groupIds, PromotionRequest request, String commit, PromotionResult result) {
    if (groupIds.isEmpty()) {
      return;
    }

    try {
      Set<ChannelGroup> updatedGroups = new LinkedHashSet<>();
      Set<String> removedGroupIds = new HashSet<>();
      boolean unreadable = false;

      for (String groupId : groupIds) {
        try {
          if (Files.exists(groupFile(groupId))) {
            updatedGroups.add(readGroup(groupId));
          } else {
            removedGroupIds.add(groupId);
          }
        } catch (Exception e) {
          unreadable = true;
          addUnreadable(ArtifactType.CHANNEL_GROUP, "Channel group", groupId, e, result);
        }
      }
      if (unreadable) {
        result.addError(
            "Channel groups: imported and removed none, because Git could not be read in full");
        return;
      }

      // The engine treats the passed set as the COMPLETE set of groups and deletes any group
      // not in it, so the changed groups must be merged with the unchanged existing ones.
      ChannelController channelController =
          ControllerFactory.getFactory().createChannelController();
      Set<ChannelGroup> completeGroups =
          mergeGroups(channelController.getChannelGroups(null), updatedGroups, removedGroupIds);
      boolean accepted =
          channelController.updateChannelGroups(
              completeGroups, removedGroupIds, request.isOverwrite());
      String refusal = REVISION_DIFFERS;
      if (!accepted) {
        result.addError("Channel groups: imported none, because " + refusal);
      }
      for (ChannelGroup group : updatedGroups) {
        result.addRecord(
            groupRecord(
                Action.PROMOTE, group.getId(), group.getName(), commit, accepted ? null : refusal));
      }
      for (String groupId : removedGroupIds) {
        result.addRecord(
            groupRecord(Action.REMOVE, groupId, groupId, commit, accepted ? null : refusal));
      }
    } catch (Exception e) {
      logger.error("Failed to import channel groups during promotion", e);
      result.addError("Channel groups: " + e.getMessage());
    }
  }

  private static SyncRecord groupRecord(
      Action action, String id, String name, String commit, String failure) {
    return failure == null
        ? SyncRecord.success(ArtifactType.CHANNEL_GROUP, action, id, name, commit)
        : SyncRecord.failure(ArtifactType.CHANNEL_GROUP, action, id, name, failure);
  }

  /**
   * Merges the groups changed in Git with the unchanged existing groups into the complete set the
   * engine expects. Removed groups are excluded; updated ones replace their existing counterparts.
   * Package-private for testability.
   */
  static Set<ChannelGroup> mergeGroups(
      List<ChannelGroup> existing, Set<ChannelGroup> updated, Set<String> removedIds) {
    Map<String, ChannelGroup> byId = new LinkedHashMap<>();
    for (ChannelGroup group : existing) {
      if (!removedIds.contains(group.getId())) {
        byId.put(group.getId(), group);
      }
    }
    for (ChannelGroup group : updated) {
      byId.put(group.getId(), group);
    }
    return new LinkedHashSet<>(byId.values());
  }

  private void importGlobalScripts(
      boolean globalScriptsChanged, String commit, PromotionResult result) {
    if (!globalScriptsChanged) {
      return;
    }

    try {
      Path scriptsDir = repoManager.getRepoPath().resolve("global-scripts");
      Map<String, String> newScripts = new LinkedHashMap<>();
      String[] keys = {"Deploy", "Undeploy", "Preprocessor", "Postprocessor"};
      for (String key : keys) {
        Path scriptFile = scriptsDir.resolve(key.toLowerCase() + ".js");
        // A script file deleted in Git blanks the corresponding script on the target — the
        // engine's setGlobalScripts puts per key, so omitting the key would silently keep the
        // old content. This mirrors the export side, which only writes non-blank scripts.
        newScripts.put(
            key,
            Files.exists(scriptFile) ? Files.readString(scriptFile, StandardCharsets.UTF_8) : "");
      }
      ScriptController scriptController = ControllerFactory.getFactory().createScriptController();
      scriptController.setGlobalScripts(newScripts);
      result.addRecord(
          SyncRecord.success(
              ArtifactType.GLOBAL_SCRIPT, Action.PROMOTE, "global", "Global Scripts", commit));
    } catch (Exception e) {
      logger.error("Failed to import global scripts during promotion", e);
      result.addError("Global scripts: " + e.getMessage());
    }
  }

  private void mergeConfigMap(String commit, PromotionResult result) {
    try {
      Path configMapTemplate =
          repoManager.getRepoPath().resolve("config-map").resolve("config-map-template.json");
      if (!Files.exists(configMapTemplate)) {
        return;
      }
      Map<String, String> templateEntries = parseConfigMapTemplate(configMapTemplate);
      if (templateEntries.isEmpty()) {
        return;
      }

      ConfigurationController configController = ConfigurationController.getInstance();
      Map<String, ConfigurationProperty> existing = configController.getConfigurationProperties();
      Map<String, ConfigurationProperty> merged = new LinkedHashMap<>(existing);
      int added = 0;
      for (Map.Entry<String, String> entry : templateEntries.entrySet()) {
        if (!merged.containsKey(entry.getKey())) {
          merged.put(entry.getKey(), new ConfigurationProperty("", entry.getValue()));
          added++;
        }
      }
      if (added > 0) {
        configController.setConfigurationProperties(merged, true);
        result.addRecord(
            SyncRecord.success(
                ArtifactType.CONFIG_MAP,
                Action.PROMOTE,
                "config-map",
                "Configuration Map (+" + added + " keys)",
                commit));
        result.addWarning(
            added
                + " new configuration map keys added with empty values"
                + " - set them in Settings > Configuration Map.");
      }
    } catch (Exception e) {
      logger.error("Failed to merge config map template during promotion", e);
      result.addError("Configuration map: " + e.getMessage());
    }
  }

  // ---------------------------------------------------------------------------
  // Deploy
  // ---------------------------------------------------------------------------

  private void deployChannels(Set<String> deployChannelIds, PromotionResult result) {
    try {
      EngineController engineController = ControllerFactory.getFactory().createEngineController();
      engineController.deployChannels(
          deployChannelIds, ServerEventContext.SYSTEM_USER_EVENT_CONTEXT, null, null);
      result.setChannelsDeployed(deployChannelIds.size());
      logger.info("Deployed {} channels after promotion", deployChannelIds.size());
    } catch (Exception e) {
      logger.error("Failed to deploy channels after promotion", e);
      result.addError("Deploy failed: " + e.getMessage());
    }
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  /**
   * Parses the config-map template into an ordered map of key to comment. The template carries keys
   * and comments only — values are deliberately never committed to Git.
   */
  Map<String, String> parseConfigMapTemplate(Path templatePath) throws IOException {
    String content = Files.readString(templatePath, StandardCharsets.UTF_8);
    JsonNode root = new ObjectMapper().readTree(content);
    if (root == null || !root.isObject()) {
      return Collections.emptyMap();
    }
    Map<String, String> entries = new LinkedHashMap<>();
    root.fields()
        .forEachRemaining(
            field -> {
              JsonNode comment =
                  field.getValue().isObject() ? field.getValue().get("comment") : null;
              entries.put(
                  field.getKey(), comment != null && comment.isTextual() ? comment.asText() : "");
            });
    return entries;
  }

  // ---------------------------------------------------------------------------
  // Inner record for change detection results
  // ---------------------------------------------------------------------------

  static class ChangedArtifacts {
    final Set<String> channelIds;
    final Set<String> libraryIds;
    final Set<String> channelGroupIds;
    boolean globalScriptsChanged;

    ChangedArtifacts(
        Set<String> channelIds,
        Set<String> libraryIds,
        Set<String> channelGroupIds,
        boolean globalScriptsChanged) {
      this.channelIds = channelIds;
      this.libraryIds = libraryIds;
      this.channelGroupIds = channelGroupIds;
      this.globalScriptsChanged = globalScriptsChanged;
    }

    void addAll(ChangedArtifacts other) {
      channelIds.addAll(other.channelIds);
      libraryIds.addAll(other.libraryIds);
      channelGroupIds.addAll(other.channelGroupIds);
      globalScriptsChanged |= other.globalScriptsChanged;
    }

    boolean isEmpty() {
      return channelIds.isEmpty()
          && libraryIds.isEmpty()
          && channelGroupIds.isEmpty()
          && !globalScriptsChanged;
    }
  }
}
