/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.mirth.commons.encryption.Encryptor;
import com.mirth.connect.client.core.Operation;
import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.client.core.api.servlets.ExtensionServletInterface;
import com.mirth.connect.model.ExtensionPermission;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.model.User;
import com.mirth.connect.plugins.gitsync.model.PromotionRequest;
import com.mirth.connect.server.api.providers.MirthResourceInvocationHandlerProvider;
import com.mirth.connect.server.api.servlets.ExtensionServlet;
import com.mirth.connect.server.controllers.AuthorizationController;
import com.mirth.connect.server.controllers.ChannelAuthorizer;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.server.controllers.EventController;
import com.mirth.connect.server.controllers.ExtensionController;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

/**
 * Saves settings and secrets the way that a client does. The calls go through the engine's own
 * servlet, its invocation handler and its audit code, over a settings table held in memory.
 */
@DisplayName("Saving settings and secrets")
class SettingsSaveTest {

    private static final String TOKEN = "dummy-token";

    @TempDir
    Path root;

    private final Map<String, String> table = new ConcurrentSkipListMap<>();
    private final List<ServerEvent> events = new ArrayList<>();
    private final List<AutoCloseable> mocks = new ArrayList<>();
    private final Set<String> denied = new HashSet<>();
    private ExtensionController extensions;
    private ConfigurationController configuration;
    private Encryptor encryptor;
    private HttpServletRequest request;
    private GitSyncPlugin plugin;

    @BeforeEach
    void setUp() throws Exception {
        ControllerFactory factory = mock(ControllerFactory.class, Mockito.RETURNS_DEEP_STUBS);
        current = this;
        extensions = EXTENSIONS;
        workingTable();

        encryptor = mock(Encryptor.class);
        when(encryptor.encrypt(anyString()))
                .thenAnswer(call -> new StringBuilder(call.<String>getArgument(0)).reverse() + "~");
        when(encryptor.decrypt(anyString())).thenAnswer(call -> {
            String cipher = call.getArgument(0);
            if (!cipher.endsWith("~")) {
                throw new IllegalArgumentException("wrong key");
            }
            return new StringBuilder(cipher.substring(0, cipher.length() - 1)).reverse()
                    .toString();
        });
        configuration = mock(ConfigurationController.class);
        when(configuration.getEncryptor()).thenReturn(encryptor);
        when(configuration.getServerId()).thenReturn("server");
        EventController eventController = mock(EventController.class);
        doAnswer(call -> events.add(call.getArgument(0))).when(eventController).dispatchEvent(any());
        User bob = new User();
        bob.setId(5);
        bob.setUsername("bob");
        when(factory.createUserController().getUser(any(), any())).thenReturn(bob);
        when(factory.createExtensionController()).thenReturn(extensions);
        when(factory.createConfigurationController()).thenReturn(configuration);
        when(factory.createEventController()).thenReturn(eventController);
        AuthorizationController authorization = new Rbac(factory);
        when(factory.createAuthorizationController()).thenReturn(authorization);

        MockedStatic<ControllerFactory> factoryStatic = mockStatic(ControllerFactory.class);
        mocks.add(factoryStatic);
        factoryStatic.when(ControllerFactory::getFactory).thenReturn(factory);
        MockedStatic<ConfigurationController> configurationStatic =
                mockStatic(ConfigurationController.class);
        mocks.add(configurationStatic);
        configurationStatic.when(ConfigurationController::getInstance).thenReturn(configuration);
        MockedStatic<ExtensionController> extensionStatic = mockStatic(ExtensionController.class);
        mocks.add(extensionStatic);
        extensionStatic.when(ExtensionController::getInstance).thenReturn(extensions);

        request = mock(HttpServletRequest.class);
        HttpSession session = mock(HttpSession.class);
        when(request.getSession()).thenReturn(session);
        when(session.getAttribute("user")).thenReturn("5");
        when(session.getAttribute("authorized")).thenReturn(true);
        plugin = new GitSyncPlugin();
    }

    @AfterEach
    void tearDown() throws Exception {
        plugin.stop();
        for (int i = mocks.size() - 1; i >= 0; i--) {
            mocks.get(i).close();
        }
    }

