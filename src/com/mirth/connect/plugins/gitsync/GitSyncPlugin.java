/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static com.mirth.connect.client.core.api.servlets.ExtensionServletInterface.OPERATION_PLUGIN_PROPERTIES_GET;
import static com.mirth.connect.client.core.api.servlets.ExtensionServletInterface.OPERATION_PLUGIN_PROPERTIES_SET;
import static com.mirth.connect.plugins.gitsync.GitSyncServletInterface.PERMISSION_MANAGE;
import static com.mirth.connect.plugins.gitsync.GitSyncServletInterface.PERMISSION_PROMOTE;
import static com.mirth.connect.plugins.gitsync.GitSyncServletInterface.PERMISSION_VIEW;
import static com.mirth.connect.plugins.gitsync.GitSyncServletInterface.PLUGIN_POINT;

import com.mirth.connect.client.core.TaskConstants;
import com.mirth.connect.client.core.api.util.OperationUtil;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.ChannelGroup;
import com.mirth.connect.model.ExtensionPermission;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.plugins.ChannelPlugin;
import com.mirth.connect.plugins.CodeTemplateServerPlugin;
import com.mirth.connect.plugins.ServicePlugin;
import com.mirth.connect.plugins.gitsync.model.GitSyncStatus;
import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.plugins.gitsync.model.PendingChangeList;
import com.mirth.connect.plugins.gitsync.model.PromotionRequest;
import com.mirth.connect.plugins.gitsync.model.PromotionResult;
import com.mirth.connect.plugins.gitsync.model.SyncRecord;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.Action;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.ArtifactType;
import com.mirth.connect.plugins.gitsync.model.UnpushedBranch;
import com.mirth.connect.server.controllers.ChannelController;
import com.mirth.connect.server.controllers.CodeTemplateController;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.util.ConfigurationProperty;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Main plugin class implementing ServicePlugin (lifecycle/configuration), ChannelPlugin
 * (save/remove/deploy hooks), and CodeTemplateServerPlugin (code template save/remove hooks).
 *
 * <p>Direction A (OIE-to-Git): On save, serialises configs and commits to Git. Direction B
 * (Git-to-OIE): Planned for Phase 3 via the promotion REST endpoint.
 */
public class GitSyncPlugin implements ServicePlugin, ChannelPlugin, CodeTemplateServerPlugin {

  private static final Logger logger = LogManager.getLogger(GitSyncPlugin.class);
  private static final int MAX_LOG_SIZE = 500;

  private static final String UNREADABLE_CREDENTIAL =
      "This server cannot read the stored Git credential, so the plugin did not contact the remote."
          + " Enter the credential again in Settings > Git Sync and save";

  private static final int MAX_REMOTE_TIMEOUT_SECONDS = 3600;

  /** How long a server that shuts down waits for a Git operation. */
  private static final long STOP_WAIT_SECONDS = 5;

  private static GitSyncPlugin instance;

  // These fields are written by init()/update() and read by save/remove hooks and Jetty request
  // threads, so they are volatile for cross-thread visibility.
  private volatile boolean enabled = false;
  private volatile String environmentName = GitSyncProperties.DEFAULT_ENVIRONMENT;
  private volatile NodeRole nodeRole = NodeRole.BOTH;
  private volatile boolean syncChannels = true;
  private volatile boolean syncCodeTemplates = true;
  private volatile boolean syncGlobalScripts = true;
  private volatile boolean syncChannelGroups = true;

  private volatile GitRepoManager repoManager;
  private volatile ArtifactSerializer serializer;
  private volatile PendingChangeTracker pendingTracker;
  private volatile SyncEventLogger eventLogger;
  private volatile GitSyncStatus status;
  private final LinkedList<SyncRecord> syncLog = new LinkedList<>();

  private volatile Set<String> ignoredChannelIds = Collections.emptySet();

  private volatile Properties currentProperties;
  private volatile Thread cloning;

  /** Guards against two threads that open the repository, or replace its manager, at once. */
  private final Object opening = new Object();

  public GitSyncPlugin() {
    instance = this;
  }

  public static GitSyncPlugin getInstance() {
    return instance;
  }

  /** Returns true if an API key is stored for the promotion endpoint, readable or not. */
  public boolean isApiKeyConfigured() {
    return currentProperties != null
        && !currentProperties.getProperty(GitSyncProperties.API_KEY, "").isEmpty();
  }

  /**
   * Returns the decrypted API key for the promotion endpoint, an empty string if there is none, or
   * null if this server cannot read it. Called by {@link GitSyncServlet} to validate the
   * X-GitSync-API-Key header, after {@link #isApiKeyConfigured()} has told those two cases apart.
   */
  public String getApiKey() {
    if (currentProperties == null) {
      return "";
    }
    String stored = currentProperties.getProperty(GitSyncProperties.API_KEY, "");
    if (stored.isEmpty()) {
      return "";
    }
    return CredentialStore.decrypt(stored);
  }

  // -----------------------------------------------------------------------
  // ServerPlugin
  // -----------------------------------------------------------------------

  @Override
  public String getPluginPointName() {
    return PLUGIN_POINT;
  }

  // -----------------------------------------------------------------------
  // ServicePlugin
  // -----------------------------------------------------------------------

  @Override
  public void init(Properties properties) {
    currentProperties = SettingsStore.protectAtStart(properties);
    status = new GitSyncStatus();
    eventLogger = new SyncEventLogger();

    registerXStreamAliases();
    applyProperties(currentProperties);
    logger.info("Git Sync plugin initialised (enabled={})", enabled);
  }

  /**
   * Registers XStream aliases for all model DTOs so the REST API serialises them with short element
   * names (e.g. {@code <promotionRequest>}) instead of fully-qualified class names.
   */
  private void registerXStreamAliases() {
    try {
      ObjectXMLSerializer.getInstance()
          .processAnnotations(
              new Class<?>[] {
                GitSyncStatus.class,
                PendingChange.class,
                PendingChangeList.class,
                PromotionRequest.class,
                PromotionResult.class,
                SyncRecord.class,
                UnpushedBranch.class,
              });
    } catch (Exception e) {
      logger.warn("Failed to register XStream aliases — XML may use fully-qualified names", e);
    }
  }

