package com.agentr.safety

import com.agentr.tools.ToolRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every tool the agent has is classified for safe mode (an undeclared one would be treated as dirty output). */
class SafeCatalogTest {
    @Test fun everyToolIsDeclared() {
        val missing = ToolRegistry().all.map { it.name }.filter { it !in SafePolicy.CATALOG }
        assertTrue("Tools without safe-mode metadata: $missing", missing.isEmpty())
    }

    @Test fun catalogHasNoStaleNames() {
        val names = ToolRegistry().all.map { it.name }.toSet()
        val stale = SafePolicy.CATALOG.keys.filter { it !in names }
        assertTrue("Declared but not registered: $stale", stale.isEmpty())
    }
}
