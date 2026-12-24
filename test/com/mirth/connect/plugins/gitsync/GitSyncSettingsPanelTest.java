/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mirth.connect.plugins.gitsync.model.PromotionResult;

import javax.swing.JLabel;
import javax.swing.JPanel;

import org.junit.jupiter.api.Test;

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