    /** The engine's servlet keeps the controller of the first test for good, so share one. */
    private static final ExtensionController EXTENSIONS =
            mock(ExtensionController.class, call -> {
                // The engine's shorter forms call the full ones.
                return Modifier.isAbstract(call.getMethod().getModifiers())
                        ? null : call.callRealMethod();
            });

    private static SettingsSaveTest current;

    private static void workingTable() throws Exception {
        doAnswer(call -> {
            if (!call.<Boolean>getArgument(2)) {
                current.table.clear();
            }
            call.<Properties>getArgument(1)
                    .forEach((k, v) -> current.table.put((String) k, (String) v));
            return null;
        }).when(EXTENSIONS).setPluginProperties(anyString(), any(), anyBoolean());
        doAnswer(call -> {
            Properties stored = new Properties();
            stored.putAll(current.table);
            return stored;
        }).when(EXTENSIONS).getPluginProperties(anyString(), any());
        doAnswer(call -> {
            current.plugin.update(call.getArgument(1));
            return null;
        }).when(EXTENSIONS).updatePluginProperties(anyString(), any());
    }

    /** Audits each call as the engine does, then refuses the operations that a test denies. */
    private final class Rbac extends AuthorizationController {
        Rbac(ControllerFactory factory) {
            super(factory);
        }

        @Override
        public boolean isUserAuthorized(Integer userId, Operation operation,
                Map<String, Object> parameters, String address, boolean audit) {
            boolean allowed =
                    !denied.contains(operation.getName().replaceFirst(".*#", ""));
            if (audit) {
                auditAuthorizationRequest(userId, operation, parameters,
                        allowed ? ServerEvent.Outcome.SUCCESS : ServerEvent.Outcome.FAILURE,
                        address);
            }
            return allowed;
        }

        @Override
        public void addExtensionPermission(ExtensionPermission permission) {}

        @Override
        public boolean doesUserHaveChannelRestrictions(Integer userId, Operation operation) {
            return false;
        }

        @Override
        public ChannelAuthorizer getChannelAuthorizer(Integer userId, Operation operation) {
            return null;
        }

        @Override
        public void usernameChanged(String oldName, String newName) {}
    }

    /** Starts the plugin with the given values in the table, as the engine does. */
    private void start(String... values) throws Exception {
        for (int i = 0; i < values.length; i += 2) {
            table.put(values[i], values[i + 1]);
        }
        table.putIfAbsent(GitSyncProperties.REPO_PATH, root.resolve("clone").toString());
        Properties settings = plugin.getDefaultProperties();
        settings.putAll(table);
        extensions.setPluginProperties("Git Sync", settings, false);
        plugin.init(settings);
        plugin.start();
        plugin.awaitClone();
    }

