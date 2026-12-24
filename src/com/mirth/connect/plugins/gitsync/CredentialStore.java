/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.commons.encryption.Encryptor;
import com.mirth.connect.server.controllers.ConfigurationController;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Encrypts secrets for storage, using OIE's configured {@link Encryptor}.
 *
 * <p>Encrypted values carry the {@link #ENCRYPTED_PREFIX}, so that the plugin can tell them from
 * clear text that an earlier version, a backup or a script stored. Nothing here ever returns a
 * secret that it could not encrypt.
 */
public final class CredentialStore {

  private static final Logger logger = LogManager.getLogger(CredentialStore.class);

  /** Prefix marking a value as encrypted. */
  public static final String ENCRYPTED_PREFIX = "{enc}";

  /**
   * Stands for a secret that was removed because it could not be encrypted. It can never be
   * decrypted, so what it protects stays closed until someone sets the secret again.
   */
  public static final String UNREADABLE = ENCRYPTED_PREFIX;

  private CredentialStore() {}

  /** Returns {@code true} if the given value is already tagged as encrypted. */
  public static boolean isEncrypted(String value) {
    return value != null && value.startsWith(ENCRYPTED_PREFIX);
  }

  /**
   * Encrypts a secret, whatever it looks like. Null and empty values are returned as they are.
   *
   * @throws IllegalStateException if the secret cannot be encrypted
   */
  public static String encrypt(String plaintext) {
    if (plaintext == null || plaintext.isEmpty()) {
      return plaintext;
    }
    Encryptor encryptor = getEncryptor();
    if (encryptor == null) {
      throw new IllegalStateException(
          "The server's encryption is not ready, so the plugin cannot store a secret. Try again"
              + " once the server has started");
    }
    String encrypted;
    try {
      encrypted = encryptor.encrypt(plaintext);
    } catch (Exception e) {
      throw new IllegalStateException(
          "The server could not encrypt the secret, so the plugin did not store it", e);
    }
    if (encrypted == null || encrypted.isEmpty()) {
      throw new IllegalStateException(
          "The server could not encrypt the secret, so the plugin did not store it");
    }
    return ENCRYPTED_PREFIX + encrypted;
  }

  /**
   * Decrypts a stored secret. A value without the {@link #ENCRYPTED_PREFIX} is clear text and is
   * returned as it is.
   *
   * @return the secret, or null if there is one but this server cannot read it
   */
  public static String decrypt(String value) {
    if (!isEncrypted(value)) {
      return value;
    }
    Encryptor encryptor = getEncryptor();
    if (encryptor == null) {
      logger.warn("OIE encryptor not yet available; cannot decrypt a stored secret.");
      return null;
    }
    try {
      String secret = encryptor.decrypt(value.substring(ENCRYPTED_PREFIX.length()));
      return secret == null || secret.isEmpty() ? null : secret;
    } catch (Exception e) {
      logger.error("Failed to decrypt a stored secret. Set it again to recover.", e);
      return null;
    }
  }

  private static Encryptor getEncryptor() {
    try {
      return ConfigurationController.getInstance().getEncryptor();
    } catch (Exception e) {
      logger.debug("Could not obtain OIE encryptor", e);
      return null;
    }
  }
}
