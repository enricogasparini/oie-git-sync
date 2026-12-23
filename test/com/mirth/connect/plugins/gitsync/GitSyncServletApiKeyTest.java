/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mirth.commons.encryption.Encryptor;
import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.plugins.gitsync.model.PromotionRequest;
import com.mirth.connect.plugins.gitsync.model.PromotionResult;
import com.mirth.connect.server.api.MirthServlet;
import com.mirth.connect.server.controllers.ConfigurationController;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Properties;

import javax.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

/** Checks who the promotion endpoints let through for each state of the stored API key. */
@DisplayName("Promotion API key check")
class GitSyncServletApiKeyTest {

    @TempDir
    Path repoPath;

    private GitSyncPlugin plugin;
    private GitSyncServlet servlet;
    private HttpServletRequest request;
    private Encryptor encryptor;
    private ConfigurationController configurationController;
    private MockedStatic<GitSyncPlugin> pluginStatic;
    private MockedStatic<ConfigurationController> configurationStatic;

    @BeforeEach
    void setUp() throws Exception {
        plugin = spy(new GitSyncPlugin());
        doReturn(new PromotionResult()).when(plugin).promote(any());
        pluginStatic = mockStatic(GitSyncPlugin.class);
        pluginStatic.when(GitSyncPlugin::getInstance).thenReturn(plugin);

        encryptor = mock(Encryptor.class);
        configurationController = mock(ConfigurationController.class);
        when(configurationController.getEncryptor()).thenReturn(encryptor);
        configurationStatic = mockStatic(ConfigurationController.class);
        configurationStatic.when(ConfigurationController::getInstance)
                .thenReturn(configurationController);

        // The real constructor logs the caller in through the OIE controllers, so bypass it.
        servlet = mock(GitSyncServlet.class, CALLS_REAL_METHODS);
        request = mock(HttpServletRequest.class);
        Field field = MirthServlet.class.getDeclaredField("request");
        field.setAccessible(true);
        field.set(servlet, request);
    }

    @AfterEach
    void tearDown() {
        configurationStatic.close();
        pluginStatic.close();
    }

    private void storeKey(String stored) {
        Properties props = plugin.getDefaultProperties();
        props.setProperty(GitSyncProperties.REPO_PATH, repoPath.toString());
        props.setProperty(GitSyncProperties.API_KEY, stored);
        plugin.init(props);
    }

    private void assertRefused() throws Exception {
        MirthApiException promote =
                assertThrows(MirthApiException.class, () -> servlet.promote(new PromotionRequest()));
        MirthApiException preview = assertThrows(MirthApiException.class,
                () -> servlet.previewPromotion(new PromotionRequest()));
        assertEquals(403, promote.getResponse().getStatus());
        assertEquals(403, preview.getResponse().getStatus());
        verify(plugin, never()).promote(any());
    }

    @Test
    void refusesWhenTheStoredKeyFailsToDecrypt() throws Exception {
        when(encryptor.decrypt("cipher")).thenThrow(new RuntimeException("wrong key"));
        storeKey("{enc}cipher");
        assertRefused();
        when(request.getHeader("X-GitSync-API-Key")).thenReturn("");
        assertRefused();
    }

    @Test
    void refusesWhenTheEncryptorIsNotAvailable() throws Exception {
        when(configurationController.getEncryptor()).thenReturn(null);
        storeKey("{enc}cipher");
        assertRefused();
    }

    @Test
    void refusesWhenDecryptionReturnsNothing() throws Exception {
        when(encryptor.decrypt("cipher")).thenReturn(null);
        storeKey("{enc}cipher");
        assertRefused();
    }

    @Test
    void refusesAWrongOrMissingKey() throws Exception {
        when(encryptor.decrypt("cipher")).thenReturn("dummy-key");
        storeKey("{enc}cipher");
        assertRefused();
        when(request.getHeader("X-GitSync-API-Key")).thenReturn("wrong");
        assertRefused();
    }

    @Test
    void acceptsTheMatchingKey() throws Exception {
        when(encryptor.decrypt("cipher")).thenReturn("dummy-key");
        storeKey("{enc}cipher");
        when(request.getHeader("X-GitSync-API-Key")).thenReturn("dummy-key");
        assertNotNull(servlet.promote(new PromotionRequest()));
    }

    @Test
    void letsCallersThroughWhenNoKeyIsConfigured() {
        storeKey("");
        assertNotNull(servlet.promote(new PromotionRequest()));
    }
}
