/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mirth.connect.plugins.gitsync.model.PromotionResult;

import org.junit.jupiter.api.Test;

class GitSyncSettingsPanelTest {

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
