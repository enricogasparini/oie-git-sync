/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mirth.connect.client.core.ControllerException;
import com.mirth.connect.model.Channel;
import com.mirth.connect.model.Connector;
import com.mirth.connect.model.ServerEventContext;
import com.mirth.connect.model.User;
import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.model.codetemplates.CodeTemplateContextSet;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrarySaveResult;
import com.mirth.connect.model.codetemplates.CodeTemplateProperties.CodeTemplateType;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.plugins.gitsync.model.PendingChange;
import com.mirth.connect.plugins.gitsync.model.PromotionRequest;
import com.mirth.connect.plugins.gitsync.model.PromotionResult;
import com.mirth.connect.server.controllers.CodeTemplateController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.ExtensionController;
import com.mirth.connect.server.util.SqlConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

/**
 * Checks that every code template reaches Git with its code. Uses the engine's own model classes
 * and serialiser. The engine strips the templates of a library to their IDs before it calls the
 * save hook, and saves the templates after the libraries, so each test does the same.
 */
class CodeTemplateContentTest {

    private static final ServerEventContext ALICE = new ServerEventContext(7);

    @TempDir
    Path repoPath;

    @TempDir
    Path bareRepo;

    /** What the engine holds: the code of each template, and the template IDs of each library. */
    private final Map<String, CodeTemplate> storedTemplates = new LinkedHashMap<>();
    private final Map<String, CodeTemplateLibrary> storedLibraries = new LinkedHashMap<>();

    private GitSyncPlugin plugin;
    private CodeTemplateController controller;
    private MockedStatic<ControllerFactory> factory;
    private MockedStatic<SqlConfig> database;

