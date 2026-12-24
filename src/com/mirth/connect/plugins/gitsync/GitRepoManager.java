/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.plugins.gitsync.model.UnpushedBranch;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.api.AddCommand;
import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.RmCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.StatusCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.TreeWalk;

/**
 * Manages the local Git repository lifecycle and operations.
 *
 * <p>All Git operations are serialised via a fair ReentrantLock to prevent concurrent modification
 * issues when multiple users save channels simultaneously.
 */
public class GitRepoManager {

  private static final Logger logger = LogManager.getLogger(GitRepoManager.class);

  /** Short commit hash length used everywhere we display or log a hash. */
  public static final int SHORT_HASH_LEN = 8;

  /**
   * Key in the branch's section of the local Git config. It records the last local tip that the
   * remote is known to have held, as {@code <commit hash> <remote URL without credentials>}.
   */
  private static final String PUSHED_KEY = "oieGitSyncPushed";

  /**
   * Key in the branch's section of the local Git config. It records the commit that the plugin made
   * the branch from. A branch still at that commit holds no work.
   */
  private static final String START_KEY = "oieGitSyncStart";

  private final CloneAwareLock gitLock = new CloneAwareLock();
  private final Path repoPath;
  private final CloneFolder folder;

  private Git git;
  private String remoteName = "origin";
  private String branch = "main";
  private String authorName = "OIE Git Sync";
  private String authorEmail = "gitsync@oie.local";
  private boolean pushEnabled = true;
  private int pushRetryCount = 3;
  private long pushRetryDelayMs = 2000;
  private CredentialsProvider credentialsProvider;

  /** Why nothing may contact the remote, or null. */
  private String remoteRefusal;

  private boolean remoteExpected;
  private int remoteTimeoutSeconds = GitSyncProperties.DEFAULT_REMOTE_TIMEOUT_SECONDS;
  private volatile boolean closed;

  public GitRepoManager(Path repoPath) {
    this.repoPath = repoPath;
    this.folder = new CloneFolder(repoPath);
  }

  /**
   * Initialises or opens the local Git repository. If a remoteUrl is provided and the repo does not
   * exist, it will be cloned. If the repo exists, it will be opened. If neither, a new repo will be
   * initialised.
   */
  public void init(String remoteUrl) throws GitAPIException, IOException {
    gitLock.lock();
    try {
      requireOpen();
      File repoDir = repoPath.toFile();
      remoteExpected = remoteUrl != null && !remoteUrl.isBlank();

      if (folder.hasRepository()) {
        logger.info("Opening existing Git repository at {}", repoPath);
        folder.recover();
        git = Git.open(repoDir);
        useNoSymlinks();

        // Ensure remote is configured (may have been added after initial init)
        if (remoteUrl != null && !remoteUrl.isBlank()) {
          try {
            ensureRemote(remoteUrl);
          } catch (GitAPIException
              | IOException
              | java.net.URISyntaxException
              | RuntimeException e) {
            // Stay uninitialised, so that nothing goes to the old remote.
            git.close();
            git = null;
            throw e;
          }
        }
      } else if (remoteUrl != null && !remoteUrl.isBlank()) {
        folder.requireUnused();
        cloneToStaging(remoteUrl);
        folder.install();
        openClone();
      } else {
        logger.info("Initialising new Git repository at {}", repoPath);
        Files.createDirectories(repoPath);
        git = Git.init().setDirectory(repoDir).setInitialBranch(branch).call();
        useNoSymlinks();
      }

      logger.info("Git repository ready at {}", repoPath);
    } catch (GitAPIException | java.net.URISyntaxException e) {
      throw new IOException("Failed to initialise Git repository at " + repoPath, e);
    } finally {
      gitLock.unlock();
    }
  }

  /**
   * Returns true if two commits have an ancestor in common. A commit of another repository has
   * none, even if the clone still holds it, and neither has a commit that the clone does not hold.
   */
  boolean sharesHistory(String commit, String otherCommit) throws IOException {
    gitLock.lock();
    try (RevWalk walk = new RevWalk(git.getRepository())) {
      walk.setRevFilter(RevFilter.MERGE_BASE);
      walk.markStart(walk.parseCommit(ObjectId.fromString(commit)));
      walk.markStart(walk.parseCommit(ObjectId.fromString(otherCommit)));
      return walk.next() != null;
    } catch (MissingObjectException e) {
      return false;
    } finally {
      gitLock.unlock();
    }
  }

  /**
   * Makes Git check out a symbolic link as a small text file. Otherwise a link in the repository
   * could make the plugin read or replace a file outside the clone. Removes the links that an
   * earlier version checked out, and the next operation puts the text files in their place. Other
   * links in the folder stay, because Git did not make them.
   */
  private void useNoSymlinks() throws IOException {
    StoredConfig config = git.getRepository().getConfig();
    if (!config.getBoolean("core", "symlinks", true)) {
      return;
    }
    DirCache tracked = git.getRepository().readDirCache();
    for (int i = 0; i < tracked.getEntryCount(); i++) {
      if (FileMode.SYMLINK.equals(tracked.getEntry(i).getFileMode())) {
        Path link = repoPath.resolve(tracked.getEntry(i).getPathString());
        if (Files.isSymbolicLink(link)) {
          Files.delete(link);
        }
      }
    }
    config.setBoolean("core", null, "symlinks", false);
    config.save();
  }

  /**
   * Runs the given action while holding the repository lock. Used by promotion to keep the working
   * tree stable across the whole detect-and-read phase: without this, a concurrent commitToBranch
   * could check out a feature branch between the fetch and the file reads, and promotion would
   * import unreviewed feature-branch content. The lock is reentrant, so the action may call other
   * GitRepoManager operations freely.
   */
  public <T> T withRepoLock(java.util.concurrent.Callable<T> action) throws Exception {
    gitLock.lock();
    try {
      return action.call();
    } finally {
      gitLock.unlock();
    }
  }