  @Override
  public void start() {
    if (!enabled) {
      logger.info("Git Sync plugin is disabled");
      return;
    }

    GitRepoManager manager = repoManager;
    if (remoteUrl() == null || manager.hasClone()) {
      open(manager);
      return;
    }
    // The engine deploys its channels only after this method returns, so a slow Git host must not
    // hold it up.
    cloning = new Thread(() -> open(manager), "Git Sync first clone");
    cloning.setDaemon(true);
    cloning.start();
    logger.info("Git Sync plugin is cloning the repository in the background");
  }

  /** Waits for a first clone that {@link #start()} left running. */
  void awaitClone() {
    try {
      if (cloning != null) {
        cloning.join();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Opens the repository if that failed before, so that an operation can go on once the cause is
   * gone. Waits for the Git host, so neither the start of the engine nor a save hook may call it.
   */
  void openRepository() {
    awaitClone();
    synchronized (opening) {
      GitRepoManager manager = repoManager;
      if (!enabled || manager == null) {
        throw new IllegalStateException("Git Sync is not enabled");
      }
      if (!manager.isInitialised()) {
        open(manager);
      }
      if (!manager.isInitialised()) {
        throw new IllegalStateException(
            "The Git repository is not initialised: "
                + status.getLastError()
                + ". Check the server log, the remote URL and the credential, then try again");
      }
    }
  }

  private void open(GitRepoManager manager) {
    try {
      manager.init(remoteUrl());
      status.setRepoInitialised(true);
      loadIgnoreFile();
      logger.info("Git Sync plugin started");
    } catch (Exception e) {
      logger.error("Failed to start Git Sync plugin", e);
      status.setRepoInitialised(false);
      status.recordFailure(e.getMessage());
    }
  }

  /** Returns the remote URL, or null if there is none. */
  private String remoteUrl() {
    String url = currentProperties.getProperty(GitSyncProperties.REMOTE_URL, "");
    return url.isBlank() ? null : url;
  }

  @Override
  public void stop() {
    if (repoManager != null && !repoManager.shutDown(STOP_WAIT_SECONDS)) {
      logger.warn("A Git operation is still running, so the plugin stopped without waiting for it");
    }
    logger.info("Git Sync plugin stopped");
  }

  /**
   * Takes a settings save. The engine calls this after it has stored what it received, and does not
   * say whether that replaced all the settings or was merged into them. So a setting that the save
   * leaves out always keeps its value, and a setting that is present but empty is cleared.
   *
   * @throws IllegalStateException if a secret in the save cannot be encrypted or the settings
   *     cannot be stored. The plugin then keeps its earlier settings.
   */
  @Override
  public void update(Properties properties) {
    boolean couldPush = currentProperties != null && GitSyncProperties.pushes(currentProperties);

    // An import that is still running must not put the old settings back, in memory or stored.
    // Store before anything that can wait for Git, because the engine may have stored a secret in
    // clear.
    synchronized (importState) {
      currentProperties = SettingsStore.save(currentProperties, properties);
    }
    awaitClone();
    synchronized (opening) {
      if (repoManager != null) {
        repoManager.close();
      }
      applyProperties(currentProperties);
      if (enabled) {
        open(repoManager);
      }
    }
    if (enabled && !couldPush && GitSyncProperties.pushes(currentProperties)) {
      String warning = getStatus().unpushedWarning();
      if (!warning.isEmpty()) {
        logger.warn(LogSanitiser.clean(warning));
      }
    }

    logger.info("Git Sync plugin configuration updated (enabled={})", enabled);
  }

  /** Encrypts and stores the Git password or token. Does not contact the remote. */
  public void setCredential(String credential) {
    storeSecret(GitSyncProperties.CREDENTIAL_PASSWORD, SettingsStore.encryptNew(credential));
  }

  public void clearCredential() {
    storeSecret(GitSyncProperties.CREDENTIAL_PASSWORD, "");
  }

  /** Encrypts and stores the key that the promotion endpoints ask for. */
  public void setApiKey(String apiKey) {
    storeSecret(GitSyncProperties.API_KEY, SettingsStore.encryptNew(apiKey));
  }

  public void clearApiKey() {
    storeSecret(GitSyncProperties.API_KEY, "");
  }

  private void storeSecret(String key, String encrypted) {
    synchronized (importState) {
      currentProperties = SettingsStore.save(currentProperties, key, encrypted);
    }
    applyCredential(currentProperties);
    logger.info("Changed the stored value of {}", key);
  }

  @Override
  public Properties getDefaultProperties() {
    return SettingsStore.defaults();
  }

  @Override
  public ExtensionPermission[] getExtensionPermissions() {
    ExtensionPermission viewPermission =
        new ExtensionPermission(
            PLUGIN_POINT,
            PERMISSION_VIEW,
            "View Git Sync status and logs.",
            OperationUtil.getOperationNamesForPermission(
                PERMISSION_VIEW, GitSyncServletInterface.class, OPERATION_PLUGIN_PROPERTIES_GET),
            new String[] {TaskConstants.SETTINGS_REFRESH});

    ExtensionPermission managePermission =
        new ExtensionPermission(
            PLUGIN_POINT,
            PERMISSION_MANAGE,
            "Manage Git Sync settings and trigger syncs.",
            OperationUtil.getOperationNamesForPermission(
                PERMISSION_MANAGE, GitSyncServletInterface.class, OPERATION_PLUGIN_PROPERTIES_SET),
            new String[] {TaskConstants.SETTINGS_SAVE});

    ExtensionPermission promotePermission =
        new ExtensionPermission(
            PLUGIN_POINT,
            PERMISSION_PROMOTE,
            "Import from Git into this server, and preview an import.",
            OperationUtil.getOperationNamesForPermission(
                PERMISSION_PROMOTE, GitSyncServletInterface.class),
            new String[0]);

    return new ExtensionPermission[] {viewPermission, managePermission, promotePermission};
  }

  // -----------------------------------------------------------------------
  // ChannelPlugin
  // -----------------------------------------------------------------------

  @Override
  public void save(Channel channel, ServerEventContext context) {
    if (!enabled || !syncChannels || SyncGuard.isSuppressed() || !isContributor()) {
      return;
    }
    if (isIgnored(channel.getId())) {
      return;
    }

    String username = EngineUsers.username(context);
    try {
      // Serialise into the user's pending directory (not the main working tree) and record in
      // the user's manifest (also removes from other users' manifests). The file write runs
      // inside the tracker lock so a concurrent reconciliation cannot delete it mid-flight.
      PendingChange change =
          new PendingChange(
              PendingChange.Type.CHANNEL,
              channel.getId(),
              channel.getName(),
              PendingChange.Action.MODIFY,
              channel.getRevision());
      pendingTracker.recordModify(
          username, change, userDir -> new ArtifactSerializer(userDir).serializeChannel(channel));

      logger.info(
          "Pending change recorded: channel '{}' modified by {}", channel.getName(), username);
    } catch (Exception e) {
      logger.error(
          "Failed to track pending change for channel '{}' ({}), but save succeeded in database.",
          channel.getName(),
          channel.getId(),
          e);
      recordFailure(ArtifactType.CHANNEL, Action.SAVE, channel.getId(), channel.getName(), e);
    }
  }

  @Override
  public void remove(Channel channel, ServerEventContext context) {
    if (!enabled || !syncChannels || SyncGuard.isSuppressed() || !isContributor()) {
      return;
    }

    String username = EngineUsers.username(context);
    try {
      // Always record the DELETE. Checking the base-branch working tree here would miss channels
      // committed to a not-yet-merged feature branch (or merged while the local tree is stale),
      // and Git would resurrect them on the next merge. A DELETE for a never-committed channel is
      // a harmless no-op at commit time.
      pendingTracker.recordDelete(
          username, PendingChange.Type.CHANNEL, channel.getId(), channel.getName(), true);

      logger.info("Pending delete recorded: channel '{}' by {}", channel.getName(), username);
    } catch (Exception e) {
      logger.error(
          "Failed to track pending delete for channel '{}' ({})",
          channel.getName(),
          channel.getId(),
          e);
      recordFailure(ArtifactType.CHANNEL, Action.REMOVE, channel.getId(), channel.getName(), e);
    }
  }

  @Override
  public void deploy(Channel channel, ServerEventContext context) {}

  @Override
  public void deploy(ServerEventContext context) {}

  @Override
  public void undeploy(String channelId, ServerEventContext context) {}

  @Override
  public void undeploy(ServerEventContext context) {}

  // -----------------------------------------------------------------------
  // CodeTemplateServerPlugin
  // -----------------------------------------------------------------------

  @Override
  public void save(CodeTemplateLibrary library, ServerEventContext context) {
    if (!enabled || !syncCodeTemplates || SyncGuard.isSuppressed() || !isContributor()) {
      return;
    }

    recordLibrary(library, null, EngineUsers.username(context));
  }

  /**
   * Records a library as a pending change, with the templates as the engine holds them. The object
   * that the hook receives lists only template IDs. If the templates cannot be loaded, the earlier
   * pending copy stays as it is.
   *
   * @param saved the template whose save calls this, or null
   */
  private void recordLibrary(CodeTemplateLibrary library, CodeTemplate saved, String username) {
    try {
      // Load before taking the tracker lock, so the engine is never called while holding it.
      CodeTemplateLibrary loaded = CodeTemplateContent.load(library, saved);
      PendingChange change =
          new PendingChange(
              PendingChange.Type.CODE_TEMPLATE_LIBRARY,
              library.getId(),
              library.getName(),
              PendingChange.Action.MODIFY,
              library.getRevision());
      pendingTracker.recordModify(
          username,
          change,
          userDir -> new ArtifactSerializer(userDir).serializePendingLibrary(loaded));

      logger.info(
          "Pending change recorded: code template library '{}' modified by {}",
          library.getName(),
          username);
    } catch (Exception e) {
      logger.error(
          "Failed to track pending change for code template library '{}' ({})",
          library.getName(),
          library.getId(),
          e);
      recordFailure(
          ArtifactType.CODE_TEMPLATE_LIBRARY, Action.SAVE, library.getId(), library.getName(), e);
    }
  }

  @Override
  public void remove(CodeTemplateLibrary library, ServerEventContext context) {
    if (!enabled || !syncCodeTemplates || SyncGuard.isSuppressed() || !isContributor()) {
      return;
    }

    String username = EngineUsers.username(context);
    try {
      // Always record the DELETE — see the channel remove hook for the rationale.
      pendingTracker.recordDelete(
          username,
          PendingChange.Type.CODE_TEMPLATE_LIBRARY,
          library.getId(),
          library.getName(),
          true);

      logger.info(
          "Pending delete recorded: code template library '{}' by {}", library.getName(), username);
    } catch (Exception e) {
      logger.error(
          "Failed to track pending delete for code template library '{}' ({})",
          library.getName(),
          library.getId(),
          e);
      recordFailure(
          ArtifactType.CODE_TEMPLATE_LIBRARY, Action.REMOVE, library.getId(), library.getName(), e);
    }
  }

  @Override
  public void save(CodeTemplate codeTemplate, ServerEventContext context) {
    if (!enabled || !syncCodeTemplates || SyncGuard.isSuppressed() || !isContributor()) {
      return;
    }

    // Git holds a template as part of its library. The engine saves templates after their library,
    // and does not call the library hook at all if only the code changed.
    String username = EngineUsers.username(context);
    try {
      CodeTemplateController controller =
          ControllerFactory.getFactory().createCodeTemplateController();
      for (CodeTemplateLibrary summary : controller.getLibraries(null, false)) {
        // getLibraries leaves out templates that the engine has yet to save or could not read.
        CodeTemplateLibrary library = controller.getLibraryById(summary.getId());
        if (library != null
            && CodeTemplateContent.listedIds(library).contains(codeTemplate.getId())) {
          recordLibrary(library, codeTemplate, username);
        }
      }
    } catch (Exception e) {
      logger.error(
          "Failed to track pending change for code template '{}' ({})",
          codeTemplate.getName(),
          codeTemplate.getId(),
          e);
      recordFailure(
          ArtifactType.CODE_TEMPLATE_LIBRARY,
          Action.SAVE,
          codeTemplate.getId(),
          codeTemplate.getName(),
          e);
    }
  }

  @Override
  public void remove(CodeTemplate codeTemplate, ServerEventContext context) {
    // Individual code template removal is handled by the library save hook
    // when the library is re-saved without this template.
  }

  // -----------------------------------------------------------------------
  // REST API support (called from GitSyncServlet)
  // -----------------------------------------------------------------------

  public GitSyncStatus getStatus() {
    status.setEnabled(enabled);
    status.setEnvironmentName(environmentName);
    status.setNodeRole(nodeRole.name());
    Thread firstClone = cloning;
    GitRepoManager manager = repoManager;
    try {
      // While a clone runs, the status leaves out the branches.
      status.setCloning(
          firstClone != null && firstClone.isAlive()
              || manager != null && !manager.runUnlessCloning(() -> describeRepository(manager)));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }

    // Total pending changes across all users
    if (pendingTracker != null) {
      try {
        status.setPendingChangeCount(pendingTracker.countPending());
      } catch (Exception e) {
        logger.debug("Failed to count pending changes", e);
      }
    }

    synchronized (syncLog) {
      status.setRecentRecords(new ArrayList<>(syncLog));
    }
    return status;
  }

  /** Puts the state of the repository in the status. Runs under the repository lock. */
  private void describeRepository(GitRepoManager manager) {
    if (!manager.isInitialised()) {
      status.setUnpushedBranches(new ArrayList<>());
      return;
    }
    status.setRepoInitialised(true);
    try {
      status.setBranch(manager.getCurrentBranch());
    } catch (Exception e) {
      logger.debug("Could not get current branch", e);
    }
    try {
      status.setUnpushedBranches(manager.getUnpushedBranches());
    } catch (Exception e) {
      logger.warn("Could not look for commits that were never pushed", e);
    }
  }

  public GitSyncStatus triggerFullSync() throws Exception {
    openRepository();

    List<SyncRecord> syncRecords = new ArrayList<>();
    int[] totalCount = {0};
    String fullSyncBranch = "gitsync/fullsync/" + LocalDate.now().toString();

    // The callback runs while the target branch is checked out, just before staging.
    // It writes all artefacts directly to the main working tree on the target branch.
    GitRepoManager.FileOperationCallback fileOps =
        (Path workingTreeRoot) -> {
          ArtifactSerializer wtSerializer = new ArtifactSerializer(workingTreeRoot);

          clearSyncDirectories(workingTreeRoot);

          if (syncChannels) {
            ChannelController channelController =
                ControllerFactory.getFactory().createChannelController();
            export(
                syncRecords,
                ArtifactType.CHANNEL,
                "channels",
                "all channels",
                () -> {
                  List<Channel> channels = channelController.getChannels(null);
                  EngineRecords.requireAllLoaded(
                      EngineRecords.CHANNELS, channels, Channel::getId, this::isIgnored);
                  for (Channel channel : channels) {
                    if (isIgnored(channel.getId())) continue;
                    export(
                        syncRecords,
                        ArtifactType.CHANNEL,
                        channel.getId(),
                        channel.getName(),
                        () -> {
                          wtSerializer.serializeChannel(channel);
                          return 1;
                        });
                  }
                  return 0;
                });

            if (syncChannelGroups) {
              export(
                  syncRecords,
                  ArtifactType.CHANNEL_GROUP,
                  "channel-groups",
                  "all channel groups",
                  () -> {
                    List<ChannelGroup> groups = channelController.getChannelGroups(null);
                    groups = groups != null ? groups : List.of();
                    EngineRecords.requireAllLoaded(
                        EngineRecords.CHANNEL_GROUPS, groups, ChannelGroup::getId, id -> false);
                    for (ChannelGroup group : groups) {
                      export(
                          syncRecords,
                          ArtifactType.CHANNEL_GROUP,
                          group.getId(),
                          group.getName(),
                          () -> {
                            wtSerializer.serializeChannelGroups(List.of(group));
                            return 1;
                          });
                    }
                    return 0;
                  });
            }
          }

          if (syncCodeTemplates) {
            CodeTemplateController codeTemplateController =
                ControllerFactory.getFactory().createCodeTemplateController();
            export(
                syncRecords,
                ArtifactType.CODE_TEMPLATE_LIBRARY,
                "code-templates",
                "all code template libraries",
                () -> {
                  List<CodeTemplateLibrary> libraries =
                      codeTemplateController.getLibraries(null, false);
                  EngineRecords.requireAllLoaded(
                      EngineRecords.LIBRARIES, libraries, CodeTemplateLibrary::getId, id -> false);
                  for (CodeTemplateLibrary summary : libraries) {
                    export(
                        syncRecords,
                        ArtifactType.CODE_TEMPLATE_LIBRARY,
                        summary.getId(),
                        summary.getName(),
                        () -> {
                          // getLibraries leaves out a template that the engine cannot read, and
                          // Git would then lose it. This library still lists every template.
                          CodeTemplateLibrary library =
                              codeTemplateController.getLibraryById(summary.getId());
                          if (library == null) {
                            throw new IOException("The server could not load the library");
                          }
                          wtSerializer.serializeCodeTemplateLibrary(
                              CodeTemplateContent.load(library, null));
                          return 1;
                        });
                  }
                  return 0;
                });
          }

          if (syncGlobalScripts) {
            export(
                syncRecords,
                ArtifactType.GLOBAL_SCRIPT,
                "global",
                "Global Scripts",
                () -> {
                  Map<String, String> scripts =
                      ControllerFactory.getFactory().createScriptController().getGlobalScripts();
                  if (scripts == null || scripts.isEmpty()) {
                    return 0;
                  }
                  wtSerializer.serializeGlobalScripts(scripts);
                  totalCount[0] += scripts.size() - 1;
                  return 1;
                });
          }

          export(
              syncRecords,
              ArtifactType.CONFIG_MAP,
              "config-map",
              "Configuration Map Template",
              () -> {
                Map<String, ConfigurationProperty> configProps =
                    ConfigurationController.getInstance().getConfigurationProperties();
                if (configProps == null || configProps.isEmpty()) {
                  return 0;
                }
                clearSyncDirectory(workingTreeRoot, "config-map");
                wtSerializer.serializeConfigMapTemplate(configProps);
                return 1;
              });

          requireAllExported(syncRecords);
          totalCount[0] += syncRecords.size();
        };

    String message = String.format("[%s] Full sync: %d artefacts", environmentName, totalCount[0]);
    // Note: totalCount is computed inside the callback so the message above is stale (0).
    // Override after the callback runs by using the syncRecords list size.
    // Actually, since the callback hasn't run yet here, we'll let commitToBranch run it
    // and recompute the message after - simpler to use a generic message.
    message = String.format("[%s] Full sync (%s)", environmentName, LocalDate.now());

    String hash =
        repoManager.commitToBranch(
            fullSyncBranch, fileOps, ArtifactSerializer.SYNCED_FOLDERS, null, message);

    if (hash != null) {
      // Stamp the commit hash onto all success records and add to log
      for (SyncRecord record : syncRecords) {
        if (record.isSuccess()) {
          record.setCommitHash(hash);
        }
        addLogRecord(record);
      }
      status.recordSuccess(hash);
      eventLogger.logFullSync(totalCount[0], hash);
    }

    return getStatus();
  }

  /** Exports one artefact, or a group of artefacts that record themselves. */
  @FunctionalInterface
  private interface Export {
    /** Returns 1 if this call exported an artefact of its own, or 0. */
    int run() throws Exception;
  }

  /** Runs an export and records its result, so that one failure does not hide the next. */
  private static void export(
      List<SyncRecord> records, ArtifactType type, String id, String name, Export export) {
    try {
      if (export.run() > 0) {
        records.add(SyncRecord.success(type, Action.SYNC, id, name, null));
      }
    } catch (Exception e) {
      logger.error("Failed to export {} '{}' during full sync", type, name, e);
      records.add(SyncRecord.failure(type, Action.SYNC, id, name, e.getMessage()));
    }
  }

  /**
   * Stops a snapshot if any export failed. The snapshot starts from empty folders, so a commit
   * would delete from Git whatever is missing, and the next import would delete it from the target.
   */
  private void requireAllExported(List<SyncRecord> records) throws IOException {
    List<String> failures = new ArrayList<>();
    for (SyncRecord record : records) {
      if (!record.isSuccess()) {
        addLogRecord(record);
        failures.add(
            describe(record.getArtifactType(), record.getArtifactName())
                + " ("
                + record.getError()
                + ")");
      }
    }
    if (!failures.isEmpty()) {
      String message =
          "Snapshot stopped, and nothing was committed. Could not export "
              + String.join("; ", failures);
      status.recordFailure(message);
      eventLogger.logSyncFailure("Snapshot", "sync", message);
      throw new IOException(message);
    }
  }

  public String testConnection() throws Exception {
    openRepository();
    return repoManager.testConnection();
  }

  /**
   * Clones again, then replaces the local clone. Also clears all per-user pending change
   * directories. If the clone fails, everything stays as it was.
   */
  public void resetLocalRepo() throws Exception {
    if (!enabled) {
      throw new IllegalStateException("Git Sync is not enabled");
    }
    if (repoManager == null) {
      throw new IllegalStateException("Repository manager not initialised");
    }
    repoManager.resetLocalRepo(remoteUrl());
    // Pending tracker reads from the same repoPath - re-create it
    pendingTracker = new PendingChangeTracker(repoPath());
    status.setRepoInitialised(true);
    loadIgnoreFile();
    logger.info("Local repo reset complete - re-cloned from remote");
  }

  // -----------------------------------------------------------------------
  // Batch commit flow
  // -----------------------------------------------------------------------

  public PendingChangeList getPending(String username) throws IOException {
    if (pendingTracker == null) {
      return new PendingChangeList(username);
    }
    return pendingTracker.getPending(username);
  }

  public List<String> getUsersWithPending() throws IOException {
    if (pendingTracker == null) {
      return Collections.emptyList();
    }
    return pendingTracker.getUsersWithPending();
  }

  public void discardPending(String username, String caller) throws IOException {
    if (pendingTracker != null) {
      pendingTracker.clearPending(username);
      logger.info(
          "User {} discarded the pending changes of user {}",
          LogSanitiser.clean(caller),
          LogSanitiser.clean(username));
    }
  }

  /**
   * Commits a user's pending changes on behalf of the caller. The commit is still authored by the
   * user who made the changes, so if the caller is someone else, the message names them.
   */
  public String commitPending(String username, String customMessage, String caller)
      throws Exception {
    return commit(
        username,
        customMessage,
        caller.equals(username) ? "" : "\n\nCommitted-by: " + LogSanitiser.clean(caller));
  }

  /**
   * Commits all pending changes for a user to their feature branch.
   *
   * @param username the user whose pending changes to commit
   * @param customMessage optional commit message (null/empty = auto-generate)
   * @return the hash of the commit made or pushed, or null if there was nothing to commit or push
   */
  public String commitPending(String username, String customMessage) throws Exception {
    return commit(username, customMessage, "");
  }

  private String commit(String username, String customMessage, String trailer) throws Exception {
    openRepository();

    PendingChangeList pending = takePending(username);
    if (pending.isEmpty()) {
      logger.info("No pending changes for user {}", LogSanitiser.clean(username));
      return null;
    }

    reloadPendingLibraries(username, pending);

    String driftPattern = currentProperties.getProperty(GitSyncProperties.DRIFT_BRANCH_PATTERN, "");
    String targetBranch =
        driftPattern.isBlank()
            ? resolveBranchPattern(username)
            : resolveDriftBranchPattern(username);

    // Gather paths to add/remove based on manifest
    List<String> pathsToAdd = new ArrayList<>();
    List<String> pathsToRemove = new ArrayList<>();
    int channelCount = 0;
    int libraryCount = 0;

    for (PendingChange change : pending.getChanges()) {
      // Defence in depth: IDs come from the on-disk manifest; never build repo paths from an ID
      // that could contain path separators or dot segments.
      ArtifactSerializer.requireSafeId(change.getId());
      String path = pathOf(change);
      if (change.getAction() == PendingChange.Action.DELETE) {
        pathsToRemove.add(path);
      } else {
        pathsToAdd.add(path);
      }
      if (change.getType() == PendingChange.Type.CHANNEL) {
        channelCount++;
      } else if (change.getType() == PendingChange.Type.CODE_TEMPLATE_LIBRARY) {
        libraryCount++;
      }
    }

    String message =
        (customMessage != null && !customMessage.isBlank()
                ? customMessage
                : buildBatchCommitMessage(username, channelCount, libraryCount))
            + trailer;

    // Deletions of something that the target branch does not have
    List<PendingChange> absent = new ArrayList<>();
    // Changes that another user took over during this commit
    List<PendingChange> skipped = new ArrayList<>();

    // File operations callback: copy from user's pending dir into main working tree
    GitRepoManager.FileOperationCallback fileOps =
        (Path workingTreeRoot) -> {
          for (PendingChange change : pending.getChanges()) {
            if (change.getAction() == PendingChange.Action.DELETE) {
              Path targetPath = workingTreeRoot.resolve(pathOf(change));
              if (Files.exists(targetPath)) {
                FileUtils.deleteRecursively(targetPath);
              } else {
                absent.add(change);
              }
            } else {
              // Replaces the whole folder, so a template deleted from a library goes from Git too.
              // commitToBranch stages the deletions.
              if (!pendingTracker.copyPendingTo(
                  username, change.getType(), change.getId(), workingTreeRoot)) {
                if (pendingTracker.isPendingModify(username, change.getType(), change.getId())) {
                  IOException refusal =
                      new IOException(
                          "Cannot commit "
                              + describe(artifactType(change), change.getName())
                              + ", because its pending copy is missing or incomplete. Nothing was"
                              + " committed. Edit and save it again, or click Discard All, which"
                              + " clears all your pending changes.");
                  recordFailure(
                      artifactType(change), Action.SAVE, change.getId(), change.getName(), refusal);
                  throw refusal;
                }
                logger.info(
                    "{} {} is no longer pending for this user, so the commit leaves it out",
                    change.getType(),
                    LogSanitiser.clean(change.getId()));
                skipped.add(change);
              } else if (change.getType() == PendingChange.Type.CODE_TEMPLATE_LIBRARY
                  && !CodeTemplateContent.isComplete(
                      workingTreeRoot.resolve("code-templates").resolve(change.getId()))) {
                throw new IOException(
                    "Code template library '"
                        + change.getName()
                        + "' was saved during the commit. Nothing was committed. Commit again.");
              }
            }
          }
        };

    // Resolve the OIE user to a Git author identity
    String[] author = EngineUsers.authorIdentity(username, currentProperties);

    String hash =
        repoManager.commitToBranch(
            targetBranch, fileOps, pathsToAdd, pathsToRemove, message, author[0], author[1]);

    if (hash != null) {
      // Record individual sync records for each change
      for (PendingChange change : pending.getChanges()) {
        if (skipped.contains(change)) {
          continue;
        }
        Action syncAction =
            change.getAction() == PendingChange.Action.DELETE ? Action.REMOVE : Action.SAVE;
        recordSuccess(artifactType(change), syncAction, change.getId(), change.getName(), hash);
      }

      logger.info(
          "Committed {} pending changes for user {} to branch {} ({})",
          pending.size(),
          LogSanitiser.clean(username),
          LogSanitiser.clean(targetBranch),
          GitRepoManager.shortHash(hash));
    } else {
      logger.info(
          "Pending changes for user {} produced no diff on branch {} (already up to date)",
          LogSanitiser.clean(username),
          LogSanitiser.clean(targetBranch));
    }

    // Clear exactly the snapshot of changes that was flushed (a null hash means the flush
    // produced no diff, which still consumes the snapshot). Changes recorded by save hooks while
    // the Git operations were in flight are preserved for the next commit rather than wiped.
    // A deletion stays pending while another branch could still bring the artefact back.
    Map<PendingChange, List<String>> kept =
        findUnfinishedDeletions(pending.getChanges(), absent, targetBranch);
    pendingTracker.clearPending(
        username, pending.getChanges().stream().filter(c -> !kept.containsKey(c)).toList());
    if (!kept.isEmpty()) {
      Map<String, List<String>> named = new LinkedHashMap<>();
      kept.forEach((c, branches) -> named.put(describe(artifactType(c), c.getName()), branches));
      String reason = Branches.explainKeptDeletions(named, hash, baseBranch(), targetBranch);
      status.recordFailure(reason);
      logger.warn(LogSanitiser.clean(reason));
      throw new IllegalStateException(reason);
    }

    return hash;
  }

  /** Returns a user's pending changes, or throws if a channel is no longer as they have it. */
  private PendingChangeList takePending(String username) throws IOException {
    try {
      PendingChangeList pending = pendingTracker.getPending(username);
      if (!ChannelRevisions.hasChannels(pending)) {
        return pending;
      }
      List<SyncRecord> outdated;
      ChannelController controller = ControllerFactory.getFactory().createChannelController();
      // The engine stores a channel and calls the hooks under this lock, so no save is half done.
      synchronized (controller) {
        pending = pendingTracker.getPending(username);
        outdated = ChannelRevisions.findOutdated(pending);
      }
      if (outdated.isEmpty()) {
        return pending;
      }
      outdated.forEach(this::addLogRecord);
      throw new IOException(ChannelRevisions.explain(outdated));
    } catch (IOException e) {
      status.recordFailure(e.getMessage());
      eventLogger.logSyncFailure("Commit", "commit", e.getMessage());
      throw e;
    }
  }

  /** Returns the deletions that a merge could undo or leave out, each with its branches. */
  private Map<PendingChange, List<String>> findUnfinishedDeletions(
      List<PendingChange> changes, List<PendingChange> absent, String targetBranch)
      throws IOException {
    Map<PendingChange, List<String>> kept = new LinkedHashMap<>();
    for (PendingChange change : changes) {
      if (change.getAction() != PendingChange.Action.DELETE) {
        continue;
      }
      List<String> branches = new ArrayList<>();
      if (absent.contains(change)) {
        branches.addAll(repoManager.getOtherBranchesWith(pathOf(change), targetBranch));
      }
      if (repoManager.staysOnBase(pathOf(change), targetBranch)) {
        branches.add(baseBranch());
      }
      if (!branches.isEmpty()) {
        kept.put(change, branches);
      }
    }
    return kept;
  }

  private String baseBranch() {
    return currentProperties.getProperty(
        GitSyncProperties.BRANCH, GitSyncProperties.DEFAULT_BRANCH);
  }

  private static String pathOf(PendingChange change) {
    return switch (change.getType()) {
      case CHANNEL -> "channels/" + change.getId();
      case CODE_TEMPLATE_LIBRARY -> "code-templates/" + change.getId();
    };
  }

  private String resolveBranchPattern(String username) {
    String pattern =
        currentProperties.getProperty(
            GitSyncProperties.COMMIT_BRANCH_PATTERN,
            GitSyncProperties.DEFAULT_COMMIT_BRANCH_PATTERN);
    String resolved = expandPattern(pattern, username);
    if (resolved.isBlank()) {
      logger.warn("Branch pattern '{}' resolved to empty, using fallback", pattern);
      return expandPattern("gitsync/{username}", username);
    }
    return resolved;
  }

  /**
   * Resolves the drift branch pattern using the same token set as the normal commit branch pattern.
   * Defaults to "prod-drift/{date}" if the stored pattern resolves to empty.
   */
  private String resolveDriftBranchPattern(String username) {
    String resolved =
        expandPattern(
            currentProperties.getProperty(GitSyncProperties.DRIFT_BRANCH_PATTERN, ""), username);
    return resolved.isBlank() ? "prod-drift/" + LocalDate.now() : resolved;
  }

  private String expandPattern(String pattern, String username) {
    return pattern
        .replace("{username}", username.toLowerCase().replaceAll("[^a-z0-9-]", "-"))
        .replace("{date}", LocalDate.now().toString())
        .replace("{environment}", environmentName)
        .replace("{branch}", baseBranch())
        // No leading slash, no double slashes, no trailing slash
        .replaceAll("/+", "/")
        .replaceAll("^/|/$", "");
  }

  private String buildBatchCommitMessage(String username, int channelCount, int libraryCount) {
    StringBuilder sb = new StringBuilder();
    sb.append("[").append(environmentName).append("] ").append(username).append(": ");
    List<String> parts = new ArrayList<>();
    if (channelCount > 0) {
      parts.add(channelCount + " channel" + (channelCount > 1 ? "s" : ""));
    }
    if (libraryCount > 0) {
      parts.add(libraryCount + " code template librar" + (libraryCount > 1 ? "ies" : "y"));
    }
    sb.append(String.join(", ", parts));
    return sb.toString();
  }

  /**
   * Clears the synced artefact directories in the working tree ahead of a full sync, so the
   * snapshot mirrors the current OIE state including artefacts deleted since the last sync —
   * otherwise the snapshot branch resurrects them if merged. commitToBranch stages the resulting
   * deletions. Directories for disabled artefact types are left untouched.
   */
  private void clearSyncDirectories(Path workingTreeRoot) throws IOException {
    if (syncChannels) {
      clearSyncDirectory(workingTreeRoot, "channels");
    }
    if (syncChannels && syncChannelGroups) {
      clearSyncDirectory(workingTreeRoot, "channel-groups");
    }
    if (syncCodeTemplates) {
      clearSyncDirectory(workingTreeRoot, "code-templates");
    }
    if (syncGlobalScripts) {
      clearSyncDirectory(workingTreeRoot, "global-scripts");
    }
  }

  private void clearSyncDirectory(Path workingTreeRoot, String dirName) throws IOException {
    Path dir = workingTreeRoot.resolve(dirName);
    if (Files.exists(dir)) {
      FileUtils.deleteRecursively(dir);
    }
  }

  /**
   * Promotes channel configurations from Git to this OIE instance (Direction B). Delegates the
   * heavy lifting to {@link PromotionService}, then handles state persistence and audit logging.
   */
  public PromotionResult promote(PromotionRequest request) throws Exception {
    openRepository();

    PromotionResult result =
        new PromotionService(repoManager, serializer).promote(request, importState);
    if (!request.isDryRun() && !result.isSuccess()) {
      logger.warn(
          "Promotion completed with errors - the next promotion tries the unfinished artefacts"
              + " again");
    }

    // Audit log
    for (SyncRecord record : result.getRecords()) {
      addLogRecord(record);
    }
    if (!request.isDryRun()) {
      eventLogger.logSync(
          "Promotion",
          "PROMOTE (" + result.getChannelsImported() + " channels)",
          result.getCommitHash());
    }

    return result;
  }

  /** Keeps the state of the imports in the plugin's properties. */
  private final ImportState.Store importState =
      new ImportState.Store() {
        /**
         * False after a write that did not reach the database, so that the next one tries again.
         */
        private boolean stored = true;

        @Override
        public synchronized ImportState load() {
          return ImportState.from(currentProperties);
        }

        @Override
        public synchronized boolean update(Consumer<ImportState> change) {
          ImportState state = load();
          change.accept(state);
          Properties props = new Properties();
          props.putAll(currentProperties);
          state.writeTo(props);
          if (stored && props.equals(currentProperties)) {
            return true;
          }
          currentProperties = props;
          stored = ImportState.persist(props);
          return stored;
        }
      };

  public List<SyncRecord> getSyncLog(int limit) {
    synchronized (syncLog) {
      int size = Math.max(0, Math.min(limit, syncLog.size()));
      return new ArrayList<>(syncLog.subList(0, size));
    }
  }

  // -----------------------------------------------------------------------
  // Internal helpers
  // -----------------------------------------------------------------------

  private void applyProperties(Properties properties) {
    enabled = Boolean.parseBoolean(properties.getProperty(GitSyncProperties.ENABLED, "false"));
    environmentName =
        properties.getProperty(
            GitSyncProperties.ENVIRONMENT_NAME, GitSyncProperties.DEFAULT_ENVIRONMENT);
    nodeRole = NodeRole.parse(properties.getProperty(GitSyncProperties.NODE_ROLE));
    syncChannels =
        Boolean.parseBoolean(properties.getProperty(GitSyncProperties.SYNC_CHANNELS, "true"));
    syncCodeTemplates =
        Boolean.parseBoolean(properties.getProperty(GitSyncProperties.SYNC_CODE_TEMPLATES, "true"));
    syncGlobalScripts =
        Boolean.parseBoolean(properties.getProperty(GitSyncProperties.SYNC_GLOBAL_SCRIPTS, "true"));
    syncChannelGroups =
        Boolean.parseBoolean(properties.getProperty(GitSyncProperties.SYNC_CHANNEL_GROUPS, "true"));

    Path repoPath =
        Paths.get(
            properties.getProperty(
                GitSyncProperties.REPO_PATH, GitSyncProperties.DEFAULT_REPO_PATH));
    repoManager = new GitRepoManager(repoPath);
    serializer = new ArtifactSerializer(repoPath);
    pendingTracker = new PendingChangeTracker(repoPath);

    repoManager.setRemoteName(
        properties.getProperty(
            GitSyncProperties.REMOTE_NAME, GitSyncProperties.DEFAULT_REMOTE_NAME));
    repoManager.setBranch(
        properties.getProperty(GitSyncProperties.BRANCH, GitSyncProperties.DEFAULT_BRANCH));
    repoManager.setPushEnabled(
        Boolean.parseBoolean(properties.getProperty(GitSyncProperties.PUSH_ENABLED, "true")));
    repoManager.setPushRetryCount(
        (int)
            Math.min(
                parseLongOrDefault(
                    properties.getProperty(GitSyncProperties.PUSH_RETRY_COUNT),
                    GitSyncProperties.PUSH_RETRY_COUNT,
                    GitSyncProperties.DEFAULT_PUSH_RETRY_COUNT),
                Integer.MAX_VALUE));
    repoManager.setPushRetryDelayMs(
        parseLongOrDefault(
            properties.getProperty(GitSyncProperties.PUSH_RETRY_DELAY_MS),
            GitSyncProperties.PUSH_RETRY_DELAY_MS,
            GitSyncProperties.DEFAULT_PUSH_RETRY_DELAY_MS));
    long timeout =
        parseLongOrDefault(
            properties.getProperty(GitSyncProperties.REMOTE_TIMEOUT_SECONDS),
            GitSyncProperties.REMOTE_TIMEOUT_SECONDS,
            GitSyncProperties.DEFAULT_REMOTE_TIMEOUT_SECONDS);
    // Git takes 0 as no limit.
    repoManager.setRemoteTimeoutSeconds(
        timeout < 1
            ? GitSyncProperties.DEFAULT_REMOTE_TIMEOUT_SECONDS
            : (int) Math.min(timeout, MAX_REMOTE_TIMEOUT_SECONDS));
    repoManager.setAuthorName(
        properties.getProperty(
            GitSyncProperties.COMMIT_AUTHOR_NAME, GitSyncProperties.DEFAULT_AUTHOR_NAME));
    repoManager.setAuthorEmail(
        properties.getProperty(
            GitSyncProperties.COMMIT_AUTHOR_EMAIL, GitSyncProperties.DEFAULT_AUTHOR_EMAIL));

    applyCredential(properties);

    status.setEnabled(enabled);
    status.setEnvironmentName(environmentName);
  }

  private void applyCredential(Properties properties) {
    CredentialType credentialType =
        CredentialType.parse(properties.getProperty(GitSyncProperties.CREDENTIAL_TYPE));
    String stored = properties.getProperty(GitSyncProperties.CREDENTIAL_PASSWORD, "");
    if (!credentialType.requiresUsernamePassword() || stored.isEmpty()) {
      repoManager.setCredentials(null, null);
      return;
    }
    String password = CredentialStore.decrypt(stored);
    if (password == null) {
      repoManager.refuseRemote(UNREADABLE_CREDENTIAL);
      status.recordFailure(UNREADABLE_CREDENTIAL);
      return;
    }
    repoManager.setCredentials(
        properties.getProperty(GitSyncProperties.CREDENTIAL_USERNAME, ""), password);
  }

  private void recordSuccess(
      ArtifactType type, Action action, String id, String name, String hash) {
    SyncRecord record = SyncRecord.success(type, action, id, name, hash);
    addLogRecord(record);
    status.recordSuccess(hash);
    eventLogger.logSync(name, action.name(), hash);
  }

  private static ArtifactType artifactType(PendingChange change) {
    return switch (change.getType()) {
      case CHANNEL -> ArtifactType.CHANNEL;
      case CODE_TEMPLATE_LIBRARY -> ArtifactType.CODE_TEMPLATE_LIBRARY;
    };
  }

  private static String describe(ArtifactType type, String name) {
    return type.name().toLowerCase(Locale.ROOT).replace('_', ' ') + " '" + name + "'";
  }

  /**
   * Loads each pending library from the engine again. A pending copy can lack the code of a new
   * template, or hold older code, because the engine calls the save hooks before it has saved
   * everything. An older version of the plugin wrote copies with no code at all. Refuses the commit
   * if the engine cannot give the full library, or gives an older one than was saved.
   */
  private void reloadPendingLibraries(String username, PendingChangeList pending) {
    for (PendingChange change : pending.getChanges()) {
      if (change.getType() != PendingChange.Type.CODE_TEMPLATE_LIBRARY
          || change.getAction() == PendingChange.Action.DELETE) {
        continue;
      }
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
            loaded, pendingTracker.getPendingTemplates(username, change.getId()));
        pendingTracker.rewriteArtefact(
            username,
            change,
            userDir -> new ArtifactSerializer(userDir).serializeCodeTemplateLibrary(loaded));
      } catch (Exception e) {
        IllegalStateException refusal =
            new IllegalStateException(
                "Cannot commit code template library '"
                    + change.getName()
                    + "', because the plugin could not load it in full: "
                    + e.getMessage()
                    + ". Nothing was committed. Check the server log first: if the server could not"
                    + " read a template, saving the library again could drop it. Otherwise save the"
                    + " library again and retry, or discard the pending changes.",
                e);
        recordFailure(
            ArtifactType.CODE_TEMPLATE_LIBRARY,
            Action.SAVE,
            change.getId(),
            change.getName(),
            refusal);
        throw refusal;
      }
    }
  }

  private void recordFailure(
      ArtifactType type, Action action, String id, String name, Exception e) {
    SyncRecord record = SyncRecord.failure(type, action, id, name, e.getMessage());
    addLogRecord(record);
    status.recordFailure(e.getMessage());
    eventLogger.logSyncFailure(name, action.name().toLowerCase(), e.getMessage());
  }

  private void addLogRecord(SyncRecord record) {
    synchronized (syncLog) {
      syncLog.addFirst(record);
      while (syncLog.size() > MAX_LOG_SIZE) {
        syncLog.removeLast();
      }
    }
  }

  private boolean isIgnored(String channelId) {
    return ignoredChannelIds.contains(channelId);
  }

  /**
   * Parses a numeric property value, falling back when the value is missing or malformed. The
   * warning deliberately logs the property key, not the value — a value mistakenly pasted into the
   * wrong settings field must not end up in the server log.
   */
  private static long parseLongOrDefault(String value, String propertyKey, long fallback) {
    if (value == null || value.isBlank()) {
      return fallback;
    }
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      logger.warn(
          "Invalid numeric value for property '{}', using default {}", propertyKey, fallback);
      return fallback;
    }
  }

  private Path repoPath() {
    return Paths.get(
        currentProperties.getProperty(
            GitSyncProperties.REPO_PATH, GitSyncProperties.DEFAULT_REPO_PATH));
  }

  private boolean isContributor() {
    return nodeRole.isContributor();
  }

  public NodeRole getNodeRole() {
    return nodeRole;
  }

  private void loadIgnoreFile() {
    Path ignoreFile = repoPath().resolve(".gitsync-ignore");
    if (Files.exists(ignoreFile)) {
      try {
        List<String> lines = Files.readAllLines(ignoreFile, StandardCharsets.UTF_8);
        Set<String> ids = new HashSet<>();
        for (String line : lines) {
          String trimmed = line.trim();
          if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
            ids.add(trimmed);
          }
        }
        ignoredChannelIds = ids;
        logger.info("Loaded {} channel IDs from .gitsync-ignore", ids.size());
      } catch (IOException e) {
        logger.warn("Failed to read .gitsync-ignore", e);
        ignoredChannelIds = Collections.emptySet();
      }
    } else {
      ignoredChannelIds = Collections.emptySet();
    }
  }
}
