/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mirth.commons.encryption.Encryptor;
import com.mirth.connect.server.controllers.ConfigurationController;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class CredentialStoreTest {

    @Nested
    @DisplayName("isEncrypted()")
    class IsEncrypted {

        @Test
        void nullIsNotEncrypted() {
            assertFalse(CredentialStore.isEncrypted(null));
        }

        @Test
        void emptyIsNotEncrypted() {
            assertFalse(CredentialStore.isEncrypted(""));
        }

        @Test
        void plaintextIsNotEncrypted() {
            assertFalse(CredentialStore.isEncrypted("ghp_tokenvalue"));
            assertFalse(CredentialStore.isEncrypted("password123"));
        }

        @Test
        void enclosedPrefixIsEncrypted() {
            assertTrue(CredentialStore.isEncrypted("{enc}abcdef=="));
            assertTrue(CredentialStore.isEncrypted(CredentialStore.ENCRYPTED_PREFIX + "payload"));
        }

        @Test
        void caseSensitivityOfPrefix() {
            // Prefix matching is exact. An upper-case variant is not treated as
            // encrypted — catches any future accidental change to toLowerCase().
            assertFalse(CredentialStore.isEncrypted("{ENC}abcdef"));
            assertFalse(CredentialStore.isEncrypted("{Enc}abcdef"));
        }
    }

    @Nested
    @DisplayName("encrypt()")
    class Encrypt {

        @Test
        void nullPassesThrough() {
            assertNull(CredentialStore.encrypt(null));
        }

        @Test
        void emptyPassesThrough() {
            assertEquals("", CredentialStore.encrypt(""));
        }

        @Test
        void plaintextIsEncryptedWithPrefixWhenEncryptorAvailable() throws Exception {
            Encryptor encryptor = mock(Encryptor.class);
            when(encryptor.encrypt("secret")).thenReturn("CIPHERTEXT");
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(encryptor);
            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                String result = CredentialStore.encrypt("secret");

                assertEquals("{enc}CIPHERTEXT", result);
                verify(encryptor).encrypt("secret");
            }
        }

        @Test
        void refusesWhenEncryptorIsNull() {
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(null);
            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                assertThrows(IllegalStateException.class, () -> CredentialStore.encrypt("secret"));
            }
        }

        @Test
        void refusesWhenGetInstanceThrows() {
            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance)
                        .thenThrow(new RuntimeException("not ready"));

                assertThrows(IllegalStateException.class, () -> CredentialStore.encrypt("secret"));
            }
        }

        @Test
        void refusesWhenEncryptorThrows() throws Exception {
            Encryptor encryptor = mock(Encryptor.class);
            when(encryptor.encrypt(anyString())).thenThrow(new RuntimeException("kaboom"));
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(encryptor);
            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                assertThrows(IllegalStateException.class, () -> CredentialStore.encrypt("secret"));
            }
        }
    }

    @Nested
    @DisplayName("decrypt()")
    class Decrypt {

        @Test
        void nullPassesThrough() {
            assertNull(CredentialStore.decrypt(null));
        }

        @Test
        void emptyPassesThrough() {
            assertEquals("", CredentialStore.decrypt(""));
        }

        @Test
        void untaggedLegacyPlaintextPassesThrough() {
            // Backwards compatibility: values stored before the encryption
            // refactor do not have the {enc} prefix. decrypt() must return
            // them unchanged so existing installs keep working across the
            // upgrade. This is the single most important CredentialStore
            // test in terms of what it protects.
            assertEquals("ghp_legacyplaintext",
                    CredentialStore.decrypt("ghp_legacyplaintext"));
        }

        @Test
        void taggedValueIsDecryptedWhenEncryptorAvailable() throws Exception {
            Encryptor encryptor = mock(Encryptor.class);
            when(encryptor.decrypt("CIPHERTEXT")).thenReturn("secret");
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(encryptor);
            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                String result = CredentialStore.decrypt("{enc}CIPHERTEXT");

                assertEquals("secret", result);
                verify(encryptor).decrypt("CIPHERTEXT");
            }
        }

        @Test
        void taggedValueIsUnreadableWhenEncryptorIsNull() {
            // Neither the ciphertext nor an empty password, because the caller
            // would then try to sign in with it.
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(null);
            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                assertNull(CredentialStore.decrypt("{enc}CIPHERTEXT"));
            }
        }

        @Test
        void taggedValueIsUnreadableWhenEncryptorThrows() throws Exception {
            Encryptor encryptor = mock(Encryptor.class);
            when(encryptor.decrypt(anyString())).thenThrow(new RuntimeException("bad key"));
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(encryptor);
            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                assertNull(CredentialStore.decrypt("{enc}CIPHERTEXT"));
            }
        }
    }

    @Nested
    @DisplayName("Round-trip")
    class RoundTrip {

        @Test
        void encryptThenDecryptRecoversOriginal() throws Exception {
            // Simulates the full save + load cycle. The Encryptor mock uses
            // a trivial base64-like round-trip so we can assert symmetry
            // without depending on OIE's actual crypto.
            Encryptor encryptor = mock(Encryptor.class);
            when(encryptor.encrypt("s3cret!")).thenReturn("ENCs3cret!");
            when(encryptor.decrypt("ENCs3cret!")).thenReturn("s3cret!");
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(encryptor);

            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                String stored = CredentialStore.encrypt("s3cret!");
                assertTrue(CredentialStore.isEncrypted(stored));
                String roundTripped = CredentialStore.decrypt(stored);
                assertEquals("s3cret!", roundTripped);
            }
        }

        @Test
        void aSecretThatLooksEncryptedIsEncryptedToo() throws Exception {
            Encryptor encryptor = mock(Encryptor.class);
            when(encryptor.encrypt("{enc}mine")).thenReturn("CIPHER");
            ConfigurationController cc = mock(ConfigurationController.class);
            when(cc.getEncryptor()).thenReturn(encryptor);

            try (MockedStatic<ConfigurationController> mocked =
                    mockStatic(ConfigurationController.class)) {
                mocked.when(ConfigurationController::getInstance).thenReturn(cc);

                assertEquals("{enc}CIPHER", CredentialStore.encrypt("{enc}mine"));
            }
        }
    }
}
