/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mockStatic;

import com.mirth.connect.plugins.gitsync.model.GitSyncStatus;
import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.server.controllers.ControllerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Checks that a fault in or around the clone never loses a change or reports a false success. */
@DisplayName("Safety of the local repository")
class RepositorySafetyTest {

    private static final String BRANCH = "work/alice";
    private static final Duration SOON = Duration.ofSeconds(20);

    @TempDir
    Path root;

    private Path bare;
    private Path clone;
    private Path work;
    private String url;
    private GitRepoManager manager;

    @BeforeEach
    void setUp() throws Exception {
        bare = root.resolve("bare");
        clone = root.resolve("clone");
        work = root.resolve("work");
        url = bare.toUri().toString();
        Git.init().setBare(true).setDirectory(bare.toFile()).setInitialBranch("main").call()
                .close();
        try (Git git = Git.cloneRepository().setURI(url).setDirectory(work.toFile()).call()) {
            Files.writeString(work.resolve("README.md"), "seed");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("seed").setSign(false).call();
            git.push().add("HEAD:refs/heads/main").call();
        }
        manager = new GitRepoManager(clone);
        manager.setPushRetryCount(1);
    }

    @AfterEach
    void tearDown() {
        manager.close();
    }

    private static void write(Path tree, String file, String text) throws IOException {
        Files.createDirectories(tree.resolve(file).getParent());
        Files.writeString(tree.resolve(file), text);
    }

    private String commit(String branch, String file) throws Exception {
        return manager.commitToBranch(branch, tree -> write(tree, file, file),
                List.of("channels"), null, "Add " + file);
    }

    /** Pushes a ref straight to the remote, as another person could. */
    private void pushFromOutside(String refSpec) throws Exception {
        try (Git git = Git.open(work.toFile())) {
            git.push().add(refSpec).call();
        }
    }

    private String remote(String ref) throws IOException {
        try (Git git = Git.open(bare.toFile())) {
            var id = git.getRepository().resolve(ref);
            return id == null ? null : id.getName();
        }
    }

    private Properties settings(GitSyncPlugin plugin) {
        Properties settings = plugin.getDefaultProperties();
        settings.setProperty(GitSyncProperties.ENABLED, "true");
        settings.setProperty(GitSyncProperties.REPO_PATH, clone.toString());
        settings.setProperty(GitSyncProperties.REMOTE_URL, url);
        settings.setProperty(GitSyncProperties.COMMIT_BRANCH_PATTERN, "day2/{username}");
        return settings;
    }

    // --- Commits reach the branch ---

    @ParameterizedTest
    @ValueSource(strings = {BRANCH, "main", "origin/main"})
    void aTagWithTheNameOfABranchDoesNotDivertACommit(String tag) throws Exception {
        pushFromOutside("HEAD:refs/tags/" + tag);
        manager.init(url);
        for (String file : List.of("channels/a.xml", "channels/b.xml")) {
            assertEquals(commit(BRANCH, file), remote("refs/heads/" + BRANCH));
            assertNotNull(remote("refs/heads/" + BRANCH + ":" + file));
        }
    }

