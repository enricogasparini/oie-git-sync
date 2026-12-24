/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.model.User;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.UserController;
import java.util.Properties;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Looks up the engine's users, for commits and pending changes. */
final class EngineUsers {

  private static final Logger logger = LogManager.getLogger(EngineUsers.class);

  private EngineUsers() {}

  /**
   * Resolves an OIE username to a Git author identity ({name, email}). Falls back to the configured
   * commitAuthorName/commitAuthorEmail if the user can't be looked up or has no email set.
   */
  static String[] authorIdentity(String username, Properties settings) {
    String fallbackName =
        settings.getProperty(
            GitSyncProperties.COMMIT_AUTHOR_NAME, GitSyncProperties.DEFAULT_AUTHOR_NAME);
    String fallbackEmail =
        settings.getProperty(
            GitSyncProperties.COMMIT_AUTHOR_EMAIL, GitSyncProperties.DEFAULT_AUTHOR_EMAIL);

    try {
      UserController userController = ControllerFactory.getFactory().createUserController();
      User user = userController.getUser(null, username);
      if (user != null) {
        String displayName = buildDisplayName(user, username);
        String email =
            (user.getEmail() != null && !user.getEmail().isBlank())
                ? user.getEmail()
                : username + "@oie.local";
        return new String[] {displayName, email};
      }
    } catch (Exception e) {
      logger.debug(
          "Could not resolve user '{}' for commit author", LogSanitiser.clean(username), e);
    }
    return new String[] {fallbackName, fallbackEmail};
  }

  private static String buildDisplayName(User user, String username) {
    StringBuilder sb = new StringBuilder();
    if (user.getFirstName() != null && !user.getFirstName().isBlank()) {
      sb.append(user.getFirstName().trim());
    }
    if (user.getLastName() != null && !user.getLastName().isBlank()) {
      if (sb.length() > 0) sb.append(' ');
      sb.append(user.getLastName().trim());
    }
    if (sb.length() == 0) {
      sb.append(username);
    }
    return sb.toString();
  }

  static String username(ServerEventContext context) {
    if (context == null || context.getUserId() == null) {
      return "system";
    }
    Integer userId = context.getUserId();
    if (userId == 0) {
      return "system";
    }
    try {
      UserController userController = ControllerFactory.getFactory().createUserController();
      User user = userController.getUser(userId, null);
      if (user != null && user.getUsername() != null) {
        return user.getUsername();
      }
    } catch (Exception e) {
      logger.debug("Could not resolve username for userId {}", userId, e);
    }
    return "user" + userId;
  }
}
