/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.mirth.connect.server.util.SqlConfig;

import java.util.List;
import java.util.Map;

import org.mockito.MockedStatic;
import org.mockito.Mockito;

/** The engine's list of channels and revisions, for tests that need nothing else of its database. */
final class EngineDatabase {

    private EngineDatabase() {}

    /** Makes the engine's database list these channels, by ID, until the caller closes the mock. */
    static MockedStatic<SqlConfig> listing(Map<String, Integer> channels) {
        MockedStatic<SqlConfig> sql = mockStatic(SqlConfig.class, Mockito.RETURNS_DEEP_STUBS);
        List<Object> rows = channels.entrySet().stream()
                .<Object>map(c -> Map.of("id", c.getKey(), "revision", c.getValue()))
                .toList();
        when(SqlConfig.getInstance().getSqlSessionManager().selectList(EngineRecords.CHANNELS))
                .thenReturn(rows);
        return sql;
    }
}