    @Test
    void refusesToCommitIfSomethingMovedTheClone() throws Exception {
        manager.init(url);
        IOException refusal = assertThrows(IOException.class, () -> manager.commitToBranch(BRANCH,
                tree -> {
                    try (Git git = Git.open(clone.toFile())) {
                        git.checkout().setName("main").call();
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                    write(tree, "channels/a.xml", "a");
                }, List.of("channels"), null, "Lost?"));
        assertTrue(refusal.getMessage().contains("stay pending"), refusal.getMessage());
        assertEquals(null, remote("refs/heads/" + BRANCH));
        assertEquals(commit(BRANCH, "channels/a.xml"), remote("refs/heads/" + BRANCH));
    }

    @Test
    void aCloneThatMovedGetsNoStrayCommitOnTheBaseBranch() throws Exception {
        // With no remote, nothing would reset the base branch afterwards.
        manager.init(null);
        try (Git git = Git.open(clone.toFile())) {
            git.commit().setAllowEmpty(true).setMessage("seed").setSign(false).call();
            var before = git.getRepository().resolve("refs/heads/main");
            assertThrows(IOException.class, () -> manager.commitToBranch(BRANCH, tree -> {
                git.getRepository().updateRef("HEAD").link("refs/heads/main");
                write(tree, "channels/a.xml", "a");
            }, List.of("channels"), null, "Stray?"));
            assertEquals(before, git.getRepository().resolve("refs/heads/main"));
        }
    }

    @Test
    void theCommitterIsTheConfiguredIdentity() throws Exception {
        manager.setAuthorName("Git Sync");
        manager.setAuthorEmail("sync@example.invalid");
        manager.init(url);
        String hash = manager.commitToBranch(BRANCH, tree -> write(tree, "channels/a.xml", "a"),
                List.of("channels"), null, "Edit", "Alice", "alice@example.invalid");
        try (Git git = Git.open(bare.toFile()); RevWalk walk = new RevWalk(git.getRepository())) {
            RevCommit commit = walk.parseCommit(git.getRepository().resolve(hash));
            PersonIdent committer = commit.getCommitterIdent();
            assertEquals("Git Sync <sync@example.invalid>",
                    committer.getName() + " <" + committer.getEmailAddress() + ">");
            assertEquals("Alice", commit.getAuthorIdent().getName());
        }
    }

    // --- Repositories and branches that the plugin cannot build on ---

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fillsARepositoryThatHasNoCommits(boolean withRemote) throws Exception {
        Path empty = root.resolve("empty");
        Git.init().setBare(true).setDirectory(empty.toFile()).call().close();
        manager.init(withRemote ? empty.toUri().toString() : null);
        assertTrue(manager.getUnpushedBranches().isEmpty());

        String first = commit("gitsync/fullsync/today", "channels/a.xml");
        String second = commit("gitsync/fullsync/today", "channels/b.xml");

        try (Git git = Git.open((withRemote ? empty : clone).toFile());
                RevWalk walk = new RevWalk(git.getRepository())) {
            var repo = git.getRepository();
            assertEquals(second, repo.resolve("refs/heads/gitsync/fullsync/today").getName());
            assertEquals(first, walk.parseCommit(repo.resolve(second)).getParent(0).getName());
            // A pull request needs a base branch that shares history with the new one.
            RevCommit base = walk.parseCommit(repo.resolve("refs/heads/main"));
            assertEquals(base, walk.parseCommit(repo.resolve(first)).getParent(0));
            assertEquals(0, base.getParentCount());
            assertEquals(org.eclipse.jgit.lib.Constants.EMPTY_TREE_ID, base.getTree().getId());
        }
    }

    @Test
    void doesNotStartABaseBranchThatItCouldNotPush() throws Exception {
        Path empty = root.resolve("empty");
        Git.init().setBare(true).setDirectory(empty.toFile()).call().close();
        manager.setPushEnabled(false);
        manager.init(empty.toUri().toString());
        IOException refusal = assertThrows(IOException.class,
                () -> commit(BRANCH, "channels/a.xml"));
        assertTrue(refusal.getMessage().contains("has no commits"), refusal.getMessage());
        manager.setPushEnabled(true);
        assertNotNull(commit(BRANCH, "channels/a.xml"));
    }

    @Test
    void doesNotStartABaseBranchIfTheRemoteHasOtherBranches() throws Exception {
        manager.init(url);
        manager.setBranch("mian");
        assertThrows(IOException.class, () -> commit(BRANCH, "channels/a.xml"));
        assertNull(remote("refs/heads/mian"));
    }

    @ParameterizedTest
    @CsvSource({
        "true, work/alice, work", "true, work, work/alice",
        "false, work/alice, work", "false, work, work/alice"})
    void saysWhichBranchBlocksTheNameOfAnother(boolean onRemote, String existing, String wanted)
            throws Exception {
        if (onRemote) {
            pushFromOutside("HEAD:refs/heads/" + existing);
            manager.init(url);
        } else {
            manager.setPushEnabled(false);
            manager.init(url);
            commit(existing, "channels/a.xml");
            manager.setPushEnabled(true);
        }
        IOException refusal = assertThrows(IOException.class,
                () -> commit(wanted, "channels/b.xml"));
        for (String part : List.of("'" + existing + "'", "'" + wanted + "'",
                onRemote ? "on the remote" : clone.toString(), "stay pending")) {
            assertTrue(refusal.getMessage().contains(part), refusal.getMessage());
        }
        assertNull(remote("refs/heads/" + wanted));
    }

    // --- A Git host that does not answer ---

    /** A host that accepts a connection and then says nothing. */
    private static ServerSocket silentHost() throws IOException {
        return new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1", "ssh://git@127.0.0.1"})
    void everyRemoteOperationGivesUpOnASilentHost(String host) throws Exception {
        try (ServerSocket silent = silentHost()) {
            String stalled = host + ":" + silent.getLocalPort() + "/r.git";
            manager.setRemoteTimeoutSeconds(1);
            assertTimeoutPreemptively(SOON, () -> {
                assertThrows(IOException.class, () -> manager.init(stalled));
            });
            assertFalse(manager.isInitialised());
            manager.init(url);
            manager.close();
            manager.init(stalled);
            assertTimeoutPreemptively(SOON, () -> {
                assertThrows(Exception.class, manager::testConnection);
                assertThrows(Exception.class, manager::fetch);
                assertThrows(Exception.class, () -> commit(BRANCH, "channels/a.xml"));
            });
        }
    }

    @Test
    void aSilentHostDelaysNeitherTheStartNorTheStopOfTheServer() throws Exception {
        try (ServerSocket silent = silentHost()) {
            GitSyncPlugin plugin = new GitSyncPlugin();
            Properties settings = settings(plugin);
            settings.setProperty(GitSyncProperties.REMOTE_URL,
                    "http://127.0.0.1:" + silent.getLocalPort() + "/r.git");
            settings.setProperty(GitSyncProperties.REMOTE_TIMEOUT_SECONDS, "7");
            plugin.init(settings);
            assertTimeoutPreemptively(Duration.ofSeconds(5), plugin::start);
            silent.accept().close();
            assertTimeoutPreemptively(Duration.ofSeconds(10), plugin::stop);
            plugin.awaitClone();
        }
    }

    @Test
    void aServerThatStopsDoesNotWaitForARunningOperation() throws Exception {
        manager.init(url);
        var inside = new java.util.concurrent.CountDownLatch(1);
        var finish = new java.util.concurrent.CountDownLatch(1);
        Thread running = new Thread(() -> assertDoesNotThrow(() -> manager.withRepoLock(() -> {
            inside.countDown();
            finish.await();
            return null;
        })));
        running.start();
        inside.await();
        assertFalse(assertTimeoutPreemptively(SOON, () -> manager.shutDown(1)));
        finish.countDown();
        running.join();
        assertTrue(manager.shutDown(1));
        assertThrows(IOException.class, () -> manager.init(url));
    }

    // --- What a stopped operation leaves ---

    @Test
    void aCommitThatFailsPartWayLeavesNoFilesBehind() throws Exception {
        manager.init(url);
        commit(BRANCH, "channels/X/channel.xml");
        write(clone, ".gitsync-pending/bob/manifest.json", "{}");
        write(clone, ".gitsync-ignore", "id");
        assertThrows(IOException.class, () -> manager.commitToBranch("work/bob", tree -> {
            write(tree, "channels/X/channel.xml", "not reviewed");
            write(tree, "config-map/y", "not reviewed");
            throw new IOException("stopped");
        }, List.of("channels"), null, "Fails"));

        manager.fetchAndReset();
        assertFalse(Files.exists(clone.resolve("channels/X/channel.xml")));
        assertFalse(Files.exists(clone.resolve("config-map/y")));
        assertTrue(Files.exists(clone.resolve(".gitsync-pending/bob/manifest.json")));
        assertTrue(Files.exists(clone.resolve(".gitsync-ignore")));
        assertNotNull(commit(BRANCH, "channels/Y/channel.xml"));
    }

    // --- Clone and reset ---

    @Test
    void aLockLeftByAStoppedServerDoesNotBlockTheNextStart() throws Exception {
        manager.init(url);
        manager.close();
        for (String lock : List.of("index.lock", "HEAD.lock", "refs/heads/main.lock")) {
            Path file = Files.createFile(clone.resolve(".git/" + lock));
            Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(86400)));
        }
        Path live = Files.createFile(clone.resolve(".git/gc.log.lock"));
        manager.init(url);
        assertTrue(Files.exists(live), "A lock of the running server is in use");
        assertNotNull(commit(BRANCH, "channels/a.xml"));
    }