    /** Sends a call through the engine's handler, which authorises and audits it. */
    private Object call(Object servlet, Class<?> api, String name, Object... args)
            throws Throwable {
        Method method = Arrays.stream(api.getMethods())
                .filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
        try {
            return new MirthResourceInvocationHandlerProvider().create(null)
                    .invoke(servlet, method, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private Object gitSync(String name, Object... args) throws Throwable {
        return call(new GitSyncServlet(request, null), GitSyncServletInterface.class, name, args);
    }

    private void save(boolean merge, String... values) throws Throwable {
        Properties settings = new Properties();
        for (int i = 0; i < values.length; i += 2) {
            settings.setProperty(values[i], values[i + 1]);
        }
        call(new ExtensionServlet(request, null), ExtensionServletInterface.class,
                "setPluginProperties", "Git Sync", settings, merge);
    }

    private String logged() {
        StringBuilder text = new StringBuilder();
        for (ServerEvent event : events) {
            text.append(event.getName()).append(event.getAttributes()).append('\n');
        }
        return text.toString();
    }

    private static final String[] HIDDEN = {
        GitSyncProperties.API_KEY, "{enc}yek~",
        GitSyncProperties.CREDENTIAL_PASSWORD, "{enc}dlo~",
        GitSyncProperties.DRIFT_BRANCH_PATTERN, "drift/{date}",
        GitSyncProperties.LAST_PROMOTED_COMMIT, "a".repeat(40),
        GitSyncProperties.UNFINISHED_IMPORTS, "CHANNEL:c1::r",
        GitSyncProperties.REMOTE_NAME, "upstream",
        GitSyncProperties.PUSH_RETRY_COUNT, "7",
        GitSyncProperties.PUSH_RETRY_DELAY_MS, "9",
        GitSyncProperties.REMOTE_TIMEOUT_SECONDS, "11",
        "someFutureSetting", "kept"
    };

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSaveKeepsEverySettingThatItLeavesOut(boolean merge) throws Throwable {
        start(HIDDEN);
        save(merge, GitSyncProperties.ENVIRONMENT_NAME, "uat");

        assertEquals("uat", table.get(GitSyncProperties.ENVIRONMENT_NAME));
        for (int i = 0; i < HIDDEN.length; i += 2) {
            assertEquals(HIDDEN[i + 1], table.get(HIDDEN[i]), HIDDEN[i]);
        }
        assertEquals("key", plugin.getApiKey());
        assertEquals("uat", plugin.getStatus().getEnvironmentName());
    }

    @ParameterizedTest
    @CsvSource(value = {"held, held", "none, ''"}, nullValues = "none")
    void aSaveNeverStoresTheImportStateOfAClient(String held, String expected) throws Throwable {
        if (held == null) {
            start();
        } else {
            start(GitSyncProperties.UNFINISHED_IMPORTS, held);
        }
        save(true, GitSyncProperties.UNFINISHED_IMPORTS, "old copy");
        assertEquals(expected, table.get(GitSyncProperties.UNFINISHED_IMPORTS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEmptyValueClearsTheSetting(boolean merge) throws Throwable {
        start(HIDDEN);
        save(merge, GitSyncProperties.API_KEY, "", GitSyncProperties.DRIFT_BRANCH_PATTERN, "",
                GitSyncProperties.CREDENTIAL_PASSWORD, "");

        assertEquals("", table.get(GitSyncProperties.API_KEY));
        assertEquals("", table.get(GitSyncProperties.DRIFT_BRANCH_PATTERN));
        assertEquals("", table.get(GitSyncProperties.CREDENTIAL_PASSWORD));
        assertFalse(plugin.isApiKeyConfigured());
        assertEquals("7", table.get(GitSyncProperties.PUSH_RETRY_COUNT));
    }

    @Test
    void aSaveDoesNotTakeAnOldValueFromALaggingReplica() throws Throwable {
        start(HIDDEN);
        gitSync("setApiKey", "new");
        Properties old = new Properties();
        old.setProperty(GitSyncProperties.API_KEY, "{enc}yek~");
        doAnswer(call -> call.getArgument(1) == null ? old : storedNow())
                .when(EXTENSIONS).getPluginProperties(anyString(), any());
        save(true, GitSyncProperties.ENVIRONMENT_NAME, "uat");
        assertEquals("new", plugin.getApiKey());
        assertEquals("{enc}wen~", table.get(GitSyncProperties.API_KEY));
    }

    @Test
    void reportsASecretThatTheEngineSilentlyFailedToStore() throws Throwable {
        start(HIDDEN);
        // The engine logs a failed write and returns as if it had worked.
        doAnswer(call -> null).when(EXTENSIONS)
                .setPluginProperties(anyString(), any(), anyBoolean());
        MirthApiException failure = assertThrows(MirthApiException.class,
                () -> gitSync("setCredential", TOKEN));
        assertTrue(String.valueOf(failure.getResponse().getEntity())
                .contains("could not be stored"));
        assertEquals("key", plugin.getApiKey());
    }

    private Properties storedNow() {
        Properties stored = new Properties();
        stored.putAll(table);
        return stored;
    }

    @ParameterizedTest
    @CsvSource({"setCredential,clearCredential,credentialPassword",
        "setApiKey,clearApiKey,apiKey"})
    void aSecretGoesToItsOwnOperationAndNeverToTheEventLog(String set, String clear, String key)
            throws Throwable {
        start();
        gitSync(set, TOKEN + "\n");

        assertEquals(TOKEN, CredentialStore.decrypt(table.get(key)));
        assertTrue(CredentialStore.isEncrypted(table.get(key)));
        assertEquals(1, events.size(), "The engine must still record that the call was made");
        assertFalse(logged().contains(TOKEN), logged());

        gitSync(set, "{enc}looks encrypted");
        assertEquals("{enc}looks encrypted", CredentialStore.decrypt(table.get(key)));

        assertThrows(MirthApiException.class, () -> gitSync(set, " "));
        assertEquals("{enc}looks encrypted", CredentialStore.decrypt(table.get(key)));
        gitSync(clear);
        assertEquals("", table.get(key));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSecretSentInClearWithTheSettingsIsReplacedAtOnce(boolean merge) throws Throwable {
        start();
        save(merge, GitSyncProperties.API_KEY, TOKEN, GitSyncProperties.CREDENTIAL_PASSWORD,
                TOKEN);

        assertFalse(table.containsValue(TOKEN), table.toString());
        assertEquals(TOKEN, plugin.getApiKey());
        // The documents tell administrators to change a secret that was sent like this.
        assertTrue(logged().contains(TOKEN));
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "throws", "empty"})
    void nothingIsStoredInClearIfEncryptionFails(String fault) throws Throwable {
        start(HIDDEN);
        breakEncryption(fault);

        for (boolean merge : new boolean[] {true, false}) {
            MirthApiException refusal = assertThrows(MirthApiException.class,
                    () -> save(merge, GitSyncProperties.API_KEY, TOKEN,
                            GitSyncProperties.ENVIRONMENT_NAME, "uat"));
            assertTrue(String.valueOf(refusal.getResponse().getEntity()).contains("not saved"));
            assertFalse(table.containsValue(TOKEN), table.toString());
            assertEquals("{enc}yek~", table.get(GitSyncProperties.API_KEY));
            assertEquals("dev", table.get(GitSyncProperties.ENVIRONMENT_NAME));
            assertEquals("dev", plugin.getStatus().getEnvironmentName());
        }
        assertThrows(MirthApiException.class, () -> gitSync("setCredential", TOKEN));
        assertEquals("{enc}dlo~", table.get(GitSyncProperties.CREDENTIAL_PASSWORD));
    }

    private void breakEncryption(String fault) throws Exception {
        switch (fault) {
            case "none" -> when(configuration.getEncryptor()).thenReturn(null);
            case "throws" -> Mockito.doThrow(new RuntimeException("no")).when(encryptor)
                    .encrypt(anyString());
            default -> Mockito.doReturn("").when(encryptor).encrypt(anyString());
        }
    }

    @Test
    void refusesANewValueThatLooksEncryptedButIsNot() throws Throwable {
        start(HIDDEN);
        assertThrows(MirthApiException.class,
                () -> save(true, GitSyncProperties.API_KEY, "{enc}really clear"));
        assertEquals("{enc}yek~", table.get(GitSyncProperties.API_KEY));
    }

    @Test
    void refusesARoleThatDoesNotExist() throws Throwable {
        start(HIDDEN);
        assertThrows(MirthApiException.class,
                () -> save(true, GitSyncProperties.NODE_ROLE, "RECIEVER"));
        assertEquals("BOTH", table.get(GitSyncProperties.NODE_ROLE));
        save(true, GitSyncProperties.NODE_ROLE, "receiver");
        assertEquals(NodeRole.RECEIVER, plugin.getNodeRole());
    }

    @Test
    void aLogRequestWithANegativeLimitGetsNothing() throws Throwable {
        start();
        assertEquals(List.of(), gitSync("getSyncLog", -1));
    }

    @Test
    void reportsThatTheDatabaseRefusedTheSettings() throws Throwable {
        start();
        doAnswer(call -> {
            throw new IllegalStateException("database down");
        }).when(extensions).setPluginProperties(anyString(), any(), anyBoolean());
        Properties settings = new Properties();
        settings.setProperty(GitSyncProperties.ENVIRONMENT_NAME, "uat");
        assertThrows(IllegalStateException.class, () -> plugin.update(settings));
        assertEquals("dev", plugin.getStatus().getEnvironmentName());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSaveThatCannotBeReadBackLeavesTheEarlierSettings(boolean merge) throws Throwable {
        start(HIDDEN);
        Properties old = storedNow();
        // A replica that lags for longer than the plugin waits.
        doAnswer(call -> old).when(EXTENSIONS).getPluginProperties(anyString(), any());
        assertThrows(MirthApiException.class,
                () -> save(merge, GitSyncProperties.ENVIRONMENT_NAME, "uat",
                        GitSyncProperties.CREDENTIAL_PASSWORD, "new", "newSetting", "x"));
        for (String key : old.stringPropertyNames()) {
            assertEquals(old.getProperty(key), table.get(key), key);
        }
        assertEquals("", table.get("newSetting"));
        assertEquals("dev", plugin.getStatus().getEnvironmentName());

        assertThrows(MirthApiException.class, () -> gitSync("setApiKey", "new"));
        assertEquals("{enc}yek~", table.get(GitSyncProperties.API_KEY));
        assertEquals("key", plugin.getApiKey());
    }

    @Test
    void anUnexpectedFaultWhileProtectingASecretNeverStopsThePlugin() throws Throwable {
        start(HIDDEN);
        try (MockedStatic<CredentialStore> broken =
                mockStatic(CredentialStore.class, Mockito.CALLS_REAL_METHODS)) {
            broken.when(() -> CredentialStore.encrypt(any()))
                    .thenThrow(new NullPointerException("fault"));
            assertThrows(MirthApiException.class, () -> save(true, GitSyncProperties.API_KEY,
                    TOKEN, GitSyncProperties.ENVIRONMENT_NAME, "uat"));
            assertEquals("{enc}yek~", table.get(GitSyncProperties.API_KEY));
            assertEquals("dev", table.get(GitSyncProperties.ENVIRONMENT_NAME));

            table.put(GitSyncProperties.API_KEY, TOKEN);
            plugin.init(storedNow());
            assertFalse(table.containsValue(TOKEN), table.toString());
            assertTrue(plugin.isApiKeyConfigured());
        }
    }

    @Test
    void twoSavesAtOnceKeepBothChanges() throws Throwable {
        start(HIDDEN);
        ControllerFactory factory = ControllerFactory.getFactory();
        Properties second = new Properties();
        second.setProperty(GitSyncProperties.DRIFT_BRANCH_PATTERN, "second");
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        Thread other = new Thread(() -> {
            // A static mock covers one thread only.
            try (var factoryStatic = mockStatic(ControllerFactory.class);
                    var configurationStatic = mockStatic(ConfigurationController.class)) {
                factoryStatic.when(ControllerFactory::getFactory).thenReturn(factory);
                configurationStatic.when(ConfigurationController::getInstance)
                        .thenReturn(configuration);
                EXTENSIONS.setPluginProperties("Git Sync", second, true);
                plugin.update(second);
            } catch (Throwable e) {
                failures.add(e);
            }
        });
        Properties first = new Properties();
        first.setProperty(GitSyncProperties.ENVIRONMENT_NAME, "first");
        doAnswer(call -> {
            Properties written = call.getArgument(1);
            if (written.size() > 1 && other.getState() == Thread.State.NEW) {
                // The plugin now stores the first save, so start the second one.
                other.start();
                other.join(500);
            }
            written.forEach((k, v) -> table.put((String) k, (String) v));
            return null;
        }).when(EXTENSIONS).setPluginProperties(anyString(), any(), anyBoolean());
        plugin.update(first);
        other.join();

        assertEquals(List.of(), failures);
        assertEquals("first", table.get(GitSyncProperties.ENVIRONMENT_NAME));
        assertEquals("second", table.get(GitSyncProperties.DRIFT_BRANCH_PATTERN));
        assertEquals("first", plugin.getStatus().getEnvironmentName());
        // The next save writes everything that the plugin holds.
        plugin.update(new Properties());
        assertEquals("second", table.get(GitSyncProperties.DRIFT_BRANCH_PATTERN));
        assertEquals("{enc}yek~", table.get(GitSyncProperties.API_KEY));
    }

    @Test
    void anUpgradeEncryptsWhatAnEarlierVersionLeftInClear() throws Exception {
        start(GitSyncProperties.API_KEY, TOKEN, GitSyncProperties.CREDENTIAL_PASSWORD, "secret");
        assertEquals(TOKEN, CredentialStore.decrypt(table.get(GitSyncProperties.API_KEY)));
        assertTrue(CredentialStore.isEncrypted(table.get(GitSyncProperties.API_KEY)));
        assertTrue(CredentialStore.isEncrypted(table.get(GitSyncProperties.CREDENTIAL_PASSWORD)));
        assertEquals("dev", table.get(GitSyncProperties.ENVIRONMENT_NAME));
    }

    @Test
    void anUpgradeRemovesAClearSecretThatItCannotEncryptAndKeepsTheCheckOn() throws Exception {
        when(configuration.getEncryptor()).thenReturn(null);
        start(GitSyncProperties.API_KEY, TOKEN);
        assertFalse(table.containsValue(TOKEN), table.toString());
        assertTrue(plugin.isApiKeyConfigured(), "The promotion check must not turn itself off");
        assertNull(plugin.getApiKey());
    }

    @ParameterizedTest
    @CsvSource({
        // URL, stored user, stored password, expected URL, user, password, type
        "https://alice:dummy-token@h.invalid/r.git,,,https://h.invalid/r.git,alice,dummy-token,"
                + "HTTPS_TOKEN",
        "https://dummy-token@h.invalid/r.git,,,https://h.invalid/r.git,git,dummy-token,HTTPS_TOKEN",
        "https://dummy-token:x-oauth-basic@h.invalid/r.git,,,https://h.invalid/r.git,git,"
                + "dummy-token,HTTPS_TOKEN",
        "https://org@h.invalid/r.git,bob,kept,https://h.invalid/r.git,bob,kept,HTTPS_BASIC",
        "ssh://git:dummy-token@h.invalid/r.git,,,ssh://git@h.invalid/r.git,,,NONE",
        "git@h.invalid:org/r.git,,,git@h.invalid:org/r.git,,,NONE",
        "git:dummy-token@h.invalid:org/r.git,,,git@h.invalid:org/r.git,,,NONE",
        "HTTPS://alice:dummy-token@h.invalid/r.git,,,HTTPS://h.invalid/r.git,alice,dummy-token,"
                + "HTTPS_TOKEN",
        "Https://dummy-token@h.invalid/r.git,,,Https://h.invalid/r.git,git,dummy-token,"
                + "HTTPS_TOKEN",
        "https://a%2Bb+c:dummy%2Dtoken@h.invalid/r.git,,,https://h.invalid/r.git,a+b+c,"
                + "dummy-token,HTTPS_TOKEN",
        "https://alice:100%dummy-token@h.invalid/r.git,,,https://h.invalid/r.git,alice,"
                + "100%dummy-token,HTTPS_TOKEN",
        // A password with a slash in it, and valid URLs that look a little like one.
        "https://alice:dummy-token/x@h.invalid/r.git,,,https://h.invalid/r.git,alice,"
                + "dummy-token/x,HTTPS_TOKEN",
        "ssh://git:pa/dummy-token@h.invalid/r.git,,,ssh://git@h.invalid/r.git,,,NONE",
        "https://h.invalid:8443/a@b.git,,,https://h.invalid:8443/a@b.git,,,NONE",
        "https://h.invalid/a:b/c@d.git,,,https://h.invalid/a:b/c@d.git,,,NONE",
        "https://h.invalid/r.git?a=b:c/d@e,,,https://h.invalid/r.git?a=b:c/d@e,,,NONE",
        "https://[2001:db8::1]:8443/a@b.git,,,https://[2001:db8::1]:8443/a@b.git,,,NONE",
        "file:///srv/a:b/c@d.git,,,file:///srv/a:b/c@d.git,,,NONE",
        // Git cannot sign in with these, so there is no credential to keep.
        "https://@h.invalid/r.git,,,https://h.invalid/r.git,,,NONE",
        "https://:@h.invalid/r.git,,,https://h.invalid/r.git,,,NONE",
        "https://:dummy-token@h.invalid/r.git,,,https://h.invalid/r.git,,,NONE",
        "SSH://git:dummy-token@h.invalid/r.git,,,SSH://git@h.invalid/r.git,,,NONE",
        "ssh://:dummy-token@h.invalid/r.git,,,ssh://h.invalid/r.git,,,NONE",
        "git+ssh://git:dummy-token@h.invalid/r.git,,,git+ssh://git@h.invalid/r.git,,,NONE",
        "ssh+git://git:dummy-token@h.invalid/r.git,,,ssh+git://git@h.invalid/r.git,,,NONE",
        "sftp://git:dummy-token@h.invalid/r.git,,,sftp://git@h.invalid/r.git,,,NONE",
        "ftp://git:dummy-token@h.invalid/r.git,,,ftp://git@h.invalid/r.git,,,NONE",
        "sftp://git@h.invalid/r.git,,,sftp://git@h.invalid/r.git,,,NONE",
        "https://h.invalid/a@b.git,,,https://h.invalid/a@b.git,,,NONE"})
    void aSecretInTheRemoteUrlBecomesTheCredential(String url, String user, String password,
            String cleanUrl, String newUser, String newPassword, String type) throws Throwable {
        String[] settings = {
            GitSyncProperties.REMOTE_URL, url,
            GitSyncProperties.CREDENTIAL_TYPE, user == null ? "NONE" : "HTTPS_BASIC",
            GitSyncProperties.CREDENTIAL_USERNAME, user == null ? "" : user,
            GitSyncProperties.CREDENTIAL_PASSWORD, password == null ? "" : password};
        start(settings);
        for (int pass = 0; pass < 2; pass++) {
            assertEquals(cleanUrl, table.get(GitSyncProperties.REMOTE_URL));
            assertEquals(newUser == null ? "" : newUser,
                    table.get(GitSyncProperties.CREDENTIAL_USERNAME));
            assertEquals(newPassword == null ? "" : newPassword, CredentialStore.decrypt(
                    table.get(GitSyncProperties.CREDENTIAL_PASSWORD)));
            assertEquals(type, table.get(GitSyncProperties.CREDENTIAL_TYPE));
            assertFalse(table.containsValue(TOKEN));
            save(true, settings);
        }
    }

    @Test
    void anUnreadableCredentialStopsEveryCallToTheRemote() throws Throwable {
        Path bare = root.resolve("bare");
        try (Git git = Git.init().setDirectory(root.resolve("seed").toFile())
                .setInitialBranch("main").call()) {
            git.commit().setAllowEmpty(true).setMessage("seed").setSign(false).call();
            Git.cloneRepository().setBare(true).setDirectory(bare.toFile())
                    .setURI(root.resolve("seed").toUri().toString()).call().close();
        }
        String[] settings = {
            GitSyncProperties.ENABLED, "true",
            GitSyncProperties.REMOTE_URL, bare.toUri().toString(),
            GitSyncProperties.CREDENTIAL_TYPE, "HTTPS_TOKEN",
            GitSyncProperties.CREDENTIAL_USERNAME, "svc",
            GitSyncProperties.CREDENTIAL_PASSWORD, "{enc}from another server"};
        start(settings);
        assertFalse(plugin.getStatus().isRepoInitialised(), "It must not even clone");
        assertTrue(plugin.getStatus().getLastError().contains("cannot read the stored Git"));
        assertFalse(Files.exists(root.resolve("clone/.git")));

        gitSync("setCredential", TOKEN);
        save(true, GitSyncProperties.ENVIRONMENT_NAME, "uat");
        assertTrue(plugin.getStatus().isRepoInitialised());
        plugin.stop();

        // The clone exists now, so the plugin starts and must refuse at each operation.
        table.put(GitSyncProperties.CREDENTIAL_PASSWORD, "{enc}from another server");
        start();
        FileUtils.deleteRecursively(bare);
        for (String operation : List.of("testConnection", "triggerFullSync")) {
            MirthApiException refusal =
                    assertThrows(MirthApiException.class, () -> gitSync(operation));
            assertTrue(String.valueOf(refusal.getResponse().getEntity())
                    .contains("cannot read the stored Git"), operation);
        }
    }

    @Test
    void theAuditNamesTheUserWhosePendingChangesWereDiscarded() throws Throwable {
        start();
        gitSync("discardPending", "alice");
        assertEquals("alice\n", events.get(0).getAttributes().get("username"));
    }

    @Test
    void aNewApiKeyDoesNotGiveTheRightToPromote() throws Throwable {
        // An access-control extension enforces what the plugin registers.
        for (ExtensionPermission permission : plugin.getExtensionPermissions()) {
            if (permission.getDisplayName().equals(GitSyncServletInterface.PERMISSION_PROMOTE)) {
                denied.addAll(List.of(permission.getOperationNames()));
            }
        }
        assertEquals(Set.of("promote", "previewPromotion"), denied);
        start();
        gitSync("setApiKey", TOKEN);
        when(request.getHeader("X-GitSync-API-Key")).thenReturn(TOKEN);
        for (String operation : denied) {
            MirthApiException refusal = assertThrows(MirthApiException.class,
                    () -> gitSync(operation,
                            new PromotionRequest()));
            assertEquals(403, refusal.getResponse().getStatus());
        }
    }
}
