/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync.model;

import com.thoughtworks.xstream.annotations.XStreamAlias;
import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@XStreamAlias("gitSyncStatus")
public class GitSyncStatus implements Serializable {

  private static final long serialVersionUID = 1L;

  private static final int MAX_NAMED_BRANCHES = 10;

  private boolean enabled;
  private boolean repoInitialised;
  private boolean cloning;
  private String branch;
  private String lastCommitHash;
  private Instant lastSyncTime;
  private String lastError;
  private Instant lastErrorTime;
  private int totalSyncs;
  private int totalErrors;
  private String environmentName;
  private String nodeRole;
  private int pendingChangeCount;
  private List<SyncRecord> recentRecords = new ArrayList<>();
  private List<UnpushedBranch> unpushedBranches = new ArrayList<>();

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public boolean isRepoInitialised() {
    return repoInitialised;
  }

  public void setRepoInitialised(boolean repoInitialised) {
    this.repoInitialised = repoInitialised;
  }

  /** Returns true while the plugin clones the repository, so that nothing else can use it yet. */
  public boolean isCloning() {
    return cloning;
  }

  public void setCloning(boolean cloning) {
    this.cloning = cloning;
  }

  public String getBranch() {
    return branch;
  }

  public void setBranch(String branch) {
    this.branch = branch;
  }

  public String getLastCommitHash() {
    return lastCommitHash;
  }

  public void setLastCommitHash(String lastCommitHash) {
    this.lastCommitHash = lastCommitHash;
  }

  public Instant getLastSyncTime() {
    return lastSyncTime;
  }

  public void setLastSyncTime(Instant lastSyncTime) {
    this.lastSyncTime = lastSyncTime;
  }

  public String getLastError() {
    return lastError;
  }

  public void setLastError(String lastError) {
    this.lastError = lastError;
  }

  public Instant getLastErrorTime() {
    return lastErrorTime;
  }

  public void setLastErrorTime(Instant lastErrorTime) {
    this.lastErrorTime = lastErrorTime;
  }

  public int getTotalSyncs() {
    return totalSyncs;
  }

  public void setTotalSyncs(int totalSyncs) {
    this.totalSyncs = totalSyncs;
  }

  public int getTotalErrors() {
    return totalErrors;
  }

  public void setTotalErrors(int totalErrors) {
    this.totalErrors = totalErrors;
  }

  public String getEnvironmentName() {
    return environmentName;
  }

  public void setEnvironmentName(String environmentName) {
    this.environmentName = environmentName;
  }

  public String getNodeRole() {
    return nodeRole;
  }

  public void setNodeRole(String nodeRole) {
    this.nodeRole = nodeRole;
  }

  public int getPendingChangeCount() {
    return pendingChangeCount;
  }

  public void setPendingChangeCount(int pendingChangeCount) {
    this.pendingChangeCount = pendingChangeCount;
  }

  public List<SyncRecord> getRecentRecords() {
    return recentRecords;
  }

  public void setRecentRecords(List<SyncRecord> recentRecords) {
    this.recentRecords = recentRecords;
  }

  /** Returns the branches with commits that never reached the remote. Never null. */
  public List<UnpushedBranch> getUnpushedBranches() {
    // An older server leaves the field out, and XStream does not run the initialiser.
    return unpushedBranches == null ? new ArrayList<>() : unpushedBranches;
  }

  public void setUnpushedBranches(List<UnpushedBranch> unpushedBranches) {
    this.unpushedBranches = unpushedBranches;
  }

  /** Describes the commits that never reached the remote, or returns an empty string. */
  public String unpushedWarning() {
    List<UnpushedBranch> branches = getUnpushedBranches();
    if (branches.isEmpty()) {
      return "";
    }
    StringBuilder text =
        new StringBuilder("The local clone has commits that it has no record of on the remote: ");
    for (int i = 0; i < branches.size() && i < MAX_NAMED_BRANCHES; i++) {
      text.append(i == 0 ? "" : ", ").append(branches.get(i));
    }
    if (branches.size() > MAX_NAMED_BRANCHES) {
      text.append(" and ").append(branches.size() - MAX_NAMED_BRANCHES).append(" more");
    }
    return text.append(
            ". Turning push on does not send them all: each commit sends only the branch it goes"
                + " to. The list can include a branch that was merged and deleted on the remote, so"
                + " check each one before you push or delete it.")
        .toString();
  }

  public void recordSuccess(String commitHash) {
    this.lastCommitHash = commitHash;
    this.lastSyncTime = Instant.now();
    this.totalSyncs++;
  }

  public void recordFailure(String error) {
    this.lastError = error;
    this.lastErrorTime = Instant.now();
    this.totalErrors++;
  }
}
