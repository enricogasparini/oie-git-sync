/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mockStatic;

import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.server.controllers.ControllerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Properties;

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
        assertThrows(IOException.class, () -> manager.resetLocalRepo(null));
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
}