    @BeforeAll
    static void initialiseTheEngineSerialiser() throws Exception {
        if (ObjectXMLSerializer.getInstance().getNormalizedVersion() == null) {
            ObjectXMLSerializer.getInstance().init("4.5.2");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        factory = mockStatic(ControllerFactory.class, Mockito.RETURNS_DEEP_STUBS);
        database = mockStatic(SqlConfig.class, Mockito.RETURNS_DEEP_STUBS);
        User alice = new User();
        alice.setId(7);
        alice.setUsername("alice");
        when(ControllerFactory.getFactory().createUserController().getUser(any(), any()))
                .thenReturn(alice);
        controller = mock(CodeTemplateController.class);
        when(ControllerFactory.getFactory().createCodeTemplateController()).thenReturn(controller);
        ExtensionController extensions = mock(ExtensionController.class);
        when(ControllerFactory.getFactory().createExtensionController()).thenReturn(extensions);
        Properties settings = new Properties();
        doAnswer(call -> {
            settings.putAll(call.<Properties>getArgument(1));
            return null;
        }).when(extensions).setPluginProperties(any(), any(), anyBoolean());
        when(extensions.getPluginProperties(any(), any())).thenReturn(settings);
        engineWorks();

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

        plugin = new GitSyncPlugin();
        Properties props = plugin.getDefaultProperties();
        props.setProperty(GitSyncProperties.ENABLED, "true");
        props.setProperty(GitSyncProperties.REPO_PATH, repoPath.toString());
        props.setProperty(GitSyncProperties.NODE_ROLE, NodeRole.BOTH.name());
        props.setProperty(GitSyncProperties.REMOTE_URL, bareRepo.toUri().toString());
        props.setProperty(GitSyncProperties.COMMIT_BRANCH_PATTERN, "work/{username}");
        props.setProperty(GitSyncProperties.PUSH_RETRY_COUNT, "1");
        plugin.init(props);
        plugin.start();
        plugin.awaitClone();
    }

    @AfterEach
    void tearDown() {
        plugin.stop();
        factory.close();
        database.close();
        SyncGuard.clearSuppression();
    }

    @Nested
    @DisplayName("Save hooks and commits")
    class SaveAndCommit {

        @Test
        void aCommittedLibraryHoldsTheSameFilesAsASnapshot() throws Exception {
            stored("t2", "return 'alpha';");
            stored("t1", "return 'beta';");
            storedTemplates.get("t2").setName("Alpha");
            storedTemplates.get("t1").setName("Beta");

            libraryHook("t1", "t2");
            String commit = plugin.commitPending("alice", "Library");
            plugin.triggerFullSync();
            String snapshot = "refs/heads/gitsync/fullsync/" + java.time.LocalDate.now();

            assertTrue(inRemote(commit, "t1.xml").contains("return &apos;beta&apos;;"));
            assertTrue(inRemote(commit, "t2.xml").contains("return &apos;alpha&apos;;"));
            for (String file : List.of("library.xml", "t1.xml", "t2.xml")) {
                assertEquals(inRemote(snapshot, file), inRemote(commit, file), file);
            }
        }

        @Test
        void anEditToATemplateAloneBecomesAPendingChangeOfItsLibrary() throws Exception {
            stored("t1", "old code");
            stored("t2", "other code");
            storedLibrary("t1", "t2");

            templateHook("t1", "new code");

            List<PendingChange> pending = plugin.getPending("alice").getChanges();
            assertEquals(1, pending.size());
            assertEquals(PendingChange.Type.CODE_TEMPLATE_LIBRARY, pending.get(0).getType());
            assertEquals("lib-1", pending.get(0).getId());
            String commit = plugin.commitPending("alice", "Template");
            assertTrue(inRemote(commit, "t1.xml").contains("new code"));
            assertTrue(inRemote(commit, "t2.xml").contains("other code"));
        }

        @Test
        void theSavedCodeIsCommittedWhicheverHookRunsLast() throws Exception {
            stored("t1", "first code");

            libraryHook("t1");
            templateHook("t1", "second code");
            assertTrue(inRemote(plugin.commitPending("alice", "Template last"), "t1.xml")
                    .contains("second code"));

            templateHook("t1", "third code");
            libraryHook("t1");
            assertTrue(inRemote(plugin.commitPending("alice", "Library last"), "t1.xml")
                    .contains("third code"));
        }

        @Test
        void newTemplatesReachGitOnceTheEngineHasSavedThem() throws Exception {
            // The engine calls the library hook before it saves the new templates.
            libraryHook("t1", "t2");
            templateHook("t1", "code one");
            templateHook("t2", "code two");

            String commit = plugin.commitPending("alice", "New library");

            assertTrue(inRemote(commit, "t1.xml").contains("code one"));
            assertTrue(inRemote(commit, "t2.xml").contains("code two"));
            assertTrue(plugin.getSyncLog(50).stream().allMatch(r -> r.isSuccess()),
                    "Adding a template is not a failure");
        }

        @Test
        void aTemplateTheEngineNeverSavedStopsTheCommit() throws Exception {
            stored("t1", "code one");
            libraryHook("t1", "t2");
            assertFalse(Files.exists(pendingLibrary().resolve("t2.xml")));

            Exception e = assertThrows(IllegalStateException.class,
                    () -> plugin.commitPending("alice", "Too early"));

            assertTrue(e.getMessage().contains("t2"), e.getMessage());
            assertEquals(1, plugin.getPending("alice").size());
            assertNull(commitInRemote("refs/heads/work/alice"));
            assertFalse(plugin.getSyncLog(1).get(0).isSuccess());

            // A save whose hook the plugin missed: the commit reads the engine again.
            stored("t2", "code two");
            assertTrue(inRemote(plugin.commitPending("alice", "Now saved"), "t2.xml")
                    .contains("code two"));
        }

        @Test
        void aFailedLoadKeepsTheEarlierPendingCopyAndReportsTheFailure() throws Exception {
            stored("t1", "good code");
            libraryHook("t1");
            String before = Files.readString(pendingLibrary().resolve("t1.xml"));

            engineFails();
            libraryHook("t1");
            assertFalse(plugin.getSyncLog(1).get(0).isSuccess());
            assertEquals(before, Files.readString(pendingLibrary().resolve("t1.xml")));

            engineWorks();
            storedTemplates.put("t1", new CodeTemplate("t1"));
            libraryHook("t1");
            assertFalse(plugin.getSyncLog(1).get(0).isSuccess());
            assertEquals(before, Files.readString(pendingLibrary().resolve("t1.xml")));

            engineFails();
            int failures = plugin.getSyncLog(50).size();
            plugin.save(storedTemplates.get("t1"), ALICE);
            assertEquals(failures + 1, plugin.getSyncLog(50).size());
            assertEquals(before, Files.readString(pendingLibrary().resolve("t1.xml")));
        }

        @Test
        void aPendingCopyFromAnOlderVersionIsRefreshedBeforeTheCommit() throws Exception {
            stored("t1", "engine code");
            storedLibrary("t1");
            pendingCopyFromAnOlderVersion("t1");

            String commit = plugin.commitPending("alice", "After an upgrade");

            assertTrue(inRemote(commit, "t1.xml").contains("engine code"));
            assertTrue(plugin.getPending("alice").isEmpty());
        }

        @Test
        void anOldPendingCopyThatCannotBeRefreshedStopsTheCommit() throws Exception {
            pendingCopyFromAnOlderVersion("t1");
            assertThrows(IllegalStateException.class,
                    () -> plugin.commitPending("alice", "Library gone"));

            stored("t1", "engine code");
            storedLibrary("t1");
            engineFails();
            Exception e = assertThrows(IllegalStateException.class,
                    () -> plugin.commitPending("alice", "Engine down"));

            assertTrue(e.getMessage().contains("Library"), e.getMessage());
            assertNull(commitInRemote("refs/heads/work/alice"));
            assertEquals(1, plugin.getPending("alice").size());
            assertFalse(plugin.getSyncLog(1).get(0).isSuccess());
        }

        @Test
        void aLibrarySavedDuringTheCommitIsNotCommittedInPart() throws Exception {
            stored("t1", "code one");
            libraryHook("t1");
            User alice = new User();
            alice.setUsername("alice");
            // The commit looks up its author after it has checked the pending copies.
            when(ControllerFactory.getFactory().createUserController().getUser(any(), any()))
                    .thenAnswer(call -> {
                        if (call.getArgument(0) == null) {
                            pendingTemplateIsMissing();
                        }
                        return alice;
                    });

            assertThrows(IllegalStateException.class,
                    () -> plugin.commitPending("alice", "During a save"));
            assertNull(commitInRemote("refs/heads/work/alice"));
            assertEquals(1, plugin.getPending("alice").size());

            when(ControllerFactory.getFactory().createUserController().getUser(any(), any()))
                    .thenReturn(alice);
            templateHook("t2", "code two");
            assertTrue(inRemote(plugin.commitPending("alice", "After it"), "t2.xml")
                    .contains("code two"));
        }

        private void pendingTemplateIsMissing() throws Exception {
            storedLibrary("t1", "t2");
            new PendingChangeTracker(repoPath).recordModify("alice",
                    new PendingChange(PendingChange.Type.CODE_TEMPLATE_LIBRARY, "lib-1", "Library",
                            PendingChange.Action.MODIFY, 2),
                    dir -> writeAsAnOlderVersion(dir, "t1", "t2"));
        }

        @Test
        void aSnapshotStopsAtATemplateWithoutCode() throws Exception {
            storedTemplates.put("t1", new CodeTemplate("t1"));
            storedLibrary("t1");

            Exception e = assertThrows(java.io.IOException.class, plugin::triggerFullSync);

            assertTrue(e.getMessage().contains("t1"), e.getMessage());
            assertNull(commitInRemote("refs/heads/gitsync/fullsync/" + java.time.LocalDate.now()));
        }

        @Test
        void hooksIgnoreTemplatesDuringAnImportAndOutsideALibrary() throws Exception {
            stored("t1", "code");
            storedLibrary("t1");
            SyncGuard.runSuppressed(() -> plugin.save(storedTemplates.get("t1"), ALICE));
            stored("loose", "code");
            plugin.save(storedTemplates.get("loose"), ALICE);

            assertTrue(plugin.getPending("alice").isEmpty());
        }

        @Test
        void aChannelReachesTheHookWhole() throws Exception {
            Channel channel = new Channel();
            channel.setId("ch-1");
            channel.setName("Channel");
            channel.setRevision(1);
            channel.setSourceConnector(new Connector());
            channel.setPreprocessingScript("return message + 'x';");

            plugin.save(channel, ALICE);

            assertTrue(Files.readString(
                    repoPath.resolve(".gitsync-pending/alice/channels/ch-1/channel.xml"))
                    .contains("return message + &apos;x&apos;;"));
        }
    }

    @Nested
    @DisplayName("Promotion of files that hold only a template ID")
    class Promotion {

        @Test
        void theEngineCannotUseATemplateThatHoldsOnlyAnId() {
            CodeTemplate shell = new CodeTemplate("t1");
            assertNull(shell.getCode());
            assertThrows(NullPointerException.class, shell::isAddToScripts);
        }

        @Test
        @SuppressWarnings({"unchecked", "rawtypes"})
        void theyAreSkippedWithAWarningAndTheTargetKeepsItsCode() throws Exception {
            damagedLibraryInGit();
            // The target has t1 and t2, but not t3.
            stored("t1", "target code");
            stored("t2", "target code");
            storedLibrary("t1", "t2");

            PromotionResult result = plugin.promote(request(false));

            assertTrue(result.isSuccess(), String.valueOf(result.getErrors()));
            assertEquals(2, result.getWarnings().size(), String.valueOf(result.getWarnings()));
            assertTrue(result.getWarnings().stream().anyMatch(w -> w.contains("t1")));
            assertTrue(result.getWarnings().stream().anyMatch(w -> w.contains("t3")));
            ArgumentCaptor<List> libraries = ArgumentCaptor.forClass(List.class);
            ArgumentCaptor<List> templates = ArgumentCaptor.forClass(List.class);
            ArgumentCaptor<Set> removed = ArgumentCaptor.forClass(Set.class);
            verify(controller).updateLibrariesAndTemplates(libraries.capture(), any(),
                    templates.capture(), removed.capture(), any(), anyBoolean());
            assertEquals(List.of("t2"), ids(templates.getValue()));
            assertEquals(Set.of(), removed.getValue());
            CodeTemplateLibrary library = (CodeTemplateLibrary) libraries.getValue().get(0);
            assertEquals(Set.of("t1", "t2"), Set.copyOf(ids(library.getCodeTemplates())),
                    "The library must not list a template that the target does not have");
        }

        @Test
        void aPreviewShowsTheSameWarnings() throws Exception {
            damagedLibraryInGit();

            PromotionResult result = plugin.promote(request(true));

            assertEquals(2, result.getWarnings().size(), String.valueOf(result.getWarnings()));
            verify(controller, never()).updateLibrariesAndTemplates(
                    any(), any(), any(), any(), any(), anyBoolean());
        }

        private PromotionRequest request(boolean dryRun) {
            PromotionRequest request = new PromotionRequest();
            request.setDeploy(false);
            request.setDryRun(dryRun);
            return request;
        }

        private List<String> ids(List<CodeTemplate> templates) {
            return templates.stream().map(CodeTemplate::getId).toList();
        }

        /** Puts a library on main as an older version committed it, with only t2 in full. */
        private void damagedLibraryInGit() throws Exception {
            Path work = Files.createTempDirectory("damaged-");
            try (Git git = Git.cloneRepository().setURI(bareRepo.toUri().toString())
                    .setDirectory(work.toFile()).call()) {
                writeAsAnOlderVersion(work, "t1", "t2", "t3");
                Files.writeString(work.resolve("code-templates/lib-1/t2.xml"),
                        ObjectXMLSerializer.getInstance().serialize(template("t2", "git code")));
                git.add().addFilepattern(".").call();
                git.commit().setMessage("damaged").setAuthor("seed", "seed@example.com").call();
                git.push().call();
            } finally {
                FileUtils.deleteRecursivelyQuietly(work);
            }
        }
    }

    // -------------------------------------------------------------------
    // The engine
    // -------------------------------------------------------------------

    private void engineWorks() throws Exception {
        Mockito.reset(controller);
        when(controller.updateLibrariesAndTemplates(
                any(), any(), any(), any(), any(), anyBoolean())).thenAnswer(call -> {
                    CodeTemplateLibrarySaveResult saved = new CodeTemplateLibrarySaveResult();
                    saved.setLibrariesSuccess(true);
                    return saved;
                });
        when(controller.getCodeTemplates(any())).thenAnswer(call ->
                new ArrayList<>(storedTemplates.values().stream().map(CodeTemplate::new).toList()));
        when(controller.getCodeTemplateById(anyString())).thenAnswer(call ->
                storedTemplates.get(call.<String>getArgument(0)));
        when(controller.getLibraryById(anyString())).thenAnswer(call -> {
            CodeTemplateLibrary library = storedLibraries.get(call.<String>getArgument(0));
            return library == null ? null : new CodeTemplateLibrary(library);
        });
        when(controller.getLibraries(any(), anyBoolean())).thenAnswer(call -> {
            List<CodeTemplateLibrary> libraries = new ArrayList<>();
            for (CodeTemplateLibrary stored : storedLibraries.values()) {
                CodeTemplateLibrary library = new CodeTemplateLibrary(stored);
                // Like the engine, leave out templates that it does not hold.
                library.setCodeTemplates(new ArrayList<>(library.getCodeTemplates().stream()
                        .map(t -> storedTemplates.get(t.getId()))
                        .filter(java.util.Objects::nonNull)
                        .map(CodeTemplate::new).toList()));
                library.sortCodeTemplates();
                if (!call.<Boolean>getArgument(1)) {
                    library.replaceCodeTemplatesWithIds();
                }
                libraries.add(library);
            }
            return libraries;
        });
    }

    private void engineFails() throws Exception {
        Mockito.reset(controller);
        when(controller.getCodeTemplates(any())).thenThrow(new ControllerException("database"));
        when(controller.getLibraryById(any())).thenThrow(new ControllerException("database"));
        when(controller.getLibraries(any(), anyBoolean()))
                .thenThrow(new ControllerException("database"));
    }

    private static CodeTemplate template(String id, String code) {
        CodeTemplate template = new CodeTemplate(id, CodeTemplateType.FUNCTION,
                CodeTemplateContextSet.getConnectorContextSet(), code);
        template.setId(id);
        template.setRevision(1);
        return template;
    }

    private void stored(String id, String code) {
        storedTemplates.put(id, template(id, code));
    }

    private CodeTemplateLibrary storedLibrary(String... templateIds) {
        CodeTemplateLibrary library = library(templateIds);
        library.replaceCodeTemplatesWithIds();
        storedLibraries.put("lib-1", library);
        return library;
    }

    private static CodeTemplateLibrary library(String... templateIds) {
        CodeTemplateLibrary library = new CodeTemplateLibrary();
        library.setId("lib-1");
        library.setName("Library");
        library.setRevision(1);
        for (String id : templateIds) {
            library.getCodeTemplates().add(template(id, "from the console"));
        }
        return library;
    }

    /** Saves a library as the engine does: strips it, stores it, then calls the hook. */
    private void libraryHook(String... templateIds) {
        plugin.save(new CodeTemplateLibrary(storedLibrary(templateIds)), ALICE);
    }

    private void templateHook(String id, String code) {
        stored(id, code);
        plugin.save(storedTemplates.get(id), ALICE);
    }

    private Path pendingLibrary() {
        return repoPath.resolve(".gitsync-pending/alice/code-templates/lib-1");
    }

    private void pendingCopyFromAnOlderVersion(String... templateIds) throws Exception {
        new PendingChangeTracker(repoPath).recordModify("alice",
                new PendingChange(PendingChange.Type.CODE_TEMPLATE_LIBRARY, "lib-1", "Library",
                        PendingChange.Action.MODIFY, 1),
                dir -> writeAsAnOlderVersion(dir, templateIds));
    }

    private static void writeAsAnOlderVersion(Path root, String... templateIds)
            throws java.io.IOException {
        CodeTemplateLibrary library = library(templateIds);
        library.replaceCodeTemplatesWithIds();
        Path dir = Files.createDirectories(root.resolve("code-templates/lib-1"));
        ObjectXMLSerializer serializer = ObjectXMLSerializer.getInstance();
        Files.writeString(dir.resolve("library.xml"), serializer.serialize(library));
        for (CodeTemplate template : library.getCodeTemplates()) {
            Files.writeString(dir.resolve(template.getId() + ".xml"),
                    serializer.serialize(template));
        }
    }

    private String commitInRemote(String revision) throws Exception {
        try (Git bare = Git.open(bareRepo.toFile())) {
            var id = bare.getRepository().resolve(revision);
            return id == null ? null : id.getName();
        }
    }

    /** Returns the text of a file of the library in a remote commit. */
    private String inRemote(String revision, String file) throws Exception {
        try (Git bare = Git.open(bareRepo.toFile())) {
            var id = bare.getRepository().resolve(revision + ":code-templates/lib-1/" + file);
            assertNotNull(id, file + " is not in Git");
            return new String(bare.getRepository().open(id).getBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
    }
}
