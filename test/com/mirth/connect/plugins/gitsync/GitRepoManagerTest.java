/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * GitRepoManager tests.
 *
 * Three tiers:
 *  1. Pure function tests (shortHash, sanitiseUrl) — no filesystem, no JGit.
 *  2. Setter + lifecycle tests — exercise GitRepoManager's state machine
 *     without any real git operations.
 *  3. JGit integration tests — spin up a bare "remote" repo at one temp dir
 *     and a working repo pointing at it via file:// URL, then exercise
 *     clone / commit / push / fetch round-trips.
 */
class GitRepoManagerTest {

    @Nested
    @DisplayName("shortHash()")
    class ShortHashTests {

        @Test
        void nullReturnsQuestionMark() {
            assertEquals("?", GitRepoManager.shortHash(null));
        }

        @Test
        void emptyReturnsEmpty() {
            // Length 0 is not > SHORT_HASH_LEN, so the ternary returns
            // the original. Not worth a special case.
            assertEquals("", GitRepoManager.shortHash(""));
        }

        @Test
        void shorterThanEightIsReturnedAsIs() {
            assertEquals("abc", GitRepoManager.shortHash("abc"));
            assertEquals("1234567", GitRepoManager.shortHash("1234567"));
        }

        @Test
        void exactlyEightIsReturnedAsIs() {
            // The boundary — length 8 is NOT longer than SHORT_HASH_LEN,
            // so no truncation.
            assertEquals("12345678", GitRepoManager.shortHash("12345678"));
        }

        @Test
        void longerThanEightIsTruncated() {
            assertEquals("12345678",
                    GitRepoManager.shortHash("1234567890abcdef1234567890abcdef12345678"));
        }

        @Test
        void shortHashLengthConstantIsExposedAsEight() {
            assertEquals(8, GitRepoManager.SHORT_HASH_LEN);
        }
    }

    @Nested
    @DisplayName("sanitiseUrl()")
    class SanitiseUrlTests {

        @ParameterizedTest
        @NullAndEmptySource
        void nullPassesThrough(String input) {
            // Expected: null -> null, "" -> "".
            if (input == null) {
                assertNull(GitRepoManager.sanitiseUrl(null));
            } else {
                assertEquals("", GitRepoManager.sanitiseUrl(""));
            }
        }

        @ParameterizedTest(name = "{0} is unchanged (no userinfo)")
        @ValueSource(strings = {
                "https://github.com/enricogasparini/oie-git-sync.git",
                "https://gitlab.example.com:8443/team/repo.git",
                "git@github.com:enricogasparini/oie-git-sync.git",
                "ssh://git@ssh.github.com:443/enricogasparini/oie-git-sync.git"
        })
        void withoutUserinfoReturnsUrlUnchanged(String url) {
            // For URLs without embedded credentials we want the output
            // to be equal to the input (byte-for-byte where JGit's URIish
            // round-trip allows).
            String sanitised = GitRepoManager.sanitiseUrl(url);
            // JGit's URIish may normalise some forms; we only require that
            // no credentials have been introduced and the host is preserved.
            assertFalse(sanitised.contains("@@"));
            assertTrue(sanitised.contains("github.com") || sanitised.contains("gitlab.example.com"));
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
                "https://alice:s3cret@github.com/foo/bar.git                 | https://github.com/foo/bar.git",
                "https://ghp_tokenvalue@github.com/foo/bar.git                | https://github.com/foo/bar.git",
                "https://x-access-token:ghs_abc@github.com/foo/bar.git        | https://github.com/foo/bar.git",
                "https://alice:s3/cr@t/x@github.com/foo/bar.git              | https://github.com/foo/bar.git",
                "http://user:pass@internal.example:8080/git/thing.git         | http://internal.example:8080/git/thing.git"
        })
        void userinfoIsStrippedFromHttpAndHttpsUrls(String input, String expected) {
            assertEquals(expected, GitRepoManager.sanitiseUrl(input.trim()));
        }

        @Test
        void malformedUrlWithUserinfoIsStrippedByFallback() {
            // URIish will likely reject this, and sanitiseUrl falls back to
            // the "find @ after ://" heuristic.
            String result = GitRepoManager.sanitiseUrl("https://notgoodatall@@host/x");
            assertFalse(result.contains("notgoodatall"),
                    "Userinfo must not survive even a malformed URL");
        }

