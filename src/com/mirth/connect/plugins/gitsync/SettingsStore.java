/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static com.mirth.connect.plugins.gitsync.GitSyncServletInterface.PLUGIN_POINT;

import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.ExtensionController;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Reads and writes the plugin's settings in the engine's database, and keeps secrets encrypted. */
final class SettingsStore {

  private static final Logger logger = LogManager.getLogger(SettingsStore.class);

  /** The settings that are stored encrypted. */
  private static final List<String> SECRETS =
      List.of(GitSyncProperties.CREDENTIAL_PASSWORD, GitSyncProperties.API_KEY);

  /** The properties that only an import changes. */
  private static final List<String> IMPORT_STATE =
      List.of(GitSyncProperties.LAST_PROMOTED_COMMIT, GitSyncProperties.UNFINISHED_IMPORTS);

  private static final int READ_ATTEMPTS = 5;
  private static final long READ_DELAY_MS = 200;

  private SettingsStore() {}

  static Properties defaults() {
    Properties defaults = new Properties();
    defaults.setProperty(GitSyncProperties.ENABLED, "false");
    defaults.setProperty(GitSyncProperties.REPO_PATH, GitSyncProperties.DEFAULT_REPO_PATH);
    defaults.setProperty(GitSyncProperties.REMOTE_URL, "");
    defaults.setProperty(GitSyncProperties.REMOTE_NAME, GitSyncProperties.DEFAULT_REMOTE_NAME);
    defaults.setProperty(GitSyncProperties.BRANCH, GitSyncProperties.DEFAULT_BRANCH);
    defaults.setProperty(GitSyncProperties.PUSH_ENABLED, "true");
    defaults.setProperty(
        GitSyncProperties.PUSH_RETRY_COUNT,
        Integer.toString(GitSyncProperties.DEFAULT_PUSH_RETRY_COUNT));
    defaults.setProperty(
        GitSyncProperties.PUSH_RETRY_DELAY_MS,
        Long.toString(GitSyncProperties.DEFAULT_PUSH_RETRY_DELAY_MS));
    defaults.setProperty(
        GitSyncProperties.REMOTE_TIMEOUT_SECONDS,
        Integer.toString(GitSyncProperties.DEFAULT_REMOTE_TIMEOUT_SECONDS));
    defaults.setProperty(GitSyncProperties.CREDENTIAL_TYPE, CredentialType.NONE.name());
    defaults.setProperty(GitSyncProperties.CREDENTIAL_USERNAME, "");
    defaults.setProperty(GitSyncProperties.CREDENTIAL_PASSWORD, "");
    defaults.setProperty(
        GitSyncProperties.COMMIT_AUTHOR_NAME, GitSyncProperties.DEFAULT_AUTHOR_NAME);
    defaults.setProperty(
        GitSyncProperties.COMMIT_AUTHOR_EMAIL, GitSyncProperties.DEFAULT_AUTHOR_EMAIL);
    defaults.setProperty(
        GitSyncProperties.COMMIT_BRANCH_PATTERN, GitSyncProperties.DEFAULT_COMMIT_BRANCH_PATTERN);
    defaults.setProperty(GitSyncProperties.ENVIRONMENT_NAME, GitSyncProperties.DEFAULT_ENVIRONMENT);
    defaults.setProperty(GitSyncProperties.NODE_ROLE, NodeRole.BOTH.name());
    defaults.setProperty(GitSyncProperties.SYNC_CHANNELS, "true");
    defaults.setProperty(GitSyncProperties.SYNC_CODE_TEMPLATES, "true");
    defaults.setProperty(GitSyncProperties.SYNC_GLOBAL_SCRIPTS, "true");
    defaults.setProperty(GitSyncProperties.SYNC_CHANNEL_GROUPS, "true");
    defaults.setProperty(GitSyncProperties.API_KEY, "");
    defaults.setProperty(GitSyncProperties.DRIFT_BRANCH_PATTERN, "");
    return defaults;
  }