  /**
   * Commits staged changes to a target feature branch and pushes.
   *
   * <p>Steps: 1. Fetch from remote 2. Checkout base branch, reset to origin/<base> (clean starting
   * state) 3. Resolve target branch (checkout existing or create new from current HEAD) 4. Apply
   * file operations: copy in MODIFY files, delete DELETE files 5. Stage additions/removals 6.
   * Commit with the given message 7. Push to the target feature branch 8. Checkout base branch
   * again (leave local repo in known state)
   *
   * <p>With push enabled and a remote configured, a normal return means the remote has every commit
   * on the branch, including any made earlier with push disabled. If the push fails, the call
   * undoes its own commit and throws, so the caller must keep the changes and try again.
   *
   * @param targetBranch the feature branch to commit to (e.g. "gitsync/admin/2026-04-10")
   * @param fileOperations callback that applies file changes to the main working tree. Called after
   *     the target branch is checked out, before staging. Receives the repo root path.
   * @param pathsToAdd relative paths to stage (matches files the callback wrote/updated)
   * @param pathsToRemove relative paths to remove from the working tree and index
   * @param message commit message
   * @return the hash of the commit made or pushed, or null if there was nothing to commit or push
   */
  public String commitToBranch(
      String targetBranch,
      FileOperationCallback fileOperations,
      List<String> pathsToAdd,
      List<String> pathsToRemove,
      String message)
      throws GitAPIException, IOException {
    return commitToBranch(
        targetBranch, fileOperations, pathsToAdd, pathsToRemove, message, null, null);
  }

  public String commitToBranch(
      String targetBranch,
      FileOperationCallback fileOperations,
      List<String> pathsToAdd,
      List<String> pathsToRemove,
      String message,
      String commitAuthorName,
      String commitAuthorEmail)
      throws GitAPIException, IOException {
    gitLock.lock();
    try {
      if (pushEnabled && remoteExpected && !hasRemote()) {
        throw new IOException(
            "The local clone has no remote called '" + remoteName + "', so nothing can be pushed");
      }
      if (!pushEnabled && hasRemote() && targetBranch.equals(branch)) {
        // Every operation resets the local base branch to the remote one, which would lose the
        // commit.
        throw new IOException(
            "Cannot commit to the base branch '"
                + branch
                + "' while push is off. Change the branch pattern or turn push on");
      }

      if (hasRemote()) {
        logger.debug("Fetching from '{}' (with prune)...", remoteName);
        fetchAndPrune();
      }

      boolean existed = git.getRepository().exactRef("refs/heads/" + targetBranch) != null;
      String hash;
      try {
        hash =
            commitAndPush(
                targetBranch,
                fileOperations,
                pathsToAdd,
                pathsToRemove,
                message,
                commitAuthorName,
                commitAuthorEmail);
      } catch (GitAPIException | IOException | RuntimeException e) {
        try {
          checkoutBaseBranch();
          if (!existed) {
            deleteUnusedBranch(targetBranch);
          }
        } catch (GitAPIException | IOException | RuntimeException restore) {
          logger.error("Could not return to the base branch after a failed commit", restore);
          e.addSuppressed(restore);
        }
        throw e;
      }

      // Step 8: return to base branch
      checkoutBaseBranch();
      if (!existed) {
        deleteUnusedBranch(targetBranch);
      }
      return hash;
    } finally {
      gitLock.unlock();
    }
  }

  /** Steps 2 to 7 of {@link #commitToBranch}. Leaves the target branch checked out. */
  private String commitAndPush(
      String targetBranch,
      FileOperationCallback fileOperations,
      List<String> pathsToAdd,
      List<String> pathsToRemove,
      String message,
      String commitAuthorName,
      String commitAuthorEmail)
      throws GitAPIException, IOException {
    if (Branches.none(git.getRepository(), remoteName)) {
      startBaseBranch();
    }

    // Step 2: checkout base branch and reset to origin/<base>
    checkoutBaseBranch();

    // Step 3: resolve target branch
    ObjectId start = checkoutOrCreateBranch(targetBranch);

    // Step 4: apply file operations from the pending directory to the main working tree
    if (fileOperations != null) {
      fileOperations.apply(repoPath);
    }

    requireOnBranch(targetBranch, start);

    // Step 5: stage changes
    if (pathsToRemove != null && !pathsToRemove.isEmpty()) {
      RmCommand rm = git.rm();
      for (String path : pathsToRemove) {
        rm.addFilepattern(path);
      }
      try {
        rm.call();
      } catch (GitAPIException e) {
        logger.warn("Failed to rm some paths: {}", e.getMessage());
      }
    }
    if (pathsToAdd != null && !pathsToAdd.isEmpty()) {
      AddCommand add = git.add();
      for (String path : pathsToAdd) {
        add.addFilepattern(path);
      }
      add.call();

      // JGit's AddCommand stages new and modified files but not deletions. When the callback
      // removed files under an added prefix (e.g. a full sync re-serialising a directory that
      // previously contained a since-deleted channel), stage those deletions explicitly so the
      // commit reflects the removal.
      Status addStatus = git.status().call();
      List<String> missingUnderPrefixes = new ArrayList<>();
      for (String missing : addStatus.getMissing()) {
        for (String prefix : pathsToAdd) {
          if (missing.equals(prefix) || missing.startsWith(prefix + "/")) {
            missingUnderPrefixes.add(missing);
            break;
          }
        }
      }
      if (!missingUnderPrefixes.isEmpty()) {
        RmCommand rmMissing = git.rm();
        for (String path : missingUnderPrefixes) {
          rmMissing.addFilepattern(path);
        }
        rmMissing.call();
      }
    }

    // Check if there's anything to commit
    Status status = git.status().call();
    if (status.getChanged().isEmpty()
        && status.getAdded().isEmpty()
        && status.getRemoved().isEmpty()
        && status.getMissing().isEmpty()) {
      logger.debug("Nothing to commit on branch {}", targetBranch);
      // Commits made while push was off, or by a process that stopped before its push, may still
      // need to go.
      if (pushEnabled && hasRemote() && !contains(remoteTip(targetBranch), start)) {
        logger.info(
            "Pushing commits on {} that the remote does not have ({})",
            LogSanitiser.clean(targetBranch),
            shortHash(start.getName()));
        pushBranch(targetBranch, start);
        return start.getName();
      }
      return null;
    }

    // Step 6: commit
    String effectiveAuthorName =
        (commitAuthorName != null && !commitAuthorName.isBlank()) ? commitAuthorName : authorName;
    String effectiveAuthorEmail =
        (commitAuthorEmail != null && !commitAuthorEmail.isBlank())
            ? commitAuthorEmail
            : authorEmail;
    RevCommit commit =
        git.commit()
            .setMessage(message)
            .setAuthor(effectiveAuthorName, effectiveAuthorEmail)
            .setCommitter(authorName, authorEmail)
            .call();
    requireOnBranch(targetBranch, commit);
    String hash = commit.getName();
    logger.info(
        "Committed to {} as {} <{}>: {} ({})",
        LogSanitiser.clean(targetBranch),
        LogSanitiser.clean(effectiveAuthorName),
        LogSanitiser.clean(effectiveAuthorEmail),
        LogSanitiser.clean(message),
        shortHash(hash));

    // Step 7: push
    if (pushEnabled && hasRemote()) {
      try {
        pushBranch(targetBranch, commit);
      } catch (GitAPIException | RuntimeException e) {
        undoCommit(targetBranch, commit, start, e);
        throw e;
      }
    }
    return hash;
  }

