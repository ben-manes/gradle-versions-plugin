package com.github.benmanes.gradle.versions.updates.gradle

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okio.buffer
import okio.source
import org.gradle.util.GradleVersion
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/**
 * Identifies the Gradle releases that ship the build's wrapper JAR, and the releases that ship a
 * newer one, from the `all` endpoint of the Gradle versions API, which lists every release with the
 * SHA-256 checksum of its wrapper JAR. The checksum is used to identify the JAR, not to validate it.
 *
 * The releases are fetched during construction, once, and only where the check is enabled and the
 * JAR exists, so a build without a wrapper JAR makes no request.
 *
 * @param enabled Whether the check was turned on.
 * @param wrapperJar The build's wrapper JAR, which the check is skipped without.
 * @param gradleVersionsApiBaseUrl The base url of the Gradle versions API, which `all` is read under.
 * @param timeoutMillis The connect and read timeout of the request, in milliseconds.
 */
internal class GradleWrapperUpdateChecker(
  enabled: Boolean,
  wrapperJar: File?,
  gradleVersionsApiBaseUrl: String,
  timeoutMillis: Int = CLIENT_TIME_OUT,
) {
  private val status: Status =
    when {
      !enabled -> Status.Skipped("update check disabled")
      wrapperJar == null || !wrapperJar.isFile -> Status.Skipped("no wrapper JAR at $DEFAULT_JAR_PATH")
      else -> check(wrapperJar, gradleVersionsApiBaseUrl, timeoutMillis)
    }

  /** Returns the result for the given release channel, which decides the pre-release steps. */
  fun result(gradleReleaseChannel: String): GradleWrapperUpdateResult =
    when (val status = status) {
      is Status.Skipped -> GradleWrapperUpdateResult(reason = status.reason)
      is Status.Failure ->
        GradleWrapperUpdateResult(
          enabled = true,
          checksum = status.checksum,
          isFailure = true,
          reason = status.reason,
        )
      is Status.Fetched -> steps(status.checksum, status.releases, gradleReleaseChannel)
    }

  private sealed class Status {
    class Skipped(val reason: String) : Status()

    class Failure(
      val checksum: String,
      val reason: String,
    ) : Status()

    class Fetched(
      val checksum: String,
      val releases: List<Release>,
    ) : Status()
  }

  /** A release in the versions API that lists the checksum of its wrapper JAR. */
  internal class Release(
    val version: GradleVersion,
    val checksum: String,
    val kind: Kind,
  )

  internal enum class Kind { RELEASE, RELEASE_CANDIDATE, MILESTONE, NIGHTLY }

  /** Represents an entry of the JSON from the `all` endpoint, of which only these fields are read. */
  private class VersionEntry {
    var version: String? = null
    var wrapperChecksum: String? = null
    var snapshot: Boolean = false
    var rcFor: String? = null
    var milestoneFor: String? = null
    var broken: Boolean = false
  }

  companion object {
    private const val CLIENT_TIME_OUT = 15_000

    /** Where the `wrapper` task writes the JAR, relative to the root project's directory. */
    const val DEFAULT_JAR_PATH = "gradle/wrapper/gradle-wrapper.jar"

    private val versionEntries =
      Moshi
        .Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()
        .adapter<List<VersionEntry>>(Types.newParameterizedType(List::class.java, VersionEntry::class.java))

    private fun check(
      wrapperJar: File,
      gradleVersionsApiBaseUrl: String,
      timeoutMillis: Int,
    ): Status {
      val checksum =
        try {
          sha256(wrapperJar)
        } catch (e: Exception) {
          return Status.Failure("", "could not read $DEFAULT_JAR_PATH: ${e.message.orEmpty()}")
        }
      return try {
        Status.Fetched(checksum, fetch(gradleVersionsApiBaseUrl, timeoutMillis))
      } catch (e: Exception) {
        Status.Failure(checksum, e.message.orEmpty())
      }
    }

    private fun sha256(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
          val read = input.read(buffer)
          if (read < 0) break
          digest.update(buffer, 0, read)
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fetch(
      gradleVersionsApiBaseUrl: String,
      timeoutMillis: Int,
    ): List<Release> {
      val connection = URI(gradleVersionsApiBaseUrl + "all").toURL().openConnection() as HttpURLConnection
      connection.connectTimeout = timeoutMillis
      connection.readTimeout = timeoutMillis
      val entries =
        try {
          connection.inputStream.source().buffer().use { body -> versionEntries.fromJson(body).orEmpty() }
        } finally {
          connection.disconnect()
        }
      return entries.mapNotNull { releaseOf(it) }
    }

    /**
     * Returns the release an entry describes, or null for one without a wrapper checksum, as the
     * releases before Gradle 5.0 are listed, for a broken release, and for a version that does not
     * parse.
     */
    private fun releaseOf(entry: VersionEntry): Release? {
      val checksum = entry.wrapperChecksum?.lowercase()
      if (checksum.isNullOrEmpty() || entry.broken) {
        return null
      }
      val version = runCatching { GradleVersion.version(entry.version.orEmpty()) }.getOrNull() ?: return null
      val kind =
        when {
          entry.snapshot -> Kind.NIGHTLY
          !entry.rcFor.isNullOrEmpty() -> Kind.RELEASE_CANDIDATE
          !entry.milestoneFor.isNullOrEmpty() -> Kind.MILESTONE
          else -> Kind.RELEASE
        }
      return Release(version, checksum, kind)
    }

    /**
     * Returns the releases that ship the JAR of [checksum], and the steps after them, each the
     * releases that ship one JAR: the JAR of the newest release sharing the major and minor version,
     * of the newest sharing the major version, of the newest release, and of the newest release
     * candidate and nightly where [gradleReleaseChannel] includes them. A step is kept only where its
     * JAR differs from every step before it and its newest release is newer than the newest release
     * of the step before it.
     */
    internal fun steps(
      checksum: String,
      releases: List<Release>,
      gradleReleaseChannel: String,
    ): GradleWrapperUpdateResult {
      val byKind = releases.groupBy { it.kind }
      val final = byKind[Kind.RELEASE].orEmpty()
      val candidates = byKind[Kind.RELEASE_CANDIDATE].orEmpty()
      val nightlies = byKind[Kind.NIGHTLY].orEmpty()

      // The JAR is identified among the releases first, so that the range of a JAR that a release
      // ships does not start at the release candidate before it.
      val current =
        listOf(final, candidates + byKind[Kind.MILESTONE].orEmpty(), nightlies)
          .asSequence()
          .map { pool -> rangeOf(checksum, pool) }
          .firstOrNull { it != null }

      val kept = mutableListOf<Pair<String, GradleVersion>>()
      current?.let { kept.add(checksum to it.second) }

      fun step(
        newest: Release?,
        pool: List<Release>,
      ): GradleWrapperRange? {
        if (newest == null || kept.any { it.first == newest.checksum }) {
          return null
        }
        val range = rangeOf(newest.checksum, pool) ?: return null
        if (kept.isNotEmpty() && range.second <= kept.last().second) {
          return null
        }
        kept.add(newest.checksum to range.second)
        return range.first
      }

      // A JAR that the newest patch shares with the newest minor or release is reported at the later
      // tier, as a version printed once for several tiers of a dependency is described by the last.
      val reference = current?.second?.let { segments(it) }
      val newestRelease = final.maxByOrNull { it.version }
      val newestMinor =
        reference?.let { parts -> final.filter { segments(it.version).take(1) == parts.take(1) }.maxByOrNull { it.version } }
      val newestPatch =
        reference?.let { parts -> final.filter { segments(it.version).take(2) == parts.take(2) }.maxByOrNull { it.version } }
      val patch =
        step(newestPatch?.takeIf { it.checksum != newestMinor?.checksum && it.checksum != newestRelease?.checksum }, final)
      val minor = step(newestMinor?.takeIf { it.checksum != newestRelease?.checksum }, final)
      val latest = step(newestRelease, final)
      val releaseCandidate =
        if (gradleReleaseChannel == GradleReleaseChannel.RELEASE_CANDIDATE.id ||
          gradleReleaseChannel == GradleReleaseChannel.NIGHTLY.id
        ) {
          step(
            candidates
              .filter { newestRelease == null || it.version > newestRelease.version }
              .maxByOrNull { it.version },
            candidates,
          )
        } else {
          null
        }
      val nightly =
        if (gradleReleaseChannel == GradleReleaseChannel.NIGHTLY.id) {
          step(nightlies.maxByOrNull { it.version }, nightlies)
        } else {
          null
        }

      return GradleWrapperUpdateResult(
        enabled = true,
        checksum = checksum,
        current = current?.first,
        patch = patch,
        minor = minor,
        latest = latest,
        releaseCandidate = releaseCandidate,
        nightly = nightly,
        reason = if (current == null) "the wrapper JAR matches no Gradle release" else "",
      )
    }

    /** Returns the oldest to newest of the releases in [pool] that ship the JAR, and the newest. */
    private fun rangeOf(
      checksum: String,
      pool: List<Release>,
    ): Pair<GradleWrapperRange, GradleVersion>? {
      val versions = pool.filter { it.checksum == checksum }.map { it.version }
      val first = versions.minOrNull() ?: return null
      val last = versions.max()
      return GradleWrapperRange(first.version, last.version) to last
    }

    /** Returns the numeric parts of a release's base version, such as `[9, 8, 2]` for 9.8.2. */
    private fun segments(version: GradleVersion): List<String> = version.baseVersion.version.split('.')
  }
}
