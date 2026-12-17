package com.zerobias.buildtools.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Which machines build through zbb only, and which Gradle runs stop there ([ZbbDispatch]). */
class ZbbDispatchTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `a machine builds through zbb only when ZBB_REQUIRE_ZBB is 1 or the require file exists`() {
        val absent = File(dir, "require-zbb")
        assertFalse(ZbbDispatch.required(emptyMap(), absent))
        assertFalse(ZbbDispatch.required(mapOf("ZBB_REQUIRE_ZBB" to "0"), absent))
        assertTrue(ZbbDispatch.required(mapOf("ZBB_REQUIRE_ZBB" to "1"), absent))
        absent.writeText("")
        assertTrue(ZbbDispatch.required(emptyMap(), absent))
    }

    @Test
    fun `there, a run zbb didn't start stops, and one it started goes on`() {
        assertNotNull(ZbbDispatch.refusal(required = true, dispatched = null))
        assertNotNull(ZbbDispatch.refusal(required = true, dispatched = "false"))
        assertNull(ZbbDispatch.refusal(required = true, dispatched = "true"))
    }

    @Test
    fun `anywhere else every run goes on`() {
        assertNull(ZbbDispatch.refusal(required = false, dispatched = null))
    }

    @Test
    fun `the refusal says what to run instead`() {
        val reason = ZbbDispatch.refusal(required = true, dispatched = null)!!
        assertTrue(reason.contains("zbb gate"), reason)
    }

    @Test
    fun `the Docker tasks are the image build and the tests that run the image`() {
        assertEquals(
            setOf("buildImage", "buildImageExec", "testDocker", "testDockerExec", "startModule", "startModuleExec",
                "stopModule", "stopModuleExec", "dockerBuild"),
            ZbbDispatch.DOCKER_TASKS,
        )
    }
}