  /**
   * Gives a repository without commits an empty first one on the base branch, so that the target
   * branch has something to build on and to merge into. The remote gets it first, so that a failed
   * push leaves nothing behind.
   */
  private void startBaseBranch() throws GitAPIException, IOException {
    if (hasRemote() && !pushEnabled) {
      throw new IOException(
          "The remote has no commits. Turn push on, or add a first commit to branch '"
              + branch
              + "' there");
    }
    Repository repo = git.getRepository();
    ObjectId first = Branches.writeEmptyCommit(repo, new PersonIdent(authorName, authorEmail));
    if (hasRemote()) {
      pushBranch(branch, first);
    }
    Branches.create(repo, branch, first);
  }

  /**
   * Puts the checked-out branch back to {@code start} after the push of {@code commit} failed. If
   * that is not possible, the commit stays on the local branch, where the next commit to the branch
   * pushes it, and the thrown exception says so.
   */
  private void undoCommit(String branchName, ObjectId commit, ObjectId start, Exception pushFailure)
      throws IOException {
    Exception cause = null;
    try {
      git.reset().setMode(ResetCommand.ResetType.HARD).setRef(start.getName()).call();
    } catch (GitAPIException | RuntimeException e) {
      cause = e;
    }
    Ref local = git.getRepository().exactRef("refs/heads/" + branchName);
    if (local != null && start.equals(local.getObjectId())) {
      if (cause != null) {
        // The branch is back. Only the files are not, and returning to the base branch resets them.
        logger.warn("Could not reset the files after a failed push", cause);
      }
      return;
    }
    IOException failure =
        new IOException(
            "The push failed ("
                + pushFailure.getMessage()
                + "), and commit "
                + shortHash(commit.getName())
                + " could not be undone. It stays on local branch '"
                + branchName
                + "', and the next commit to that branch pushes it",
            pushFailure);
    if (cause != null) {
      failure.addSuppressed(cause);
    }
    logger.error("Could not undo a commit after a failed push", failure);
    throw failure;
  }

  /**
   * Deletes a branch that the current call created, if it is still at the commit it was made from.
   * A branch with any commit of its own stays. A failure is harmless, because the start record also
   * marks the branch as holding no work.
   */
  private void deleteUnusedBranch(String branchName) {
    try {
      Repository repo = git.getRepository();
      ObjectId start = startTip(branchName);
      Ref local = repo.exactRef("refs/heads/" + branchName);
      if (start == null || local == null || !start.equals(local.getObjectId())) {
        return;
      }
      RefUpdate delete = repo.updateRef(local.getName());
      delete.setExpectedOldObjectId(start);
      delete.setForceUpdate(true);
      RefUpdate.Result result = delete.delete();
      if (result != RefUpdate.Result.FORCED) {
        throw new IOException("Delete returned " + result);
      }
      StoredConfig config = repo.getConfig();
      config.unsetSection("branch", branchName);
      config.save();
    } catch (IOException | RuntimeException e) {
      logger.warn("Could not delete unused branch {}", LogSanitiser.clean(branchName), e);
    }
  }

  /**
   * Callback interface for applying file operations during a branch commit. The callback runs while
   * the repository is checked out on the target branch, with the lock held, just before staging.
   */
  @FunctionalInterface
  public interface FileOperationCallback {
    void apply(Path repoPath) throws IOException;
  }

  /**
   * Fetches from the remote and prunes branches deleted there. A fetch replaces what the clone
   * knows about the remote, so first note which local branches the remote has already held in full.
   */
  private void fetchAndPrune() throws GitAPIException, IOException {
    requireRemoteAllowed();
    recordPushedBranches();
    git.fetch()
        .setRemote(remoteName)
        .setCredentialsProvider(credentialsProvider)
        .setTimeout(remoteTimeoutSeconds)
        .setRemoveDeletedRefs(true)
        .call();
  }

  /** Records the tip of each local branch whose commits are all on its remote-tracking branch. */
  private void recordPushedBranches() throws IOException {
    Repository repo = git.getRepository();
    StoredConfig config = repo.getConfig();
    boolean changed = false;
    for (Ref local : repo.getRefDatabase().getRefsByPrefix("refs/heads/")) {
      String branchName = local.getName().substring("refs/heads/".length());
      Ref tracking = repo.exactRef("refs/remotes/" + remoteName + "/" + branchName);
      ObjectId tip = local.getObjectId();
      if (branchName.equals(branch) || tracking == null || tip.equals(pushedTip(branchName))) {
        continue;
      }
      try {
        if (contains(tracking.getObjectId(), tip)) {
          config.setString("branch", branchName, PUSHED_KEY, tip.getName() + " " + remoteUrl());
          changed = true;
        }
      } catch (IOException e) {
        // One damaged branch must not stop work on the others.
        logger.warn("Could not read local branch {}: {}", branchName, e.getMessage());
      }
    }
    if (changed) {
      config.save();
    }
  }

