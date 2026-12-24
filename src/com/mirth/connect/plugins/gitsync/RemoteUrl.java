/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits the user name and password from a Git remote URL. Works on the text alone, so that it also
 * finds them in a URL that Git cannot use.
 */
final class RemoteUrl {

  /** Matches scheme://user:password@host/path. */
  private static final Pattern WITH_SCHEME =
      Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)([^/]*)@(.*)", Pattern.DOTALL);

  /**
   * Matches scheme://user:pass/word@host/path, which Git cannot use. A host and port followed by a
   * path with an @ in it looks the same, so what follows the colon must not be a port.
   */
  private static final Pattern WITH_SLASH_IN_PASSWORD =
      Pattern.compile(
          "([a-zA-Z][a-zA-Z0-9+.-]*://)([^/?#:@\\[]+:(?!\\d{0,5}/).*)@(.*)", Pattern.DOTALL);

  /** Matches user:password@host:path. */
  private static final Pattern WITHOUT_SCHEME =
      Pattern.compile("()([^\\s/\\\\]*)@([^\\s:/]+:.*)", Pattern.DOTALL);

  private final String scheme;
  private final String userInfo;
  private final String rest;

  private RemoteUrl(String scheme, String userInfo, String rest) {
    this.scheme = scheme;
    this.userInfo = userInfo;
    this.rest = rest;
  }

  static RemoteUrl parse(String url) {
    String text = url == null ? "" : url.trim();
    for (Pattern pattern : List.of(WITH_SCHEME, WITH_SLASH_IN_PASSWORD, WITHOUT_SCHEME)) {
      Matcher matcher = pattern.matcher(text);
      if (matcher.matches()) {
        return new RemoteUrl(matcher.group(1), matcher.group(2), matcher.group(3));
      }
    }
    return new RemoteUrl("", null, text);
  }

  boolean isHttp() {
    return scheme.equalsIgnoreCase("http://") || scheme.equalsIgnoreCase("https://");
  }

  boolean hasUserInfo() {
    return userInfo != null;
  }

  /**
   * Returns true if the URL holds a user name, token or password that does not belong in it. Only
   * http and https URLs need no user name. Others do, such as git@host.
   */
  boolean hasSecret() {
    return hasUserInfo() && (isHttp() || userInfo.contains(":"));
  }

  /** Returns the user name, or an empty string. */
  String user() {
    return hasUserInfo() ? decode(rawUser()) : "";
  }

  /** Returns the password, or an empty string. */
  String password() {
    return hasUserInfo() && userInfo.contains(":")
        ? decode(userInfo.substring(userInfo.indexOf(':') + 1))
        : "";
  }

  String withoutUserInfo() {
    return scheme + rest;
  }

  /** Returns the URL with only what may stay in it. */
  String withoutSecret() {
    if (!hasUserInfo() || isHttp() || rawUser().isEmpty()) {
      return withoutUserInfo();
    }
    return scheme + rawUser() + "@" + rest;
  }

  private String rawUser() {
    int colon = userInfo.indexOf(':');
    return colon < 0 ? userInfo : userInfo.substring(0, colon);
  }

  /** Decodes %XX, or returns the text as it is if that is not possible. */
  private static String decode(String text) {
    try {
      return URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return text;
    }
  }
}
