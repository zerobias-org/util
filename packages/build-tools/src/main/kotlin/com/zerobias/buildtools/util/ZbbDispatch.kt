package com.zerobias.buildtools.util

import org.gradle.api.GradleException
import org.gradle.api.Project
import java.io.File

/**
 * Gradle runs that zbb starts, and the machines where nothing else may start one.
 *
 * zbb loads the slot, the stack's environment, the ZB_ENV routing and the gate's checks before it
 * runs Gradle, and marks the run with the `zbbDispatched` property (zbb sets
 * `ORG_GRADLE_PROJECT_zbbDispatched`, which Gradle reads per build, so a warm daemon can't carry it
 * into a later run). A machine that builds through zbb only, as a workspace (an AI dev environment)
 * does, says so with `ZBB_REQUIRE_ZBB=1` or the file `/etc/zbb/require-zbb`. There a Gradle run
 * without the mark stops at configuration, so an agent can't go around zbb with `./gradlew`.
 *
 * zbb also passes `zbbSkipDocker` (`zbb gate --skip-docker`, or `ZBB_SKIP_DOCKER=1` where there is no
 * Docker): the image build and the tests that run the image are skipped, and the gate stamp records
 * them as skipped, which it accepts.
 */
object ZbbDispatch {
    const val REQUIRE_ENV = "ZBB_REQUIRE_ZBB"
    const val REQUIRE_FILE = "/etc/zbb/require-zbb"
    const val DISPATCHED_PROPERTY = "zbbDispatched"
    const val SKIP_DOCKER_PROPERTY = "zbbSkipDocker"

    /** The tasks that build or run a package's Docker image. */
    val DOCKER_TASKS: Set<String> = setOf(
        "buildImage", "buildImageExec",
        "testDocker", "testDockerExec",
        "startModule", "startModuleExec", "stopModule", "stopModuleExec",
        "dockerBuild",
    )

    /** Whether this machine builds through zbb only. */
    fun required(env: Map<String, String> = System.getenv(), requireFile: File = File(REQUIRE_FILE)): Boolean =
        env[REQUIRE_ENV] == "1" || requireFile.exists()

    /** Why a run stops, when it does: on a machine that builds through zbb only, a run zbb didn't start. */
    fun refusal(required: Boolean, dispatched: String?): String? =
        if (required && dispatched != "true") {
            "This machine builds through zbb only: run `zbb gate` (or `zbb build`, `zbb test`) in the repo, " +
                "and zbb runs Gradle. A Gradle run started any other way stops here."
        } else {
            null
        }

    /** Stops [project]'s configuration when zbb didn't start this run on a machine that builds through zbb only. */
    fun check(project: Project) {
        val reason = refusal(required(), project.providers.gradleProperty(DISPATCHED_PROPERTY).orNull)
        if (reason != null) throw GradleException(reason)
    }

    /** Skips [project]'s Docker tasks when zbb says this machine builds no images. */
    fun skipDockerWhenAsked(project: Project) {
        val skip = project.providers.gradleProperty(SKIP_DOCKER_PROPERTY).map { it == "true" }.orElse(false)
        project.tasks.matching { it.name in DOCKER_TASKS }.configureEach {
            onlyIf("zbb --skip-docker: no Docker on this machine; CI builds the image") { !skip.get() }
        }
    }
}