  /** Returns the last tip of this branch that the current remote is known to have held, or null. */
  private ObjectId pushedTip(String branchName) {
    String value = git.getRepository().getConfig().getString("branch", branchName, PUSHED_KEY);
    if (value == null) {
      return null;
    }
    String[] parts = value.split(" ", 2);
    return parts.length == 2 && parts[1].equals(remoteUrl()) && ObjectId.isId(parts[0])
        ? ObjectId.fromString(parts[0])
        : null;
  }

  /** Returns the commit that the plugin made this branch from, or null if there is no record. */
  private ObjectId startTip(String branchName) {
    String value = git.getRepository().getConfig().getString("branch", branchName, START_KEY);
    return value != null && ObjectId.isId(value) ? ObjectId.fromString(value) : null;
  }

  private String remoteUrl() {
    return sanitiseUrl(git.getRepository().getConfig().getString("remote", remoteName, "url"));
  }

  /**
   * Returns the tip of the branch on the remote, or of the base branch if the remote has no such
   * branch. Expects a fetch and {@link #checkoutBaseBranch} to have brought both up to date.
   */
  private ObjectId remoteTip(String branchName) throws IOException {
    Repository repo = git.getRepository();
    Ref remoteRef = repo.exactRef("refs/remotes/" + remoteName + "/" + branchName);
    if (remoteRef != null) {
      return remoteRef.getObjectId();
    }
    Ref baseRef = repo.exactRef("refs/heads/" + branch);
    if (baseRef == null) {
      throw new IOException("Base branch '" + branch + "' has no commits yet");
    }
    return baseRef.getObjectId();
  }

  private boolean contains(ObjectId tip, ObjectId commit) throws IOException {
    return Branches.contains(git.getRepository(), tip, commit);
  }

