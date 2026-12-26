package com.hope.chufala.agent;

import java.io.IOException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PythonEndpointsTest {
    @Test
    void onlyConfiguredAliasesCanBeResolved() throws Exception {
        var pool = new PythonEndpoints("a=http://127.0.0.1:8011,b=http://127.0.0.1:8012", "test");
        String key = "a:" + "f".repeat(32);
        assertEquals(8011, pool.resolve(key).base().getPort());
        assertEquals(key, pool.resolve(key).key());
        assertThrows(IOException.class, () -> pool.resolve("removed:" + "f".repeat(32)));
        assertThrows(IOException.class, () -> pool.resolve("a:old"));
        assertFalse(new PythonEndpoints("", "").enabled());
    }

    @Test
    void invalidPoolsFailBeforeAnyRequest() {
        for (String config : new String[]{"a=http://host:80,a=http://host:81",
                "a=http://host:80,b=http://host:80","a=http://host/path",
                "a=http://host?x","a=http://test@host","a=file:///temp","http://host"}) {
            assertThrows(IllegalArgumentException.class, () -> new PythonEndpoints(config,"test"));
        }
    }
}
