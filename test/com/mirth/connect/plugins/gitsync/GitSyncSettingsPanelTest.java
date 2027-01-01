/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mirth.connect.client.core.ClientException;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.plugins.gitsync.model.GitSyncStatus;
import com.mirth.connect.plugins.gitsync.model.PromotionResult;
import com.mirth.connect.plugins.gitsync.model.UnpushedBranch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.swing.JLabel;
import javax.swing.JPanel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitSyncSettingsPanelTest {

    @Test
    void hiddenFieldsTakeNoSpace() {
        JPanel panel = GitSyncSettingsPanel.fieldPanel();
        for (int row = 0; row < 4; row++) {
            panel.add(new JLabel("name"));
            panel.add(new JLabel("value"), "wrap");
        }
        int all = panel.getPreferredSize().height;
        for (int i = 2; i < 8; i++) {
            panel.getComponent(i).setVisible(false);
        }
        assertTrue(panel.getPreferredSize().height < all / 2);
    }

    @Test
    void turningPushOnWarnsAboutUnpushedCommits() {
        GitSyncStatus status = new GitSyncStatus();
        assertEquals("", GitSyncSettingsPanel.pushWarning(false, true, status));

        status.setUnpushedBranches(List.of(new UnpushedBranch("work/x", 3)));
        assertTrue(GitSyncSettingsPanel.pushWarning(false, true, status)
                .contains("work/x (3 commits)"));
        assertEquals("", GitSyncSettingsPanel.pushWarning(true, true, status));
        assertEquals("", GitSyncSettingsPanel.pushWarning(false, false, status));
        assertTrue(GitSyncSettingsPanel.pushWarning(false, true, null).contains("could not check"));
    }

    @Test
    void theStateSaysThatTheCloneIsRunning() {
        GitSyncStatus status = new GitSyncStatus();
        assertEquals("Disabled", GitSyncSettingsPanel.stateText(status));
        status.setEnabled(true);
        assertEquals("Enabled (repo not initialised)", GitSyncSettingsPanel.stateText(status));
        status.setCloning(true);
        assertEquals("Cloning the repository", GitSyncSettingsPanel.stateText(status));
        status.setCloning(false);
        status.setRepoInitialised(true);
        assertEquals("Active", GitSyncSettingsPanel.stateText(status));
    }

    @Test
    void theCredentialSettingsMustFitTogether() {
        String url = "https://h.invalid/r.git";
        CredentialType none = CredentialType.NONE;
        CredentialType token = CredentialType.HTTPS_TOKEN;
        // Typed, stored, remove.
        assertEquals("", GitSyncSettingsPanel.credentialProblem(url, token, false, true, false));
        assertEquals("", GitSyncSettingsPanel.credentialProblem(url, token, true, false, false));
        assertEquals("", GitSyncSettingsPanel.credentialProblem(url, none, false, true, true));
        assertTrue(GitSyncSettingsPanel.credentialProblem(url, token, false, false, false)
                .contains("required"));
        assertTrue(GitSyncSettingsPanel.credentialProblem(url, token, false, true, true)
                .contains("before you remove"));
        assertTrue(GitSyncSettingsPanel.credentialProblem(url, token, true, true, true)
                .contains("not both"));
        assertTrue(GitSyncSettingsPanel.credentialProblem(
                        "https://dummy@h.invalid/r.git", token, false, true, false)
                .contains("out of the remote URL"));
    }

    @Test
    void anImportAppliesTheCommitOfItsPreview() {
        assertEquals("abc",
                GitSyncSettingsPanel.applyRequest(true, false, "abc").getCommitHash());
    }

    @Test
    void aCommitThatChangedNothingNamesNoCommit() {
        assertFalse(GitSyncSettingsPanel.commitOutcome("abc", "abc").contains("abc"));
        assertTrue(GitSyncSettingsPanel.commitOutcome(null, "abc").contains("abc"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not JSON", "{}", "{\"changes\":[]}"})
    void offersADiscardIfTheServerCannotUseTheList(String damaged, @TempDir Path clone)
            throws Exception {
        PendingChangeTracker tracker = new PendingChangeTracker(clone);
        Path copies = Files.createDirectories(tracker.getUserDir("alice").resolve("channels/c1"));
        Files.writeString(copies.resolve("channel.xml"), "<channel/>");
        Files.writeString(tracker.getUserDir("alice").resolve("manifest.json"), damaged);
        IOException refusal =
                assertThrows(IOException.class, () -> tracker.getPending("alice"));

        // The engine sends the error as XML. The console may not rebuild it, but keeps its text.
        Throwable received = ObjectXMLSerializer.getInstance().deserialize(
                "<java.io.IOException><detailMessage>" + refusal.getMessage()
                        + "</detailMessage></java.io.IOException>", Throwable.class);

        assertTrue(GitSyncSettingsPanel.isListUnusable(
                new ClientException("Method failed", received)));
    }

    @Test
    void offersNoDiscardAfterAnyOtherError() {
        assertFalse(GitSyncSettingsPanel.isListUnusable(
                new ClientException("Method failed", new IOException("Connection reset"))));
        assertFalse(GitSyncSettingsPanel.isListUnusable(new ClientException((String) null)));
    }

    @Test
    void theResetWarningNamesTheCommitsItWouldDelete() {
        assertTrue(GitSyncSettingsPanel.resetWarning("work/alice (2 commits)")
                .contains("lose:\nwork/alice"));
        assertFalse(GitSyncSettingsPanel.resetWarning("").contains("push first"));
    }

    @Test
    void theApiKeyGoesInTheHeaderOnlyIfThereIsOne() {
        assertEquals(java.util.Map.of("X-GitSync-API-Key", List.of("dummy")),
                GitSyncSettingsPanel.apiKeyHeader("dummy"));
        org.junit.jupiter.api.Assertions.assertNull(GitSyncSettingsPanel.apiKeyHeader(""));
    }

    @Test
    void problemsListsErrorsBeforeWarnings() {
        PromotionResult result = new PromotionResult();
        assertEquals("", GitSyncSettingsPanel.problems(result));

        result.addWarning("w1");
        assertEquals("Warnings:\nw1", GitSyncSettingsPanel.problems(result));

        result.addError("e1");
        result.addError("e2");
        assertEquals("Errors:\ne1\ne2\n\nWarnings:\nw1", GitSyncSettingsPanel.problems(result));
    }
}