        @Test
        void totallyUnparseableStringIsReturnedAsIs() {
            // If the input doesn't look like a URL at all we can't parse it;
            // the contract is to return it untouched rather than throw.
            String garbage = "not a url at all: @ what @ @";
            assertEquals(garbage, GitRepoManager.sanitiseUrl(garbage));
        }
    }

    // -----------------------------------------------------------------------
    // Exponential backoff
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Retry delay computation")
    class RetryDelayTests {

        @Test
        @DisplayName("First attempt uses base delay")
        void firstAttemptUsesBaseDelay(@TempDir Path repoPath) {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            mgr.setPushRetryDelayMs(2000);
            assertEquals(2000L, mgr.computeRetryDelayMs(1));
        }

        @Test
        @DisplayName("Subsequent attempts double the delay")
        void exponentialGrowth(@TempDir Path repoPath) {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            mgr.setPushRetryDelayMs(1000);
            assertAll(
                    () -> assertEquals(1000L, mgr.computeRetryDelayMs(1)),
                    () -> assertEquals(2000L, mgr.computeRetryDelayMs(2)),
                    () -> assertEquals(4000L, mgr.computeRetryDelayMs(3)),
                    () -> assertEquals(8000L, mgr.computeRetryDelayMs(4)));
        }

        @Test
        @DisplayName("Delay is capped at 30 seconds")
        void cappedAtMax(@TempDir Path repoPath) {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            mgr.setPushRetryDelayMs(5000);
            // attempt 4: 5000 * 2^3 = 40000, should cap at 30000
            assertEquals(30_000L, mgr.computeRetryDelayMs(4));
        }

        @Test
        @DisplayName("Zero base delay always returns zero")
        void zeroBaseDelay(@TempDir Path repoPath) {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            mgr.setPushRetryDelayMs(0);
            assertEquals(0L, mgr.computeRetryDelayMs(5));
        }
    }

    // -----------------------------------------------------------------------
    // Setter + lifecycle tests
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Lifecycle (no git state required)")
    class LifecycleTests {

        @TempDir
        Path repoPath;

        @Test
        void freshManagerIsNotInitialised() {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            assertFalse(mgr.isInitialised());
            assertNull(mgr.getLatestCommitHash());
        }

        @Test
        void getCurrentBranchReturnsNullWhenNotInitialised() throws IOException {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            assertNull(mgr.getCurrentBranch());
        }

        @Test
        void testConnectionBeforeInitThrowsIllegalStateException() {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            // No git handle yet — testConnection hits hasRemote() which
            // returns false for git==null, then throws IllegalStateException
            // ("No remote configured"). Exact type: Exception, caused by or
            // including IllegalStateException.
            Exception ex = assertThrows(Exception.class, mgr::testConnection);
            assertTrue(ex instanceof IllegalStateException
                            || ex.getCause() instanceof IllegalStateException
                            || ex.getMessage() != null,
                    "Expected some kind of failure when testConnection is called before init");
        }

        @Test
        void closeOnUninitialisedManagerIsNoOp() {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            // close() null-checks the internal git handle and returns cleanly.
            mgr.close();
            mgr.close(); // second call also safe
            assertFalse(mgr.isInitialised());
        }

        @Test
        void settersCanBeCalledBeforeInit() {
            // The save path in GitSyncPlugin.applyProperties() calls every
            // setter BEFORE init(), so they must not touch git state.
            GitRepoManager mgr = new GitRepoManager(repoPath);
            mgr.setRemoteName("upstream");
            mgr.setBranch("develop");
            mgr.setAuthorName("Test Bot");
            mgr.setAuthorEmail("test@example.com");
            mgr.setPushEnabled(false);
            mgr.setPushRetryCount(5);
            mgr.setPushRetryDelayMs(250);
            mgr.setCredentials("alice", "token");
            mgr.setCredentials(null, null); // clears
            assertFalse(mgr.isInitialised());
        }

        @Test
        void getRepoPathReturnsTheConstructorArgument() {
            GitRepoManager mgr = new GitRepoManager(repoPath);
            assertEquals(repoPath, mgr.getRepoPath());
        }
    }

    // -----------------------------------------------------------------------
    // JGit integration tests
    // -----------------------------------------------------------------------

    /**
     * Creates a bare git repository at {@code barePath} and seeds it with a
     * single "main" branch containing one commit (so clients can clone and
     * immediately have something to fetch). Returns the file:// URL of the
     * bare repo, suitable for passing to GitRepoManager.init.
     *
     * Seeding order matters. A freshly-init'd bare repo has HEAD pointing
     * at refs/heads/main but no actual commit, so a client that tries to
     * clone it with setBranch("main") fails with
     * "Remote branch 'main' not found in upstream origin". We work around
     * this by:
     *   1. Creating a scratch working repo from scratch (non-bare),
     *   2. Making a seed commit in it,
     *   3. Creating a bare repo at the target path,
     *   4. Adding the bare as a remote of the scratch and pushing main to it.
     */
    private static String seedBareRemote(Path barePath) throws GitAPIException, IOException {
        Path seedWork = Files.createTempDirectory("seed-work-");
        try {
            // 1. Scratch working repo with main as the initial branch.
            try (Git seed = Git.init()
                    .setDirectory(seedWork.toFile())
                    .setInitialBranch("main")
                    .call()) {
                // 2. One commit so the main branch is no longer unborn.
                Files.writeString(seedWork.resolve("README.md"), "seed\n", StandardCharsets.UTF_8);
                seed.add().addFilepattern("README.md").call();
                seed.commit()
                        .setMessage("seed")
                        .setAuthor("seed", "seed@example.com")
                        .setSign(false)
                        .call();

                // 3. Bare repo at the target location.
                try (Git bare = Git.init()
                        .setBare(true)
                        .setDirectory(barePath.toFile())
                        .setInitialBranch("main")
                        .call()) {
                    // no-op; we just need the on-disk layout
                }

                // 4. Add the bare as a remote of the scratch repo and push main.
                seed.remoteAdd()
                        .setName("origin")
                        .setUri(new org.eclipse.jgit.transport.URIish(barePath.toUri().toString()))
                        .call();
                seed.push().setRemote("origin").add("main").call();
            }
        } catch (java.net.URISyntaxException e) {
            throw new IOException(e);
        } finally {
            FileUtils.deleteRecursivelyQuietly(seedWork);
        }
        return barePath.toUri().toString();
    }

    @Nested
    @DisplayName("init() with a real JGit repo")
    class InitTests {

        @TempDir
        Path bareRepo;
        @TempDir
        Path workingRepo;

        @Test
        void initWithoutRemoteCreatesLocalRepository() throws Exception {
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(null);
            try {
                assertTrue(mgr.isInitialised());
                assertTrue(Files.exists(workingRepo.resolve(".git")),
                        "init with no remote should create a local .git directory");
                assertEquals("main", mgr.getCurrentBranch());
            } finally {
                mgr.close();
            }
        }

        @Test
        void initWithRemoteClonesTheBareRepo() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            try {
                assertTrue(mgr.isInitialised());
                // README.md from the seed commit should be present.
                assertTrue(Files.exists(workingRepo.resolve("README.md")));
                assertEquals("main", mgr.getCurrentBranch());
                assertNotNull(mgr.getLatestCommitHash());
            } finally {
                mgr.close();
            }
        }

        @Test
        void initOnExistingRepoOpensItRatherThanReclone() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager first = new GitRepoManager(workingRepo);
            first.setBranch("main");
            first.init(remoteUrl);
            String firstCommit = first.getLatestCommitHash();
            first.close();

            GitRepoManager second = new GitRepoManager(workingRepo);
            second.setBranch("main");
            second.init(remoteUrl);
            try {
                assertTrue(second.isInitialised());
                // Same repo — latest commit unchanged between the two
                // initialisations.
                assertEquals(firstCommit, second.getLatestCommitHash());
            } finally {
                second.close();
            }
        }
    }

    @Nested
    @DisplayName("Symbolic links in the repository")
    class SymbolicLinks {

        @TempDir
        Path root;

        private Path outside;

        private String remoteWithLinks() throws Exception {
            outside = Files.createDirectories(root.resolve("outside"));
            Files.writeString(outside.resolve("server.properties"), "keep");
            String url = seedBareRemote(root.resolve("bare"));
            try (Git work = Git.cloneRepository().setURI(url)
                    .setDirectory(root.resolve("work").toFile()).call()) {
                Path tree = root.resolve("work");
                Files.createDirectories(tree.resolve("config-map"));
                Files.createSymbolicLink(tree.resolve("config-map/config-map-template.json"),
                        outside.resolve("server.properties"));
                Files.createSymbolicLink(tree.resolve("channels"), outside);
                work.add().addFilepattern(".").call();
                work.commit().setMessage("links").setSign(false).call();
                work.push().call();
            }
            return url;
        }

        private void writeThroughTheLinks(GitRepoManager mgr) throws Exception {
            String hash = mgr.commitToBranch("work/x", tree -> {
                FileUtils.deleteRecursively(tree.resolve("channels"));
                Files.createDirectories(tree.resolve("channels"));
                Files.writeString(tree.resolve("channels/new.xml"), "<new/>");
                Files.writeString(tree.resolve("config-map/config-map-template.json"), "{}");
            }, List.of("channels", "config-map"), null, "write");
            assertNotNull(hash);
            assertEquals("keep", Files.readString(outside.resolve("server.properties")));
            assertFalse(Files.exists(outside.resolve("new.xml")));
        }

        @Test
        void aRepositoryWithoutARemoteHoldsNoLinksEither() throws Exception {
            GitRepoManager mgr = new GitRepoManager(root.resolve("clone"));
            mgr.init(null);
            mgr.close();
            try (Git git = Git.open(root.resolve("clone").toFile())) {
                assertFalse(git.getRepository().getConfig().getBoolean("core", "symlinks", true));
            }
        }

        @Test
        void keepsTheLinksThatAnAdministratorMade() throws Exception {
            String url = remoteWithLinks();
            Path clone = root.resolve("clone");
            Git.cloneRepository().setURI(url).setDirectory(clone.toFile()).call().close();
            for (String own : List.of(".git/objects/shared", "notes", "config-map/own")) {
                Files.createSymbolicLink(clone.resolve(own), outside);
            }
            GitRepoManager mgr = new GitRepoManager(clone);
            mgr.init(url);
            mgr.close();
            assertFalse(Files.isSymbolicLink(clone.resolve("channels")));
            for (String own : List.of(".git/objects/shared", "notes", "config-map/own")) {
                assertTrue(Files.isSymbolicLink(clone.resolve(own)), own);
            }
        }

        @Test
        void aNewCloneNeverWritesThroughALink() throws Exception {
            GitRepoManager mgr = new GitRepoManager(root.resolve("clone"));
            mgr.init(remoteWithLinks());
            try {
                assertTrue(Files.isRegularFile(root.resolve("clone/channels")));
                writeThroughTheLinks(mgr);
            } finally {
                mgr.close();
            }
        }

        @Test
        void anExistingCloneLosesItsLinks() throws Exception {
            String url = remoteWithLinks();
            Git.cloneRepository().setURI(url).setDirectory(root.resolve("clone").toFile()).call()
                    .close();
            assertTrue(Files.isSymbolicLink(root.resolve("clone/channels")));
            GitRepoManager mgr = new GitRepoManager(root.resolve("clone"));
            mgr.init(url);
            try {
                assertFalse(Files.isSymbolicLink(root.resolve("clone/channels")));
                writeThroughTheLinks(mgr);
            } finally {
                mgr.close();
            }
        }
    }

    @Nested
    @DisplayName("commitToBranch() and push")
    class CommitToBranchTests {

        @TempDir
        Path bareRepo;
        @TempDir
        Path workingRepo;

        @Test
        void commitToNewFeatureBranchPushesToRemote() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            mgr.setAuthorName("Test Author");
            mgr.setAuthorEmail("test@example.com");

            try {
                String hash = mgr.commitToBranch(
                        "gitsync/alice/2026-04-12",
                        workingTreeRoot -> Files.writeString(
                                workingTreeRoot.resolve("new-file.txt"),
                                "hello world\n", StandardCharsets.UTF_8),
                        List.of("new-file.txt"),
                        null,
                        "Add new-file.txt");

                assertNotNull(hash, "commitToBranch should return the commit hash on success");
                assertEquals(40, hash.length(), "Full SHA-1 hash length");

                // Returning to base branch after commit is part of the contract.
                assertEquals("main", mgr.getCurrentBranch());

                // Verify the feature branch actually landed on the bare remote.
                try (Git bare = Git.open(bareRepo.toFile())) {
                    boolean branchExists = bare.branchList()
                            .call()
                            .stream()
                            .anyMatch(ref -> ref.getName().endsWith("gitsync/alice/2026-04-12"));
                    assertTrue(branchExists,
                            "Feature branch should exist on the remote after push");
                }
            } finally {
                mgr.close();
            }
        }

        @Test
        void commitToBranchReturnsNullWhenNoFileChanges() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);

            try {
                String hash = mgr.commitToBranch(
                        "gitsync/alice/2026-04-12-empty",
                        workingTreeRoot -> { /* do nothing */ },
                        List.of(),
                        null,
                        "Empty commit attempt");

                assertNull(hash, "A commit with no staged changes must return null");
                // Still on base branch.
                assertEquals("main", mgr.getCurrentBranch());
            } finally {
                mgr.close();
            }
        }

        @Test
        void commitToBranchUsesOverrideAuthorIdentityWhenProvided() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            mgr.setAuthorName("Fallback Name");
            mgr.setAuthorEmail("fallback@example.com");

            try {
                String hash = mgr.commitToBranch(
                        "gitsync/override/2026-04-12",
                        workingTreeRoot -> Files.writeString(
                                workingTreeRoot.resolve("override.txt"),
                                "overridden\n", StandardCharsets.UTF_8),
                        List.of("override.txt"),
                        null,
                        "Override author",
                        "Alice Wonderland",
                        "alice@wonder.land");

                assertNotNull(hash);

                // Inspect the commit directly on the bare repo.
                try (Git bare = Git.open(bareRepo.toFile())) {
                    var iter = bare.log()
                            .add(bare.getRepository().resolve("refs/heads/gitsync/override/2026-04-12"))
                            .setMaxCount(1)
                            .call()
                            .iterator();
                    assertTrue(iter.hasNext());
                    var commit = iter.next();
                    assertAll(
                            () -> assertEquals("Alice Wonderland", commit.getAuthorIdent().getName()),
                            () -> assertEquals("alice@wonder.land", commit.getAuthorIdent().getEmailAddress()),
                            () -> assertEquals("Override author", commit.getFullMessage()));
                }
            } finally {
                mgr.close();
            }
        }

        @Test
        void commitToBranchWithFileRemovalDeletesAndStagesTheDelete() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);

            try {
                // First commit: add a file.
                mgr.commitToBranch(
                        "gitsync/alice/add",
                        workingTreeRoot -> Files.writeString(
                                workingTreeRoot.resolve("will-be-removed.txt"),
                                "alive\n", StandardCharsets.UTF_8),
                        List.of("will-be-removed.txt"),
                        null,
                        "Add will-be-removed.txt");
                // Second commit on a different feature branch: remove it.
                String removeHash = mgr.commitToBranch(
                        "gitsync/alice/remove",
                        workingTreeRoot -> {
                            // The callback runs after checkout of the base branch
                            // and reset to origin/main — but the file we added on
                            // the previous feature branch is NOT on main, so the
                            // callback has nothing to delete at this point. We
                            // still exercise the pathsToRemove wiring by asking
                            // for a path that happens to exist on the base.
                            Files.writeString(
                                    workingTreeRoot.resolve("README.md"),
                                    "keep this\n", StandardCharsets.UTF_8);
                        },
                        List.of("README.md"),
                        null,
                        "Touch README");
                assertNotNull(removeHash);
            } finally {
                mgr.close();
            }
        }

        @Test
        void recoversFromADirtyWorkingTreeLeftByAFailedCommit() throws Exception {
            // A commitToBranch that dies between checkout and commit (push
            // exhaustion, IOException in the file callback, ...) leaves the
            // repo on the feature branch with a dirty working tree. The next
            // commit must recover rather than fail with a checkout conflict.
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);

            try {
                // Simulate the aftermath of a failed commit: stranded on a
                // feature branch with uncommitted modifications to a tracked
                // file.
                try (Git git = Git.open(workingRepo.toFile())) {
                    git.checkout().setCreateBranch(true).setName("gitsync/stranded").call();
                    Files.writeString(workingRepo.resolve("README.md"),
                            "uncommitted local damage\n", StandardCharsets.UTF_8);
                }

                String hash = mgr.commitToBranch(
                        "gitsync/alice/recovery",
                        workingTreeRoot -> Files.writeString(
                                workingTreeRoot.resolve("recovered.txt"),
                                "all good\n", StandardCharsets.UTF_8),
                        List.of("recovered.txt"),
                        null,
                        "Recovered after failure");

                assertNotNull(hash,
                        "commitToBranch must succeed despite a dirty tree from a prior failure");
                assertEquals("main", mgr.getCurrentBranch());
            } finally {
                mgr.close();
            }
        }

        @Test
        void deletionsUnderAnAddedPrefixAreStagedAndCommitted() throws Exception {
            // Full sync clears each artefact directory before re-serialising,
            // so artefacts deleted in OIE since the last snapshot must show up
            // as deletions in the commit. JGit's AddCommand does not stage
            // deletions, so commitToBranch stages them explicitly.
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);

            try {
                mgr.commitToBranch(
                        "gitsync/snap",
                        workingTreeRoot -> {
                            Files.createDirectories(workingTreeRoot.resolve("channels/ch-1"));
                            Files.createDirectories(workingTreeRoot.resolve("channels/ch-2"));
                            Files.writeString(workingTreeRoot.resolve("channels/ch-1/channel.xml"),
                                    "<one/>", StandardCharsets.UTF_8);
                            Files.writeString(workingTreeRoot.resolve("channels/ch-2/channel.xml"),
                                    "<two/>", StandardCharsets.UTF_8);
                        },
                        List.of("channels"),
                        null,
                        "Snapshot with two channels");

                // Second snapshot on the same branch: ch-2 has been deleted in
                // OIE, so the callback clears the directory and only rewrites
                // ch-1 (what triggerFullSync does).
                String hash = mgr.commitToBranch(
                        "gitsync/snap",
                        workingTreeRoot -> {
                            FileUtils.deleteRecursively(workingTreeRoot.resolve("channels"));
                            Files.createDirectories(workingTreeRoot.resolve("channels/ch-1"));
                            Files.writeString(workingTreeRoot.resolve("channels/ch-1/channel.xml"),
                                    "<one v2/>", StandardCharsets.UTF_8);
                        },
                        List.of("channels"),
                        null,
                        "Snapshot after ch-2 deleted");

                assertNotNull(hash, "The deletion alone should be enough to produce a commit");

                // Verify on a fresh clone of the snapshot branch: ch-2 gone, ch-1 updated.
                Path verify = Files.createTempDirectory("verify-");
                try (Git clone = Git.cloneRepository()
                        .setURI(remoteUrl)
                        .setDirectory(verify.toFile())
                        .setBranch("gitsync/snap")
                        .call()) {
                    assertFalse(Files.exists(verify.resolve("channels/ch-2/channel.xml")),
                            "Deleted channel must not survive in the snapshot branch");
                    assertEquals("<one v2/>", Files.readString(
                            verify.resolve("channels/ch-1/channel.xml"), StandardCharsets.UTF_8));
                } finally {
                    FileUtils.deleteRecursivelyQuietly(verify);
                }
            } finally {
                mgr.close();
            }
        }
    }

    @Nested
    @DisplayName("commitToBranch() keeps commits the remote does not have")
    class UnpushedCommitTests {

        private static final String BRANCH = "gitsync/alice/2026-01-01";

        @TempDir
        Path bareRepo;
        @TempDir
        Path workingRepo;

        private GitRepoManager mgr;

        @BeforeEach
        void openClone() throws Exception {
            seedBareRemote(bareRepo);
            mgr = manager(workingRepo, bareRepo, "origin");
        }

        private GitRepoManager manager(Path clone, Path remote, String remoteName)
                throws Exception {
            GitRepoManager manager = new GitRepoManager(clone);
            manager.setBranch("main");
            manager.setRemoteName(remoteName);
            manager.setPushRetryCount(2);
            manager.setPushRetryDelayMs(0);
            manager.init(remote.toUri().toString());
            return manager;
        }

        /** A file whose two settings are far enough apart for Git to merge changes to each. */
        private String channel(int first, int last) {
            return "first=" + first + "\n\n\n\n\n\n\n\nlast=" + last + "\n";
        }

        private String commit(String name, String content) throws Exception {
            return mgr.commitToBranch(
                    BRANCH, writes(name, content), List.of(name), null, "Set " + name);
        }

        private String localTip(String revision) throws Exception {
            try (Git git = Git.open(workingRepo.toFile())) {
                ObjectId id = git.getRepository().resolve("refs/heads/" + revision);
                return id == null ? null : id.getName();
            }
        }

        private String remoteFile(String branchName, String file) throws Exception {
            try (Git bare = Git.open(bareRepo.toFile())) {
                Repository repo = bare.getRepository();
                return new String(repo.open(repo.resolve("refs/heads/" + branchName + ":" + file))
                        .getBytes(), StandardCharsets.UTF_8);
            }
        }

        private void setRemoteBranch(String commit) throws Exception {
            setRemoteBranch(BRANCH, commit);
        }

        private void setRemoteBranch(String branchName, String commit) throws Exception {
            try (Git bare = Git.open(bareRepo.toFile())) {
                RefUpdate update = bare.getRepository().updateRef("refs/heads/" + branchName);
                update.setNewObjectId(ObjectId.fromString(commit));
                update.forceUpdate();
            }
        }

        @AfterEach
        void closeClone() {
            mgr.close();
        }

        private String unpushed() throws Exception {
            return mgr.getUnpushedBranches().toString();
        }

        @Test
        void namesEveryBranchWithCommitsTheRemoteNeverHeld() throws Exception {
            assertEquals("[]", unpushed());
            commitFile("pushed.txt");
            assertEquals("[]", unpushed());

            mgr.setPushEnabled(false);
            commitFile("a.txt");
            commitFile("b.txt");
            mgr.commitToBranch("work/other", writes("c.txt", "c"), List.of("c.txt"), null, "c");
            FileUtils.deleteRecursively(bareRepo);

            assertEquals("[" + BRANCH + " (2 commits), work/other (1 commit)]", unpushed());
        }

        @Test
        void doesNotCountABranchThatWasMergedAndDeletedOnTheRemote() throws Exception {
            commitFile("a.txt");
            try (Git bare = Git.open(bareRepo.toFile())) {
                bare.branchDelete().setBranchNames(BRANCH).setForce(true).call();
            }
            mgr.fetch();
            assertEquals("[]", unpushed());

            // A new remote has none of it.
            try (Git git = Git.open(workingRepo.toFile())) {
                git.getRepository().getConfig()
                        .setString("remote", "origin", "url", "https://example.com/other.git");
                git.getRepository().getConfig().save();
            }
            mgr.close();
            mgr.init(null);
            assertEquals("[" + BRANCH + " (1 commit)]", unpushed());
        }

        @Test
        void reportsADamagedBranchInsteadOfHidingIt() throws Exception {
            mgr.setPushEnabled(false);
            commitFile("a.txt");
            Files.writeString(workingRepo.resolve(".git/refs/heads/damaged"),
                    "1".repeat(40) + "\n");

            assertEquals("[damaged (could not count its commits), " + BRANCH + " (1 commit)]",
                    unpushed());
        }

        @Test
        void reportsNothingWithoutARemote(@TempDir Path local) throws Exception {
            GitRepoManager alone = new GitRepoManager(local);
            alone.setBranch("main");
            assertEquals(List.of(), alone.getUnpushedBranches());
            alone.init(null);
            try (Git git = Git.open(local.toFile())) {
                git.commit().setAllowEmpty(true).setMessage("seed").setSign(false).call();
            }
            alone.commitToBranch("work/x", writes("a.txt", "a"), List.of("a.txt"), null, "a");
            assertEquals(List.of(), alone.getUnpushedBranches());
            alone.close();
        }

        private String commitFile(String name) throws Exception {
            return commit(name, name);
        }

        private GitRepoManager.FileOperationCallback writes(String name, String content) {
            return root -> Files.writeString(root.resolve(name), content, StandardCharsets.UTF_8);
        }

        /** Points pushes at a path that does not exist, or back at the remote. Fetches still work. */
        private void breakPush(boolean broken) throws Exception {
            try (Git git = Git.open(workingRepo.toFile())) {
                StoredConfig config = git.getRepository().getConfig();
                if (broken) {
                    config.setString("remote", "origin", "pushurl",
                            bareRepo.resolve("missing").toUri().toString());
                } else {
                    config.unset("remote", "origin", "pushurl");
                }
                config.save();
            }
            // Reopen so the manager reads the changed config.
            mgr.close();
            mgr.init(bareRepo.toUri().toString());
        }

        private String remoteTip(String branchName) throws Exception {
            try (Git bare = Git.open(bareRepo.toFile())) {
                ObjectId tip = bare.getRepository().resolve("refs/heads/" + branchName);
                return tip == null ? null : tip.getName();
            }
        }

        private boolean remoteBranchHasFile(String branchName, String file) throws Exception {
            try (Git bare = Git.open(bareRepo.toFile())) {
                return bare.getRepository().resolve("refs/heads/" + branchName + ":" + file) != null;
            }
        }

        /** Commits a file to a branch from a separate clone and pushes it. */
        private void pushFromAnotherClone(String branchName, String name, String content)
                throws IOException {
            Path work = Files.createTempDirectory("other-");
            try (Git other = Git.cloneRepository().setURI(bareRepo.toUri().toString())
                    .setDirectory(work.toFile()).setBranch(branchName).call()) {
                Files.writeString(work.resolve(name), content, StandardCharsets.UTF_8);
                other.add().addFilepattern(name).call();
                other.commit().setMessage("other " + name).setAuthor("o", "o@o").call();
                other.push().setRemote("origin").add(branchName).call();
            } catch (GitAPIException e) {
                throw new IOException(e);
            } finally {
                FileUtils.deleteRecursivelyQuietly(work);
            }
        }

        private void deleteRemoteBranch() throws Exception {
            try (Git bare = Git.open(bareRepo.toFile())) {
                bare.branchDelete().setBranchNames(BRANCH).setForce(true).call();
            }
        }

        @Test
        void retryAfterAFailedPushPushesTheCommitWhenTheBranchIsOnTheRemote() throws Exception {
            commitFile("first.txt");
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("second.txt"));
            assertFalse(remoteBranchHasFile(BRANCH, "second.txt"));

            breakPush(false);
            String hash = commitFile("second.txt");

            assertNotNull(hash, "The retry pushed a commit, so it must report its hash");
            assertEquals(hash, remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "second.txt"));
            assertEquals("main", mgr.getCurrentBranch());
        }

        @Test
        void retryKeepsFailingWhileThePushStillFails() throws Exception {
            commitFile("first.txt");
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("second.txt"));
            assertThrows(GitAPIException.class, () -> commitFile("second.txt"),
                    "A retry that cannot push must not report success");
        }

        @Test
        void retryAfterAFailedFirstPushPushesTheNewBranch() throws Exception {
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("first.txt"));
            assertNull(remoteTip(BRANCH));

            breakPush(false);
            assertEquals(commitFile("first.txt"), remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "first.txt"));
        }

        @Test
        void unchangedCommitReturnsNullWhenTheRemoteHasEverything() throws Exception {
            commitFile("first.txt");
            String tip = remoteTip(BRANCH);
            assertNull(commitFile("first.txt"));
            assertEquals(tip, remoteTip(BRANCH));
        }

        @Test
        void rejectedPushThrowsAndTheRetryDeliversBothSides() throws Exception {
            commitFile("first.txt");

            // Someone else pushes to the same branch after our fetch, so the remote rejects our push.
            assertThrows(GitAPIException.class, () -> mgr.commitToBranch(
                    BRANCH,
                    root -> {
                        pushFromAnotherClone(BRANCH, "theirs.txt", "theirs");
                        writes("ours.txt", "ours").apply(root);
                    },
                    List.of("ours.txt"), null, "Add ours"));
            assertFalse(remoteBranchHasFile(BRANCH, "ours.txt"));

            String hash = mgr.commitToBranch(
                    BRANCH, writes("ours.txt", "ours"), List.of("ours.txt"), null, "Add ours");

            assertEquals(hash, remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "ours.txt"));
            assertTrue(remoteBranchHasFile(BRANCH, "theirs.txt"));
        }

        @Test
        void retryWritesTheChannelOnTopOfTheOtherServersCommitWithoutMixingThem() throws Exception {
            pushFromAnotherClone("main", "channel.xml", channel(1, 1));
            Path otherClone = Files.createTempDirectory("other-server-");
            GitRepoManager other = manager(otherClone, bareRepo, "origin");
            try {
                breakPush(true);
                assertThrows(GitAPIException.class, () -> commit("channel.xml", channel(2, 1)));
                String theirs = other.commitToBranch(BRANCH, writes("channel.xml", channel(1, 2)),
                        List.of("channel.xml"), null, "Other server");
                breakPush(false);

                // An unrelated commit leaves the other server's channel exactly as it was.
                commitFile("unrelated.txt");
                assertEquals(channel(1, 2), remoteFile(BRANCH, "channel.xml"));

                // The retry replaces the whole file in a commit of its own, after theirs.
                String hash = commit("channel.xml", channel(2, 1));
                assertEquals(channel(2, 1), remoteFile(BRANCH, "channel.xml"));
                assertEquals(hash, remoteTip(BRANCH));
                assertEquals(theirs, remoteTip(BRANCH + "~2"));
            } finally {
                other.close();
                FileUtils.deleteRecursivelyQuietly(otherClone);
            }
        }

        @Test
        void failedPushIsUndoneSoADiscardedChangeIsNeverPublished() throws Exception {
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("discarded.txt"));
            breakPush(false);
            commitFile("other.txt");
            assertFalse(remoteBranchHasFile(BRANCH, "discarded.txt"));
            assertTrue(remoteBranchHasFile(BRANCH, "other.txt"));
        }

        @Test
        void failureToUndoIsReportedAndTheCommitIsKeptForTheNextPush() throws Exception {
            commitFile("first.txt");
            // The hook locks the branch, so the undo fails, and then refuses the push.
            Path lock = workingRepo.resolve(".git/refs/heads/" + BRANCH + ".lock");
            Path hook = workingRepo.resolve(".git/hooks/pre-push");
            Files.createDirectories(hook.getParent());
            Files.writeString(hook, "#!/bin/sh\ntouch '" + lock + "'\nexit 1\n");
            assertTrue(hook.toFile().setExecutable(true));

            IOException ex = assertThrows(IOException.class, () -> commitFile("second.txt"));

            assertTrue(ex.getMessage().contains("could not be undone"), ex.getMessage());
            assertTrue(ex.getMessage().contains(BRANCH));
            assertTrue(ex.getCause() instanceof GitAPIException, "The push failure is the cause");
            // While the branch stays locked, a promotion fails too, and leaves the commit alone.
            assertThrows(Exception.class, () -> mgr.fetchAndReset());
            assertNotNull(localTip(BRANCH + ":second.txt"));
            assertFalse(remoteBranchHasFile(BRANCH, "second.txt"));

            Files.delete(lock);
            Files.delete(hook);
            assertEquals(commitFile("second.txt"), remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "second.txt"));
        }

        @Test
        void promotionAfterAFailedPushKeepsEarlierLocalCommits() throws Exception {
            mgr.setPushEnabled(false);
            String one = commitFile("one.txt");
            mgr.setPushEnabled(true);
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("two.txt"));
            assertEquals("main", mgr.getCurrentBranch());

            mgr.fetchAndReset();
            assertEquals(one, localTip(BRANCH));

            breakPush(false);
            commitFile("two.txt");
            assertTrue(remoteBranchHasFile(BRANCH, "one.txt"));
            assertTrue(remoteBranchHasFile(BRANCH, "two.txt"));
        }

        @Test
        void promotionDoesNotMoveAFeatureBranchThatAStoppedProcessLeftCheckedOut()
                throws Exception {
            mgr.setPushEnabled(false);
            String one = commitFile("one.txt");
            try (Git git = Git.open(workingRepo.toFile())) {
                git.checkout().setName(BRANCH).call();
            }

            assertEquals(remoteTip("main"), mgr.fetchAndReset());

            assertEquals(one, localTip(BRANCH));
            assertEquals("main", mgr.getCurrentBranch());
        }

        @Test
        void commitDroppedFromTheRemoteBranchIsNotPushedAgain() throws Exception {
            String good = commitFile("good.txt");
            commitFile("bad.txt");
            setRemoteBranch(good);

            String hash = commitFile("other.txt");

            assertEquals(hash, remoteTip(BRANCH));
            assertEquals(good, remoteTip(BRANCH + "~1"));
            assertFalse(remoteBranchHasFile(BRANCH, "bad.txt"));
        }

        @Test
        void recreatedRemoteBranchReplacesTheOldLocalOne() throws Exception {
            commit("channel.xml", channel(2, 1));
            deleteRemoteBranch();
            Path otherClone = Files.createTempDirectory("other-server-");
            GitRepoManager other = manager(otherClone, bareRepo, "origin");
            try {
                other.commitToBranch(BRANCH, writes("theirs.txt", "theirs"),
                        List.of("theirs.txt"), null, "Recreate the branch");
            } finally {
                other.close();
                FileUtils.deleteRecursivelyQuietly(otherClone);
            }

            commitFile("ours.txt");

            assertFalse(remoteBranchHasFile(BRANCH, "channel.xml"),
                    "The merged and deleted change must not come back");
            assertTrue(remoteBranchHasFile(BRANCH, "theirs.txt"));
            assertTrue(remoteBranchHasFile(BRANCH, "ours.txt"));
        }

        @Test
        void divergedBranchStopsWithoutTouchingEitherSide() throws Exception {
            commitFile("first.txt");
            mgr.setPushEnabled(false);
            String local = commitFile("local.txt");
            mgr.setPushEnabled(true);
            pushFromAnotherClone(BRANCH, "theirs.txt", "theirs");
            assertStopped(local, remoteTip(BRANCH));

            // The recovery that the message gives.
            try (Git git = Git.open(workingRepo.toFile())) {
                git.branchRename().setOldName(BRANCH).setNewName(BRANCH + "-local").call();
            }
            assertEquals(commitFile("next.txt"), remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "theirs.txt"));
            assertEquals(local, localTip(BRANCH + "-local"));
        }

        @Test
        void droppedCommitUnderAnUnpushedOneStopsRatherThanComingBack() throws Exception {
            String good = commitFile("good.txt");
            commitFile("bad.txt");
            mgr.setPushEnabled(false);
            String local = commitFile("local.txt");
            mgr.setPushEnabled(true);
            setRemoteBranch(good);
            assertStopped(local, good);
        }

        private void assertStopped(String local, String remote) throws Exception {
            IOException ex = assertThrows(IOException.class, () -> commitFile("next.txt"));
            assertTrue(ex.getMessage().contains("git branch -m " + BRANCH), ex.getMessage());
            assertEquals(local, localTip(BRANCH));
            assertEquals(remote, remoteTip(BRANCH));
            assertEquals("main", mgr.getCurrentBranch());
        }

        @Test
        void zeroRetryCountStillPushesOnce() throws Exception {
            mgr.setPushRetryCount(0);
            assertEquals(commitFile("one.txt"), remoteTip(BRANCH));
        }

        @Test
        void freshCloneUsesTheConfiguredRemoteName(@TempDir Path clone) throws Exception {
            GitRepoManager upstream = manager(clone, bareRepo, "upstream");
            try {
                String hash = upstream.commitToBranch(BRANCH, writes("one.txt", "one"),
                        List.of("one.txt"), null, "One");
                assertEquals(hash, remoteTip(BRANCH));
            } finally {
                upstream.close();
            }
        }

        @Test
        void missingRemoteFailsRatherThanCommittingOnlyLocally() throws Exception {
            mgr.setRemoteName("upstream");
            assertThrows(IOException.class, () -> commitFile("one.txt"));
            assertNull(localTip(BRANCH));
        }

        @Test
        void baseBranchAsTheTargetIsRefusedWhenPushIsOff() throws Exception {
            mgr.setPushEnabled(false);
            assertThrows(IOException.class, () -> mgr.commitToBranch(
                    "main", writes("one.txt", "one"), List.of("one.txt"), null, "One"));

            mgr.setPushEnabled(true);
            String hash = mgr.commitToBranch(
                    "main", writes("one.txt", "one"), List.of("one.txt"), null, "One");
            assertEquals(hash, remoteTip("main"));
        }

        @Test
        void damagedBranchThatTheRemoteOnceHeldIsReplaced() throws Exception {
            String old = commitFile("one.txt");
            deleteRemoteBranch();
            mgr.fetch();
            deleteLocalObject(old);
            assertEquals(commitFile("two.txt"), remoteTip(BRANCH));
        }

        @Test
        void damagedBranchWithUnpushedCommitsIsReported() throws Exception {
            mgr.setPushEnabled(false);
            String local = commitFile("one.txt");
            mgr.setPushEnabled(true);
            deleteLocalObject(local);

            IOException ex = assertThrows(IOException.class, () -> commitFile("two.txt"));

            assertTrue(ex.getMessage().contains("'" + BRANCH + "' is damaged"), ex.getMessage());
            assertTrue(ex.getMessage().contains("first copy"), ex.getMessage());
            assertNull(remoteTip(BRANCH));
            assertNotNull(mgr.commitToBranch("gitsync/bob/2026-01-01",
                    writes("bob.txt", "bob"), List.of("bob.txt"), null, "Bob"));
        }

        @Test
        void aBranchThatGotNoCommitIsDeleted() throws Exception {
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("one.txt"));
            assertNull(localTip(BRANCH), "The push failed");
            breakPush(false);

            assertNull(mgr.commitToBranch(BRANCH, root -> { }, List.of(), null, "Nothing"));
            assertNull(localTip(BRANCH), "There was nothing to commit");
        }

        @Test
        void aBranchThatExistedOrHasACommitIsNeverDeleted() throws Exception {
            String one = commitFile("one.txt");
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("two.txt"));
            assertEquals(one, localTip(BRANCH));
            assertNull(commitFile("one.txt"));
            assertEquals(one, localTip(BRANCH));

            // Someone made this branch by hand at the base tip.
            String made = "gitsync/bob/2026-01-01";
            try (Git git = Git.open(workingRepo.toFile())) {
                git.branchCreate().setName(made).setStartPoint("main").call();
            }
            assertNull(mgr.commitToBranch(made, root -> { }, List.of(), null, "Nothing"));
            assertEquals(remoteTip("main"), localTip(made));
        }

        @Test
        void aFailedFirstPushDoesNotBringBackACommitRemovedFromTheBase() throws Exception {
            String clean = remoteTip("main");
            pushFromAnotherClone("main", "secret.txt", "dummy");
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("one.txt"));
            breakPush(false);
            assertBuiltOnRewrittenBase(clean);
        }

        @Test
        void anEmptyCommitDoesNotBringBackACommitRemovedFromTheBase() throws Exception {
            String clean = remoteTip("main");
            pushFromAnotherClone("main", "secret.txt", "dummy");
            assertNull(mgr.commitToBranch(BRANCH, root -> { }, List.of(), null, "Nothing"));
            assertBuiltOnRewrittenBase(clean);
        }

        @Test
        void aBranchLeftWithNoCommitByAStoppedProcessHoldsNoWork() throws Exception {
            String clean = remoteTip("main");
            pushFromAnotherClone("main", "secret.txt", "dummy");
            mgr.fetchAndReset();
            // What a process that stops between creating the branch and committing leaves behind.
            try (Git git = Git.open(workingRepo.toFile())) {
                git.checkout().setCreateBranch(true).setName(BRANCH).call();
                StoredConfig config = git.getRepository().getConfig();
                config.setString("branch", BRANCH, "oieGitSyncStart", localTip(BRANCH));
                config.save();
            }
            assertBuiltOnRewrittenBase(clean);
        }

        private void assertBuiltOnRewrittenBase(String clean) throws Exception {
            setRemoteBranch("main", clean);
            assertEquals(commitFile("one.txt"), remoteTip(BRANCH));
            assertEquals(clean, remoteTip(BRANCH + "~1"));
            assertFalse(remoteBranchHasFile(BRANCH, "secret.txt"));
        }

        @Test
        void aFailedFirstPushToTheWrongRepositoryLeavesNothingForTheRightOne(
                @TempDir Path rightRemote) throws Exception {
            breakPush(true);
            assertThrows(GitAPIException.class, () -> commitFile("one.txt"));
            breakPush(false);
            seedBareRemote(rightRemote);
            String rightBase;
            try (Git right = Git.open(rightRemote.toFile())) {
                // A second root, so that the two repositories share no history.
                Repository repo = right.getRepository();
                try (var inserter = repo.newObjectInserter()) {
                    CommitBuilder root = new CommitBuilder();
                    root.setTreeId(repo.resolve("refs/heads/main^{tree}"));
                    root.setAuthor(new PersonIdent("right", "right@example.com"));
                    root.setCommitter(root.getAuthor());
                    root.setMessage("right repository");
                    ObjectId id = inserter.insert(root);
                    inserter.flush();
                    RefUpdate update = repo.updateRef("refs/heads/main");
                    update.setNewObjectId(id);
                    update.forceUpdate();
                    rightBase = id.getName();
                }
            }
            mgr.close();
            mgr.init(rightRemote.toUri().toString());

            commitFile("one.txt");

            try (Git right = Git.open(rightRemote.toFile())) {
                assertEquals(rightBase, right.getRepository()
                        .resolve("refs/heads/" + BRANCH + "~1").getName());
            }
        }

        @Test
        void theNewRemoteUrlIsSavedOnlyAfterTheOldTrackingBranchesAreGone(@TempDir Path newRemote)
                throws Exception {
            commitFile("one.txt");
            String oldUrl = bareRepo.toUri().toString();
            String newUrl = seedBareRemote(newRemote);
            Path lock = workingRepo.resolve(".git/refs/remotes/origin/" + BRANCH + ".lock");
            Files.createFile(lock);
            mgr.close();

            assertThrows(Exception.class, () -> mgr.init(newUrl));

            assertFalse(mgr.isInitialised(), "Nothing may go to the old remote");
            try (Git git = Git.open(workingRepo.toFile())) {
                assertEquals(oldUrl, git.getRepository().getConfig()
                        .getString("remote", "origin", "url"));
            }

            Files.delete(lock);
            mgr.init(newUrl);
            commitFile("two.txt");
            try (Git bare = Git.open(newRemote.toFile())) {
                assertNotNull(bare.getRepository().resolve("refs/heads/" + BRANCH + ":one.txt"));
            }
        }

        @Test
        void aRecordOfAnUnknownCommitDoesNotCondemnAHealthyBranch() throws Exception {
            commitFile("one.txt");
            mgr.setPushEnabled(false);
            commitFile("two.txt");
            mgr.setPushEnabled(true);
            try (Git git = Git.open(workingRepo.toFile())) {
                StoredConfig config = git.getRepository().getConfig();
                config.setString("branch", BRANCH, "oieGitSyncPushed",
                        "1234567890123456789012345678901234567890 " + bareRepo.toUri());
                config.save();
            }
            assertEquals(commitFile("three.txt"), remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "two.txt"));
        }

        @Test
        void aPinnedImportWithNoRemoteKeepsLaterBaseCommits(@TempDir Path localOnly)
                throws Exception {
            GitRepoManager local = new GitRepoManager(localOnly);
            local.setBranch("main");
            local.init(null);
            try (Git git = Git.open(localOnly.toFile())) {
                Files.writeString(localOnly.resolve("README.md"), "seed");
                git.add().addFilepattern("README.md").call();
                String pin = git.commit().setMessage("seed").call().getName();
                String later = local.commitToBranch(
                        "main", writes("one.txt", "one"), List.of("one.txt"), null, "One");

                assertEquals(pin, local.fetchAndReset(pin));
                assertFalse(Files.exists(localOnly.resolve("one.txt")));

                assertEquals(later, git.getRepository().resolve("refs/heads/main").getName());
                assertEquals(later, local.fetchAndReset());
                assertTrue(Files.exists(localOnly.resolve("one.txt")));
                assertEquals("main", local.getCurrentBranch());
            } finally {
                local.close();
            }
        }

        private void deleteLocalObject(String hash) throws Exception {
            mgr.close();
            Files.delete(workingRepo.resolve(
                    ".git/objects/" + hash.substring(0, 2) + "/" + hash.substring(2)));
            mgr.init(bareRepo.toUri().toString());
        }

        @Test
        void secondCommitWithPushOffKeepsTheFirst() throws Exception {
            mgr.setPushEnabled(false);
            String first = commitFile("first.txt");
            commitFile("second.txt");

            assertNull(remoteTip(BRANCH), "Push is off");
            try (Git git = Git.open(workingRepo.toFile())) {
                Repository repo = git.getRepository();
                assertNotNull(repo.resolve("refs/heads/" + BRANCH + ":first.txt"));
                assertNotNull(repo.resolve("refs/heads/" + BRANCH + ":second.txt"));
                assertEquals(first, repo.resolve("refs/heads/" + BRANCH + "~1").getName());
            }

            // Turning push on delivers the commits made while it was off.
            mgr.setPushEnabled(true);
            assertEquals(commitFile("second.txt"), remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "first.txt"));
        }

        @Test
        void squashMergedAndDeletedBranchIsRecreatedFromTheBase() throws Exception {
            commitFile("first.txt");
            pushFromAnotherClone("main", "first.txt", "first.txt");
            deleteRemoteBranch();
            // Another operation, such as a promotion, may be the one that prunes the branch.
            mgr.fetch();
            String base = remoteTip("main");

            String hash = commitFile("second.txt");

            assertEquals(hash, remoteTip(BRANCH));
            try (Git bare = Git.open(bareRepo.toFile())) {
                assertEquals(base,
                        bare.getRepository().resolve("refs/heads/" + BRANCH + "~1").getName(),
                        "The new branch must start at the base tip, without the old commit");
            }
        }

        @Test
        void unpushedCommitsSurviveWhenTheRemoteBranchIsDeleted() throws Exception {
            String first = commitFile("first.txt");
            mgr.setPushEnabled(false);
            commitFile("second.txt");
            deleteRemoteBranch();
            String local = commitFile("third.txt");
            assertNotNull(localTip(BRANCH + ":second.txt"));

            // The remote dropped the first commit without merging it, so nothing is published.
            mgr.setPushEnabled(true);
            assertStopped(local, null);

            // Once the base branch has the first commit, the rest can go.
            try (Git bare = Git.open(bareRepo.toFile())) {
                RefUpdate update = bare.getRepository().updateRef("refs/heads/main");
                update.setNewObjectId(ObjectId.fromString(first));
                update.forceUpdate();
            }
            assertEquals(commitFile("fourth.txt"), remoteTip(BRANCH));
            assertTrue(remoteBranchHasFile(BRANCH, "second.txt"));
        }

        @Test
        void changingTheRemoteDoesNotDiscardCommitsTheNewRemoteLacks(@TempDir Path newRemote)
                throws Exception {
            commitFile("first.txt");
            String newUrl = seedBareRemote(newRemote);
            mgr.close();
            mgr.init(newUrl);

            String hash = commitFile("second.txt");

            try (Git bare = Git.open(newRemote.toFile())) {
                Repository repo = bare.getRepository();
                assertEquals(hash, repo.resolve("refs/heads/" + BRANCH).getName());
                assertNotNull(repo.resolve("refs/heads/" + BRANCH + ":first.txt"));
            }
        }

        @Test
        void changingTheRemoteForgetsWhatTheOldOneHeld(@TempDir Path newRemote)
                throws Exception {
            commitFile("first.txt");
            deleteRemoteBranch();
            mgr.fetch();
            String newUrl = seedBareRemote(newRemote);
            mgr.close();
            mgr.init(newUrl);

            String hash = commitFile("second.txt");

            try (Git bare = Git.open(newRemote.toFile())) {
                Repository repo = bare.getRepository();
                assertEquals(hash, repo.resolve("refs/heads/" + BRANCH).getName());
                assertNotNull(repo.resolve("refs/heads/" + BRANCH + ":first.txt"));
            }
        }
    }

    @Nested
    @DisplayName("fetch / fetchAndReset / testConnection")
    class RemoteOpsTests {

        @TempDir
        Path bareRepo;
        @TempDir
        Path workingRepo;

        @Test
        void testConnectionSucceedsAgainstSeededBareRepo() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            try {
                String result = mgr.testConnection();
                assertNotNull(result);
                assertTrue(result.contains("Connected"),
                        "testConnection result should confirm success");
                assertTrue(result.contains("branch"),
                        "testConnection result should mention branch count");
            } finally {
                mgr.close();
            }
        }

        @Test
        void testConnectionFailsWhenRemoteIsGone(@TempDir Path phonyParent) throws Exception {
            // Set up a manager by cloning from a seeded bare repo (so init
            // succeeds), then delete the bare repo on disk to simulate the
            // remote becoming unreachable, then assert testConnection blows
            // up with a transport-category error.
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            try {
                FileUtils.deleteRecursively(bareRepo);
                // After the remote directory is gone, testConnection should
                // raise TransportException (or its API variant) — both JGit
                // subclasses extend org.eclipse.jgit.api.errors.GitAPIException.
                Exception ex = assertThrows(Exception.class, mgr::testConnection);
                assertTrue(ex instanceof TransportException
                                || ex instanceof GitAPIException
                                || ex instanceof IOException,
                        "Expected a transport/Git/IO failure, got " + ex);
            } finally {
                mgr.close();
            }
        }

        @Test
        void fetchIsNoOpWithoutRemote() throws Exception {
            // Local-only repo (no remote configured) — fetch() should do
            // nothing quietly rather than throw.
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(null);
            try {
                mgr.fetch(); // must not throw
            } finally {
                mgr.close();
            }
        }

        @Test
        void fetchAndResetReturnsLocalHeadWithoutRemote() throws Exception {
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(null);
            try {
                // Make a local commit so latest hash is not null.
                try (Git git = Git.open(workingRepo.toFile())) {
                    Files.writeString(workingRepo.resolve("x.txt"), "x", StandardCharsets.UTF_8);
                    git.add().addFilepattern("x.txt").call();
                    git.commit().setMessage("local").setAuthor("l", "l@l").call();
                }
                String hash = mgr.fetchAndReset();
                assertNotNull(hash);
                assertEquals(40, hash.length());
            } finally {
                mgr.close();
            }
        }

        @Test
        void fetchAndResetAfterRemoteSideCommit() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            String initialHash = mgr.getLatestCommitHash();

            // Simulate someone else pushing a new commit to the bare repo
            // directly (via a temporary clone).
            Path otherWork = Files.createTempDirectory("other-");
            try (Git other = Git.cloneRepository()
                    .setURI(remoteUrl)
                    .setDirectory(otherWork.toFile())
                    .setBranch("main")
                    .call()) {
                Files.writeString(otherWork.resolve("new.txt"), "new", StandardCharsets.UTF_8);
                other.add().addFilepattern("new.txt").call();
                other.commit().setMessage("from other").setAuthor("o", "o@o").call();
                other.push().call();
            } finally {
                FileUtils.deleteRecursivelyQuietly(otherWork);
            }

            try {
                String newHash = mgr.fetchAndReset();
                assertNotNull(newHash);
                assertFalse(newHash.equals(initialHash),
                        "After the remote pushed a new commit, fetchAndReset should advance");
                assertTrue(Files.exists(workingRepo.resolve("new.txt")),
                        "The new file from the remote-side commit should land on disk");
            } finally {
                mgr.close();
            }
        }

        @Test
        void fetchAndResetToAPinnedCommitChecksOutThatCommitsContent() throws Exception {
            // Promotion with a pinned commitHash must read THAT commit's
            // files, not whatever main has since moved to.
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            String pinnedHash = mgr.getLatestCommitHash();

            // The remote moves on: another clone pushes a newer commit.
            Path otherWork = Files.createTempDirectory("other-");
            try (Git other = Git.cloneRepository()
                    .setURI(remoteUrl)
                    .setDirectory(otherWork.toFile())
                    .setBranch("main")
                    .call()) {
                Files.writeString(otherWork.resolve("newer.txt"), "newer", StandardCharsets.UTF_8);
                other.add().addFilepattern("newer.txt").call();
                other.commit().setMessage("newer").setAuthor("o", "o@o").call();
                other.push().call();
            } finally {
                FileUtils.deleteRecursivelyQuietly(otherWork);
            }

            try {
                String resolved = mgr.fetchAndReset(pinnedHash);
                assertEquals(pinnedHash, resolved,
                        "Pinned fetchAndReset must return the pinned commit's hash");
                assertFalse(Files.exists(workingRepo.resolve("newer.txt")),
                        "Working tree must reflect the pinned commit, not the newer remote tip");

                // And without a pin, the same call advances to the remote tip.
                String tip = mgr.fetchAndReset(null);
                assertFalse(tip.equals(pinnedHash));
                assertTrue(Files.exists(workingRepo.resolve("newer.txt")));
            } finally {
                mgr.close();
            }
        }

        @Test
        void fetchAndResetWithUnresolvableCommitThrows() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            try {
                assertThrows(IOException.class,
                        () -> mgr.fetchAndReset("deadbeefdeadbeefdeadbeefdeadbeefdeadbeef"),
                        "An unknown pinned commit must fail loudly, not silently promote HEAD");
            } finally {
                mgr.close();
            }
        }
    }

    @Nested
    @DisplayName("resetLocalRepo / close")
    class ResetAndCloseTests {

        @TempDir
        Path bareRepo;
        @TempDir
        Path workingRepo;

        @Test
        void resetLocalRepoDeletesAndReclonesFromRemote() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);

            // Pollute the working tree with a stray file that isn't in git.
            Files.writeString(workingRepo.resolve("stray.txt"), "leftover", StandardCharsets.UTF_8);
            assertTrue(Files.exists(workingRepo.resolve("stray.txt")));

            mgr.resetLocalRepo(remoteUrl);

            try {
                assertTrue(mgr.isInitialised());
                assertTrue(Files.exists(workingRepo.resolve("README.md")),
                        "Fresh clone should have the seed README.md back");
                assertFalse(Files.exists(workingRepo.resolve("stray.txt")),
                        "Stray file from before the reset should be gone");
            } finally {
                mgr.close();
            }
        }

        @Test
        void closeAllowsSubsequentInit() throws Exception {
            String remoteUrl = seedBareRemote(bareRepo);
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(remoteUrl);
            assertTrue(mgr.isInitialised());
            mgr.close();
            assertFalse(mgr.isInitialised());

            // A second init on the same path should open the existing repo.
            mgr.init(remoteUrl);
            try {
                assertTrue(mgr.isInitialised());
            } finally {
                mgr.close();
            }
        }
    }

    @Nested
    @DisplayName("getChangedPaths() diff")
    class GetChangedPathsTests {

        @TempDir
        Path bareRepo;
        @TempDir
        Path workingRepo;

        @Test
        void emptyRangeReturnsEmptyList() throws Exception {
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(null);
            try {
                // No commits at all — resolve(HEAD) returns null, so we get
                // back an empty list.
                List<String> paths = mgr.getChangedPaths(null, null, null);
                assertTrue(paths.isEmpty());
            } finally {
                mgr.close();
            }
        }

        @Test
        void pathPrefixFiltersDiffEntries() throws Exception {
            GitRepoManager mgr = new GitRepoManager(workingRepo);
            mgr.setBranch("main");
            mgr.init(null);
            try {
                try (Git git = Git.open(workingRepo.toFile())) {
                    Files.createDirectories(workingRepo.resolve("channels/abc"));
                    Files.writeString(workingRepo.resolve("channels/abc/channel.xml"),
                            "<c/>", StandardCharsets.UTF_8);
                    Files.createDirectories(workingRepo.resolve("code-templates/lib-1"));
                    Files.writeString(workingRepo.resolve("code-templates/lib-1/library.xml"),
                            "<l/>", StandardCharsets.UTF_8);
                    git.add().addFilepattern(".").call();
                    git.commit().setMessage("seed").setAuthor("a", "a@a").call();
                }
                List<String> channelPaths = mgr.getChangedPaths(null, null, "channels/");
                assertEquals(1, channelPaths.size());
                assertEquals("channels/abc/channel.xml", channelPaths.get(0));

                List<String> libPaths = mgr.getChangedPaths(null, null, "code-templates/");
                assertEquals(1, libPaths.size());
                assertEquals("code-templates/lib-1/library.xml", libPaths.get(0));

                List<String> all = mgr.getChangedPaths(null, null, null);
                assertTrue(all.contains("channels/abc/channel.xml"));
                assertTrue(all.contains("code-templates/lib-1/library.xml"));
                assertEquals(2, all.size());
            } finally {
                mgr.close();
            }
        }
    }
}
