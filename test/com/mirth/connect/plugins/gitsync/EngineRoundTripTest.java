/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mirth.connect.donkey.model.channel.DeployedState;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.ChannelDependency;
import com.mirth.connect.model.ChannelGroup;
import com.mirth.connect.model.ChannelMetadata;
import com.mirth.connect.model.Connector;
import com.mirth.connect.model.Filter;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.model.ServerSettings;
import com.mirth.connect.model.Transformer;
import com.mirth.connect.model.User;
import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.model.codetemplates.CodeTemplateContextSet;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.model.codetemplates.CodeTemplateProperties.CodeTemplateType;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.plugins.CodeTemplateServerPlugin;
import com.mirth.connect.plugins.gitsync.SimulatedEngine.Fault;
import com.mirth.connect.plugins.gitsync.model.PromotionRequest;
import com.mirth.connect.plugins.gitsync.model.PromotionResult;
import com.mirth.connect.plugins.gitsync.model.SyncRecord;
import com.mirth.connect.plugins.gitsync.model.SyncRecord.Action;
import com.mirth.connect.server.channel.ChannelTaskHandler;
import com.mirth.connect.server.controllers.ChannelController;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.DefaultChannelController;
import com.mirth.connect.server.controllers.DefaultCodeTemplateController;
import com.mirth.connect.server.controllers.ExtensionController;
import com.mirth.connect.server.util.ChannelDependencyServerUtil;
import com.mirth.connect.server.util.DatabaseUtil;
import com.mirth.connect.server.util.SqlConfig;
import com.mirth.connect.util.ChannelDependencyUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.ibatis.session.SqlSessionManager;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

/**
 * Takes code templates and channels from one server through Git to another. The code templates go
 * through the engine's own controller, cache and serialiser, over a database held in memory, so
 * the hooks run in the engine's order with the engine's objects.
 */
class EngineRoundTripTest {

    private static final ServerEventContext ALICE = new ServerEventContext(7);
    private static final ObjectXMLSerializer XML = ObjectXMLSerializer.getInstance();
    private static final String SNAPSHOT = "refs/heads/gitsync/fullsync/" + LocalDate.now();

    @TempDir
    Path root;

    private final List<AutoCloseable> mocks = new ArrayList<>();
    private final List<GitSyncPlugin> plugins = new ArrayList<>();
    private Path bare;
    private ExtensionController extensions;
    private ChannelController channelController;
    private Server current;
    private Server source;
    private Server target;
    private SimulatedEngine engine;
    private final Set<ChannelDependency> dependencies = new HashSet<>();

    /** One OIE server: its tables, its code template controller, its channels and its plugin. */
    private static final class Server {
        Map<String, Object[]> libraries = new LinkedHashMap<>();
        Map<String, Object[]> templates = new LinkedHashMap<>();
        /** What a lagging replica still returns, or null. */
        Server replica;
        final Set<String> unreadableRows = new HashSet<>();
        final Map<String, Channel> channels = new LinkedHashMap<>();
        /** The plugin's settings as the database holds them. */
        final Properties settings = new Properties();
        final List<ChannelGroup> groups = new ArrayList<>();
        DefaultCodeTemplateController controller;
        GitSyncPlugin plugin;
        Path clone;

        /** The engine's own channel controller, for the tests that need it. */
        DefaultChannelController channelController;
        final Map<String, Object[]> channelRows = new LinkedHashMap<>();
        final Map<String, Object[]> groupRows = new LinkedHashMap<>();
        Map<String, ChannelMetadata> channelMetadata = new HashMap<>();

        Map<String, Object[]> table(String query) {
            if (query.startsWith("CodeTemplate.")) {
                return query.contains("Library") ? libraries : templates;
            }
            return query.contains("Group") ? groupRows : channelRows;
        }
    }

    @BeforeAll
    static void initialiseTheEngineSerialiser() throws Exception {
        if (XML.getNormalizedVersion() == null) {
            XML.init("4.5.2");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        MockedStatic<ControllerFactory> factory =
                mockStatic(ControllerFactory.class, Mockito.RETURNS_DEEP_STUBS);
        mocks.add(factory);
        User alice = new User();
        alice.setId(7);
        alice.setUsername("alice");
        when(ControllerFactory.getFactory().createUserController().getUser(any(), any()))
                .thenReturn(alice);
        extensions = mock(ExtensionController.class);
        when(ControllerFactory.getFactory().createExtensionController()).thenReturn(extensions);
        doAnswer(call -> {
            current.settings.clear();
            current.settings.putAll(call.<Properties>getArgument(1));
            return null;
        }).when(extensions).setPluginProperties(any(), any());
        doAnswer(call -> {
            current.settings.putAll(call.<Properties>getArgument(1));
            return null;
        }).when(extensions).setPluginProperties(any(), any(), eq(true));
        when(extensions.getPluginProperties(any(), any())).thenAnswer(call -> {
            Properties found = new Properties();
            found.putAll(current.settings);
            found.keySet().retainAll(call.<Set<String>>getArgument(1));
            return found;
        });
        channelController = mock(ChannelController.class);
        when(ControllerFactory.getFactory().createChannelController())
                .thenReturn(channelController);
        when(channelController.getChannels(any()))
                .thenAnswer(call -> new ArrayList<>(current.channels.values()));
        when(channelController.getChannelById(anyString()))
                .thenAnswer(call -> current.channels.get(call.<String>getArgument(0)));
        when(channelController.getChannelGroups(any()))
                .thenAnswer(call -> new ArrayList<>(current.groups));
        when(channelController.updateChannel(any(), any(), anyBoolean(), any())).thenReturn(true);
        when(channelController.updateChannelGroups(any(), any(), anyBoolean())).thenReturn(true);
        MockedStatic<ConfigurationController> configuration =
                mockStatic(ConfigurationController.class);
        mocks.add(configuration);
        ConfigurationController config = mock(ConfigurationController.class);
        configuration.when(ConfigurationController::getInstance).thenReturn(config);
        when(ControllerFactory.getFactory().createConfigurationController()).thenReturn(config);
        when(config.getChannelMetadata())
                .thenAnswer(call -> new HashMap<>(current.channelMetadata));
        doAnswer(call -> {
            current.channelMetadata = new HashMap<>(call.getArgument(0));
            return null;
        }).when(config).setChannelMetadata(any());
        when(config.getChannelTags()).thenAnswer(call -> new HashSet<>());
        // The engine's class keeps the configuration controller of the first test for good.
        MockedStatic<ChannelDependencyServerUtil> graph =
                mockStatic(ChannelDependencyServerUtil.class);
        mocks.add(graph);
        graph.when(ChannelDependencyServerUtil::getDependencyGraph)
                .thenAnswer(call -> ChannelDependencyUtil.getDependencyGraph(dependencies));
        when(config.getChannelDependencies()).thenAnswer(call -> dependencies);
        when(config.getServerSettings()).thenReturn(new ServerSettings());
        mocks.add(mockStatic(com.mirth.connect.donkey.server.controllers.ChannelController.class,
                Mockito.RETURNS_DEEP_STUBS));
        engine = spy(new SimulatedEngine());
        ControllerFactory controllers = ControllerFactory.getFactory();
        doReturn(engine).when(controllers).createEngineController();

        MockedStatic<SqlConfig> sql = mockStatic(SqlConfig.class);
        mocks.add(sql);
        SqlConfig sqlConfig = mock(SqlConfig.class);
        sql.when(SqlConfig::getInstance).thenReturn(sqlConfig);
        SqlSessionManager primary = database(false);
        SqlSessionManager readOnly = database(true);
        when(sqlConfig.getSqlSessionManager()).thenReturn(primary);
        when(sqlConfig.getReadOnlySqlSessionManager()).thenReturn(readOnly);
        when(sqlConfig.isSplitReadWrite()).thenReturn(true);
        mocks.add(mockStatic(DatabaseUtil.class));

        bare = Files.createDirectories(root.resolve("bare"));
        Git.init().setBare(true).setDirectory(bare.toFile()).setInitialBranch("main")
                .call().close();
        changeMain(work -> Files.writeString(work.resolve("README.md"), "seed"));
        source = server("source");
        target = server("target");
    }

    @AfterEach
    void tearDown() throws Exception {
        for (GitSyncPlugin plugin : plugins) {
            plugin.stop();
        }
        for (int i = mocks.size() - 1; i >= 0; i--) {
            mocks.get(i).close();
        }
        SyncGuard.clearSuppression();
    }

    // -------------------------------------------------------------------
    // Imports
    // -------------------------------------------------------------------

    @Test
    void aTemplateThatMovedBetweenLibrariesStaysOnTheTarget() throws Exception {
        twoLibrariesOnBothServers();

        save(source, List.of(library("A", "t1"), library("B", "t3", "t2")), List.of());
        merge(commit());

        assertClean(promote(true));
        assertEquals("{A=[t1:one], B=[t2:two, t3:three]}", state(target));
    }

    @Test
    void aMoveImportsWhenGitHasOnlyTheReceivingLibrary() throws Exception {
        twoLibrariesOnBothServers();

        save(source, List.of(library("A", "t1"), library("B", "t3", "t2")), List.of());
        String commit = commit();
        changeMain(work -> {
            for (String file : List.of("library.xml", "t2.xml", "t3.xml")) {
                Path path = work.resolve("code-templates/B/" + file);
                Files.writeString(path, inGit(commit, "code-templates/B/" + file));
            }
        });

        assertClean(promote(true));
        assertEquals("{A=[t1:one], B=[t2:two, t3:three]}", state(target));
    }

    @Test
    void aLibraryThatCannotBeReadFromGitStopsTheImportOfAllLibraries() throws Exception {
        twoLibrariesOnBothServers();
        String before = state(target);
        String promoted = lastPromoted();
        save(source, List.of(library("A", "t1"), library("B", "t3", "t2")), List.of());
        String commit = commit();
        merge(commit);
        for (String damaged : List.of("library.xml", "t2.xml")) {
            changeMain(work ->
                    Files.writeString(work.resolve("code-templates/B/" + damaged), "<broken"));

            PromotionResult preview = promote(true, true);
            PromotionResult result = promote(true);

            assertErrorsName("B", preview);
            assertErrorsName("B", result);
            assertTrue(result.getRecords().stream().noneMatch(SyncRecord::isSuccess));
            assertEquals(before, state(target));
            assertEquals(promoted, lastPromoted());
            merge(commit);
        }
    }

    @Test
    void aFileMissingFromALibraryInGitIsNotTakenForADeletion() throws Exception {
        twoLibrariesOnBothServers();
        String before = state(target);
        String good = inGitHash("main");
        for (String missing : List.of("t2.xml", "library.xml")) {
            changeMain(work -> Files.delete(work.resolve("code-templates/A/" + missing)));

            assertErrorsName("A", promote(true, true));
            assertErrorsName("A", promote(true));

            assertEquals(before, state(target));
            merge(good);
        }
    }

    @Test
    void anImportThatTheEngineRefusesFailsAndCanBeTriedAgain() throws Exception {
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        merge(commit());
        assertClean(promote(true));
        String promoted = lastPromoted();
        SyncGuard.runSuppressed(() -> save(target, List.of(library("A", "t1")),
                List.of(template("t1", "edited_on_target"))));
        save(source, List.of(library("A", "t1")), List.of(template("t1", "two")));
        save(source, List.of(library("A", "t1")), List.of(template("t1", "three")));
        merge(commit());

        PromotionResult refused = promote(false);

        assertErrorsName("overwrite as true", refused);
        assertTrue(refused.getRecords().stream().noneMatch(SyncRecord::isSuccess));
        assertEquals("{A=[t1:edited_on_target]}", state(target));
        assertEquals(promoted, lastPromoted());
        assertClean(promote(true));
        assertEquals("{A=[t1:three]}", state(target));
    }

    @Test
    void aTemplateThatTheEngineRejectsFailsTheImport() throws Exception {
        save(source, List.of(library("A", "t1", "t2")),
                List.of(template("t1", "one"), template("t2", "two")));
        String commit = commit();
        merge(commit);
        changeMain(work -> {
            Path file = work.resolve("code-templates/A/t2.xml");
            Files.writeString(file, Files.readString(file).replace("two", "return ((;"));
        });

        PromotionResult result = promote(true);

        assertErrorsName("t2", result);
        assertFalse(result.getRecords().get(0).isSuccess());
        assertNull(lastPromoted());
    }

    @Test
    void anImportKeepsATemplateThatTheTargetCannotRead() throws Exception {
        twoLibrariesOnBothServers();
        target.controller = newController();
        target.unreadableRows.add("t3");
        save(source, List.of(library("A", "t1", "t2"), library("B", "t3")),
                List.of(template("t1", "changed")));
        merge(commit());

        promote(true);

        target.unreadableRows.clear();
        target.controller = newController();
        assertEquals("{A=[t1:changed, t2:two], B=[t3:three]}", state(target));
    }

    @Test
    void anUnreadableChannelStopsTheRemovalOfOthers() throws Exception {
        for (String id : List.of("c1", "c2", "c3")) {
            source.channels.put(id, channel(id));
            target.channels.put(id, channel(id));
        }
        merge(snapshot());
        assertClean(promote(true));
        String promoted = lastPromoted();
        Mockito.clearInvocations(channelController);
        String good = inGitHash("main");
        for (String damage : List.of("broken", "invalid", "missing")) {
            changeMain(work -> {
                FileUtils.deleteRecursively(work.resolve("channels/c1"));
                Path file = work.resolve("channels/c2/channel.xml");
                if (damage.equals("broken")) {
                    Files.writeString(file, "<channel><broken");
                } else if (damage.equals("invalid")) {
                    Files.writeString(file, "<channel version=\"4.5.2\"><id>c2</id>"
                            + "<name>c2</name><revision>1</revision><sourceConnector>"
                            + "<metaDataId>x</metaDataId></sourceConnector></channel>");
                } else {
                    Files.delete(file);
                }
            });

            assertErrorsName("c2", promote(true, true));
            PromotionResult result = promote(true);

            assertErrorsName("c2", result);
            assertErrorsName("c1", result);
            verify(channelController, never()).removeChannel(any(), any());
            assertEquals(promoted, lastPromoted());
            merge(good);
        }

        changeMain(work -> FileUtils.deleteRecursively(work.resolve("channels/c1")));
        assertClean(promote(true));
        verify(channelController).removeChannel(any(), any());
    }

    @Test
    void aRefusedChannelOrGroupFailsTheImport() throws Exception {
        source.channels.put("c1", channel("c1"));
        source.groups.add(group("g1"));
        merge(snapshot());
        when(channelController.updateChannel(any(), any(), anyBoolean(), any())).thenReturn(false);
        when(channelController.updateChannelGroups(any(), any(), anyBoolean())).thenReturn(false);

        PromotionResult result = promote(false);

        assertErrorsName("c1", result);
        assertErrorsName("Channel groups", result);
        assertTrue(result.getRecords().stream().noneMatch(SyncRecord::isSuccess));
        assertNull(lastPromoted());
    }

    @Test
    void anUnreadableGroupStopsTheImportOfAllGroups() throws Exception {
        source.groups.add(group("g1"));
        source.groups.add(group("g2"));
        merge(snapshot());
        changeMain(work -> Files.writeString(work.resolve("channel-groups/g2.xml"), "<broken"));

        assertErrorsName("g2", promote(true, true));
        assertErrorsName("g2", promote(true));

        verify(channelController, never()).updateChannelGroups(any(), any(), anyBoolean());
    }

    @Test
    void aChannelThatNeedsAMissingExtensionIsStoredButNotDeployed() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        saveRealChannel("c2", "return 2;");
        merge(snapshot());
        changeMain(work -> {
            Path file = work.resolve("channels/c1/channel.xml");
            Files.writeString(file, needingAnExtension(Files.readString(file)));
        });

        PromotionResult preview = promote(true, true);
        use(target);
        PromotionRequest request = new PromotionRequest();
        request.setDeploy(true);
        PromotionResult result = target.plugin.promote(request);

        assertTrue(result.isSuccess(), String.valueOf(result.getErrors()));
        assertNotNull(lastPromoted());
        for (PromotionResult shown : List.of(preview, result)) {
            assertEquals(1, shown.getWarnings().size());
            assertTrue(shown.getWarnings().get(0).contains("c1"));
        }
        assertTrue(((String) target.channelRows.get("c1")[1]).contains("com.example.Missing"));
        verify(ControllerFactory.getFactory().createEngineController())
                .deployChannels(eq(Set.of("c2")), any(), any(), any());

        saveRealChannel("c1", "return 3;");
        merge(snapshot());
        assertClean(promote(true));
    }

