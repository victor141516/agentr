package com.agentr.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BundledSkillsTest {
    @Test fun installsOnceAndUpdatesOnlyUntouchedCopies() {
        assertTrue("first time", BundledSkills.shouldWrite("v1", current = null, last = null))
        assertFalse("the user has one with that name", BundledSkills.shouldWrite("v1", current = "mine", last = null))
        assertFalse("nothing new", BundledSkills.shouldWrite("v1", current = "v1", last = "v1"))
        assertTrue("new version", BundledSkills.shouldWrite("v2", current = "v1", last = "v1"))
        assertFalse("edited", BundledSkills.shouldWrite("v2", current = "v1 edited", last = "v1"))
        assertFalse("deleted", BundledSkills.shouldWrite("v2", current = null, last = "v1"))
    }

    @Test fun bundledSkillsAreValid() {
        val dirs = File("src/main/assets/skills").listFiles().orEmpty()
        assertTrue(dirs.isNotEmpty())
        dirs.forEach { dir ->
            val fm = Skills.parseFrontmatter(File(dir, "SKILL.md").readText())
            assertEquals(dir.name, fm["name"])
            assertTrue(Skills.validName(dir.name))
            assertTrue(fm["description"].orEmpty().isNotBlank())
        }
    }
}