    @Test
    void aSaveBeforeTheFirstCloneDoesNotBlockIt() throws Exception {
        assertThrows(IOException.class, () -> manager.init(root.resolve("none").toUri() + ""));
        write(clone, ".gitsync-pending/alice/manifest.json", "{}");
        manager.init(url);
        assertTrue(Files.exists(clone.resolve("README.md")));
        assertTrue(Files.exists(clone.resolve(".gitsync-pending/alice/manifest.json")));
        assertFalse(Files.exists(clone.resolve(".gitsync-clone")));
    }

    @Test
    void doesNotCloneIntoAFolderWithOtherFiles() throws Exception {
        write(clone, "keep.txt", "keep");
        assertThrows(IOException.class, () -> manager.init(url));
        assertThrows(IOException.class, () -> manager.resetLocalRepo(url));
        assertEquals("keep", Files.readString(clone.resolve("keep.txt")));
        assertFalse(Files.exists(clone.resolve(".git")));
    }

    @Test
    void aResetThatCannotCloneChangesNothing() throws Exception {
        manager.init(url);
        manager.setPushEnabled(false);
        commit(BRANCH, "channels/a.xml");
        write(clone, ".gitsync-pending/alice/manifest.json", "{}");
        Files.move(bare, root.resolve("away"));

        assertThrows(Exception.class, () -> manager.resetLocalRepo(url));

        assertTrue(manager.isInitialised());
        assertEquals(1, manager.getUnpushedBranches().size());
        assertTrue(Files.exists(clone.resolve(".gitsync-pending/alice/manifest.json")));
        Files.move(root.resolve("away"), bare);

        manager.resetLocalRepo(url);
        assertTrue(manager.getUnpushedBranches().isEmpty());
        assertFalse(Files.exists(clone.resolve(".gitsync-pending")));
        assertFalse(Files.exists(clone.resolve(".gitsync-old")));
        assertTrue(Files.exists(clone.resolve("README.md")));
    }