    @Test
    void aChannelThatNeedsAMissingExtensionDoesNotReplaceAWorkingOne() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        merge(snapshot());
        assertClean(promote(true));
        Object before = target.channelRows.get("c1")[1];
        changeMain(work -> {
            Path file = work.resolve("channels/c1/channel.xml");
            Files.writeString(file, needingAnExtension(Files.readString(file)));
        });

        assertErrorsName("c1", promote(true));

        assertEquals(before, target.channelRows.get("c1")[1]);
    }

    @Test
    void aRequestWithoutOverwriteReplacesWhatTheTargetHolds() throws Exception {
        useRealChannelControllers();
        saveRealGroup("one");
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        merge(snapshot());
        assertClean(promote(true));
        for (String value : List.of("two", "three")) {
            saveRealGroup(value);
            save(source, List.of(library("A", "t1")), List.of(template("t1", value)));
        }
        merge(snapshot());

        PromotionResult refused = promote(false);
        assertErrorsName("Code templates: imported none, because the revision number", refused);
        assertErrorsName("Channel groups: imported none, because the revision number", refused);
        assertErrorsName("overwrite as true", refused);

        use(target);
        assertClean(target.plugin.promote(XML.deserialize(
                "<com.mirth.connect.plugins.gitsync.model.PromotionRequest/>",
                PromotionRequest.class)));
        assertEquals("{A=[t1:three]}", state(target));
        assertTrue(((String) target.groupRows.get("g1")[1]).contains("three"));
    }

    @Test
    void anImportIgnoresTemplateFilesThatTheLibraryDoesNotList() throws Exception {
        save(source, List.of(library("A", "t1", "t2", "t4"), library("B", "t3")),
                List.of(template("t1", "one"), template("t2", "two"), template("t3", "three"),
                        template("t4", "four")));
        String first = commit();
        merge(first);
        assertClean(promote(true));
        save(source, List.of(library("A", "t1"), library("B", "t3", "t2")), List.of(), "t4");
        merge(commit());
        // Version 1.0.1 left the files of moved and deleted templates behind.
        changeMain(work -> {
            for (String id : List.of("t2", "t4")) {
                String file = "code-templates/A/" + id + ".xml";
                Files.writeString(work.resolve(file), inGit(first, file));
            }
        });

        assertClean(promote(true, true));
        assertClean(promote(true));

        assertEquals("{A=[t1:one], B=[t2:two, t3:three]}", state(target));
        assertFalse(target.templates.containsKey("t4"));
    }

    @Test
    void aDeployedChannelIsNotRecordedAsRemoved() throws Exception {
        source.channels.put("c1", channel("c1"));
        source.channels.put("c2", channel("c2"));
        target.channels.putAll(source.channels);
        merge(snapshot());
        assertClean(promote(true));
        changeMain(work -> FileUtils.deleteRecursively(work.resolve("channels/c1")));
        engine.running.put("c1", mock(com.mirth.connect.donkey.server.channel.Channel.class));

        PromotionResult result = promote(true);

        assertTrue(result.isSuccess());
        assertTrue(result.getWarnings().get(0).contains("name c1"));
        assertTrue(result.getRecords().isEmpty());
    }

    @Test
    void anImportWithoutOverwriteKeepsAnEditedChannelAndReplacesTheRest() throws Exception {
        useRealChannelControllers();
        for (String script : List.of("return 0;", "return 1;")) {
            saveRealChannel("c1", script);
            saveRealChannel("c2", script);
        }
        merge(snapshot());
        assertClean(promote(false));
        assertEquals(1, target.channelRows.get("c2")[0]);
        saveRealChannel(target, "c1", "return 'edited';");
        saveRealChannel("c1", "return 2;");
        saveRealChannel("c2", "return 2;");
        merge(snapshot());

        PromotionResult preview = promote(false, true);
        PromotionResult first = promote(false);
        PromotionResult second = promote(false);

        for (PromotionResult result : List.of(preview, first, second)) {
            assertEquals(1, result.getErrors().size(), String.valueOf(result.getErrors()));
            assertErrorsName("c1", result);
            assertErrorsName("may have local edits", result);
            assertEquals(List.of("c1"), result.getRecords().stream()
                    .filter(r -> !r.isSuccess()).map(SyncRecord::getArtifactId).toList());
            assertEquals(List.of("c1"), result.getKeptChannelIds());
        }
        assertEquals("return 'edited';", script("c1"));
        assertEquals("return 2;", script("c2"));
        assertEquals(inGitHash("main"), lastPromoted());

        assertClean(promote(true));
        assertEquals("return 2;", script("c1"));
    }

    @Test
    void anImportWithoutOverwriteRefusesAChannelItHasNoRecordOf() throws Exception {
        useRealChannelControllers();
        saveRealChannel(target, "c1", "return 'mine';");
        saveRealChannel(target, "c2", "return 1;");
        saveRealChannel("c1", "return 1;");
        saveRealChannel("c2", "return 1;");
        merge(snapshot());

        PromotionResult result = promote(false);

        assertEquals(1, result.getErrors().size(), String.valueOf(result.getErrors()));
        assertErrorsName("c1", result);
        assertEquals("return 'mine';", script("c1"));
        assertErrorsName("c1", promote(false));
    }

    @Test
    void anImportWithoutOverwriteIgnoresTheCounterForNewConnectors() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        merge(snapshot());
        assertClean(promote(false));
        Channel held = target.channelController.getChannelById("c1").clone();
        held.setNextMetaDataId(9);
        assertTrue(target.channelController.updateChannel(held, ALICE, true, null));
        saveRealChannel("c1", "return 2;");
        merge(snapshot());

        assertClean(promote(false));

        assertEquals("return 2;", script("c1"));
    }

    @Test
    void anImportWithoutOverwriteReplacesAnUneditedChannelThatIsNotValidHere() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        merge(snapshot());
        changeMain(work -> {
            Path file = work.resolve("channels/c1/channel.xml");
            Files.writeString(file, needingAnExtension(Files.readString(file)));
        });
        assertTrue(promote(false).isSuccess());
        saveRealChannel("c1", "return 2;");
        merge(snapshot());

        assertClean(promote(false));

        assertEquals("return 2;", script("c1"));
    }

    @Test
    void anImportWithoutOverwriteRemovesOnlyAnUneditedChannel() throws Exception {
        for (String id : List.of("c1", "c2")) {
            source.channels.put(id, channel(id));
            target.channels.put(id, channel(id));
        }
        merge(snapshot());
        assertClean(promote(false));
        Channel edited = channel("c1");
        edited.setDescription("edited here");
        target.channels.put("c1", edited);
        target.channels.get("c2").setRevision(8);
        changeMain(work -> {
            FileUtils.deleteRecursively(work.resolve("channels/c1"));
            FileUtils.deleteRecursively(work.resolve("channels/c2"));
        });
        doAnswer(call -> {
            assertTrue(Thread.holdsLock(channelController));
            return target.channels.remove(call.<Channel>getArgument(0).getId());
        }).when(channelController).removeChannel(any(), any());

        for (PromotionResult result : List.of(promote(false, true), promote(false))) {
            assertEquals(1, result.getErrors().size(), String.valueOf(result.getErrors()));
            assertErrorsName("c1", result);
            assertErrorsName("Not removed", result);
        }
        assertEquals(Set.of("c1"), target.channels.keySet());
        assertEquals(inGitHash("main"), lastPromoted());
        assertErrorsName("Not removed", promote(false));

        assertClean(promote(true));
        assertTrue(target.channels.isEmpty());
    }

    @Test
    void theCheckForEditsAndTheImportHoldTheEnginesLock() throws Exception {
        source.channels.put("c1", channel("c1"));
        merge(snapshot());
        when(channelController.updateChannel(any(), any(), anyBoolean(), any()))
                .thenAnswer(call -> Thread.holdsLock(channelController));

        assertClean(promote(false));
    }

    @Test
    void aPartlyFailedImportDeploysNothingAndTheRetryDeploysEverything() throws Exception {
        for (boolean overwrite : List.of(true, false)) {
            useRealChannelControllers();
            source.channelRows.clear();
            target.channelRows.clear();
            saveRealChannel("c1", "return " + overwrite + ";");
            saveRealChannel("c2", "return " + overwrite + ";");
            merge(snapshot());
            damageALibrary();

            PromotionResult failed = promoteAndDeploy(overwrite);

            assertErrorsName("Code template library A", failed);
            assertEquals(2, failed.getChannelsImported());
            verifyNothingDeployed(failed);
            assertEquals(List.of(), promote(overwrite).getWarnings());

            repairTheLibrary();
            assertClean(promoteAndDeploy(overwrite));
            verifyDeployed("c1", "c2");
        }
    }

    @Test
    void aWarningAloneDoesNotStopDeployment() throws Exception {
        source.channels.put("c1", channel("c1"));
        source.channels.put("c2", channel("c2"));
        target.channels.putAll(source.channels);
        merge(snapshot());
        assertClean(promote(true));
        source.channels.get("c2").setDescription("new");
        merge(snapshot());
        changeMain(work -> FileUtils.deleteRecursively(work.resolve("channels/c1")));
        engine.running.put("c1", mock(com.mirth.connect.donkey.server.channel.Channel.class));

        PromotionResult result = promoteAndDeploy(true);

        assertTrue(result.isSuccess());
        assertEquals(1, result.getWarnings().size());
        verifyDeployed("c2");
    }

    @Test
    void theRetryCoversWhatGitChangedBackAfterAPartlyFailedImport() throws Exception {
        for (boolean overwrite : List.of(true, false)) {
            useRealChannelControllers();
            source.channelRows.clear();
            target.channelRows.clear();
            saveRealChannel("c1", "return 1;");
            merge(snapshot());
            assertClean(promote(true));
            String good = inGitHash("main");
            saveRealChannel("c1", "return 2;");
            saveRealChannel("c2", "return 2;");
            merge(snapshot());
            damageALibrary();
            verifyNothingDeployed(promoteAndDeploy(overwrite));
            assertEquals("return 2;", script("c1"));
            changeMain(work -> {
                FileUtils.deleteRecursively(work.resolve("code-templates/A"));
                String file = "channels/c1/channel.xml";
                Files.writeString(work.resolve(file), inGit(good, file));
            });

            assertClean(promoteAndDeploy(overwrite));

            assertEquals("return 1;", script("c1"));
            verifyDeployed("c1", "c2");
            assertEquals(inGitHash("main"), lastPromoted());
            assertNull(property(GitSyncProperties.UNFINISHED_IMPORTS));
        }
    }

    @Test
    void theRetryOfAFirstImportRemovesWhatGitDeletedSince() throws Exception {
        source.channels.put("c1", channel("c1"));
        merge(snapshot());
        damageALibrary();
        assertFalse(promote(true).isSuccess());
        target.channels.put("c1", channel("c1"));
        changeMain(work -> {
            FileUtils.deleteRecursively(work.resolve("code-templates/A"));
            FileUtils.deleteRecursively(work.resolve("channels/c1"));
        });

        assertClean(promote(false));

        verify(channelController).removeChannel(any(), any());
    }

    @Test
    void anImportOfOneChannelKeepsTheOthersThatAnEarlierOneLeftUnfinished() throws Exception {
        for (String chosen : List.of("c1", "c2")) {
            useRealChannelControllers();
            source.channelRows.clear();
            target.channelRows.clear();
            refuseC1();
            Set<String> others = new HashSet<>(Set.of("c1", "c2", "c3"));
            others.remove(chosen);

            PromotionResult one = promoteAndDeploy(chosen.equals("c1"), chosen);

            assertTrue(one.isSuccess(), String.valueOf(one.getErrors()));
            verifyDeployed(chosen);
            assertEquals(inGitHash("main"), lastPromoted());
            for (String id : others) {
                assertTrue(one.getWarnings().stream().anyMatch(w -> w.contains(id)),
                        String.valueOf(one.getWarnings()));
            }

            if (chosen.equals("c2")) {
                assertErrorsName("c1", promoteAndDeploy(false));
                assertEquals("return 'edited';", script("c1"));
                verifyDeployed("c3");
                others.remove("c3");
            }
            assertClean(promoteAndDeploy(true));
            assertEquals("return 1;", script("c1"));
            verifyDeployed(others.toArray(new String[0]));
            assertNull(property(GitSyncProperties.UNFINISHED_IMPORTS));
        }
    }

    @Test
    void aRestoreThatFailsAtTheLastCleanCommitIsFinishedByAnOrdinaryImport() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 0;");
        saveRealChannel("c2", "return 0;");
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        merge(snapshot());
        assertClean(promote(true));
        saveRealChannel(target, "c1", "return 'edited';");
        save(target, List.of(library("A", "t1")), List.of(template("t1", "two")));
        save(target, List.of(library("A", "t1")), List.of(template("t1", "three")));
        target.channelRows.remove("c2");

        PromotionRequest restore = new PromotionRequest();
        restore.setFresh(true);
        restore.setDeploy(true);
        restore.setOverwrite(false);
        use(target);
        PromotionResult failed = target.plugin.promote(restore);
        assertErrorsName("c1", failed);
        assertErrorsName("Code templates", failed);
        assertEquals("return 0;", script("c2"));

        assertClean(promoteAndDeploy(true));

        verifyDeployed("c1", "c2");
        assertEquals("return 0;", script("c1"));
        assertEquals("{A=[t1:one]}", state(target));
    }

    @Test
    void aKeptChannelDoesNotStopTheOthersFromDeploying() throws Exception {
        newVersionOfC1();
        saveRealChannel("c2", "return 1;");
        merge(snapshot());
        saveRealChannel(target, "c1", "return 'edited';");
        dependencies.add(new ChannelDependency("c2", "c1"));

        PromotionResult first = promoteAndDeploy(false);

        assertFalse(first.isSuccess());
        assertEquals(List.of("c1"), first.getKeptChannelIds());
        assertEquals(1, first.getErrors().size());
        assertEquals(1, first.getChannelsDeployed());
        verifyDeployed("c2");
        assertEquals(1, first.getWarnings().size());
        assertTrue(first.getWarnings().get(0).startsWith("Channel c2 depends on channel c1"));
        assertEquals(inGitHash("main"), lastPromoted());

        // The next import reports the kept channel again, and leaves the others alone.
        PromotionResult second = promoteAndDeploy(false);
        assertErrorsName("may have local edits", second);
        assertEquals(List.of("c1"), second.getKeptChannelIds());
        assertEquals(List.of(), second.getWarnings());
        assertEquals(0, second.getChannelsImported());
        verify(engine, never()).deployChannels(any(), any(), any(), any());
        assertEquals("return 'edited';", script("c1"));

        PromotionResult other = promoteAndDeploy(false, "c2");
        assertTrue(other.isSuccess());
        assertEquals(1, other.getWarnings().size());
        assertTrue(other.getWarnings().get(0).contains("channels: c1."));

        assertClean(promoteAndDeploy(true));
        assertEquals("return 1;", script("c1"));
        verifyDeployed("c1");
    }

    @Test
    void anImportThatKeepsAChannelDoesNotLoseThoseThatItsFilterLeftOut() throws Exception {
        newVersionOfC1();
        saveRealChannel("c2", "return 1;");
        merge(snapshot());
        saveRealChannel(target, "c1", "return 'edited';");

        PromotionResult one = promoteAndDeploy(false, "c1");

        assertEquals(List.of("c1"), one.getKeptChannelIds());
        assertTrue(one.getWarnings().get(0).contains("channels: c2."));
        PromotionResult all = promoteAndDeploy(false);
        assertEquals(List.of("c1"), all.getKeptChannelIds());
        assertEquals("return 1;", script("c2"));
        verifyDeployed("c2");

        // A restore of one channel must not make the next import replace an edit to another.
        saveRealChannel(target, "c2", "return 'edited';");
        PromotionRequest restore = new PromotionRequest();
        restore.setFresh(true);
        restore.setOverwrite(false);
        restore.setChannelIds(Set.of("c1"));
        assertEquals(List.of("c1"), target.plugin.promote(restore).getKeptChannelIds());
        assertClean(promoteAndDeploy(true));
        assertEquals("return 1;", script("c1"));
        assertEquals("return 'edited';", script("c2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"c1", "c3"})
    void anImportWithAFilterRemembersAndNamesTheChangesThatItLeftOut(String chosen)
            throws Exception {
        newVersionOfC1();
        saveRealChannel("c2", "return 1;");
        merge(snapshot());

        for (PromotionResult one : List.of(preview(chosen), promoteAndDeploy(true, chosen),
                promoteAndDeploy(true, chosen))) {
            assertTrue(one.isSuccess());
            String warnings = String.valueOf(one.getWarnings());
            assertTrue(warnings.contains("left out") && warnings.contains("c2"), warnings);
            assertFalse(warnings.contains("No changes"), warnings);
        }

        assertClean(promoteAndDeploy(true));
        assertEquals("return 1;", script("c1"));
        assertEquals("return 1;", script("c2"));
        assertEquals(Set.of("c1", "c2"), engine.started().keySet());
    }

    @Test
    void aFilterDoesNotLoseANewVersionOfAChannelThatWaitsForItsDeployment() throws Exception {
        newVersionOfC1();
        engine.faults.put("c1", Fault.DEPLOY_SCRIPT);
        assertFalse(promoteAndDeploy(true).isSuccess());
        saveRealChannel("c1", "return 2;");
        merge(snapshot());

        String warnings = String.valueOf(promoteAndDeploy(true, "c2").getWarnings());
        assertTrue(warnings.contains("left out") && warnings.contains("c1"), warnings);
        assertFalse(warnings.contains("No changes"), warnings);

        // Someone deploys the version that the first import saved.
        engine.faults.clear();
        use(target);
        engine.deployChannels(Set.of("c1"), ALICE, null, null);
        assertClean(promoteAndDeploy(true));
        assertEquals("return 2;", script("c1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "c1", "c2"})
    void anImportWithFreshRemembersWhatGitDeleted(String chosen) throws Exception {
        newVersionOfC1();
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        merge(snapshot());
        assertTrue(promoteAndDeploy(true).isSuccess());
        changeMain(work -> {
            FileUtils.deleteRecursively(work.resolve("channels/c2"));
            FileUtils.deleteRecursively(work.resolve("code-templates/A"));
        });
        use(target);
        engine.undeploy("c2");

        for (boolean dryRun : List.of(true, false, false)) {
            PromotionRequest request = new PromotionRequest();
            request.setFresh(true);
            request.setDryRun(dryRun);
            request.setChannelIds(chosen.isEmpty() ? null : Set.of(chosen));
            PromotionResult fresh = target.plugin.promote(request);
            assertTrue(fresh.isSuccess(), String.valueOf(fresh.getErrors()));
            String warnings = String.valueOf(fresh.getWarnings());
            assertTrue(warnings.contains("left out") && warnings.contains("c2"), warnings);
            assertTrue(warnings.contains("removes nothing: A."), warnings);
            assertEquals(Set.of("c1", "c2"), target.channelRows.keySet());
        }

        assertClean(promote(true));
        assertEquals(Set.of("c1"), target.channelRows.keySet());
        assertEquals("{}", state(target));
        assertEquals("", property(GitSyncProperties.UNFINISHED_IMPORTS) == null ? ""
                : property(GitSyncProperties.UNFINISHED_IMPORTS));
    }

    @Test
    void aLaterImportKeepsAnEditOfAChannelThatFreshDidNotRemove() throws Exception {
        newVersionOfC1();
        changeMain(work -> FileUtils.deleteRecursively(work.resolve("channels/c2")));
        use(target);
        engine.undeploy("c2");
        PromotionRequest request = new PromotionRequest();
        request.setFresh(true);
        assertTrue(target.plugin.promote(request).isSuccess());
        saveRealChannel(target, "c2", "return 'edited';");

        PromotionResult result = promote(false);

        assertEquals(List.of("c2"), result.getKeptChannelIds());
        assertEquals("return 'edited';", script("c2"));
    }

    private PromotionResult preview(String id) throws Exception {
        use(target);
        PromotionRequest request = new PromotionRequest();
        request.setDryRun(true);
        request.setChannelIds(Set.of(id));
        return target.plugin.promote(request);
    }

    @Test
    void aSettingsSaveKeepsWhatImportsLeftUnfinished() throws Exception {
        newVersionOfC1();
        changeMain(work -> FileUtils.deleteRecursively(work.resolve("channels/c2")));
        engine.undeploy("c2");
        engine.faults.put("c1", Fault.START);
        assertFalse(promoteAndDeploy(true, "c1").isSuccess());
        String unfinished = property(GitSyncProperties.UNFINISHED_IMPORTS);

        saveThePanel();

        for (Properties held : List.of(properties(), target.settings)) {
            assertEquals(unfinished, held.getProperty(GitSyncProperties.UNFINISHED_IMPORTS));
            assertEquals(inGitHash("main"),
                    held.getProperty(GitSyncProperties.LAST_PROMOTED_COMMIT));
        }
        assertTrue(String.valueOf(promote(true).getWarnings()).contains("version: c1."));
        assertEquals(Set.of("c1"), target.channelRows.keySet());
    }

    @Test
    void aSettingsSaveIgnoresAnOldCopyOfTheImportState() throws Exception {
        newVersionOfC1();
        Properties before = new Properties();
        before.putAll(properties());
        engine.faults.put("c1", Fault.START);
        assertFalse(promoteAndDeploy(true).isSuccess());
        String unfinished = property(GitSyncProperties.UNFINISHED_IMPORTS);
        before.setProperty(GitSyncProperties.UNFINISHED_IMPORTS, "");
        before.setProperty(GitSyncProperties.ENVIRONMENT_NAME, "changed");

        use(target);
        target.plugin.update(before);

        for (Properties held : List.of(properties(), target.settings)) {
            assertEquals("changed", held.getProperty(GitSyncProperties.ENVIRONMENT_NAME));
            assertEquals(unfinished, held.getProperty(GitSyncProperties.UNFINISHED_IMPORTS));
            assertEquals(inGitHash("main"),
                    held.getProperty(GitSyncProperties.LAST_PROMOTED_COMMIT));
        }

        engine.faults.clear();
        assertTrue(promoteAndDeploy(true).isSuccess());
        assertNull(property(GitSyncProperties.UNFINISHED_IMPORTS));
        Properties old = new Properties();
        old.putAll(properties());
        old.setProperty(GitSyncProperties.UNFINISHED_IMPORTS, unfinished);
        target.plugin.update(old);
        assertNull(property(GitSyncProperties.UNFINISHED_IMPORTS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aChannelDeletedDuringItsDeploymentIsNoFailure(boolean stillRuns) throws Exception {
        newVersionOfC1();
        assertTrue(promote(true).isSuccess());
        engine.faults.put("c1", Fault.DEPLOY_SCRIPT);
        PromotionRequest again = new PromotionRequest();
        again.setFresh(true);
        again.setDeploy(true);
        use(target);
        assertFalse(target.plugin.promote(again).isSuccess());
        engine.faults.clear();
        if (!stillRuns) {
            engine.running.put("c1", engine.running.get("c2"));
        }
        doAnswer(call -> {
            call.callRealMethod();
            target.channelRows.remove("c1");
            if (!stillRuns) {
                engine.running.remove("c1");
            }
            return null;
        }).when(engine).deployChannels(any(), any(), any(), any());

        PromotionResult result = promoteAndDeploy(true);

        assertClean(result);
        assertEquals(stillRuns ? List.of("c1") : List.of(),
                result.getRecords().stream().map(SyncRecord::getArtifactName).toList());
        assertNull(property(GitSyncProperties.UNFINISHED_IMPORTS));
    }

    /** Saves the settings as the panel does, which sends only the properties that it shows. */
    private void saveThePanel() throws Exception {
        use(target);
        Properties shown = new Properties();
        shown.putAll(properties());
        shown.remove(GitSyncProperties.UNFINISHED_IMPORTS);
        shown.remove(GitSyncProperties.LAST_PROMOTED_COMMIT);
        target.plugin.update(shown);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anImportFromAnotherRepositoryRemovesNothing(boolean clean) throws Exception {
        newVersionOfC1();
        if (!clean) {
            damageALibrary();
        }
        assertEquals(clean, promote(true).isSuccess());
        anotherRepository();
        saveThePanel();

        for (PromotionResult result : List.of(promote(true, true), promote(true))) {
            assertTrue(result.isSuccess(), String.valueOf(result.getErrors()));
            String warnings = String.valueOf(result.getWarnings());
            assertTrue(warnings.contains("shares no history"), warnings);
            assertEquals(!clean, warnings.contains("unfinished channels: c1"), warnings);
        }
        assertEquals(Set.of("c1", "c2", "c9"), target.channelRows.keySet());
        assertEquals(inGitHash("main"), lastPromoted());
        assertFalse(String.valueOf(promote(true).getWarnings()).contains("shares no history"));
    }

    /** Puts a history with one channel, c9, in place of main. */
    private void anotherRepository() throws Exception {
        saveRealChannel("c9", "return 9;");
        String xml = (String) source.channelRows.remove("c9")[1];
        source.channelController = null;
        useRealChannelControllers();
        Path other = Files.createTempDirectory(root, "other-");
        try (Git git = Git.init().setDirectory(other.toFile()).call()) {
            Files.createDirectories(other.resolve("channels/c9"));
            Files.writeString(other.resolve("channels/c9/channel.xml"), xml);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("other").setAuthor("dev", "dev@example.com").call();
            git.push().setRemote(bare.toUri().toString()).setForce(true)
                    .add("HEAD:refs/heads/main").call();
        }
    }

    @Test
    void aFileWithTheIdOfAnotherArtefactIsRefused() throws Exception {
        newVersionOfC1();
        save(source, List.of(library("A", "t1", "t2")),
                List.of(template("t1", "one"), template("t2", "two")));
        merge(snapshot());
        assertClean(promoteAndDeploy(true));
        saveRealChannel(target, "c1", "return 'edited';");
        changeMain(work -> {
            Files.createDirectories(work.resolve("channels/zz"));
            Files.copy(work.resolve("channels/c1/channel.xml"),
                    work.resolve("channels/zz/channel.xml"));
            Path file = work.resolve("code-templates/A/t1.xml");
            Files.writeString(file, Files.readString(work.resolve("code-templates/A/t2.xml"))
                    .replace("two", "wrong"));
        });

        for (PromotionResult result : List.of(promote(false, true), promoteAndDeploy(false))) {
            assertErrorsName("Channel zz could not be read from Git: channel.xml in Git has the ID"
                    + " of another channel", result);
            assertErrorsName("t1.xml in Git has the ID of another code template", result);
        }
        assertEquals("return 'edited';", script("c1"));
        assertEquals("{A=[t1:one, t2:two]}", state(target));
    }

    @Test
    void anImportNamesTheDeployedChannelsThatStillRunOldTemplates() throws Exception {
        useRealChannelControllers();
        for (String id : List.of("c1", "c2", "c3", "c4", "c5")) {
            saveRealChannel(id, "return 0;");
        }
        CodeTemplateLibrary a = library("A", "t1");
        a.setEnabledChannelIds(new HashSet<>(Set.of("c1", "c5")));
        CodeTemplateLibrary b = library("B", "t2");
        b.setIncludeNewChannels(true);
        b.setDisabledChannelIds(new HashSet<>(Set.of("c1", "c2", "c5")));
        CodeTemplateLibrary c = library("C", "t3");
        c.setEnabledChannelIds(new HashSet<>(Set.of("c2")));
        save(source, List.of(a, b, c),
                List.of(template("t1", "1"), template("t2", "2"), template("t3", "3")));
        merge(snapshot());
        assertClean(promoteAndDeploy(true));
        engine.undeploy("c5");

        save(source, List.of(a, b, c), List.of(template("t1", "one")));
        saveRealChannel("c3", "return 1;");
        merge(snapshot());
        PromotionResult one = promoteAndDeploy(true);
        assertTrue(one.isSuccess());
        verifyDeployed("c3");
        assertEquals(1, one.getWarnings().size());
        assertTrue(one.getWarnings().get(0).endsWith("deploy them again: c1"));

        save(source, List.of(a, b, c), List.of(template("t2", "two")));
        saveRealChannel("c3", "return 2;");
        merge(snapshot());
        assertTrue(promoteAndDeploy(true).getWarnings().get(0).endsWith("again: c4"));

        save(source, List.of(a, b, c), List.of(template("t2", "again")));
        saveRealChannel("c3", "return 3;");
        merge(snapshot());
        assertTrue(promote(true).getWarnings().get(0).endsWith("again: c3, c4"));

        changeMain(work -> FileUtils.deleteRecursively(work.resolve("code-templates/C")));
        assertTrue(promote(true).getWarnings().get(0).endsWith("again: c2"));

        // Nothing differs, so no channel runs old code because of this one.
        use(target);
        PromotionRequest again = new PromotionRequest();
        again.setFresh(true);
        again.setDeploy(false);
        assertClean(target.plugin.promote(again));
    }

    @Test
    void anImportSaysIfTheServerDidNotStoreItsState() throws Exception {
        newVersionOfC1();
        boolean[] fails = {true};
        doAnswer(call -> {
            if (!fails[0]) {
                current.settings.putAll(call.<Properties>getArgument(1));
            }
            return null;
        }).when(extensions).setPluginProperties(any(), any(), eq(true));

        PromotionResult result = promoteAndDeploy(true);

        assertTrue(result.isSuccess());
        assertEquals(1, result.getWarnings().size());
        assertTrue(result.getWarnings().get(0).contains("could not confirm that it stored"));

        fails[0] = false;
        promote(true);
        assertEquals(inGitHash("main"),
                target.settings.getProperty(GitSyncProperties.LAST_PROMOTED_COMMIT));
    }

    @Test
    void anImportNamesWhatItSkipsAndMentionsDeploymentOnlyIfItHadAny() throws Exception {
        changeMain(work -> {
            Files.createDirectories(work.resolve("channels/..."));
            Files.writeString(work.resolve("channels/.../channel.xml"), "x");
        });
        damageALibrary();

        PromotionResult result = promoteAndDeploy(true);

        assertFalse(result.isSuccess());
        assertEquals(1, result.getWarnings().size(), String.valueOf(result.getWarnings()));
        assertTrue(result.getWarnings().get(0).endsWith("not valid IDs: channels/..."));
    }

    @Test
    void aFailureStillStopsDeploymentIfTheImportAlsoKeptAChannel() throws Exception {
        newVersionOfC1();
        saveRealChannel("c2", "return 1;");
        merge(snapshot());
        saveRealChannel(target, "c1", "return 'edited';");
        damageALibrary();
        String promoted = lastPromoted();

        PromotionResult failed = promoteAndDeploy(false);

        assertEquals(List.of("c1"), failed.getKeptChannelIds());
        verifyNothingDeployed(failed);
        assertEquals(promoted, lastPromoted());

        repairTheLibrary();
        PromotionResult retry = promoteAndDeploy(false);
        assertEquals(List.of("c1"), retry.getKeptChannelIds());
        verifyDeployed("c2");
    }

    @Test
    void anImportThatDoesNotDeployLeavesTheChannelsWaitingUntilSomeoneDoes() throws Exception {
        useRealChannelControllers();
        refuseC1();

        PromotionResult saved = promote(true);

        assertTrue(saved.isSuccess());
        assertEquals(1, saved.getWarnings().size());
        assertTrue(saved.getWarnings().get(0).contains("c2, c3"));
        assertEquals(List.of(Action.DEPLOY, Action.DEPLOY), promote(true, true).getRecords()
                .stream().map(SyncRecord::getAction).toList());

        engine.deployChannels(Set.of("c2"), ALICE, null, null);
        assertTrue(promote(true).getWarnings().get(1).contains("version: c3."));
        engine.undeploy("c3");
        target.channelController.removeChannel(
                target.channelController.getChannelById("c3"), ALICE);
        assertEquals(List.of("No changes detected since last promotion."),
                promoteAndDeploy(true).getWarnings());
    }

    @Test
    void aFailureAnywhereInADeploymentLeavesTheChannelWaiting() throws Exception {
        for (Fault fault : Fault.values()) {
            newVersionOfC1();
            engine.faults.put("c1", fault);

            PromotionResult failed = promoteAndDeploy(true);

            assertErrorsName("c1", failed);
            assertEquals(0, failed.getChannelsDeployed(), fault.name());
            assertTrue(promote(true).getWarnings().get(1).contains("c1"), fault.name());

            engine.faults.clear();
            assertClean(promoteAndDeploy(true));
            verifyDeployed("c1");
            assertEquals(Set.of("c1", "c2"), engine.started().keySet());
            assertEquals(List.of("No changes detected since last promotion."),
                    promoteAndDeploy(true).getWarnings());
        }
    }

    @Test
    void channelsThatDependOnAFailedOneAreReportedAndDeployedLater() throws Exception {
        newVersionOfC1();
        saveRealChannel("c2", "return 1;");
        saveRealChannel("c3", "return 1;");
        merge(snapshot());
        dependencies.add(new ChannelDependency("c2", "c1"));
        dependencies.add(new ChannelDependency("c3", "c2"));
        engine.faults.put("c1", Fault.DEPLOY_SCRIPT);

        PromotionResult failed = promoteAndDeploy(true);

        assertErrorsName("c1: script error", failed);
        assertErrorsName("channel c2", failed);
        assertErrorsName("channel c3", failed);
        assertEquals(0, failed.getChannelsDeployed());
        assertEquals(Map.of(), engine.started());

        engine.faults.clear();
        PromotionResult retry = promoteAndDeploy(true);
        assertClean(retry);
        assertEquals(3, retry.getChannelsDeployed());
        assertEquals(Set.of("c1", "c2", "c3"), engine.started().keySet());
    }

    @Test
    void aFailedDeploymentStillNamesTheOtherChannelsThatWait() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        saveRealChannel("c2", "return 1;");
        merge(snapshot());
        engine.faults.put("c1", Fault.START);
        engine.faults.put("c2", Fault.START);
        assertFalse(promoteAndDeploy(true).isSuccess());

        PromotionResult failed = promoteAndDeploy(true, "c1");

        assertErrorsName("c1: port in use", failed);
        assertEquals(1, failed.getWarnings().size());
        assertTrue(failed.getWarnings().get(0).contains("version: c2."));
    }

    @Test
    void theRetryOfADeploymentKeepsAFixMadeOnTheTarget() throws Exception {
        for (boolean overwrite : List.of(true, false)) {
            newVersionOfC1();
            engine.faults.put("c1", Fault.START);
            assertErrorsName("port in use", promoteAndDeploy(true));
            saveRealChannel(target, "c1", "return 'fixed';");
            engine.faults.clear();

            PromotionResult retry = promoteAndDeploy(overwrite);

            assertTrue(retry.isSuccess(), String.valueOf(retry.getErrors()));
            assertEquals(1, retry.getWarnings().size());
            assertTrue(retry.getWarnings().get(0).contains("the copies on this server: c1."));
            assertEquals(List.of(Action.DEPLOY), retry.getRecords().stream()
                    .map(SyncRecord::getAction).toList());
            assertEquals(0, retry.getChannelsImported());
            assertEquals(1, retry.getChannelsDeployed());
            assertEquals("return 'fixed';", script("c1"));
            assertEquals(target.channelRows.get("c1")[0], engine.started().get("c1"));

            // A later version in Git replaces the fix, but only if the request allows it.
            saveRealChannel("c1", "return 2;");
            merge(snapshot());
            assertErrorsName("may have local edits", promoteAndDeploy(false));
            assertClean(promoteAndDeploy(true));
            assertEquals("return 2;", script("c1"));
        }
    }

    @Test
    void theRetryOfADeploymentImportsWhatGitChangedSince() throws Exception {
        newVersionOfC1();
        engine.faults.put("c1", Fault.START);
        assertErrorsName("port in use", promoteAndDeploy(true));
        engine.faults.clear();
        saveRealChannel("c1", "return 2;");
        merge(snapshot());

        assertClean(promoteAndDeploy(true));

        assertEquals("return 2;", script("c1"));
        assertEquals(target.channelRows.get("c1")[0], engine.started().get("c1"));
    }

    @Test
    void theRetryAfterAnErrorElsewhereKeepsAFixButRestoresADeletedChannel() throws Exception {
        newVersionOfC1();
        saveRealChannel("c2", "return 1;");
        merge(snapshot());
        damageALibrary();
        assertFalse(promoteAndDeploy(true).isSuccess());
        saveRealChannel(target, "c1", "return 'fixed';");
        engine.undeploy("c2");
        target.channelRows.remove("c2");
        repairTheLibrary();

        PromotionResult retry = promoteAndDeploy(true);

        assertTrue(retry.isSuccess(), String.valueOf(retry.getErrors()));
        assertEquals(1, retry.getWarnings().size());
        assertTrue(retry.getWarnings().get(0).contains("the copies on this server: c1."));
        assertEquals("return 'fixed';", script("c1"));
        assertEquals("return 1;", script("c2"));
        assertEquals(Set.of("c1", "c2"), engine.started().keySet());
    }

    @Test
    void theSavesOfAnImportDoNotGrowWithItsChannels() throws Exception {
        useRealChannelControllers();
        for (int i = 0; i < 20; i++) {
            saveRealChannel("c" + i, "return " + i + ";");
        }
        merge(snapshot());
        damageALibrary();
        assertFalse(promoteAndDeploy(true).isSuccess());
        repairTheLibrary();
        Mockito.clearInvocations(extensions);
        Properties settings = new Properties();
        settings.putAll(properties());

        PromotionResult result = promoteAndDeploy(true);

        assertEquals(20, result.getChannelsDeployed());
        verify(extensions, never()).setPluginProperties(any(), any());
        // A whole rewrite deletes the settings first, so an import writes its own two values only.
        var written = ArgumentCaptor.forClass(Properties.class);
        verify(extensions, atMost(4)).setPluginProperties(any(), written.capture(), eq(true));
        for (Properties values : written.getAllValues()) {
            assertEquals(1, values.size());
            assertTrue(Set.of(GitSyncProperties.LAST_PROMOTED_COMMIT,
                    GitSyncProperties.UNFINISHED_IMPORTS)
                    .containsAll(values.keySet()));
        }
    }

    @Test
    void theDeploymentOfAnOlderRevisionLeavesTheChannelWaiting() throws Exception {
        newVersionOfC1();
        damageALibrary();
        assertFalse(promoteAndDeploy(true).isSuccess());

        // The old revision of c1 is still running.
        assertEquals(Set.of("c1", "c2"), engine.started().keySet());
        repairTheLibrary();
        assertTrue(promote(true).getWarnings().get(0).contains("version: c1."));
        engine.deployChannels(Set.of("c1"), ALICE, null, null);
        assertEquals(1, promote(true).getWarnings().size());
        assertNull(property(GitSyncProperties.UNFINISHED_IMPORTS));
    }

    @Test
    void aDisabledChannelIsReportedOnceAndNotCountedAsDeployed() throws Exception {
        newVersionOfC1();
        ChannelMetadata metadata = new ChannelMetadata();
        metadata.setEnabled(false);
        target.channelMetadata.put("c1", metadata);

        PromotionResult result = promoteAndDeploy(true);

        assertTrue(result.isSuccess());
        assertEquals(0, result.getChannelsDeployed());
        assertEquals(2, result.getWarnings().size());
        assertTrue(result.getWarnings().get(0).contains("c1 ('name c1') is disabled"));
        assertTrue(result.getWarnings().get(1).startsWith("The import undeployed these channels"));
        assertEquals(List.of("No changes detected since last promotion."),
                promoteAndDeploy(true).getWarnings());
    }

    @Test
    void aChannelThatStartsStoppedOrPausedCountsAsDeployed() throws Exception {
        for (DeployedState initial : List.of(DeployedState.STOPPED, DeployedState.PAUSED)) {
            newVersionOfC1();
            changeMain(work -> {
                Path file = work.resolve("channels/c1/channel.xml");
                Files.writeString(file, Files.readString(file).replace(
                        "<initialState>STARTED<", "<initialState>" + initial.name() + "<"));
            });

            PromotionResult result = promoteAndDeploy(true);

            assertClean(result);
            assertEquals(1, result.getChannelsDeployed());
            assertEquals(initial, engine.running.get("c1").getCurrentState());
        }
    }

    @Test
    void aChannelUndeployedAfterAGoodDeploymentDoesNotComeBack() throws Exception {
        newVersionOfC1();
        assertClean(promoteAndDeploy(true));
        engine.undeploy("c1");

        assertEquals(List.of("No changes detected since last promotion."),
                promoteAndDeploy(true).getWarnings());
        assertEquals(Set.of("c2"), engine.started().keySet());
    }

    @Test
    void aWaitingChannelThatSomeoneStoppedIsReported() throws Exception {
        newVersionOfC1();
        engine.faults.put("c1", Fault.DEPLOY_SCRIPT);
        assertFalse(promoteAndDeploy(true).isSuccess());
        engine.faults.clear();
        engine.deployChannels(Set.of("c1"), ALICE, null, null);
        engine.setState("c1", DeployedState.STOPPED);
        assertTrue(promote(true).getWarnings().get(1).contains("c1"));

        // Only a channel that started can be paused, if its settings do not ask for it.
        engine.setState("c1", DeployedState.PAUSED);
        assertEquals(1, promote(true).getWarnings().size());
    }

    @Test
    void anImportAndASettingsSaveNeverPutBackWhatTheOtherChanged() throws Exception {
        use(target);
        Properties changed = new Properties();
        changed.putAll(properties());
        changed.setProperty(GitSyncProperties.ENABLED, "false");
        changed.setProperty(GitSyncProperties.ENVIRONMENT_NAME, "new");
        String commit = "1".repeat(40);
        var outcome = new ImportState.Outcome(commit, true, false, Map.of(), Set.of(), Set.of(), Set.of(),
                Map.of());
        var field = GitSyncPlugin.class.getDeclaredField("importState");
        field.setAccessible(true);
        ImportState.Store store = (ImportState.Store) field.get(target.plugin);
        ControllerFactory shared = ControllerFactory.getFactory();
        Thread save = new Thread(() -> {
            // A static mock covers one thread only.
            try (var factory = mockStatic(ControllerFactory.class)) {
                factory.when(ControllerFactory::getFactory).thenReturn(shared);
                target.plugin.update(changed);
            }
        });
        store.update(state -> {
            startAndWait(save);
            state.imported(outcome);
        });
        save.join();
        assertEquals("new", property(GitSyncProperties.ENVIRONMENT_NAME));

        Thread record = new Thread(() -> store.update(state -> state.imported(outcome)));
        List<Boolean> waited = new ArrayList<>();
        doAnswer(call -> {
            startAndWait(record);
            waited.add(record.isAlive());
            current.settings.putAll(call.<Properties>getArgument(1));
            return null;
        }).when(extensions).setPluginProperties(any(), any(), eq(true));
        target.plugin.update(changed);
        record.join();
        assertEquals(List.of(true), waited);
        assertEquals(commit, lastPromoted());
    }

    @Test
    void aSettingsSaveDuringAnImportKeepsWhatBothChanged() throws Exception {
        newVersionOfC1();
        use(target);
        Properties changed = new Properties();
        changed.putAll(properties());
        changed.setProperty(GitSyncProperties.ENVIRONMENT_NAME, "new");
        ControllerFactory shared = ControllerFactory.getFactory();
        Thread save = new Thread(() -> {
            try (var factory = mockStatic(ControllerFactory.class)) {
                factory.when(ControllerFactory::getFactory).thenReturn(shared);
                target.plugin.update(changed);
            }
        });
        target.channelController = spy(target.channelController);
        doAnswer(call -> {
            startAndWait(save);
            return call.callRealMethod();
        }).when(target.channelController).updateChannel(any(), any(), anyBoolean(), any());

        assertClean(promote(true));
        save.join();

        for (Properties held : List.of(properties(), target.settings)) {
            assertEquals("new", held.getProperty(GitSyncProperties.ENVIRONMENT_NAME));
            assertEquals(inGitHash("main"),
                    held.getProperty(GitSyncProperties.LAST_PROMOTED_COMMIT));
        }
    }

    private static void startAndWait(Thread thread) {
        thread.start();
        try {
            thread.join(300);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aChannelThatIsRemovedOrNotValidHereNoLongerWaitsForDeployment() throws Exception {
        for (String id : List.of("c1", "c2")) {
            source.channels.put(id, channel(id));
        }
        merge(snapshot());
        damageALibrary();
        assertFalse(promoteAndDeploy(true).isSuccess());
        target.channels.put("c1", channel("c1"));
        changeMain(work -> {
            FileUtils.deleteRecursively(work.resolve("code-templates/A"));
            FileUtils.deleteRecursively(work.resolve("channels/c1"));
            Path file = work.resolve("channels/c2/channel.xml");
            Files.writeString(file, needingAnExtension(Files.readString(file)));
        });

        PromotionResult result = promoteAndDeploy(true);

        assertTrue(result.isSuccess(), String.valueOf(result.getErrors()));
        assertEquals(1, result.getWarnings().size(), String.valueOf(result.getWarnings()));
        verify(channelController).removeChannel(any(), any());
        assertNull(property(GitSyncProperties.UNFINISHED_IMPORTS));
    }

    @Test
    void aFailedOrInterruptedDeploymentIsTriedAgain() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        saveRealChannel("c2", "return 2;");
        merge(snapshot());
        List<Runnable> faults = List.of(
                () -> { throw new IllegalStateException("engine busy"); },
                () -> { throw new OutOfMemoryError("stop"); });
        for (Runnable fault : faults) {
            doAnswer(call -> {
                fault.run();
                return null;
            }).when(engine).deployChannels(any(), any(), any(), any());
            try {
                assertErrorsName("engine busy", promoteAndDeploy(true));
            } catch (OutOfMemoryError e) {
                assertEquals("stop", e.getMessage());
            }
            assertEquals(inGitHash("main"), lastPromoted());
        }
        doAnswer(call -> {
            ChannelTaskHandler handler = call.getArgument(2);
            handler.taskCancelled("c1", null, null);
            return null;
        }).when(engine).deployChannels(any(), any(), any(), any());
        assertErrorsName("c1: cancelled", promoteAndDeploy(true));
        doCallRealMethod().when(engine).deployChannels(any(), any(), any(), any());

        assertClean(promoteAndDeploy(true));

        assertEquals(Set.of("c1", "c2"), engine.started().keySet());
    }

    @Test
    void aChannelPutBackToAnOlderVersionCountsAsEdited() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        merge(snapshot());
        assertClean(promote(false));
        saveRealChannel("c1", "return 2;");
        merge(snapshot());
        damageALibrary();
        assertFalse(promote(false).isSuccess());
        saveRealChannel(target, "c1", "return 1;");
        saveRealChannel("c1", "return 3;");
        merge(snapshot());

        assertErrorsName("may have local edits", promote(false));

        // The version of the last import counts as unedited, even if someone put it back by hand.
        saveRealChannel(target, "c1", "return 2;");
        assertClean(promote(false));
        assertEquals("return 3;", script("c1"));
    }

    @Test
    void anImportRefusesIfTheCommitItCameFromIsGone() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        merge(snapshot());
        assertClean(promote(false));
        use(target);
        Properties props = new Properties();
        props.putAll(properties());
        props.setProperty(GitSyncProperties.UNFINISHED_IMPORTS,
                "CHANNEL:c1:" + "1".repeat(40) + ":r");
        target.plugin.stop();
        target.plugin.init(props);
        target.plugin.start();
        saveRealChannel("c1", "return 2;");
        merge(snapshot());

        assertErrorsName("may have local edits", promote(false));
    }

    @Test
    void theCheckForEditsSeesEveryChangeToAValueOfAChannelThatIsNotValidHere() throws Exception {
        for (String value : List.of("1 ", "2", " ", "")) {
            useRealChannelControllers();
            source.channelRows.clear();
            target.channelRows.clear();
            saveRealChannel("c1", "return 1;");
            merge(snapshot());
            changeMain(work -> {
                Path file = work.resolve("channels/c1/channel.xml");
                Files.writeString(file, needingAnExtension(Files.readString(file)));
            });
            assertTrue(promote(true).isSuccess());
            Object[] row = target.channelRows.get("c1");
            String edited = ((String) row[1]).replace("<x>1</x>", "<x>" + value + "</x>");
            assertFalse(edited.equals(row[1]));
            target.channelRows.put("c1", new Object[] {(int) row[0] + 1, edited});
            saveRealChannel("c1", "return 2;");
            merge(snapshot());

            assertErrorsName("may have local edits", promote(false));
        }
    }

    // -------------------------------------------------------------------
    // Snapshots
    // -------------------------------------------------------------------

    @Test
    void aSnapshotNamesEveryFailedExportAndCommitsNothing() throws Exception {
        source.channels.put("c1", channel("c1"));
        source.channels.put("c2", channel("c2"));
        save(source, List.of(library("A", "t1", "t2")),
                List.of(template("t1", "one"), template("t2", "two")));
        String before = snapshot();

        source.channels.put("c1", brokenChannel("c1"));
        source.controller = newController();
        source.unreadableRows.add("t2");
        use(source);
        when(channelController.getChannelGroups(any())).thenThrow(new RuntimeException("groups"));
        when(ControllerFactory.getFactory().createScriptController().getGlobalScripts())
                .thenThrow(new RuntimeException("scripts"));
        Exception e = assertThrows(Exception.class, source.plugin::triggerFullSync);

        for (String name : List.of("c1", "t2", "groups", "scripts")) {
            assertTrue(e.getMessage().contains(name), e.getMessage());
        }
        assertEquals(before, inGitHash(SNAPSHOT));
        List<SyncRecord> log = source.plugin.getSyncLog(4);
        assertEquals(4, log.size());
        assertTrue(log.stream().noneMatch(SyncRecord::isSuccess));
    }

    @ParameterizedTest
    @ValueSource(strings = {"c1", "g1", "A"})
    void aSnapshotStopsIfTheServerCannotLoadAnArtefact(String broken) throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        source.groupRows.put("g1", new Object[] {1, XML.serialize(group("g1"))});
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        String before = snapshot();
        assertNotNull(before);

        source.unreadableRows.add(broken);
        useRealChannelControllers();
        source.controller = newController();

        IOException failure = assertThrows(IOException.class, this::snapshot);
        assertTrue(failure.getMessage().contains("could not load " + broken),
                failure.getMessage());
        assertEquals(before, inGitHash(SNAPSHOT));
        source.unreadableRows.clear();
        assertEquals(before, snapshot());
    }

    @Test
    void anExcludedChannelThatTheServerCannotLoadDoesNotStopASnapshot() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        source.unreadableRows.add("c1");
        useRealChannelControllers();
        use(source);
        assertThrows(IOException.class, () -> source.plugin.triggerFullSync());
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        Files.writeString(source.clone.resolve(".gitsync-ignore"), "c1");
        source.plugin.update(new Properties());
        assertNotNull(snapshot());
    }

    @Test
    void aSnapshotKeepsAChannelWhoseExtensionTheServerLacks() throws Exception {
        useRealChannelControllers();
        saveRealChannel("c1", "return 1;");
        Object[] row = source.channelRows.get("c1");
        source.channelRows.put("c1",
                new Object[] {99, needingAnExtension((String) row[1])});

        String xml = inGit(snapshot(), "channels/c1/channel.xml");

        assertTrue(xml.contains("com.example.Missing"), xml);
        assertTrue(xml.contains("return 1;"), xml);
    }

    @Test
    void aSnapshotStopsIfTheServerCannotListItsLibrariesOrChannels() throws Exception {
        use(source);
        when(channelController.getChannels(any())).thenThrow(new RuntimeException("no channels"));

        Exception e = assertThrows(Exception.class, source.plugin::triggerFullSync);

        assertTrue(e.getMessage().contains("no channels"), e.getMessage());
        assertNull(inGitHash(SNAPSHOT));
    }

    // -------------------------------------------------------------------
    // Commits
    // -------------------------------------------------------------------

    @Test
    void everyKindOfTemplateChangeReachesTheTarget() throws Exception {
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        merge(commit());
        assertClean(promote(true));

        save(source, List.of(library("A", "t1")), List.of(template("t1", "edited")));
        merge(commit());
        assertClean(promote(true));
        assertEquals("{A=[t1:edited]}", state(target));

        save(source, List.of(library("A", "t1", "t2")), List.of(template("t2", "two")));
        merge(commit());
        assertClean(promote(true));
        assertEquals("{A=[t1:edited, t2:two]}", state(target));

        save(source, List.of(library("A", "t2")), List.of(), "t1");
        merge(commit());
        assertClean(promote(true));
        assertEquals("{A=[t2:two]}", state(target));
    }

    @Test
    void aLaggingReplicaNeverPutsOldCodeInGit() throws Exception {
        save(source, List.of(library("A", "t1")), List.of(template("t1", "oldCode")));
        merge(commit());

        source.replica = copyOf(source);
        save(source, List.of(library("A", "t1", "t2")),
                List.of(template("t1", "newCode"), template("t2", "added")));
        assertTrue(Files.readString(source.clone.resolve(
                ".gitsync-pending/alice/code-templates/A/t1.xml")).contains("newCode"));
        Exception e = assertThrows(IllegalStateException.class, this::commit);
        assertTrue(e.getMessage().contains("older version"), e.getMessage());
        assertTrue(e.getMessage().contains("Check the server log first"), e.getMessage());
        assertEquals(1, source.plugin.getPending("alice").size());

        source.replica = null;
        String commit = commit();
        assertTrue(inGit(commit, "code-templates/A/t1.xml").contains("newCode"));
        assertTrue(inGit(commit, "code-templates/A/t2.xml").contains("added"));

        source.replica = copyOf(source);
        save(source, List.of(library("A", "t1", "t2")), List.of(template("t1", "newerCode")));
        e = assertThrows(IllegalStateException.class, this::commit);
        assertTrue(e.getMessage().contains("t1"), e.getMessage());
        source.replica = null;
        assertTrue(inGit(commit(), "code-templates/A/t1.xml").contains("newerCode"));
    }

    @Test
    void aChannelWithoutItsPendingCopyStaysPendingUntilDiscardedOrSavedAgain() throws Exception {
        use(source);
        for (String id : List.of("c1", "c2")) {
            source.channelRows.put(id, new Object[] {1, XML.serialize(channel(id))});
            source.plugin.save(channel(id), ALICE);
        }
        Path copy = source.clone.resolve(".gitsync-pending/alice/channels/c1");
        FileUtils.deleteRecursively(copy);

        Exception e = assertThrows(Exception.class, this::commit);

        assertTrue(e.getMessage().contains("name c1"), e.getMessage());
        assertTrue(e.getMessage().contains("Discard All"), e.getMessage());
        assertEquals(2, source.plugin.getPending("alice").size());
        assertNull(inGitHash("refs/heads/work/alice"));
        assertFalse(source.plugin.getSyncLog(1).get(0).isSuccess());

        source.plugin.save(channel("c1"), ALICE);
        assertNotNull(commit());
        assertTrue(source.plugin.getPending("alice").isEmpty());

        source.plugin.save(channel("c1"), ALICE);
        FileUtils.deleteRecursively(copy);
        source.plugin.discardPending("alice", "alice");
        assertTrue(source.plugin.getPending("alice").isEmpty());
        assertNull(commit());
    }

    @Test
    void aCommitRefusesAnOlderChannelAfterASaveHookFailed() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 'older';");
        saveRealChannel("c2", "return 'other';");
        try (var full = Mockito.mockConstruction(ArtifactSerializer.class, (serializer, context) ->
                Mockito.doThrow(new IOException("No space left on device"))
                        .when(serializer).serializeChannel(any()))) {
            saveRealChannel("c1", "return 'newer';");
        }
        assertFalse(source.plugin.getSyncLog(1).get(0).isSuccess());

        assertCommitRefused("'name c1'", "revision 1", "revision 2", "edit and save it again");
        assertEquals(2, source.plugin.getPending("alice").size());

        saveRealChannel("c1", "return 'newest';");
        String commit = commit();
        assertTrue(inGit(commit, "channels/c1/channel.xml").contains("newest"));
        assertTrue(inGit(commit, "channels/c2/channel.xml").contains("other"));
        assertTrue(source.plugin.getPending("alice").isEmpty());
    }

    @Test
    void aCommitRefusesAChannelThatAnImportReplacedAndNoOther() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 'merged';");
        saveRealChannel("c2", "return 'merged';");
        merge(commit());

        // An import that leaves the pending channel alone does not stop its commit.
        saveRealChannel("c1", "return 'edited';");
        changeMain(work -> {
            Path file = work.resolve("channels/c2/channel.xml");
            Files.writeString(file, Files.readString(file).replace("'merged'", "'from Git'"));
        });
        importOnSource("c2");
        assertTrue(inGit(commit(), "channels/c1/channel.xml").contains("edited"));

        saveRealChannel("c1", "return 'edited again';");
        importOnSource("c1");
        assertCommitRefused("'name c1'", "revision");
        assertEquals(1, source.plugin.getPending("alice").size());
        assertTrue(Files.readString(source.clone.resolve(
                ".gitsync-pending/alice/channels/c1/channel.xml")).contains("edited again"));
        source.plugin.discardPending("alice", "alice");
        assertNull(commit());
    }

    private void importOnSource(String id) throws Exception {
        PromotionRequest request = new PromotionRequest();
        request.setFresh(true);
        request.setDeploy(false);
        request.setChannelIds(Set.of(id));
        PromotionResult result = source.plugin.promote(request);
        assertTrue(result.isSuccess(), String.valueOf(result.getErrors()));
    }

    @Test
    void aCommitRefusesAChannelOrADeletionThatDoesNotMatchTheServer() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 1;");
        merge(commit());

        saveRealChannel("c1", "return 2;");
        Object[] row = source.channelRows.remove("c1");
        assertCommitRefused("'name c1'", "no longer has this channel");
        source.channelRows.put("c1", row);

        source.plugin.remove(channel("c1"), ALICE);
        assertCommitRefused("'name c1'", "deletion is pending", "Delete it again");
        source.channelRows.remove("c1");
        String commit = commit();
        assertNull(inGitHash(commit + ":channels/c1"));
        assertTrue(source.plugin.getPending("alice").isEmpty());
    }

    @Test
    void aCommitAsksThePrimaryDatabaseAndStopsIfThatFails() throws Exception {
        useRealChannelHooks();
        source.replica = new Server();
        saveRealChannel("c1", "return 1;");
        SqlSessionManager primary = SqlConfig.getInstance().getSqlSessionManager();
        Mockito.doThrow(new IllegalStateException("database down"))
                .when(primary).selectList(EngineRecords.CHANNELS);

        IOException refusal = assertThrows(IOException.class, this::commit);

        assertTrue(refusal.getMessage().contains("Nothing was committed"), refusal.getMessage());
        assertNull(inGitHash("refs/heads/work/alice"));
        assertEquals(1, source.plugin.getPending("alice").size());
        assertEquals(refusal.getMessage(), source.plugin.getStatus().getLastError());
        SqlSessionManager back = database(false);
        when(SqlConfig.getInstance().getSqlSessionManager()).thenReturn(back);
        assertNotNull(commit());
    }

    @Test
    void anUnreadableManifestStopsTheCommitAndKeepsThePendingCopies() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 1;");
        saveRealChannel("c2", "return 2;");
        Path folder = source.clone.resolve(".gitsync-pending/alice");
        Files.writeString(folder.resolve("manifest.json"), "");

        saveRealChannel("c3", "return 3;");
        assertFalse(source.plugin.getSyncLog(1).get(0).isSuccess());
        IOException refusal = assertThrows(IOException.class, this::commit);

        assertTrue(refusal.getMessage().contains("manifest.json"), refusal.getMessage());
        assertEquals(refusal.getMessage(), source.plugin.getStatus().getLastError());
        assertNull(inGitHash("refs/heads/work/alice"));
        for (String id : List.of("c1", "c2")) {
            assertTrue(Files.exists(folder.resolve("channels/" + id + "/channel.xml")));
        }

        Files.move(folder, root.resolve("aside"));
        saveRealChannel("c3", "return 4;");
        assertNotNull(commit());
    }

    /** Makes the engine's own channel controller call the hooks of the source server. */
    private void useRealChannelHooks() throws Exception {
        useRealChannelControllers();
        when(extensions.getChannelPlugins()).thenReturn(Map.of("gitsync", source.plugin));
    }

    @Test
    void aCommitThatWaitedForGitChecksTheServerAgain() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 'older';");
        saveRealChannel("c2", "return 'other';");
        Object[] row = source.channelRows.get("c1");
        GitRepoManager manager = repoManager();
        Object engineLock = source.channelController;
        Thread committer = Thread.currentThread();
        CountDownLatch locked = new CountDownLatch(1);
        // Holds the Git lock as an import does, and stores a channel that no hook records.
        Thread importer = new Thread(() -> {
            try {
                manager.withRepoLock(() -> {
                    locked.countDown();
                    while (!isWaitingIn(committer, "commitToBranch")) {
                        Thread.onSpinWait();
                    }
                    synchronized (engineLock) {
                        source.channelRows.put("c1", new Object[] {2, row[1]});
                    }
                    return null;
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        duringTheCommit(() -> {
            importer.start();
            assertTrue(locked.await(20, TimeUnit.SECONDS));
        });

        assertTimeout(Duration.ofSeconds(60),
                () -> assertCommitRefused("'name c1'", "revision 1", "revision 2"));

        importer.join();
        assertCloneIsClean();
        assertEquals(2, source.plugin.getPending("alice").size());
        assertTrue(Files.readString(source.clone.resolve(
                ".gitsync-pending/alice/channels/c1/channel.xml")).contains("older"));
        saveRealChannel("c1", "return 'newest';");
        assertTrue(inGit(commit(), "channels/c1/channel.xml").contains("newest"));
    }

    private static boolean isWaitingIn(Thread thread, String method) {
        return thread.getState() == Thread.State.WAITING
                && Arrays.stream(thread.getStackTrace())
                        .anyMatch(frame -> frame.getMethodName().equals(method));
    }

    @Test
    void anImportDuringACommitStopsTheCommit() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 'merged';");
        String merged = commit();
        merge(merged);
        saveRealChannel("c1", "return 'edited';");
        duringTheCommit(() -> importOnSource("c1"));

        assertCommitRefused("'name c1'", "revision 2", "revision 3");

        assertCloneIsClean();
        assertEquals(merged, inGitHash("refs/heads/work/alice"));
        assertEquals(1, source.plugin.getPending("alice").size());
    }

    @Test
    void aRecordedSaveDuringACommitDoesNotStopIt() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 'first';");
        duringTheCommit(() -> saveRealChannel("c1", "return 'second';"));

        assertTrue(inGit(commit(), "channels/c1/channel.xml").contains("second"));

        assertNull(commit());
        assertTrue(source.plugin.getPending("alice").isEmpty());
    }

    @Test
    void aChannelThatComesBackDuringTheCommitOfItsDeletionStopsIt() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 1;");
        merge(commit());
        Object[] row = source.channelRows.get("c1");
        removeC1();
        duringTheCommit(() -> source.channelRows.put("c1", row));
        assertCommitRefused("'name c1'", "deletion is pending");
        assertCloneIsClean();

        source.channelRows.remove("c1");
        duringTheCommit(() -> saveRealChannel("c1", "return 2;"));
        assertCommitRefused("'name c1'", "saved again during the commit", "Commit again");
        assertCloneIsClean();
        assertTrue(inGit(commit(), "channels/c1/channel.xml").contains("return 2;"));
    }

    @Test
    void aSecondCommitOfTheSameDeletionDoesNotBlameASave() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 1;");
        merge(commit());
        removeC1();
        // The first commit finishes while the second one waits, and takes the deletion with it.
        duringTheCommit(this::commit);

        IOException refusal = assertThrows(IOException.class, this::commit);

        assertTrue(refusal.getMessage().contains("stopped being pending"), refusal.getMessage());
        assertFalse(refusal.getMessage().contains("saved again"), refusal.getMessage());
        assertCloneIsClean();
        assertNull(inGitHash("refs/heads/work/alice:channels/c1"));
        assertTrue(source.plugin.getPending("alice").isEmpty());
        assertNull(commit());
    }

    private void removeC1() throws Exception {
        source.channelController.removeChannel(
                source.channelController.getChannelById("c1"), ALICE);
    }

    @Test
    void aPendingDeletionOfALibraryThatTheServerHasStopsTheCommit() throws Exception {
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        String merged = commit();
        merge(merged);
        removeLibraryA();
        SyncGuard.runSuppressed(() ->
                save(source, List.of(library("A", "t1")), List.of(template("t1", "back"))));

        assertCommitRefused("code template library 'Library A'", "deletion is pending");

        assertEquals(1, source.plugin.getPending("alice").size());
        removeLibraryA();
        assertNull(inGitHash(commit() + ":code-templates/A"));
        assertTrue(source.plugin.getPending("alice").isEmpty());
    }

    private void removeLibraryA() throws Exception {
        use(source);
        assertTrue(source.controller.updateLibrariesAndTemplates(List.of(), Set.of("A"),
                List.of(), Set.of("t1"), ALICE, true).isLibrariesSuccess());
    }

    @Test
    void aCommitTakesTheCodeThatTheServerHoldsWhenItCopiesALibrary() throws Exception {
        save(source, List.of(library("A", "t1")), List.of(template("t1", "one")));
        duringTheCommit(() -> SyncGuard.runSuppressed(() ->
                save(source, List.of(library("A", "t1")), List.of(template("t1", "two")))));

        assertTrue(inGit(commit(), "code-templates/A/t1.xml").contains("two"));
    }

    @Test
    void theAdviceForAnExcludedChannelWorks() throws Exception {
        useRealChannelHooks();
        saveRealChannel("c1", "return 1;");
        saveRealChannel("c2", "return 2;");
        Files.writeString(source.clone.resolve(".gitsync-ignore"), "c1");
        source.plugin.update(new Properties());
        saveRealChannel("c1", "return 3;");

        IOException refusal = assertThrows(IOException.class, this::commit);

        assertTrue(refusal.getMessage().contains(".gitsync-ignore"), refusal.getMessage());
        assertFalse(refusal.getMessage().contains("edit and save"), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("Discard All"), refusal.getMessage());
        source.plugin.discardPending("alice", "alice");
        assertTrue(inGit(snapshot(), "channels/c2/channel.xml").contains("return 2;"));
        saveRealChannel("c2", "return 4;");
        assertNotNull(commit());
    }

    /** Runs the action once, at the user lookup that a commit makes after its first check. */
    private void duringTheCommit(Step action) throws Exception {
        User alice = new User();
        alice.setId(7);
        alice.setUsername("alice");
        AtomicBoolean done = new AtomicBoolean();
        when(ControllerFactory.getFactory().createUserController().getUser(any(), eq("alice")))
                .thenAnswer(call -> {
                    if (done.compareAndSet(false, true)) {
                        action.run();
                    }
                    return alice;
                });
    }

    private interface Step {
        void run() throws Exception;
    }

    private GitRepoManager repoManager() throws Exception {
        var field = GitSyncPlugin.class.getDeclaredField("repoManager");
        field.setAccessible(true);
        return (GitRepoManager) field.get(source.plugin);
    }

    /** Checks that a refused commit left the clone on its base branch, with nothing changed. */
    private void assertCloneIsClean() throws Exception {
        try (Git git = Git.open(source.clone.toFile())) {
            assertEquals("main", git.getRepository().getBranch());
            assertTrue(git.status().call().getUncommittedChanges().isEmpty());
            assertTrue(git.status().call().getUntracked().stream()
                    .allMatch(file -> file.startsWith(".gitsync-pending/")));
            ObjectId local = git.getRepository().resolve("refs/heads/work/alice");
            assertEquals(inGitHash("refs/heads/work/alice"), local == null ? null : local.getName());
        }
    }

    private void assertCommitRefused(String... reasons) throws Exception {
        String before = inGitHash("refs/heads/work/alice");
        Exception e = assertThrows(IOException.class, this::commit);
        for (String reason : reasons) {
            assertTrue(e.getMessage().contains(reason), e.getMessage());
        }
        assertTrue(e.getMessage().startsWith("Nothing was committed"), e.getMessage());
        assertEquals(before, inGitHash("refs/heads/work/alice"));
        assertFalse(source.plugin.getSyncLog(1).get(0).isSuccess());
    }

    // -------------------------------------------------------------------
    // Servers
    // -------------------------------------------------------------------

    private Server server(String name) throws Exception {
        Server server = new Server();
        server.controller = newController();
        server.clone = Files.createDirectories(root.resolve(name));
        server.plugin = new GitSyncPlugin();
        plugins.add(server.plugin);
        Properties props = server.plugin.getDefaultProperties();
        props.setProperty(GitSyncProperties.ENABLED, "true");
        props.setProperty(GitSyncProperties.REPO_PATH, server.clone.toString());
        props.setProperty(GitSyncProperties.NODE_ROLE, NodeRole.BOTH.name());
        props.setProperty(GitSyncProperties.REMOTE_URL, bare.toUri().toString());
        props.setProperty(GitSyncProperties.COMMIT_BRANCH_PATTERN, "work/{username}");
        props.setProperty(GitSyncProperties.PUSH_RETRY_COUNT, "1");
        when(extensions.getPluginProperties(anyString())).thenAnswer(call -> new Properties());
        server.plugin.init(props);
        server.plugin.start();
        server.plugin.awaitClone();
        return server;
    }

    private static DefaultCodeTemplateController newController() throws Exception {
        var constructor = DefaultCodeTemplateController.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    /** Makes the engine's singletons answer for this server. */
    private void use(Server server) {
        current = server;
        if (server.channelController != null) {
            when(ControllerFactory.getFactory().createChannelController())
                    .thenReturn(server.channelController);
        }
        engine.use(server.channelController != null ? server.channelController
                : channelController, server.plugin);
        when(ControllerFactory.getFactory().createCodeTemplateController())
                .thenReturn(server.controller);
        Map<String, CodeTemplateServerPlugin> hooks = Map.of("gitsync", server.plugin);
        when(extensions.getCodeTemplateServerPlugins()).thenReturn(hooks);
    }

    private SqlSessionManager database(boolean readOnly) {
        SqlSessionManager sql = mock(SqlSessionManager.class);
        when(sql.insert(anyString(), any()))
                .thenAnswer(call -> write(call.getArgument(0), call.getArgument(1)));
        when(sql.update(anyString(), any()))
                .thenAnswer(call -> write(call.getArgument(0), call.getArgument(1)));
        when(sql.delete(anyString(), any())).thenAnswer(call -> {
            current.table(call.getArgument(0)).remove(call.<String>getArgument(1));
            return 1;
        });
        when(sql.selectList(anyString())).thenAnswer(call -> {
            List<Object> revisions = new ArrayList<>();
            seenBy(readOnly).table(call.getArgument(0)).forEach((id, row) -> {
                Map<String, Object> revision = new HashMap<>();
                revision.put("id", id);
                revision.put("revision", row[0]);
                revisions.add(revision);
            });
            return revisions;
        });
        when(sql.selectOne(anyString(), any())).thenAnswer(call -> {
            String query = call.getArgument(0);
            String id = call.getArgument(1);
            if (current.unreadableRows.contains(id)) {
                throw new IllegalStateException("row unreadable");
            }
            Object[] row = seenBy(readOnly).table(query).get(id);
            if (row == null) {
                return null;
            }
            return XML.deserialize((String) row[1], typeOf(query));
        });
        return sql;
    }

    private Server seenBy(boolean readOnly) {
        return readOnly && current.replica != null ? current.replica : current;
    }

    private int write(String query, Object parameters) {
        Map<?, ?> values = (Map<?, ?>) parameters;
        Object item = values.values().stream().filter(typeOf(query)::isInstance)
                .findFirst().orElseThrow();
        current.table(query).put((String) values.get("id"),
                new Object[] {values.get("revision"), XML.serialize(item)});
        return 1;
    }

    private static Class<?> typeOf(String query) {
        if (query.startsWith("CodeTemplate.")) {
            return query.contains("Library") ? CodeTemplateLibrary.class : CodeTemplate.class;
        }
        return query.contains("Group") ? ChannelGroup.class : Channel.class;
    }

    private void useRealChannelControllers() throws Exception {
        for (Server server : List.of(source, target)) {
            var constructor = DefaultChannelController.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            server.channelController = constructor.newInstance();
        }
    }

    private void saveRealChannel(String id, String script) throws Exception {
        saveRealChannel(source, id, script);
    }

    private void saveRealChannel(Server server, String id, String script) throws Exception {
        use(server);
        Channel channel = channel(id);
        channel.getSourceConnector().setName("source");
        channel.getSourceConnector().setFilter(new Filter());
        channel.getSourceConnector().setTransformer(new Transformer());
        channel.setPreprocessingScript(script);
        ChannelMetadata metadata = new ChannelMetadata();
        metadata.setLastModified(Calendar.getInstance());
        channel.getExportData().setMetadata(metadata);
        assertTrue(server.channelController.updateChannel(channel, ALICE, true, null));
    }

    private void saveRealGroup(String description) throws Exception {
        use(source);
        ChannelGroup group = group("g1");
        group.setDescription(description);
        group.setRevision(1);
        assertTrue(source.channelController.updateChannelGroups(
                new HashSet<>(Set.of(group)), new HashSet<>(), true));
    }

    /** Makes a channel use a class that no server in the test has. */
    private static String needingAnExtension(String channelXml) {
        String changed = channelXml.replaceFirst("(<sourceConnector[^>]*>)",
                "$1<properties class=\"com.example.Missing\" version=\"4.5.2\">"
                        + "<x>1</x></properties>");
        assertTrue(changed.contains("com.example.Missing"));
        return changed;
    }

    private static Server copyOf(Server server) {
        Server copy = new Server();
        copy.libraries = new LinkedHashMap<>(server.libraries);
        copy.templates = new LinkedHashMap<>(server.templates);
        return copy;
    }

    /** Saves as the console does: every library, and only the templates that changed. */
    private void save(Server server, List<CodeTemplateLibrary> libraries,
            List<CodeTemplate> templates, String... removedTemplates) {
        use(server);
        var saved = server.controller.updateLibrariesAndTemplates(libraries, new HashSet<>(),
                templates, new HashSet<>(List.of(removedTemplates)), ALICE, true);
        assertTrue(saved.isLibrariesSuccess());
        assertTrue(saved.getCodeTemplateResults().values().stream().allMatch(r -> r.isSuccess()));
    }

    private void twoLibrariesOnBothServers() throws Exception {
        save(source, List.of(library("A", "t1", "t2"), library("B", "t3")),
                List.of(template("t1", "one"), template("t2", "two"), template("t3", "three")));
        merge(commit());
        assertClean(promote(true));
        assertEquals("{A=[t1:one, t2:two], B=[t3:three]}", state(target));
    }

    private String commit() throws Exception {
        use(source);
        return source.plugin.commitPending("alice", "Commit");
    }

    private String snapshot() throws Exception {
        use(source);
        source.plugin.triggerFullSync();
        return inGitHash(SNAPSHOT);
    }

    private PromotionResult promote(boolean overwrite) throws Exception {
        return promote(overwrite, false);
    }

    private PromotionResult promote(boolean overwrite, boolean dryRun) throws Exception {
        use(target);
        PromotionRequest request = new PromotionRequest();
        request.setDeploy(false);
        request.setOverwrite(overwrite);
        request.setDryRun(dryRun);
        return target.plugin.promote(request);
    }

    /** Leaves an edited c1 kept, and c2 and c3 saved but not deployed after a failure. */
    private void refuseC1() throws Exception {
        for (String id : List.of("c1", "c2", "c3")) {
            saveRealChannel(id, "return 0;");
        }
        merge(snapshot());
        assertClean(promoteAndDeploy(true));
        saveRealChannel(target, "c1", "return 'edited';");
        for (String id : List.of("c1", "c2", "c3")) {
            saveRealChannel(id, "return 1;");
        }
        merge(snapshot());
        damageALibrary();
        PromotionResult refused = promoteAndDeploy(false);
        assertErrorsName("c1", refused);
        verifyNothingDeployed(refused);
        repairTheLibrary();
        assertEquals("return 1;", script("c2"));
    }

    /** Deploys c1 and c2 on the target, and then puts a new version of c1 in Git. */
    private void newVersionOfC1() throws Exception {
        useRealChannelControllers();
        source.channelRows.clear();
        target.channelRows.clear();
        engine.running.clear();
        saveRealChannel("c1", "return 0;");
        saveRealChannel("c2", "return 0;");
        merge(snapshot());
        use(target);
        PromotionRequest first = new PromotionRequest();
        first.setFresh(true);
        first.setDeploy(true);
        assertClean(target.plugin.promote(first));
        saveRealChannel("c1", "return 1;");
        merge(snapshot());
    }

    private PromotionResult promoteAndDeploy(boolean overwrite, String... ids) throws Exception {
        use(target);
        Mockito.clearInvocations(ControllerFactory.getFactory().createEngineController());
        PromotionRequest request = new PromotionRequest();
        request.setDeploy(true);
        request.setOverwrite(overwrite);
        if (ids.length > 0) {
            request.setChannelIds(new HashSet<>(List.of(ids)));
        }
        return target.plugin.promote(request);
    }

    private static void verifyDeployed(String... ids) throws Exception {
        verify(ControllerFactory.getFactory().createEngineController())
                .deployChannels(eq(Set.of(ids)), any(), any(), any());
    }

    private static void verifyNothingDeployed(PromotionResult result) throws Exception {
        verify(ControllerFactory.getFactory().createEngineController(), never())
                .deployChannels(any(), any(), any(), any());
        assertEquals(0, result.getChannelsDeployed());
        assertEquals(1, result.getWarnings().stream()
                .filter(w -> w.startsWith("Deployment skipped") && w.contains("import failed"))
                .count(), String.valueOf(result.getWarnings()));
    }

    private void damageALibrary() throws Exception {
        changeMain(work -> {
            Files.createDirectories(work.resolve("code-templates/A"));
            Files.writeString(work.resolve("code-templates/A/library.xml"), "<broken");
        });
    }

    private void repairTheLibrary() throws Exception {
        changeMain(work -> FileUtils.deleteRecursively(work.resolve("code-templates/A")));
    }

    private String script(String id) {
        String xml = (String) target.channelRows.get(id)[1];
        return XML.deserialize(xml, Channel.class).getPreprocessingScript();
    }

    private String lastPromoted() throws Exception {
        return property(GitSyncProperties.LAST_PROMOTED_COMMIT);
    }

    private String property(String key) throws Exception {
        return properties().getProperty(key);
    }

    private Properties properties() throws Exception {
        var field = GitSyncPlugin.class.getDeclaredField("currentProperties");
        field.setAccessible(true);
        return (Properties) field.get(target.plugin);
    }

    /** Returns the libraries of a server with their templates and code. */
    private String state(Server server) throws Exception {
        use(server);
        Map<String, List<String>> state = new TreeMap<>();
        for (CodeTemplateLibrary library : server.controller.getLibraries(null, true)) {
            state.put(library.getId(), library.getCodeTemplates().stream()
                    .map(t -> t.getId() + ":" + t.getCode()).sorted().toList());
        }
        return state.toString();
    }

    private static void assertClean(PromotionResult result) {
        assertTrue(result.isSuccess(), String.valueOf(result.getErrors()));
        assertEquals(List.of(), result.getWarnings());
    }

    private static void assertErrorsName(String text, PromotionResult result) {
        assertFalse(result.isSuccess());
        assertTrue(result.getErrors().stream().anyMatch(e -> e.contains(text)),
                text + " is not in " + result.getErrors());
    }

    // -------------------------------------------------------------------
    // Artefacts
    // -------------------------------------------------------------------

    private static CodeTemplate template(String id, String code) {
        CodeTemplate template = new CodeTemplate(id, CodeTemplateType.FUNCTION,
                CodeTemplateContextSet.getConnectorContextSet(), code);
        template.setId(id);
        template.setRevision(1);
        return template;
    }

    private static CodeTemplateLibrary library(String id, String... templateIds) {
        CodeTemplateLibrary library = new CodeTemplateLibrary();
        library.setId(id);
        library.setName("Library " + id);
        library.setRevision(1);
        for (String templateId : templateIds) {
            library.getCodeTemplates().add(new CodeTemplate(templateId));
        }
        return library;
    }

    private static Channel channel(String id) {
        Channel channel = new Channel();
        channel.setId(id);
        channel.setName("name " + id);
        channel.setRevision(1);
        channel.setSourceConnector(new Connector());
        return channel;
    }

    private static Channel brokenChannel(String id) {
        return mock(Channel.class, call -> switch (call.getMethod().getName()) {
            case "getId" -> id;
            case "getName" -> "name " + id;
            default -> throw new IllegalStateException("cannot export");
        });
    }

    private static ChannelGroup group(String id) {
        ChannelGroup group = new ChannelGroup("name " + id, "");
        group.setId(id);
        return group;
    }

    // -------------------------------------------------------------------
    // Git
    // -------------------------------------------------------------------

    private interface Change {
        void apply(Path workingTree) throws Exception;
    }

    private void changeMain(Change change) throws Exception {
        Path work = Files.createTempDirectory(root, "work-");
        try (Git git = Git.cloneRepository().setURI(bare.toUri().toString())
                .setDirectory(work.toFile()).call()) {
            change.apply(work);
            git.add().addFilepattern(".").call();
            git.add().setUpdate(true).addFilepattern(".").call();
            git.commit().setMessage("change").setAuthor("dev", "dev@example.com").call();
            git.push().add("HEAD:refs/heads/main").call();
        }
    }

    /** Points main at a commit, as a merged pull request would. */
    private void merge(String commit) throws Exception {
        assertNotNull(commit);
        try (Git git = Git.open(bare.toFile())) {
            RefUpdate update = git.getRepository().updateRef("refs/heads/main");
            update.setNewObjectId(ObjectId.fromString(commit));
            update.setForceUpdate(true);
            update.update();
        }
    }

    private String inGitHash(String revision) throws Exception {
        try (Git git = Git.open(bare.toFile())) {
            ObjectId id = git.getRepository().resolve(revision);
            return id == null ? null : id.getName();
        }
    }

    private String inGit(String revision, String file) throws Exception {
        try (Git git = Git.open(bare.toFile())) {
            ObjectId id = git.getRepository().resolve(revision + ":" + file);
            assertNotNull(id, file + " is not in Git");
            return new String(
                    git.getRepository().open(id).getBytes(), StandardCharsets.UTF_8);
        }
    }
}
