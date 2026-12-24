/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync.model;

import com.thoughtworks.xstream.annotations.XStreamAlias;
import java.io.Serializable;

/** A local branch with commits that the clone has no record of the remote ever holding. */
@XStreamAlias("unpushedBranch")
public class UnpushedBranch implements Serializable {

  private static final long serialVersionUID = 1L;

  private String name;

  /** Null if the clone is damaged and the commits could not be counted. */
  private Integer commits;

  public UnpushedBranch() {}

  public UnpushedBranch(String name, Integer commits) {
    this.name = name;
    this.commits = commits;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public Integer getCommits() {
    return commits;
  }

  public void setCommits(Integer commits) {
    this.commits = commits;
  }

  @Override
  public String toString() {
    if (commits == null) {
      return name + " (could not count its commits)";
    }
    return name + " (" + commits + (commits == 1 ? " commit)" : " commits)");
  }
}
