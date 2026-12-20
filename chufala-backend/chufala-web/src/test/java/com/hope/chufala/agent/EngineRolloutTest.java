package com.hope.chufala.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EngineRolloutTest {
    private EngineRollout group(int percent, String users) {
        return new EngineRollout("python", percent, users, "test-only");
    }

    @Test
    void stableAcrossInstancesAndExpansionsIncludingNegativeHashes() {
        var small = group(5, "");
        var restarted = group(5, "");
        var larger = group(25, "");
        var all = group(100, "");
        var none = group(0, "");
        var rollback = new EngineRollout("java", 100, "1", "");
        for (long id = 1; id <= 100; id++) {
            assertEquals(id % 100 < 5, small.python(id));
            assertEquals(small.python(id), restarted.python(id));
            assertEquals(id % 100 < 25, larger.python(id));
            assertFalse(small.python(id) && !larger.python(id));
            assertTrue(all.python(id));
            assertFalse(none.python(id));
            assertFalse(rollback.python(id));
        }
        assertFalse(small.python(0xffff_ffffL)); // hashCode = -1，原聊天分桶为 99
        assertTrue(all.python(0xffff_ffffL));
    }

    @Test
    void restrictToInternalAccountsWithoutOverridingPercentage() {
        var internal = group(100, "1, 9007199254740993");
        assertTrue(internal.python(9007199254740993L));
        assertTrue(internal.python(1));
        assertFalse(internal.python(101));
        assertFalse(group(0, "1").python(1));
        assertFalse(internal.toString().contains("9007199254740993"));
    }

    @Test
    void rejectInvalidConfigurationAtStartup() {
        for (var users : java.util.List.of(" ", "1,", "-1", "0", "a", "1,,3", "9223372036854775808")) {
            assertThrows(IllegalArgumentException.class, () -> group(5, users));
        }
        assertThrows(IllegalArgumentException.class, () -> group(-1, ""));
        assertThrows(IllegalArgumentException.class, () -> group(101, ""));
        assertThrows(IllegalArgumentException.class, () -> new EngineRollout("typo", 1, "", "test"));
        assertThrows(IllegalArgumentException.class, () -> new EngineRollout("python", 1, "", ""));
    }
}
