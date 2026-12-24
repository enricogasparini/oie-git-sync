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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.mirth.commons.encryption.Encryptor;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.Connector;
import com.mirth.connect.model.ExtensionPermission;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.model.codetemplates.BasicCodeTemplateProperties;
import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrarySaveResult;
import com.mirth.connect.model.codetemplates.CodeTemplateProperties.CodeTemplateType;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.plugins.gitsync.model.GitSyncStatus;
import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.plugins.gitsync.model.PendingChangeList;
import com.mirth.connect.plugins.gitsync.model.PromotionRequest;
import com.mirth.connect.server.controllers.CodeTemplateController;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

/**
 * Unit tests for GitSyncPlugin. Covers the parts of the plugin facade that
 * don't require a running OIE server — the constant / default properties
 * contract, extension permissions, save-hook early returns, credential save
 * policy (via update()), and the status round-trip after init/start.
 *
 * Heavier flows (promote(), triggerFullSync(), commitPending()) are
 * validated by the live container tests in the refactor branch rather than
 * here, because they need real OIE ControllerFactory wiring that can't be
 * cleanly stood up inside a unit test without mocking a dozen layers.
 */
class GitSyncPluginTest {

    @TempDir
    Path repoPath;

    GitSyncPlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new GitSyncPlugin();
    }

    @AfterEach
    void tearDown() {
        if (plugin != null) {
            try {
                plugin.stop();
            } catch (Throwable ignored) {
                // stop() should never throw, but don't let AfterEach mask a
                // test's real failure if it does.
            }
        }
        // Reset SyncGuard state in case a test left it suppressed.
        SyncGuard.clearSuppression();
    }

    private Properties baseProperties() {
        Properties p = plugin.getDefaultProperties();
        p.setProperty(GitSyncProperties.ENABLED, "true");
        p.setProperty(GitSyncProperties.REPO_PATH, repoPath.toString());
        p.setProperty(GitSyncProperties.NODE_ROLE, NodeRole.BOTH.name());
        return p;
    }

    @Nested
    @DisplayName("getDefaultProperties()")
    class DefaultProperties {

        @Test
        void includesEveryKnownKeyWithAnExpectedDefault() {
            Properties defaults = plugin.getDefaultProperties();

            assertAll(
                    () -> assertEquals("false", defaults.getProperty(GitSyncProperties.ENABLED)),
                    () -> assertEquals(GitSyncProperties.DEFAULT_REPO_PATH,
                            defaults.getProperty(GitSyncProperties.REPO_PATH)),
                    () -> assertEquals("", defaults.getProperty(GitSyncProperties.REMOTE_URL)),
                    () -> assertEquals(GitSyncProperties.DEFAULT_REMOTE_NAME,
                            defaults.getProperty(GitSyncProperties.REMOTE_NAME)),
                    () -> assertEquals(GitSyncProperties.DEFAULT_BRANCH,
                            defaults.getProperty(GitSyncProperties.BRANCH)),
                    () -> assertEquals("true", defaults.getProperty(GitSyncProperties.PUSH_ENABLED)),
                    () -> assertEquals("3", defaults.getProperty(GitSyncProperties.PUSH_RETRY_COUNT)),
                    () -> assertEquals("2000",
                            defaults.getProperty(GitSyncProperties.PUSH_RETRY_DELAY_MS)),
                    () -> assertEquals(CredentialType.NONE.name(),
                            defaults.getProperty(GitSyncProperties.CREDENTIAL_TYPE)),
                    () -> assertEquals("", defaults.getProperty(GitSyncProperties.CREDENTIAL_USERNAME)),
                    () -> assertEquals("", defaults.getProperty(GitSyncProperties.CREDENTIAL_PASSWORD)),
                    () -> assertEquals(GitSyncProperties.DEFAULT_AUTHOR_NAME,
                            defaults.getProperty(GitSyncProperties.COMMIT_AUTHOR_NAME)),
                    () -> assertEquals(GitSyncProperties.DEFAULT_AUTHOR_EMAIL,
                            defaults.getProperty(GitSyncProperties.COMMIT_AUTHOR_EMAIL)),
                    () -> assertEquals(GitSyncProperties.DEFAULT_COMMIT_BRANCH_PATTERN,
                            defaults.getProperty(GitSyncProperties.COMMIT_BRANCH_PATTERN)),
                    () -> assertEquals(GitSyncProperties.DEFAULT_ENVIRONMENT,
                            defaults.getProperty(GitSyncProperties.ENVIRONMENT_NAME)),
                    () -> assertEquals(NodeRole.BOTH.name(),
                            defaults.getProperty(GitSyncProperties.NODE_ROLE)),
                    () -> assertEquals("true", defaults.getProperty(GitSyncProperties.SYNC_CHANNELS)),
                    () -> assertEquals("true",
                            defaults.getProperty(GitSyncProperties.SYNC_CODE_TEMPLATES)),
                    () -> assertEquals("true",
                            defaults.getProperty(GitSyncProperties.SYNC_GLOBAL_SCRIPTS)),
                    () -> assertEquals("true",
                            defaults.getProperty(GitSyncProperties.SYNC_CHANNEL_GROUPS)),
                    () -> assertEquals("",
                            defaults.getProperty(GitSyncProperties.API_KEY)),
                    () -> assertEquals("",
                            defaults.getProperty(GitSyncProperties.DRIFT_BRANCH_PATTERN)));
        }

        @Test
        void defaultPropertiesAreADefensiveCopy() {
            Properties first = plugin.getDefaultProperties();
            first.setProperty(GitSyncProperties.BRANCH, "custom");
            Properties second = plugin.getDefaultProperties();
            assertEquals("main", second.getProperty(GitSyncProperties.BRANCH),
                    "Each call should produce a fresh Properties instance");
        }
    }

    @Nested
    @DisplayName("getExtensionPermissions()")
    class ExtensionPermissions {

        @Test
        void coverEveryOperationExactlyOnce() {
            List<String> registered = new ArrayList<>();
            java.util.Map<String, List<String>> byName = new java.util.TreeMap<>();
            for (ExtensionPermission p : plugin.getExtensionPermissions()) {
                registered.addAll(List.of(p.getOperationNames()));
                byName.put(p.getDisplayName(), List.of(p.getOperationNames()));
            }
            List<String> declared = new ArrayList<>(
                    List.of("getPluginProperties", "setPluginProperties"));
            for (var method : GitSyncServletInterface.class.getDeclaredMethods()) {
                var operation = method.getAnnotation(
                        com.mirth.connect.client.core.api.MirthOperation.class);
                if (operation != null) {
                    declared.add(operation.name());
                }
            }
            java.util.Collections.sort(registered);
            java.util.Collections.sort(declared);
            assertEquals(declared, registered);
            assertEquals(java.util.Set.of("promote", "previewPromotion"),
                    java.util.Set.copyOf(byName.get(GitSyncServletInterface.PERMISSION_PROMOTE)));
        }
    }

    @Nested
    @DisplayName("getPluginPointName()")
    class PluginPointName {

        @Test
        void matchesTheServletInterfacePluginPoint() {
            assertEquals(GitSyncServletInterface.PLUGIN_POINT, plugin.getPluginPointName());
            assertEquals("Git Sync", plugin.getPluginPointName());
        }
    }

    @Nested
    @DisplayName("init() + start() + getStatus()")
    class Lifecycle {

        @Test
        void turningPushOnWarnsAboutCommitsThatNeverReachedTheRemote(
                @TempDir Path bare, @TempDir Path clone) throws Exception {
            try (Git git = Git.init().setDirectory(clone.toFile()).setInitialBranch("main").call()) {
                git.commit().setAllowEmpty(true).setMessage("seed").setSign(false).call();
                Git.init().setBare(true).setDirectory(bare.toFile()).setInitialBranch("main")
                        .call().close();
                git.remoteAdd().setName("origin").setUri(new URIish(bare.toUri().toString()))
                        .call();
                git.push().add("main").call();
                git.checkout().setCreateBranch(true).setName("work/old").call();
                git.commit().setAllowEmpty(true).setMessage("one").setSign(false).call();
                git.commit().setAllowEmpty(true).setMessage("two").setSign(false).call();
            }
            // The remote cannot be reached from here on.
            FileUtils.deleteRecursively(bare);
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.REPO_PATH, clone.toString());
            props.setProperty(GitSyncProperties.PUSH_ENABLED, "false");
            plugin.init(props);
            plugin.start();
            plugin.awaitClone();
            assertEquals("work/old (2 commits)",
                    plugin.getStatus().getUnpushedBranches().get(0).toString());

            LoggerContext context = (LoggerContext) LogManager.getContext(false);
            List<String> logged = new ArrayList<>();
            AbstractAppender appender = new AbstractAppender(
                    "unpushed", null, null, true, Property.EMPTY_ARRAY) {
                @Override
                public void append(LogEvent event) {
                    logged.add(event.getMessage().getFormattedMessage());
                }
            };
            appender.start();
            context.getRootLogger().addAppender(appender);
            Configurator.setLevel(GitSyncPlugin.class.getName(), Level.WARN);
            try (var factory = mockStatic(ControllerFactory.class,
                    org.mockito.Mockito.RETURNS_DEEP_STUBS)) {
                props = (Properties) props.clone();
                props.setProperty(GitSyncProperties.PUSH_ENABLED, "true");
                plugin.update(props);
                assertEquals(1, logged.stream().filter(m -> m.contains("work/old (2 c")).count(),
                        String.valueOf(logged));
                plugin.update(props);
                assertEquals(1, logged.stream().filter(m -> m.contains("work/old (2 c")).count());
            } finally {
                Configurator.setLevel(GitSyncPlugin.class.getName(), Level.ERROR);
                context.getRootLogger().removeAppender(appender);
            }

            props.setProperty(GitSyncProperties.ENABLED, "false");
            try (var factory = mockStatic(ControllerFactory.class,
                    org.mockito.Mockito.RETURNS_DEEP_STUBS)) {
                plugin.update(props);
            }
            assertEquals("", plugin.getStatus().unpushedWarning());
        }

        @Test
        void freshInitLocalOnlyRepoExposesEnabledInStatus() {
            plugin.init(baseProperties());
            plugin.start();
            plugin.awaitClone();
            try {
                GitSyncStatus status = plugin.getStatus();
                assertAll(
                        () -> assertTrue(status.isEnabled()),
                        () -> assertTrue(status.isRepoInitialised()),
                        () -> assertEquals(NodeRole.BOTH.name(), status.getNodeRole()),
                        () -> assertEquals(GitSyncProperties.DEFAULT_ENVIRONMENT,
                                status.getEnvironmentName()));
            } finally {
                plugin.stop();
            }
        }

        @Test
        void disabledPluginDoesNotInitialiseRepositoryOnStart() {
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.ENABLED, "false");
            plugin.init(props);
            plugin.start();
            plugin.awaitClone();
            GitSyncStatus status = plugin.getStatus();
            assertFalse(status.isEnabled());
            assertFalse(status.isRepoInitialised(),
                    "A disabled plugin must not open or clone a repository on start()");
        }

        @Test
        void getSyncLogIsEmptyAfterFreshInit() {
            plugin.init(baseProperties());
            plugin.start();
            plugin.awaitClone();
            try {
                List<?> log = plugin.getSyncLog(50);
                assertNotNull(log);
                assertTrue(log.isEmpty());
            } finally {
                plugin.stop();
            }
        }

        @Test
        void getNodeRoleReflectsConfiguredProperty() {
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.NODE_ROLE, NodeRole.RECEIVER.name());
            plugin.init(props);
            assertEquals(NodeRole.RECEIVER, plugin.getNodeRole());
        }

        @Test
        void getNodeRoleDefaultsToBothForUnknownInput() {
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.NODE_ROLE, "NOT_A_VALID_ROLE");
            plugin.init(props);
            assertEquals(NodeRole.BOTH, plugin.getNodeRole(),
                    "Unknown role strings must default to BOTH, not crash");
        }

        @Test
        void stopOnUninitialisedPluginDoesNotThrow() {
            // Never called init — should still be a safe teardown.
            plugin.stop();
        }
    }

    @Nested
    @DisplayName("update() credential save policy")
    class UpdateCredentialPolicy {

        /** Saves these settings on top of a stored credential, and returns what gets stored. */
        private Properties saved(String stored, Consumer<Properties> change) throws Exception {
            Encryptor encryptor = mock(Encryptor.class);
            when(encryptor.encrypt("hunter2")).thenReturn("CIPHER");
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(encryptor);
            try (MockedStatic<ConfigurationController> mocked =
                            mockStatic(ConfigurationController.class);
                    var factory = mockStatic(ControllerFactory.class,
                            org.mockito.Mockito.RETURNS_DEEP_STUBS)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);
                Properties initial = baseProperties();
                initial.setProperty(GitSyncProperties.CREDENTIAL_TYPE,
                        CredentialType.HTTPS_TOKEN.name());
                initial.setProperty(GitSyncProperties.CREDENTIAL_PASSWORD, stored);
                plugin.init(initial);
                var extensions = ControllerFactory.getFactory().createExtensionController();
                Properties database = new Properties();
                org.mockito.Mockito.doAnswer(call -> {
                    database.putAll(call.<Properties>getArgument(1));
                    return null;
                }).when(extensions).setPluginProperties(any(), any(), eq(true));
                when(extensions.getPluginProperties(any(), any())).thenReturn(database);
                Properties next = (Properties) initial.clone();
                change.accept(next);
                plugin.update(next);
                var written = org.mockito.ArgumentCaptor.forClass(Properties.class);
                org.mockito.Mockito.verify(
                                ControllerFactory.getFactory().createExtensionController())
                        .setPluginProperties(eq("Git Sync"), written.capture(), eq(true));
                return written.getValue();
            }
        }

        @Test
        void aSaveWithoutThePasswordKeepsTheStoredValue() throws Exception {
            assertEquals("{enc}oldCipher",
                    saved("{enc}oldCipher", p -> p.remove(GitSyncProperties.CREDENTIAL_PASSWORD))
                            .getProperty(GitSyncProperties.CREDENTIAL_PASSWORD));
        }

        @Test
        void plaintextIncomingPasswordIsEncryptedBeforePersisting() throws Exception {
            assertEquals("{enc}CIPHER",
                    saved("", p -> p.setProperty(GitSyncProperties.CREDENTIAL_PASSWORD, "hunter2"))
                            .getProperty(GitSyncProperties.CREDENTIAL_PASSWORD));
        }
    }

    @Nested
    @DisplayName("save(Channel) hook guards")
    class SaveChannelGuards {

        /**
         * Create a Channel that can be cloned by ArtifactSerializer without
         * NPE'ing on its internal state. Same helper pattern as the
         * ArtifactSerializerTest.
         */
        private Channel buildChannel(String id, String name) {
            Channel c = new Channel();
            c.setId(id);
            c.setName(name);
            c.setRevision(1);
            c.setSourceConnector(new Connector("source"));
            return c;
        }

        @Test
        void saveIsNoOpWhenPluginIsDisabled() throws Exception {
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.ENABLED, "false");
            plugin.init(props);
            // init+start for the disabled plugin is fine — no repo created.
            plugin.start();
            plugin.awaitClone();

            // A save hook fires, but should return before touching the
            // (non-existent) pending tracker. We can't verify "did nothing"
            // directly; we verify "did not throw and did not create the
            // pending directory".
            plugin.save(buildChannel("ch-1", "X"), ServerEventContext.SYSTEM_USER_EVENT_CONTEXT);
            assertFalse(Files.exists(repoPath.resolve(".gitsync-pending")),
                    "Disabled plugin must not create the pending tracker directory");
        }

        @Test
        void saveIsNoOpWhenSyncChannelsIsDisabled() throws Exception {
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.SYNC_CHANNELS, "false");
            plugin.init(props);
            plugin.start();
            plugin.awaitClone();

            plugin.save(buildChannel("ch-1", "X"), ServerEventContext.SYSTEM_USER_EVENT_CONTEXT);
            assertFalse(Files.exists(repoPath.resolve(".gitsync-pending/admin")),
                    "syncChannels=false must prevent the pending entry from landing");
        }

        @Test
        void saveIsNoOpWhenSyncGuardIsSuppressed() throws Exception {
            Properties props = baseProperties();
            plugin.init(props);
            plugin.start();
            plugin.awaitClone();

            SyncGuard.suppressSync();
            try {
                plugin.save(buildChannel("ch-1", "X"),
                        ServerEventContext.SYSTEM_USER_EVENT_CONTEXT);
            } finally {
                SyncGuard.clearSuppression();
            }
            assertFalse(Files.exists(repoPath.resolve(".gitsync-pending/admin")),
                    "SyncGuard suppression must block the save hook from recording");
        }

        @Test
        void saveIsNoOpOnReceiverNode() throws Exception {
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.NODE_ROLE, NodeRole.RECEIVER.name());
            plugin.init(props);
            plugin.start();
            plugin.awaitClone();

            plugin.save(buildChannel("ch-1", "X"),
                    ServerEventContext.SYSTEM_USER_EVENT_CONTEXT);
            assertFalse(Files.exists(repoPath.resolve(".gitsync-pending/admin")),
                    "RECEIVER-only nodes must ignore save hooks entirely");
        }
    }

    @Nested
    @DisplayName("testConnection()")
    class TestConnectionTests {

        @Test
        void throwsIllegalStateWhenNotInitialised() {
            // init has not run — getStatus / testConnection should refuse.
            Exception ex =
                    org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                            () -> plugin.testConnection());
            assertTrue(ex instanceof IllegalStateException
                            || ex.getCause() instanceof IllegalStateException,
                    "Expected IllegalStateException or a wrapper thereof, got " + ex);
        }

        @Test
        void throwsIllegalStateWhenDisabledEvenAfterInit() {
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.ENABLED, "false");
            plugin.init(props);
            plugin.start();
            plugin.awaitClone();
            // Disabled plugin never opened the repo; testConnection should
            // complain that the manager is not initialised.
            org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                    () -> plugin.testConnection());
        }
    }

    @Nested
    @DisplayName("getPending() / getUsersWithPending() / discardPending()")
    class PendingApi {

        @Test
        void getPendingReturnsEmptyListBeforeAnySave() throws Exception {
            plugin.init(baseProperties());
            plugin.start();
            plugin.awaitClone();
            try {
                PendingChangeList list = plugin.getPending("alice");
                assertTrue(list.isEmpty());
                assertEquals("alice", list.getUsername());
            } finally {
                plugin.stop();
            }
        }

        @Test
        void getUsersWithPendingIsEmptyByDefault() throws Exception {
            plugin.init(baseProperties());
            plugin.start();
            plugin.awaitClone();
            try {
                assertTrue(plugin.getUsersWithPending().isEmpty());
            } finally {
                plugin.stop();
            }
        }

        @Test
        void discardPendingIsNoOpWithoutPriorSaves() throws Exception {
            plugin.init(baseProperties());
            plugin.start();
            plugin.awaitClone();
            try {
                plugin.discardPending("alice", "alice");
                assertTrue(plugin.getUsersWithPending().isEmpty());
            } finally {
                plugin.stop();
            }
        }
    }

    @Nested
    @DisplayName("commitPending()")
    class CommitPending {

        @TempDir
        Path bareRepo;

        @Test
        void rejectedPushKeepsPendingChangesAndTheRetryDeliversThem() throws Exception {
            startWithRemote();
            saveChannel("channel.xml");

            try (var factory = mockStatic(ControllerFactory.class,
                            org.mockito.Mockito.RETURNS_DEEP_STUBS);
                    var database = EngineDatabase.listing(Map.of("ch-1", 1));
                    Git bare = Git.open(bareRepo.toFile())) {
                // A branch called "work" stops the remote from creating "work/alice".
                bare.branchCreate().setName("work").call();
                assertThrows(Exception.class, () -> plugin.commitPending("alice", "Edit"));
                assertEquals(1, plugin.getPending("alice").size(),
                        "A rejected push must keep the pending changes");

                bare.branchDelete().setBranchNames("work").setForce(true).call();
                String hash = plugin.commitPending("alice", "Edit");

                assertEquals(hash,
                        bare.getRepository().resolve("refs/heads/work/alice").getName());
                assertTrue(plugin.getPending("alice").isEmpty());
            }
        }

        @Test
        void templateDeletedFromALibraryGoesFromGitAndFromThePromotionTarget(@TempDir Path target)
                throws Exception {
            startWithRemote();
            try (var factory = mockStatic(ControllerFactory.class,
                            org.mockito.Mockito.RETURNS_DEEP_STUBS);
                    var xml = mockStatic(ObjectXMLSerializer.class)) {
                ObjectXMLSerializer serializer = mock(ObjectXMLSerializer.class);
                xml.when(ObjectXMLSerializer::getInstance).thenReturn(serializer);
                when(serializer.serialize(any())).thenAnswer(call ->
                        call.getArgument(0) instanceof CodeTemplate template
                                ? template.getId()
                                : ((CodeTemplateLibrary) call.getArgument(0)).getCodeTemplates()
                                        .stream().map(CodeTemplate::getId)
                                        .collect(java.util.stream.Collectors.joining(",")));
                when(serializer.deserialize(anyString(), eq(CodeTemplate.class)))
                        .thenAnswer(call -> template(call.<String>getArgument(0)));
                when(serializer.deserialize(anyString(), eq(CodeTemplateLibrary.class)))
                        .thenAnswer(call -> library(call.<String>getArgument(0).split(",")));

                CodeTemplateController templates = mock(CodeTemplateController.class);
                when(ControllerFactory.getFactory().createCodeTemplateController())
                        .thenReturn(templates);
                when(templates.getCodeTemplates(any()))
                        .thenReturn(List.of(template("t1"), template("t2")));
                when(templates.getLibraryById("lib-1")).thenReturn(library("t1", "t2"));
                CodeTemplateLibrarySaveResult accepted = new CodeTemplateLibrarySaveResult();
                accepted.setLibrariesSuccess(true);
                when(templates.updateLibrariesAndTemplates(any(), any(), any(), any(), any(),
                        org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(accepted);

                saveLibrary(library("t1", "t2"));
                String first = plugin.commitPending("alice", "Two templates");
                // Saved twice before the commit, so the pending copy must drop the template too.
                saveLibrary(library("t1", "t2"));
                saveLibrary(library("t1"));
                when(templates.getLibraryById("lib-1")).thenReturn(library("t1"));
                String second = plugin.commitPending("alice", "One template");

                assertNotNull(inRemote(first, "code-templates/lib-1/t2.xml"));
                assertNotNull(inRemote(second, "code-templates/lib-1/library.xml"));
                assertNotNull(inRemote(second, "code-templates/lib-1/t1.xml"));
                assertNull(inRemote(second, "code-templates/lib-1/t2.xml"));

                when(templates.getLibraryById("lib-1")).thenReturn(library("t1", "t2"));
                when(templates.getLibraries(any(), org.mockito.ArgumentMatchers.anyBoolean()))
                        .thenReturn(List.of(library("t1", "t2")));
                GitRepoManager receiver = new GitRepoManager(target);
                receiver.setBranch("work/alice");
                receiver.init(bareRepo.toUri().toString());
                try {
                    PromotionRequest request = new PromotionRequest();
                    request.setDeploy(false);
                    var result = new PromotionService(receiver, new ArtifactSerializer(target))
                            .promote(request, new ImportState.Store() {
                                @Override
                                public ImportState load() {
                                    Properties state = new Properties();
                                    state.setProperty(
                                            GitSyncProperties.LAST_PROMOTED_COMMIT, first);
                                    return ImportState.from(state);
                                }

                                @Override
                                public boolean update(Consumer<ImportState> change) {
                                    change.accept(load());
                                    return true;
                                }
                            });
                    assertTrue(result.isSuccess(), String.valueOf(result.getErrors()));
                } finally {
                    receiver.close();
                }
                org.mockito.Mockito.verify(templates).updateLibrariesAndTemplates(
                        any(), any(), any(), eq(java.util.Set.of("t2")), any(),
                        org.mockito.ArgumentMatchers.anyBoolean());
            }
        }

        @Test
        void aCommitForSomeoneElseNamesTheCaller() throws Exception {
            startWithRemote();
            try (var factory = mockStatic(ControllerFactory.class,
                            org.mockito.Mockito.RETURNS_DEEP_STUBS);
                    var database = EngineDatabase.listing(Map.of("ch-1", 1));
                    Git bare = Git.open(bareRepo.toFile())) {
                saveChannel("channel.xml");
                plugin.commitPending("alice", "Edit", "bob\nCommitted-by: eve");
                saveChannel("channel.xml", "two.xml");
                plugin.commitPending("alice", "Own edit", "alice");
                var log = bare.log().add(bare.getRepository().resolve("refs/heads/work/alice"))
                        .call().iterator();
                assertEquals("Own edit", log.next().getFullMessage());
                String message = log.next().getFullMessage();
                assertTrue(message.startsWith("Edit\n\nCommitted-by: bob"), message);
                assertFalse(message.contains("\nCommitted-by: eve"), message);
            }
        }

        @Test
        void channelFolderIsReplacedAsAWhole() throws Exception {
            startWithRemote();
            try (var factory = mockStatic(ControllerFactory.class,
                            org.mockito.Mockito.RETURNS_DEEP_STUBS);
                    var database = EngineDatabase.listing(Map.of("ch-1", 1))) {
                saveChannel("channel.xml", "old-extra.txt");
                plugin.commitPending("alice", "Two files");
                saveChannel("channel.xml");
                Files.writeString(repoPath.resolve(
                        ".gitsync-pending/alice/channels/ch-1/channel.xml"), "<two/>");
                String hash = plugin.commitPending("alice", "One file");

                assertNotNull(inRemote(hash, "channels/ch-1/channel.xml"));
                assertNull(inRemote(hash, "channels/ch-1/old-extra.txt"));
            }
        }

        @Test
        void missingOrIncompletePendingCopyLeavesTheFolderInGitAlone() throws Exception {
            startWithRemote();
            try (var factory = mockStatic(ControllerFactory.class,
                            org.mockito.Mockito.RETURNS_DEEP_STUBS);
                    var database = EngineDatabase.listing(Map.of("ch-1", 1))) {
                saveChannel("channel.xml");
                String hash = plugin.commitPending("alice", "Channel");
                Path copy = repoPath.resolve(".gitsync-pending/alice/channels/ch-1");

                saveChannel("channel.xml");
                FileUtils.deleteRecursively(copy);
                assertThrows(java.io.IOException.class,
                        () -> plugin.commitPending("alice", "No copy"));

                saveChannel("channel.xml");
                Files.delete(copy.resolve("channel.xml"));
                assertThrows(java.io.IOException.class,
                        () -> plugin.commitPending("alice", "Empty copy"));

                assertEquals(1, plugin.getPending("alice").size());
                assertEquals(hash, inRemote("refs/heads/work/alice", null));
                assertNotNull(inRemote(hash, "channels/ch-1/channel.xml"));
            }
        }

        private void startWithRemote() throws Exception {
            seedRemote();
            Properties props = baseProperties();
            props.setProperty(GitSyncProperties.REMOTE_URL, bareRepo.toUri().toString());
            props.setProperty(GitSyncProperties.COMMIT_BRANCH_PATTERN, "work/{username}");
            props.setProperty(GitSyncProperties.PUSH_RETRY_COUNT, "1");
            plugin.init(props);
            plugin.start();
            plugin.awaitClone();
        }

        private CodeTemplateLibrary library(String... templateIds) {
            CodeTemplateLibrary library = new CodeTemplateLibrary();
            library.setId("lib-1");
            library.setName("Library");
            for (String id : templateIds) {
                library.getCodeTemplates().add(template(id));
            }
            return library;
        }

        private CodeTemplate template(String id) {
            CodeTemplate template = new CodeTemplate(id);
            template.setProperties(
                    new BasicCodeTemplateProperties(CodeTemplateType.FUNCTION, "return 1;"));
            return template;
        }

        private void saveLibrary(CodeTemplateLibrary library) throws Exception {
            new PendingChangeTracker(repoPath).recordModify(
                    "alice",
                    new PendingChange(PendingChange.Type.CODE_TEMPLATE_LIBRARY, "lib-1", "Library",
                            PendingChange.Action.MODIFY, 1),
                    dir -> new ArtifactSerializer(dir).serializeCodeTemplateLibrary(library));
        }

        private void saveChannel(String... files) throws Exception {
            new PendingChangeTracker(repoPath).recordModify(
                    "alice",
                    new PendingChange(PendingChange.Type.CHANNEL, "ch-1", "Channel 1",
                            PendingChange.Action.MODIFY, 1),
                    dir -> {
                        Files.createDirectories(dir.resolve("channels/ch-1"));
                        for (String file : files) {
                            Files.writeString(dir.resolve("channels/ch-1/" + file), "<one/>");
                        }
                    });
        }

        /** Returns the hash of a file in a remote commit, or of the commit if file is null. */
        private String inRemote(String revision, String file) throws Exception {
            try (Git bare = Git.open(bareRepo.toFile())) {
                var id = bare.getRepository().resolve(file == null ? revision : revision + ":" + file);
                return id == null ? null : id.getName();
            }
        }

        private void seedRemote() throws Exception {
            Path work = Files.createTempDirectory("seed-");
            Git.init().setBare(true).setDirectory(bareRepo.toFile()).setInitialBranch("main")
                    .call().close();
            try (Git seed = Git.init().setDirectory(work.toFile()).setInitialBranch("main").call()) {
                Files.writeString(work.resolve("README.md"), "seed");
                seed.add().addFilepattern("README.md").call();
                seed.commit().setMessage("seed").setAuthor("seed", "seed@example.com").call();
                seed.push().setRemote(bareRepo.toUri().toString()).add("main").call();
            } finally {
                FileUtils.deleteRecursivelyQuietly(work);
            }
        }
    }
}