  /**
   * Stores a settings save on top of what the plugin already has, and returns the result.
   *
   * @param held the plugin's settings, or null if it has none yet
   * @throws IllegalStateException if a secret cannot be encrypted or the settings cannot be stored
   */
  static Properties save(Properties held, Properties incoming) {
    Properties before = held == null ? defaults() : held;
    Properties updated = new Properties();
    updated.putAll(before);
    updated.putAll(incoming);
    if (held != null) {
      keepImportState(held, updated);
    }
    try {
      requireRole(incoming);
      requireReadable(incoming, before);
      protectSecrets(updated);
      storeAll(updated);
      return updated;
    } catch (RuntimeException e) {
      Properties earlier = new Properties();
      incoming.stringPropertyNames().forEach(key -> earlier.setProperty(key, ""));
      earlier.putAll(before);
      try {
        storeAll(earlier);
      } catch (RuntimeException restore) {
        e.addSuppressed(restore);
        throw new IllegalStateException(
            "The Git Sync settings were not saved, and the database may still hold them, with any"
                + " credential or API key in clear. Save again, then change those. "
                + e.getMessage(),
            e);
      }
      throw new IllegalStateException("The Git Sync settings were not saved. " + e.getMessage(), e);
    }
  }

  /**
   * Stores one setting on top of what the plugin already has, and returns the result.
   *
   * @throws IllegalStateException if the setting cannot be stored
   */
  static Properties save(Properties before, String key, String value) {
    Properties one = new Properties();
    one.setProperty(key, value);
    try {
      store(one);
    } catch (RuntimeException e) {
      one.setProperty(key, before.getProperty(key, ""));
      try {
        store(one);
      } catch (RuntimeException restore) {
        e.addSuppressed(restore);
      }
      throw e;
    }
    Properties updated = new Properties();
    updated.putAll(before);
    updated.putAll(one);
    return updated;
  }

  /** Keeps what the imports recorded. A client may send an old copy of it, or none. */
  private static void keepImportState(Properties held, Properties updated) {
    for (String key : IMPORT_STATE) {
      String value = held.getProperty(key);
      if (value == null) {
        updated.remove(key);
      } else {
        updated.setProperty(key, value);
      }
    }
  }

  /** Stores a full set. Also blanks an import state that only the client had. */
  private static void storeAll(Properties properties) {
    Properties all = new Properties();
    IMPORT_STATE.forEach(key -> all.setProperty(key, ""));
    all.putAll(properties);
    store(all);
  }

  static String encryptNew(String secret) {
    // A client that sends a file often adds a line break at the end.
    String value = secret == null ? "" : secret.replaceAll("[\\r\\n]+$", "");
    if (value.isBlank()) {
      throw new IllegalArgumentException(
          "The value is empty. To remove it, use the clear operation");
    }
    return CredentialStore.encrypt(value);
  }

