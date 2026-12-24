/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mirth.connect.plugins.gitsync.ImportState.Kind;
import com.mirth.connect.plugins.gitsync.ImportState.Outcome;

import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.junit.jupiter.api.Test;

class ImportStateTest {

    private static final String FIRST = "1".repeat(40);
    private static final String SECOND = "2".repeat(40);

    private static Properties properties(String unfinished) {
        Properties properties = new Properties();
        properties.setProperty(GitSyncProperties.LAST_PROMOTED_COMMIT, FIRST);
        if (unfinished != null) {
            properties.setProperty(GitSyncProperties.UNFINISHED_IMPORTS, unfinished);
        }
        return properties;
    }

    private static Outcome outcome(boolean clean, Set<String> channels, Set<String> saved) {
        return new Outcome(SECOND, clean, true, Map.of(Kind.CHANNEL, channels), saved, Set.of(),
                Set.of(), Set.of());
    }

    @Test
    void readsTheStateOfVersion101AndWritesItBackUnchanged() {
        ImportState state = ImportState.from(properties(null));

        assertEquals(FIRST, state.lastCommit());
        assertEquals(FIRST, state.commitOf("c1"));
        assertTrue(state.toRetry(Kind.CHANNEL).isEmpty());
        Properties written = properties(null);
        state.writeTo(written);
        assertEquals(properties(null), written);

        ImportState none = ImportState.from(new Properties());
        assertNull(none.lastCommit());
        assertNull(none.commitOf("c1"));
        Properties empty = new Properties();
        none.writeTo(empty);
        assertTrue(empty.isEmpty());
    }

    @Test
    void surviveARestartWithAnyId() {
        String odd = "c:1,2 %é";
        ImportState state = ImportState.from(properties(null));
        state.imported(outcome(false, Set.of(odd, "refused"), Set.of(odd)));
        Properties written = new Properties();
        state.writeTo(written);

        ImportState read = ImportState.from(written);

        assertEquals(FIRST, read.lastCommit());
        assertEquals(Set.of(odd, "refused"), read.toRetry(Kind.CHANNEL));
        assertEquals(Set.of(odd), read.toDeploy());
        assertEquals(SECOND, read.commitOf(odd));
        assertEquals(FIRST, read.commitOf("refused"));
        read.imported(outcome(true, Set.of(odd), Set.of(odd)));
        assertEquals(SECOND, read.lastCommit());
        assertEquals(FIRST, read.commitOf("refused"));
        assertEquals(Set.of("refused"), read.toRetry(Kind.CHANNEL));
        read.deployed(Set.of(odd, "unknown"));
        assertTrue(read.toDeploy().isEmpty());
    }

    @Test
    void growsWithTheArtefactsAndNotWithTheImports() {
        ImportState state = ImportState.from(properties(null));
        Properties written = new Properties();
        state.imported(outcome(false, Set.of("c1"), Set.of()));
        state.writeTo(written);
        String once = written.getProperty(GitSyncProperties.UNFINISHED_IMPORTS);
        for (int i = 0; i < 50; i++) {
            state.imported(outcome(false, Set.of("c1"), Set.of()));
        }
        state.writeTo(written);
        assertEquals(once, written.getProperty(GitSyncProperties.UNFINISHED_IMPORTS));
    }

    @Test
    void ignoresAnEntryThatIsNotValidAndKeepsTheRest() {
        ImportState state = ImportState.from(
                properties("junk,OTHER:x::r,CHANNEL:%zz::r,LIBRARY:A::r, ,SCRIPTS:global::r"));

        assertEquals(Set.of("A"), state.toRetry(Kind.LIBRARY));
        assertEquals(Set.of("global"), state.toRetry(Kind.SCRIPTS));
        assertTrue(state.toRetry(Kind.CHANNEL).isEmpty());
    }
}
