/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefDatabase;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.treewalk.TreeWalk;

/** Checks and changes the branches of the local clone. The caller holds the lock on the clone. */
final class Branches {

  private static final Logger logger = LogManager.getLogger(Branches.class);

  private Branches() {}

  /** Returns true if neither the clone nor, as of the last fetch, the remote has any branch. */
  static boolean none(Repository repo, String remoteName) throws IOException {
    RefDatabase refs = repo.getRefDatabase();
    return refs.getRefsByPrefix(Constants.R_HEADS).isEmpty()
        && refs.getRefsByPrefix(Constants.R_REMOTES + remoteName + "/").isEmpty();
  }

  /** Writes a commit that has no parent and no files. No branch points to it yet. */
  static ObjectId writeEmptyCommit(Repository repo, PersonIdent author) throws IOException {
    try (ObjectInserter inserter = repo.newObjectInserter()) {
      CommitBuilder commit = new CommitBuilder();
      commit.setTreeId(inserter.insert(Constants.OBJ_TREE, new byte[0]));
      commit.setAuthor(author);
      commit.setCommitter(author);
      commit.setMessage("Start the repository");
      ObjectId id = inserter.insert(commit);
      inserter.flush();
      return id;
    }
  }

  static void create(Repository repo, String branchName, ObjectId commit) throws IOException {
    RefUpdate update = repo.updateRef(Constants.R_HEADS + branchName);
    update.setExpectedOldObjectId(ObjectId.zeroId());
    update.setNewObjectId(commit);
    RefUpdate.Result result = update.update();
    if (result != RefUpdate.Result.NEW) {
      throw new IOException("Creating branch '" + branchName + "' returned " + result);
    }
  }

  /**
   * Throws if another branch stops Git from holding one with this name. Git keeps branches like
   * files in folders, so {@code work} and {@code work/alice} cannot both exist.
   */
  static void requireNameFree(Repository repo, String remoteName, String branchName)
      throws IOException {
    String remotePrefix = Constants.R_REMOTES + remoteName + "/";
    for (String prefix : new String[] {remotePrefix, Constants.R_HEADS}) {
      for (String conflict : repo.getRefDatabase().getConflictingNames(prefix + branchName)) {
        String other = conflict.substring(prefix.length());
        boolean onRemote = prefix.equals(remotePrefix);
        throw new IOException(
            "Git cannot hold branch '"
                + branchName
                + "' while branch '"
                + other
                + "' exists "
                + (onRemote ? "on the remote" : "in " + repo.getWorkTree())
                + ". Change the commit branch pattern, or "
                + (onRemote
                    ? "merge and delete '" + other + "' on the remote"
                    : "rename it there with 'git branch -m " + other + " <new name>'")
                + ". Then commit again. Your changes stay pending");
      }
    }
  }

  /** Returns true if {@code commit} is {@code tip} or one of its ancestors. */
  static boolean contains(Repository repo, ObjectId tip, ObjectId commit) throws IOException {
    if (tip.equals(commit)) {
      return true;
    }
    try (RevWalk walk = new RevWalk(repo)) {
      return walk.isMergedInto(walk.parseCommit(commit), walk.parseCommit(tip));
    }
  }

  /**
   * Returns true if {@code into} holds a path that is not on {@code from}, and merging {@code from}
   * would not delete it. That is so if the two branches parted before {@code into} got the path.
   */
  static boolean staysAfterMerge(Repository repo, ObjectId from, ObjectId into, String path)
      throws IOException {
    try (RevWalk walk = new RevWalk(repo)) {
      RevCommit source = walk.parseCommit(from);
      RevCommit target = walk.parseCommit(into);
      if (holds(repo, source, path) || !holds(repo, target, path)) {
        return false;
      }
      walk.setRevFilter(RevFilter.MERGE_BASE);
      walk.markStart(source);
      walk.markStart(target);
      RevCommit parted = walk.next();
      return parted == null || !holds(repo, parted, path);
    }
  }

  private static boolean holds(Repository repo, RevCommit commit, String path) throws IOException {
    try (TreeWalk found = TreeWalk.forPath(repo, path, commit.getTree())) {
      return found != null;
    }
  }

  /** Returns the branches that hold a path and are not merged into {@code base}. */
  static List<String> unmergedWith(
      Repository repo, Map<String, ObjectId> tips, ObjectId base, String path) {
    List<String> found = new ArrayList<>();
    for (Map.Entry<String, ObjectId> tip : tips.entrySet()) {
      try (RevWalk walk = new RevWalk(repo)) {
        RevCommit commit = walk.parseCommit(tip.getValue());
        if (holds(repo, commit, path) && !contains(repo, base, commit)) {
          found.add(tip.getKey());
        }
      } catch (IOException e) {
        // One damaged branch must not stop work on the others.
        logger.warn(
            "Could not read branch {}: {}", LogSanitiser.clean(tip.getKey()), e.getMessage());
      }
    }
    return found;
  }

  /**
   * Says why deletions stay pending and how to complete them.
   *
   * @param kept each deleted artefact, with the branches that still hold it
   * @param hash the commit that was made, or null
   */
  static String explainKeptDeletions(
      Map<String, List<String>> kept, String hash, String base, String target) {
    List<String> details = new ArrayList<>();
    Set<String> others = new TreeSet<>();
    kept.forEach(
        (name, branches) -> {
          others.addAll(branches);
          details.add(name + " is still on " + String.join(", ", branches));
        });
    List<String> steps = new ArrayList<>();
    if (others.remove(base)) {
      steps.add(
          "Merge '" + base + "' into '" + target + "', or merge '" + target + "' and delete it");
    }
    if (!others.isEmpty()) {
      steps.add("Merge or delete " + String.join(", ", others));
    }
    return (hash == null
            ? "Nothing was committed"
            : "Committed what changed (" + GitRepoManager.shortHash(hash) + ")")
        + ". A deletion stays pending, because a merge would leave the artefact in Git or bring it"
        + " back: "
        + String.join("; ", details)
        + ". "
        + String.join(". ", steps)
        + ". Then commit again. To drop the deletion, click Discard All";
  }

  /** Deletes what the clone remembers of the branches on the remote. */
  static void deleteTracking(Repository repo, String remoteName) throws IOException {
    for (Ref stale :
        repo.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES + remoteName + "/")) {
      RefUpdate delete = repo.updateRef(stale.getName(), true);
      delete.setForceUpdate(true);
      RefUpdate.Result result = delete.delete();
      if (repo.exactRef(stale.getName()) != null) {
        throw new IOException(
            "Could not change the remote URL, because deleting "
                + stale.getName()
                + " returned "
                + result);
      }
    }
  }
}