  private void checkoutBaseBranch() throws GitAPIException, IOException {
    // A previous commitToBranch may have failed mid-flight (e.g. push exhaustion or an IOException
    // from the file-operations callback), leaving the repo on the feature branch with a dirty
    // working tree. A plain checkout would then fail with a CheckoutConflictException and wedge
    // every subsequent commit, so discard any local modifications first.
    if (git.getRepository().resolve("HEAD") != null) {
      git.reset().setMode(ResetCommand.ResetType.HARD).call();
    }
    deleteLeftovers();
    if (!("refs/heads/" + branch).equals(git.getRepository().getFullBranch())) {
      if (git.getRepository().exactRef("refs/heads/" + branch) == null) {
        // Local base branch doesn't exist yet - create it tracking the remote
        String remoteRef = "refs/remotes/" + remoteName + "/" + branch;
        if (git.getRepository().exactRef(remoteRef) == null) {
          throw new IOException("Base branch '" + branch + "' does not exist locally or on remote");
        }
        git.branchCreate()
            .setName(branch)
            .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK)
            .setStartPoint(remoteRef)
            .call();
      }
      checkoutLocal(branch);
    }
    // Reset hard to remote tip if we have a remote
    if (hasRemote()) {
      Ref remoteRef = git.getRepository().findRef("refs/remotes/" + remoteName + "/" + branch);
      if (remoteRef != null) {
        git.reset().setMode(ResetCommand.ResetType.HARD).setRef(remoteRef.getName()).call();
      }
    }
  }

  /** Checks out a local branch by its full name, because a tag can have the same short name. */
  private void checkoutLocal(String branchName) throws GitAPIException {
    git.checkout().setName("refs/heads/" + branchName).call();
  }

  /** Throws unless the branch is checked out at the given commit. */
  private void requireOnBranch(String branchName, ObjectId tip) throws IOException {
    Repository repo = git.getRepository();
    String name = "refs/heads/" + branchName;
    Ref ref = repo.exactRef(name);
    if (!name.equals(repo.getFullBranch()) || ref == null || !tip.equals(ref.getObjectId())) {
      throw new IOException(
          "Something else changed the local clone during the commit, so nothing was pushed. Your"
              + " changes stay pending. Check that no other program or server uses "
              + repoPath
              + ", then commit again");
    }
  }

  /**
   * Deletes files in the synced folders that Git does not track. A commit that stopped part-way
   * leaves them, and an import would read them. Expects the index to match the checked-out commit.
   */
  private void deleteLeftovers() throws GitAPIException, IOException {
    StatusCommand command = git.status();
    ArtifactSerializer.SYNCED_FOLDERS.forEach(command::addPath);
    Status status = command.call();
    Set<String> leftovers = new HashSet<>(status.getUntracked());
    leftovers.addAll(status.getIgnoredNotInIndex());
    for (String leftover : leftovers) {
      FileUtils.deleteRecursively(repoPath.resolve(leftover));
      logger.info("Deleted {}, which an earlier operation left", LogSanitiser.clean(leftover));
    }
  }

  /**
   * Checks out the target branch at the commit to build on, and returns that commit. Expects the
   * base branch to be checked out and up to date.
   */
  private ObjectId checkoutOrCreateBranch(String branchName) throws GitAPIException, IOException {
    Repository repo = git.getRepository();
    Branches.requireNameFree(repo, remoteName, branchName);
    Ref localRef = repo.exactRef("refs/heads/" + branchName);
    ObjectId local = localRef == null ? null : localRef.getObjectId();

    ObjectId start;
    try {
      start = chooseStart(branchName, local);
    } catch (MissingObjectException e) {
      throw new IOException(
          "Local branch '"
              + branchName
              + "' is damaged: "
              + e.getMessage()
              + ". Commits made with push off may exist only on that branch, so first copy "
              + repoPath
              + ". Then delete the branch with 'git update-ref -d refs/heads/"
              + branchName
              + "' and commit again. The changes in this commit stay pending",
          e);
    }

    if (!start.equals(local)) {
      if (local != null) {
        logger.info(
            "Moving local branch {} from {} to {}. The remote has, or once had, all its commits",
            LogSanitiser.clean(branchName),
            shortHash(local.getName()),
            shortHash(start.getName()));
      }
      StoredConfig config = repo.getConfig();
      boolean onRemote = repo.exactRef("refs/remotes/" + remoteName + "/" + branchName) != null;
      if (local == null || !onRemote) {
        // Recorded first, so that a stop at any point leaves a branch known to hold no work.
        config.setString("branch", branchName, START_KEY, start.getName());
        config.save();
      }
      git.branchCreate().setName(branchName).setStartPoint(start.getName()).setForce(true).call();
      if (config.getString("branch", branchName, PUSHED_KEY) != null) {
        config.unset("branch", branchName, PUSHED_KEY);
        config.save();
      }
    }
    checkoutLocal(branchName);
    requireOnBranch(branchName, start);
    logger.debug("Checked out branch {}", branchName);
    return start;
  }

  /**
   * Chooses the commit to build on. Never drops a local commit that the remote has not held, and
   * never combines or replays history: if that would be needed, throws.
   */
  private ObjectId chooseStart(String branchName, ObjectId local) throws IOException {
    if (local == null || local.equals(startTip(branchName))) {
      return remoteTip(branchName);
    }
    if (!hasRemote()) {
      return local;
    }
    // If the remote branch is gone, it was merged and deleted, or never pushed.
    ObjectId remote = remoteTip(branchName);
    ObjectId pushed = pushedTip(branchName);
    if (local.equals(pushed) || contains(remote, local)) {
      return remote;
    }

    // The local branch has commits that never reached the remote.
    if (!pushEnabled) {
      return local;
    }
    boolean onRemote =
        git.getRepository().exactRef("refs/remotes/" + remoteName + "/" + branchName) != null;
    // A record of a commit that the clone does not have proves nothing, so ignore it.
    boolean remoteKeptItsCommits =
        pushed == null
            || !git.getRepository().getObjectDatabase().has(pushed)
            || contains(remote, pushed);
    if (remoteKeptItsCommits && (!onRemote || contains(local, remote))) {
      return local;
    }
    throw new IOException(
        "Local branch '"
            + branchName
            + "' has commits that never reached the remote, and the remote branch has changed"
            + " since. Rename the local branch in "
            + repoPath
            + " with 'git branch -m "
            + branchName
            + " "
            + branchName
            + "-local', then commit again. The renamed branch keeps those commits, and your changes"
            + " stay pending");
  }

  private void pushBranch(String branchName, ObjectId tip) throws GitAPIException {
    GitAPIException lastException = null;
    int attempts = Math.max(1, pushRetryCount);
    for (int attempt = 1; attempt <= attempts; attempt++) {
      try {
        requireAccepted(
            git.push()
                .setRemote(remoteName)
                .add(tip.getName() + ":refs/heads/" + branchName)
                .setCredentialsProvider(credentialsProvider)
                .setTimeout(remoteTimeoutSeconds)
                .call());
        logger.debug("Push of {} succeeded on attempt {}", branchName, attempt);
        return;
      } catch (GitAPIException e) {
        lastException = e;
        logger.warn(
            "Push attempt {}/{} for {} failed: {}", attempt, attempts, branchName, e.getMessage());
        if (closed) {
          throw e;
        }
        if (attempt < attempts) {
          try {
            Thread.sleep(computeRetryDelayMs(attempt));
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw e;
          }
        }
      }
    }
    logger.error("Push of {} failed after {} attempts", branchName, attempts, lastException);
    throw lastException;
  }

  /**
   * Throws unless the remote confirmed the push. JGit reports a rejected ref only in the result,
   * not as an exception.
   */
  private static void requireAccepted(Iterable<PushResult> results) throws TransportException {
    boolean confirmed = false;
    for (PushResult result : results) {
      for (RemoteRefUpdate update : result.getRemoteUpdates()) {
        RemoteRefUpdate.Status status = update.getStatus();
        if (status != RemoteRefUpdate.Status.OK && status != RemoteRefUpdate.Status.UP_TO_DATE) {
          String detail = update.getMessage() == null ? "" : ": " + update.getMessage();
          throw new TransportException(
              "Remote did not accept " + update.getRemoteName() + " (" + status + ")" + detail);
        }
        confirmed = true;
      }
    }
    if (!confirmed) {
      throw new TransportException("Remote did not confirm the push");
    }
  }

  private static final long MAX_RETRY_DELAY_MS = 30_000;

  /**
   * Computes the retry delay for the given attempt using exponential backoff: {@code
   * pushRetryDelayMs * 2^(attempt-1)}, capped at 30 seconds.
   *
   * <p>Package-private for testability.
   */
  long computeRetryDelayMs(int attempt) {
    long delay = pushRetryDelayMs * (1L << (attempt - 1));
    return Math.min(delay, MAX_RETRY_DELAY_MS);
  }

  /**
   * Tests connectivity to the remote by performing a ls-remote. Returns a success message or throws
   * on failure.
   */
  public String testConnection() throws Exception {
    gitLock.lock();
    try {
      if (!hasRemote()) {
        throw new IllegalStateException("No remote configured");
      }
      requireRemoteAllowed();
      var refs =
          git.lsRemote()
              .setRemote(remoteName)
              .setCredentialsProvider(credentialsProvider)
              .setTimeout(remoteTimeoutSeconds)
              .setHeads(true)
              .call();
      return "Connected successfully. Found " + refs.size() + " remote branch(es).";
    } finally {
      gitLock.unlock();
    }
  }

  /**
   * Returns a list of changed file paths between two commits (or since the beginning if fromCommit
   * is null). Only returns paths under the given prefix (e.g. "channels/").
   */
  public List<String> getChangedPaths(String fromCommitHash, String toCommitHash, String pathPrefix)
      throws IOException, GitAPIException {
    gitLock.lock();
    try {
      Repository repo = git.getRepository();
      List<String> paths = new ArrayList<>();

      try (ObjectReader reader = repo.newObjectReader();
          RevWalk revWalk = new RevWalk(repo)) {
        // Resolve the "to" commit (HEAD if not specified)
        ObjectId toId =
            toCommitHash != null && !toCommitHash.isBlank()
                ? repo.resolve(toCommitHash)
                : repo.resolve("HEAD");
        if (toId == null) {
          return paths;
        }
        RevCommit toCommit = revWalk.parseCommit(toId);
        RevTree toTree = toCommit.getTree();
        CanonicalTreeParser newTreeParser = new CanonicalTreeParser();
        newTreeParser.reset(reader, toTree);

        CanonicalTreeParser oldTreeParser = new CanonicalTreeParser();
        if (fromCommitHash != null && !fromCommitHash.isBlank()) {
          ObjectId fromId = repo.resolve(fromCommitHash);
          if (fromId != null) {
            RevCommit fromCommit = revWalk.parseCommit(fromId);
            oldTreeParser.reset(reader, fromCommit.getTree());
          }
        }
        // If fromCommit is null, oldTreeParser is empty - meaning everything in toTree is "new"

        List<DiffEntry> diffs =
            git.diff().setOldTree(oldTreeParser).setNewTree(newTreeParser).call();

        for (DiffEntry diff : diffs) {
          String path =
              diff.getChangeType() == DiffEntry.ChangeType.DELETE
                  ? diff.getOldPath()
                  : diff.getNewPath();
          if (pathPrefix == null || path.startsWith(pathPrefix)) {
            paths.add(path);
          }
        }
      }

      return paths;
    } finally {
      gitLock.unlock();
    }
  }

  /**
   * Fetches from remote and resets the local branch to match the remote. Used by promotion to get
   * the latest approved state from Git.
   */
  public String fetchAndReset() throws GitAPIException, IOException {
    return fetchAndReset(null);
  }

  /**
   * Fetches from remote and resets the working tree to the given commit, or to the remote tip of
   * the base branch when {@code targetCommitHash} is null/blank. Promotion uses the pinned variant
   * so the files it reads from the working tree belong to the commit being promoted, not to
   * whatever HEAD has since moved to.
   *
   * @return the full hash of the commit the working tree now reflects
   */
  public String fetchAndReset(String targetCommitHash) throws GitAPIException, IOException {
    gitLock.lock();
    try {
      if (hasRemote()) {
        logger.info("Fetching from remote '{}' (with prune)...", remoteName);
        fetchAndPrune();
      }

      // A stopped process can leave a feature branch checked out, and the resets below move
      // whichever branch that is.
      checkoutBaseBranch();

      if (targetCommitHash != null && !targetCommitHash.isBlank()) {
        ObjectId target = requireOnBase(targetCommitHash.trim());
        if (git.getRepository().exactRef("refs/remotes/" + remoteName + "/" + branch) != null) {
          git.reset().setMode(ResetCommand.ResetType.HARD).setRef(target.getName()).call();
        } else {
          // Only the local base branch holds its commits, so leave it where it is.
          git.checkout().setName(target.getName()).call();
        }
        logger.info("Reset working tree to pinned commit {}", shortHash(target.getName()));
        return target.getName();
      }

      if (hasRemote()) {
        ObjectId remoteHead =
            git.getRepository().resolve("refs/remotes/" + remoteName + "/" + branch);
        if (remoteHead != null) {
          git.reset().setMode(ResetCommand.ResetType.HARD).setRef(remoteHead.getName()).call();
          logger.info(
              "Reset local branch to {}/{} ({})",
              remoteName,
              branch,
              shortHash(remoteHead.getName()));
          return remoteHead.getName();
        } else {
          logger.warn(
              "No remote tracking branch found for {}/{}, using local HEAD", remoteName, branch);
        }
      }
      return getLatestCommitHash();
    } finally {
      gitLock.unlock();
    }
  }

  /** Returns the commit if this is its full hash and the base branch contains it. */
  private ObjectId requireOnBase(String hash) throws IOException {
    if (!ObjectId.isId(hash)) {
      throw new IOException("'" + hash + "' is not a full 40-character commit hash");
    }
    ObjectId commit = ObjectId.fromString(hash);
    try {
      if (contains(remoteTip(branch), commit)) {
        return commit;
      }
    } catch (MissingObjectException | IncorrectObjectTypeException e) {
      logger.debug("Commit {} is not in the clone", hash, e);
    }
    throw new IOException("Commit " + hash + " is not on the base branch '" + branch + "'");
  }

  /**
   * Returns the content of a file as it was in a commit, or null if the commit does not have it.
   * Throws if the clone does not have the commit.
   */
  public String readFile(String commitHash, String path) throws IOException {
    gitLock.lock();
    try {
      Repository repo = git.getRepository();
      try (RevWalk walk = new RevWalk(repo)) {
        RevCommit commit = walk.parseCommit(ObjectId.fromString(commitHash));
        try (TreeWalk file = TreeWalk.forPath(repo, path, commit.getTree())) {
          return file == null
              ? null
              : new String(repo.open(file.getObjectId(0)).getBytes(), StandardCharsets.UTF_8);
        }
      }
    } finally {
      gitLock.unlock();
    }
  }

  /**
   * Returns the local branches with commits that the clone has no record of on the remote. Reads
   * the clone only, so it knows what the remote held at the last fetch or push. Returns none if
   * there is no remote.
   */
  public List<UnpushedBranch> getUnpushedBranches() throws IOException {
    gitLock.lock();
    try {
      List<UnpushedBranch> unpushed = new ArrayList<>();
      if (!hasRemote()) {
        return unpushed;
      }
      Repository repo = git.getRepository();
      List<Ref> locals = repo.getRefDatabase().getRefsByPrefix("refs/heads/");
      Set<ObjectId> onRemote = new HashSet<>();
      for (Ref tracking :
          repo.getRefDatabase().getRefsByPrefix("refs/remotes/" + remoteName + "/")) {
        onRemote.add(tracking.getObjectId());
      }
      for (Ref local : locals) {
        // Covers a branch that was merged by squash and then deleted on the remote.
        onRemote.add(pushedTip(local.getName().substring("refs/heads/".length())));
      }
      for (Ref local : locals) {
        String name = local.getName().substring("refs/heads/".length());
        try {
          int commits =
              local.getObjectId().equals(startTip(name))
                  ? 0
                  : countCommits(local.getObjectId(), onRemote);
          if (commits > 0) {
            unpushed.add(new UnpushedBranch(name, commits));
          }
        } catch (IOException e) {
          logger.warn("Could not read local branch {}: {}", name, e.getMessage());
          unpushed.add(new UnpushedBranch(name, null));
        }
      }
      return unpushed;
    } finally {
      gitLock.unlock();
    }
  }

  /** Counts the commits that a tip has and none of the other tips have. */
  private int countCommits(ObjectId tip, Set<ObjectId> others) throws IOException {
    Repository repo = git.getRepository();
    try (RevWalk walk = new RevWalk(repo)) {
      walk.setRetainBody(false);
      walk.markStart(walk.parseCommit(tip));
      for (ObjectId other : others) {
        // A record of a commit that the clone does not have proves nothing, so ignore it.
        if (other != null && repo.getObjectDatabase().has(other)) {
          walk.markUninteresting(walk.parseCommit(other));
        }
      }
      int count = 0;
      while (walk.next() != null) {
        count++;
      }
      return count;
    }
  }

  /**
   * Returns the other branches that still hold a folder and are not merged into the base branch, so
   * that merging one would bring the folder back. Reads the clone only.
   */
  public List<String> getOtherBranchesWith(String path, String targetBranch) throws IOException {
    gitLock.lock();
    try {
      Repository repo = git.getRepository();
      Map<String, ObjectId> tips = new TreeMap<>();
      if (hasRemote()) {
        String prefix = "refs/remotes/" + remoteName + "/";
        for (Ref ref : repo.getRefDatabase().getRefsByPrefix(prefix)) {
          tips.put(ref.getName().substring(prefix.length()), ref.getObjectId());
        }
        for (UnpushedBranch local : getUnpushedBranches()) {
          Ref ref = repo.exactRef("refs/heads/" + local.getName());
          tips.put(local.getName(), ref.getObjectId());
        }
      } else {
        for (Ref ref : repo.getRefDatabase().getRefsByPrefix("refs/heads/")) {
          tips.put(ref.getName().substring("refs/heads/".length()), ref.getObjectId());
        }
      }
      tips.remove(branch);
      tips.remove(targetBranch);
      tips.remove("HEAD");
      return Branches.unmergedWith(repo, tips, remoteTip(branch), path);
    } finally {
      gitLock.unlock();
    }
  }

  /** Returns true if the base branch keeps a folder even after a merge of the target branch. */
  public boolean staysOnBase(String path, String targetBranch) throws IOException {
    gitLock.lock();
    try {
      Repository repo = git.getRepository();
      Ref local = repo.exactRef("refs/heads/" + targetBranch);
      ObjectId target = local == null ? remoteTip(targetBranch) : local.getObjectId();
      return Branches.staysAfterMerge(repo, target, remoteTip(branch), path);
    } finally {
      gitLock.unlock();
    }
  }

  public Path getRepoPath() {
    return repoPath;
  }

  /** Fetches from the remote. */
  public void fetch() throws GitAPIException, IOException {
    gitLock.lock();
    try {
      if (hasRemote()) {
        fetchAndPrune();
        logger.debug("Fetched from {} (with prune)", remoteName);
      }
    } finally {
      gitLock.unlock();
    }
  }

  public void close() {
    gitLock.lock();
    try {
      closeRepository();
    } finally {
      gitLock.unlock();
    }
  }

  /**
   * Closes the repository for good when the server stops, but waits only so long for the operation
   * that is running.
   *
   * @return false if that operation still runs
   */
  public boolean shutDown(long waitSeconds) {
    closed = true;
    try {
      if (!gitLock.tryLock(waitSeconds, TimeUnit.SECONDS)) {
        return false;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
    try {
      closeRepository();
      return true;
    } finally {
      gitLock.unlock();
    }
  }

  private void closeRepository() {
    if (git != null) {
      git.close();
      git = null;
    }
  }

  private void requireOpen() throws IOException {
    if (closed) {
      throw new IOException("The plugin has stopped");
    }
  }

  /**
   * Replaces the local clone with a new one. Clones first, so that a failure leaves the present
   * clone and every pending change as they were. Then deletes the commits and files that only the
   * old clone had, including pending changes.
   */
  public void resetLocalRepo(String remoteUrl) throws GitAPIException, IOException {
    gitLock.lock();
    try {
      if (remoteUrl == null || remoteUrl.isBlank()) {
        throw new IOException(
            "There is no remote URL, so the local repository is the only copy. Nothing was reset");
      }
      requireOpen();
      folder.requireCloneOf(remoteName, remoteUrl);
      List<UnpushedBranch> lost = git == null ? List.of() : getUnpushedBranches();
      cloneToStaging(remoteUrl);

      if (git != null) {
        git.close();
        git = null;
      }
      try {
        folder.install();
      } catch (IOException e) {
        init(remoteUrl);
        throw e;
      }
      for (UnpushedBranch branchLost : lost) {
        logger.warn(
            "The reset deleted commits that never reached the remote: {}",
            LogSanitiser.clean(branchLost.toString()));
      }
      remoteExpected = true;
      folder.deleteFiles();
      openClone();
      logger.info("Local repo reset complete");
    } finally {
      gitLock.unlock();
    }
  }

  private void cloneToStaging(String remoteUrl) throws GitAPIException, IOException {
    requireRemoteAllowed();
    gitLock.setCloning(true);
    logger.info("Cloning from {} to {}", sanitiseUrl(remoteUrl), repoPath);
    try {
      Git.cloneRepository()
          .setURI(remoteUrl)
          .setRemote(remoteName)
          .setDirectory(folder.prepareStaging())
          .setBranch(branch)
          .setCredentialsProvider(credentialsProvider)
          .setTimeout(remoteTimeoutSeconds)
          .setNoCheckout(true)
          .call()
          .close();
    } catch (GitAPIException | IOException | RuntimeException e) {
      folder.discardStaging();
      throw e;
    } finally {
      gitLock.setCloning(false);
    }
  }

  /** Opens a new clone and checks out the base branch, if the remote has it. */
  private void openClone() throws GitAPIException, IOException {
    git = Git.open(repoPath.toFile());
    useNoSymlinks();
    if (git.getRepository().exactRef("refs/remotes/" + remoteName + "/" + branch) != null) {
      checkoutBaseBranch();
    }
  }

  // Status getters take gitLock so a concurrent resetLocalRepo() cannot null or close the
  // underlying Git instance between the null-check and the use.

  /** Returns true if the folder already holds a clone, so that opening it needs no network. */
  public boolean hasClone() {
    return folder.hasRepository();
  }

  /** Runs the action under the lock and returns true, or returns false if a clone is running. */
  boolean runUnlessCloning(Runnable action) throws InterruptedException {
    return gitLock.runUnlessCloning(action);
  }

  public boolean isInitialised() {
    gitLock.lock();
    try {
      return git != null;
    } finally {
      gitLock.unlock();
    }
  }

  public String getCurrentBranch() throws IOException {
    gitLock.lock();
    try {
      if (git == null) return null;
      return git.getRepository().getBranch();
    } finally {
      gitLock.unlock();
    }
  }

  public String getLatestCommitHash() {
    gitLock.lock();
    try {
      if (git == null) {
        return null;
      }
      var iter = git.log().setMaxCount(1).call().iterator();
      return iter.hasNext() ? iter.next().getName() : null;
    } catch (GitAPIException e) {
      logger.debug("Could not read latest commit hash", e);
      return null;
    } finally {
      gitLock.unlock();
    }
  }

  // --- Configuration setters ---
  //
  // All config mutation goes through gitLock so it cannot race with an
  // in-flight commit/push/fetch. These are individually synchronised rather
  // than via a single configure(Config) call so the existing caller shape in
  // GitSyncPlugin.applyProperties() stays unchanged — a future refactor may
  // collapse them into one atomic setter.

  public void setRemoteName(String remoteName) {
    gitLock.lock();
    try {
      this.remoteName = remoteName;
    } finally {
      gitLock.unlock();
    }
  }

  public void setBranch(String branch) {
    gitLock.lock();
    try {
      this.branch = branch;
    } finally {
      gitLock.unlock();
    }
  }

  public void setAuthorName(String authorName) {
    gitLock.lock();
    try {
      this.authorName = authorName;
    } finally {
      gitLock.unlock();
    }
  }

  public void setAuthorEmail(String authorEmail) {
    gitLock.lock();
    try {
      this.authorEmail = authorEmail;
    } finally {
      gitLock.unlock();
    }
  }

  public void setPushEnabled(boolean pushEnabled) {
    gitLock.lock();
    try {
      this.pushEnabled = pushEnabled;
    } finally {
      gitLock.unlock();
    }
  }

  public void setPushRetryCount(int pushRetryCount) {
    gitLock.lock();
    try {
      this.pushRetryCount = pushRetryCount;
    } finally {
      gitLock.unlock();
    }
  }

  public void setPushRetryDelayMs(long pushRetryDelayMs) {
    gitLock.lock();
    try {
      this.pushRetryDelayMs = pushRetryDelayMs;
    } finally {
      gitLock.unlock();
    }
  }

  /** Sets how long a remote operation may wait for a silent Git host. */
  public void setRemoteTimeoutSeconds(int remoteTimeoutSeconds) {
    gitLock.lock();
    try {
      this.remoteTimeoutSeconds = remoteTimeoutSeconds;
    } finally {
      gitLock.unlock();
    }
  }

  /** Stops every operation that would contact the remote, until the next credentials arrive. */
  public void refuseRemote(String reason) {
    gitLock.lock();
    try {
      remoteRefusal = reason;
    } finally {
      gitLock.unlock();
    }
  }

  /** Throws if nothing may contact the remote. Every push follows a fetch, which asks first. */
  private void requireRemoteAllowed() throws IOException {
    if (remoteRefusal != null) {
      throw new IOException(remoteRefusal);
    }
  }

  public void setCredentials(String username, String password) {
    gitLock.lock();
    try {
      remoteRefusal = null;
      if (username != null && !username.isBlank()) {
        this.credentialsProvider = new UsernamePasswordCredentialsProvider(username, password);
      } else {
        this.credentialsProvider = null;
      }
    } finally {
      gitLock.unlock();
    }
  }

  // --- Internal helpers ---

  /**
   * Returns the first {@link #SHORT_HASH_LEN} characters of a commit hash, or {@code "?"} if the
   * hash is null, for display and log messages.
   */
  public static String shortHash(String hash) {
    if (hash == null) {
      return "?";
    }
    return hash.length() > SHORT_HASH_LEN ? hash.substring(0, SHORT_HASH_LEN) : hash;
  }

  /** Takes the user name and password out of a URL, so that they do not reach the log. */
  static String sanitiseUrl(String url) {
    RemoteUrl parsed = RemoteUrl.parse(url);
    return parsed.hasUserInfo() ? parsed.withoutUserInfo() : url;
  }

  private boolean hasRemote() {
    if (git == null) {
      return false;
    }
    return git.getRepository().getRemoteNames().contains(remoteName);
  }

  private void ensureRemote(String remoteUrl)
      throws GitAPIException, IOException, java.net.URISyntaxException {
    if (hasRemote()) {
      // Update existing remote URL if it's changed
      StoredConfig config = git.getRepository().getConfig();
      String existingUrl = config.getString("remote", remoteName, "url");
      if (!remoteUrl.equals(existingUrl)) {
        // The tracking branches describe the old remote. Left in place, they would make local
        // commits look as if the new remote had held them. Delete them before saving the URL, so
        // that a stop in between repeats this at the next start.
        if (!sanitiseUrl(remoteUrl).equals(sanitiseUrl(existingUrl))) {
          Branches.deleteTracking(git.getRepository(), remoteName);
        }
        config.setString("remote", remoteName, "url", remoteUrl);
        config.save();
        logger.info("Updated remote '{}' URL", remoteName);
      }
    } else {
      git.remoteAdd().setName(remoteName).setUri(new URIish(remoteUrl)).call();
      logger.info("Added remote '{}'", remoteName);
    }
  }
}