  /** Writes these settings and leaves the others, because a full save deletes them all first. */
  private static void store(Properties properties) {
    Exception cause = null;
    try {
      ExtensionController extensions = ControllerFactory.getFactory().createExtensionController();
      extensions.setPluginProperties(PLUGIN_POINT, properties, true);
      if (hasStoredSecrets(extensions, properties)) {
        return;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      cause = e;
    } catch (Exception e) {
      cause = e;
    }
    throw new IllegalStateException("The settings could not be stored in the database", cause);
  }

  /**
   * Reads back the settings that can hold a secret, because the engine only logs a failed write. A
   * read-only database replica can lag a little behind.
   */
  private static boolean hasStoredSecrets(ExtensionController extensions, Properties written)
      throws Exception {
    Set<String> keys = new HashSet<>(SECRETS);
    keys.add(GitSyncProperties.REMOTE_URL);
    keys.removeIf(key -> written.getProperty(key, "").isEmpty());
    if (keys.isEmpty()) {
      return true;
    }
    for (int attempt = 0; attempt < READ_ATTEMPTS; attempt++) {
      if (attempt > 0) {
        Thread.sleep(READ_DELAY_MS);
      }
      Properties found = extensions.getPluginProperties(PLUGIN_POINT, keys);
      if (keys.stream().allMatch(key -> written.getProperty(key).equals(found.getProperty(key)))) {
        return true;
      }
    }
    return false;
  }

  /** Refuses a role that does not exist, because it would count as BOTH and turn tracking on. */
  private static void requireRole(Properties incoming) {
    String role = incoming.getProperty(GitSyncProperties.NODE_ROLE, "");
    if (!role.isBlank() && !NodeRole.parse(role).name().equalsIgnoreCase(role.trim())) {
      throw new IllegalStateException(
          "The node role must be CONTRIBUTOR, RECEIVER or BOTH, not '" + role + "'");
    }
  }

  /** Refuses a new secret that looks encrypted, unless this server can read it. */
  private static void requireReadable(Properties incoming, Properties before) {
    for (String key : SECRETS) {
      String value = incoming.getProperty(key, "");
      if (CredentialStore.isEncrypted(value)
          && !value.equals(before.getProperty(key, ""))
          && CredentialStore.decrypt(value) == null) {
        throw new IllegalStateException(
            "This server cannot decrypt the value of " + key + ". Set it with its own operation");
      }
    }
  }

  /**
   * Encrypts any secret that is in clear, and takes a user name and token out of the remote URL.
   *
   * @throws IllegalStateException if a secret cannot be encrypted
   */
  private static void protectSecrets(Properties properties) {
    moveSecretFromUrl(properties);
    for (String key : SECRETS) {
      String value = properties.getProperty(key, "");
      if (!value.isEmpty() && !CredentialStore.isEncrypted(value)) {
        properties.setProperty(key, CredentialStore.encrypt(value));
        warnToChange(key);
      }
    }
  }

  private static void warnToChange(String key) {
    logger.warn(
        "The engine held {} in clear. The plugin replaced the stored value, but the engine's event"
            + " log and any backup may still have the original, so change it. The upgrade guide"
            + " says how",
        key);
  }

  /**
   * Protects the secrets that an earlier version or a restored backup left in clear. A secret that
   * cannot be encrypted is removed, and what it protects stays closed until someone sets it again.
   */
  static Properties protectAtStart(Properties properties) {
    Properties safe = new Properties();
    safe.putAll(properties);
    try {
      protectSecrets(safe);
    } catch (RuntimeException e) {
      logger.error("Removed the stored secrets that are in clear. Set them again", e);
      for (String key : SECRETS) {
        if (!safe.getProperty(key, "").isEmpty()
            && !CredentialStore.isEncrypted(safe.getProperty(key))) {
          safe.setProperty(key, CredentialStore.UNREADABLE);
        }
      }
    }
    Properties changed = new Properties();
    safe.forEach(
        (key, value) -> {
          if (!value.equals(properties.get(key))) {
            changed.put(key, value);
          }
        });
    if (!changed.isEmpty()) {
      try {
        store(changed);
      } catch (RuntimeException e) {
        logger.error("Could not replace a secret that is stored in clear", e);
      }
    }
    return safe;
  }

  /**
   * Takes a user name, token or password out of the remote URL. If Git used it to sign in, it
   * becomes the credential, still in clear for the caller to encrypt.
   */
  private static void moveSecretFromUrl(Properties properties) {
    RemoteUrl url = RemoteUrl.parse(properties.getProperty(GitSyncProperties.REMOTE_URL, ""));
    if (!url.hasSecret()) {
      return;
    }
    properties.setProperty(GitSyncProperties.REMOTE_URL, url.withoutSecret());
    warnToChange(GitSyncProperties.REMOTE_URL);
    CredentialType type =
        CredentialType.parse(properties.getProperty(GitSyncProperties.CREDENTIAL_TYPE));
    boolean replaced =
        type.requiresUsernamePassword()
            && !properties.getProperty(GitSyncProperties.CREDENTIAL_USERNAME, "").isBlank()
            && !properties.getProperty(GitSyncProperties.CREDENTIAL_PASSWORD, "").isEmpty();
    // Git cannot sign in without a user name.
    if (!url.isHttp() || replaced || url.user().isEmpty()) {
      return;
    }
    // Some hosts take a token as the user name, with no password or a fixed one.
    boolean tokenIsUser = url.password().isEmpty() || "x-oauth-basic".equals(url.password());
    properties.setProperty(GitSyncProperties.CREDENTIAL_USERNAME, tokenIsUser ? "git" : url.user());
    properties.setProperty(
        GitSyncProperties.CREDENTIAL_PASSWORD, tokenIsUser ? url.user() : url.password());
    if (!type.requiresUsernamePassword()) {
      properties.setProperty(GitSyncProperties.CREDENTIAL_TYPE, CredentialType.HTTPS_TOKEN.name());
    }
  }
}