    @Test
    void aResetWithNoRemoteKeepsTheOnlyCopy() throws Exception {
        manager.init(null);
        IOException refusal =
                assertThrows(IOException.class, () -> manager.resetLocalRepo(null));
        assertTrue(refusal.getMessage().contains("only copy"), refusal.getMessage());
        assertTrue(Files.exists(clone.resolve(".git")));
    }

    @Test
    void aResetLeavesTheRepositoryOfAnotherProject() throws Exception {
        Path project = root.resolve("project");
        Git.init().setDirectory(project.toFile()).call().close();
        write(project, "source.txt", "keep");
        GitRepoManager other = new GitRepoManager(project);
        assertThrows(IOException.class, () -> other.resetLocalRepo(url));
        assertEquals("keep", Files.readString(project.resolve("source.txt")));
    }

    @Test
    void aResetThatAStoppedServerInterruptedIsUndone() throws Exception {
        manager.init(url);
        manager.close();
        Files.move(clone.resolve(".git"), clone.resolve(".gitsync-old"));
        manager.init(url);
        assertNotNull(commit(BRANCH, "channels/a.xml"));
    }

    // --- Imports of a named commit ---

    @Test
    void importsOnlyAFullCommitHashThatIsOnTheBaseBranch() throws Exception {
        manager.init(url);
        String base = manager.fetchAndReset();
        String feature = commit(BRANCH, "channels/a.xml");
        for (String refused : List.of("main", "origin/" + BRANCH, "HEAD", base.substring(0, 12),
                feature, "1".repeat(40), base + "~0")) {
            assertThrows(IOException.class, () -> manager.fetchAndReset(refused), refused);
        }
        pushFromOutside("HEAD:refs/heads/other");
        assertEquals(base, manager.fetchAndReset(base));
    }

    // --- Deletions ---

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDeletionStaysPendingWhileAnotherBranchHasTheChannel(boolean push) throws Exception {
        manager.setPushEnabled(push);
        manager.init(url);
        commit("day1/alice", "channels/X/channel.xml");
        manager.close();
        GitSyncPlugin plugin = new GitSyncPlugin();
        Properties settings = settings(plugin);
        settings.setProperty(GitSyncProperties.PUSH_ENABLED, String.valueOf(push));
        plugin.init(settings);
        plugin.start();
        try (var factory = mockStatic(ControllerFactory.class, RETURNS_DEEP_STUBS);
                var database = EngineDatabase.listing(Map.of("Y", 1))) {
            PendingChangeTracker tracker = new PendingChangeTracker(clone);
            tracker.recordDelete("alice", PendingChange.Type.CHANNEL, "X", "Orders", true);
            tracker.recordDelete("alice", PendingChange.Type.CHANNEL, "never", "Never", true);
            tracker.recordModify("alice", new PendingChange(PendingChange.Type.CHANNEL, "Y", "Y",
                            PendingChange.Action.MODIFY, 1),
                    dir -> write(dir, "channels/Y/channel.xml", "<y/>"));

            IllegalStateException kept = assertThrows(IllegalStateException.class,
                    () -> plugin.commitPending("alice", "Day 2"));
            assertTrue(kept.getMessage().contains("'Orders' is still on day1/alice"),
                    kept.getMessage());
            assertTrue(kept.getMessage().startsWith("Committed what changed"));
            List<PendingChange> pending = plugin.getPending("alice").getChanges();
            assertEquals(List.of("X"), pending.stream().map(PendingChange::getId).toList());

            // Once the other branch is gone, the deletion has nothing left to do.
            try (Git git = Git.open(clone.toFile()); Git remote = Git.open(bare.toFile())) {
                git.branchDelete().setBranchNames("day1/alice").setForce(true).call();
                if (push) {
                    remote.branchDelete().setBranchNames("day1/alice").setForce(true).call();
                }
            }
            plugin.commitPending("alice", "Day 2");
            assertTrue(plugin.getPending("alice").isEmpty());
        } finally {
            plugin.stop();
        }
    }

    // --- Deletions that a merge of the target branch would not carry ---

    private GitSyncPlugin startPlugin(boolean push) {
        GitSyncPlugin plugin = new GitSyncPlugin();
        Properties settings = settings(plugin);
        settings.setProperty(GitSyncProperties.PUSH_ENABLED, String.valueOf(push));
        plugin.init(settings);
        plugin.start();
        plugin.awaitClone();
        return plugin;
    }

    private void deleteOrders() throws Exception {
        new PendingChangeTracker(clone).recordDelete("alice", PendingChange.Type.CHANNEL, "X",
                "Orders", true);
    }

    /** Runs Git commands in the work tree of another person. */
    private void git(String... commands) throws Exception {
        gitIn(work, commands);
    }

    private static void gitIn(Path folder, String... commands) throws Exception {
        try (Git git = Git.open(folder.toFile())) {
            var repo = git.getRepository();
            for (String command : commands) {
                String[] words = command.split(" ");
                switch (words[0]) {
                    case "fetch" -> git.fetch().setRemoveDeletedRefs(true).call();
                    case "checkout" -> git.checkout().setName(words[1])
                            .setCreateBranch(repo.exactRef("refs/heads/" + words[1]) == null)
                            .setStartPoint(words.length > 2 ? words[2] : null).call();
                    case "add" -> {
                        write(folder, words[1], words[1]);
                        git.add().addFilepattern(".").call();
                        git.commit().setMessage(command).setSign(false).call();
                    }
                    case "merge" -> assertTrue(git.merge().include(repo.resolve(words[1])).call()
                            .getMergeStatus().isSuccessful(), command);
                    case "push" -> git.push().add(words[1]).call();
                    case "delete" -> git.branchDelete().setBranchNames(words[1]).setForce(true)
                            .call();
                    default -> throw new IllegalArgumentException(command);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true, merge", "true, delete", "false, merge", "false, delete"})
    void aDeletionStaysPendingWhileOnlyTheBaseBranchHasTheChannel(boolean push, String advice)
            throws Exception {
        manager.setPushEnabled(push);
        manager.init(url);
        commit("day2/alice", "channels/A/channel.xml");
        manager.close();
        git("add channels/X/channel.xml", "push HEAD:refs/heads/main");
        GitSyncPlugin plugin = startPlugin(push);
        try (var factory = mockStatic(ControllerFactory.class, RETURNS_DEEP_STUBS);
                var database = EngineDatabase.listing(Map.of("Y", 1))) {
            deleteOrders();
            for (int attempt = 0; attempt < 2; attempt++) {
                IllegalStateException kept = assertThrows(IllegalStateException.class,
                        () -> plugin.commitPending("alice", "Remove"));
                assertTrue(kept.getMessage().contains("'Orders' is still on main"),
                        kept.getMessage());
                assertTrue(kept.getMessage().contains("Merge 'main' into 'day2/alice'"),
                        kept.getMessage());
                assertEquals(1, plugin.getPending("alice").getChanges().size());
            }

            // Do what the message says.
            if (push && advice.equals("merge")) {
                git("fetch", "checkout day2/alice origin/day2/alice", "merge origin/main",
                        "push day2/alice");
            } else if (push) {
                try (Git remote = Git.open(bare.toFile())) {
                    remote.branchDelete().setBranchNames("day2/alice").setForce(true).call();
                }
            } else if (advice.equals("merge")) {
                gitIn(clone, "checkout day2/alice", "merge origin/main", "checkout main");
            } else {
                gitIn(clone, "delete day2/alice");
            }
            assertNotNull(plugin.commitPending("alice", "Remove"));
            assertTrue(plugin.getPending("alice").isEmpty());
            assertMergeRemovesOrders(push);
        } finally {
            plugin.stop();
        }
    }

    private void assertMergeRemovesOrders(boolean push) throws Exception {
        if (push) {
            git("fetch", "checkout check origin/main", "merge origin/day2/alice");
        } else {
            gitIn(clone, "checkout check origin/main", "merge day2/alice");
        }
        assertFalse(Files.exists((push ? work : clone).resolve("channels/X/channel.xml")));
    }

    @Test
    void aDeletionStaysPendingIfBothBranchesAddedTheChannel() throws Exception {
        manager.init(url);
        commit("day2/alice", "channels/X/channel.xml");
        manager.close();
        git("add channels/X/channel.xml", "push HEAD:refs/heads/main");
        GitSyncPlugin plugin = startPlugin(true);
        try (var factory = mockStatic(ControllerFactory.class, RETURNS_DEEP_STUBS);
                var database = EngineDatabase.listing(Map.of("Y", 1))) {
            deleteOrders();
            IllegalStateException kept = assertThrows(IllegalStateException.class,
                    () -> plugin.commitPending("alice", "Remove"));
            assertTrue(kept.getMessage().contains("Merge 'main' into 'day2/alice'"),
                    kept.getMessage());
            git("fetch", "checkout day2/alice origin/day2/alice", "merge origin/main",
                    "push day2/alice");
            assertNotNull(plugin.commitPending("alice", "Remove"));
            assertTrue(plugin.getPending("alice").isEmpty());
            assertMergeRemovesOrders(true);
        } finally {
            plugin.stop();
        }
    }

    @Test
    void aDeletionThatTheTargetBranchAlreadyCarriesIsDone() throws Exception {
        git("add channels/X/channel.xml", "push HEAD:refs/heads/main");
        GitSyncPlugin plugin = startPlugin(true);
        try (var factory = mockStatic(ControllerFactory.class, RETURNS_DEEP_STUBS);
                var database = EngineDatabase.listing(Map.of("Y", 1))) {
            deleteOrders();
            assertNotNull(plugin.commitPending("alice", "Remove"));
            deleteOrders();
            assertNull(plugin.commitPending("alice", "Remove again"));
            assertTrue(plugin.getPending("alice").isEmpty());
            assertMergeRemovesOrders(true);
        } finally {
            plugin.stop();
        }
    }

    @Test
    void aDeletionOfAChannelThatGitNeverHadIsDone() throws Exception {
        GitSyncPlugin plugin = startPlugin(true);
        try (var factory = mockStatic(ControllerFactory.class, RETURNS_DEEP_STUBS);
                var database = EngineDatabase.listing(Map.of("Y", 1))) {
            deleteOrders();
            assertNull(plugin.commitPending("alice", "Remove"));
            assertTrue(plugin.getPending("alice").isEmpty());
        } finally {
            plugin.stop();
        }
    }

    // --- A first clone that runs or failed ---

    @Test
    void theStatusAnswersWhileTheFirstCloneRuns() throws Exception {
        try (ServerSocket silent = silentHost()) {
            GitSyncPlugin plugin = new GitSyncPlugin();
            Properties settings = settings(plugin);
            settings.setProperty(GitSyncProperties.REMOTE_URL,
                    "http://127.0.0.1:" + silent.getLocalPort() + "/r.git");
            plugin.init(settings);
            // A settings save clones in its own thread.
            for (boolean save : new boolean[] {false, true}) {
                if (!save) {
                    plugin.start();
                }
                Thread cloning = new Thread(save ? plugin::openRepository : plugin::awaitClone);
                cloning.start();
                silent.setSoTimeout((int) SOON.toMillis());
                try (var connection = silent.accept()) {
                    var status = assertTimeoutPreemptively(Duration.ofSeconds(2),
                            plugin::getStatus);
                    assertTrue(status.isCloning());
                    assertFalse(status.isRepoInitialised());
                }
                refuseUntilDone(silent, cloning);
                assertFalse(plugin.getStatus().isCloning());
            }
            plugin.stop();
        }
    }

    /**
     * Closes every connection until the clone gives up. The HTTP client connects again after a
     * connection that closes, and the next clone must not be taken for that one.
     */
    private static void refuseUntilDone(ServerSocket host, Thread cloning) throws IOException {
        host.setSoTimeout(100);
        boolean running;
        boolean connected;
        do {
            running = cloning.isAlive();
            connected = true;
            try {
                host.accept().close();
            } catch (SocketTimeoutException e) {
                connected = false;
            }
        } while (running || connected);
    }

    @Test
    void theStatusAnswersIfACloneStartsWhileItWaits() throws Exception {
        try (ServerSocket silent = silentHost()) {
            GitSyncPlugin plugin = new GitSyncPlugin();
            plugin.init(settings(plugin));
            var field = GitSyncPlugin.class.getDeclaredField("repoManager");
            field.setAccessible(true);
            GitRepoManager cloner = (GitRepoManager) field.get(plugin);
            AtomicReference<GitSyncStatus> answer = new AtomicReference<>();
            Thread request = new Thread(() -> answer.set(plugin.getStatus()));
            CountDownLatch waiting = new CountDownLatch(1);
            Thread cloning = new Thread(() -> assertThrows(IOException.class,
                    () -> cloner.withRepoLock(() -> {
                        request.start();
                        while (request.getState() != Thread.State.TIMED_WAITING
                                && request.getState() != Thread.State.WAITING) {
                            Thread.onSpinWait();
                        }
                        waiting.countDown();
                        cloner.init("http://127.0.0.1:" + silent.getLocalPort() + "/r.git");
                        return null;
                    })));
            cloning.start();
            assertTrue(waiting.await(SOON.toSeconds(), TimeUnit.SECONDS));
            silent.setSoTimeout((int) SOON.toMillis());
            try (var connection = silent.accept()) {
                request.join(5000);
                assertNotNull(answer.get(), "The status waited for the clone");
                assertTrue(answer.get().isCloning());
            }
            refuseUntilDone(silent, cloning);
            plugin.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"commit", "snapshot", "import", "test"})
    void theNextOperationTriesAFailedCloneAgain(String operation) throws Exception {
        Files.move(bare, root.resolve("away"));
        GitSyncPlugin plugin = startPlugin(true);
        try (var factory = mockStatic(ControllerFactory.class, RETURNS_DEEP_STUBS);
                var database = EngineDatabase.listing(Map.of("Y", 1))) {
            deleteOrders();
            assertFalse(plugin.getStatus().isRepoInitialised());
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> run(plugin, operation));
            assertTrue(failure.getMessage().contains("not initialised"), failure.getMessage());
            assertTrue(failure.getMessage().contains("try again"), failure.getMessage());
            assertEquals(1, plugin.getPending("alice").getChanges().size());

            Files.move(root.resolve("away"), bare);
            try {
                run(plugin, operation);
            } catch (Exception e) {
                // Some operations need more of the engine than this test has.
                assertFalse(String.valueOf(e.getMessage()).contains("not initialised"), e::toString);
            }
            assertTrue(plugin.getStatus().isRepoInitialised());
        } finally {
            plugin.stop();
        }
    }

    private static void run(GitSyncPlugin plugin, String operation) throws Exception {
        switch (operation) {
            case "commit" -> plugin.commitPending("alice", "Retry");
            case "snapshot" -> plugin.triggerFullSync();
            case "import" -> {
                var request = new com.mirth.connect.plugins.gitsync.model.PromotionRequest();
                request.setDryRun(true);
                plugin.promote(request);
            }
            default -> plugin.testConnection();
        }
    }

    @Test
    void aDisabledPluginDoesNotClone() throws Exception {
        GitSyncPlugin plugin = new GitSyncPlugin();
        Properties settings = settings(plugin);
        settings.setProperty(GitSyncProperties.ENABLED, "false");
        plugin.init(settings);
        plugin.start();
        assertThrows(IllegalStateException.class, () -> run(plugin, "import"));
        assertFalse(Files.exists(clone.resolve(".git")));
        plugin.stop();
    }
}
