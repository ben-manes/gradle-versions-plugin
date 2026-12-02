package com.github.benmanes.gradle.versions.updates.gradle

/**
 * The Gradle releases that ship one wrapper JAR, from the oldest to the newest of them. A JAR is
 * shared by every release from the one that changed it until the next change, so a range rather
 * than a single version identifies it.
 *
 * @property first The oldest release that ships the JAR.
 * @property last The newest release that ships the JAR.
 */
class GradleWrapperRange(
  val first: String,
  val last: String,
) {
  /** Returns the range in Gradle's range notation, or the version alone where one release ships it. */
  override fun toString(): String = if (first == last) first else "[$first, $last]"
}

/**
 * The result of the check for a newer Gradle wrapper JAR. The JAR is identified by its checksum,
 * which is matched against the checksums the Gradle versions API lists for each release. This is not
 * an integrity check: a JAR that matches no release is reported as such and nothing more.
 *
 * Each later step is present only where it is a different JAR than the steps before it and its
 * newest release is newer than theirs, so the steps that are present read as a breadcrumb in order.
 *
 * @property enabled Whether the check ran. It does not where it is turned off or where the build has
 * no wrapper JAR, which [reason] then says.
 * @property checksum The SHA-256 checksum of the build's wrapper JAR, empty where it was not read.
 * @property current The releases that ship the build's wrapper JAR, absent where none does.
 * @property patch The releases that ship the newest JAR of the newest release sharing the major and
 * minor version of [current]'s newest release.
 * @property minor The releases that ship the newest JAR of the newest release sharing the major
 * version of [current]'s newest release.
 * @property latest The releases that ship the JAR of the newest release.
 * @property releaseCandidate The release candidates that ship the JAR of the newest release
 * candidate, where it is newer than the newest release and the release channel includes it.
 * @property nightly The nightly builds that ship the JAR of the newest nightly, where the release
 * channel is `nightly`.
 * @property isUpdateAvailable Whether any later step is present.
 * @property isFailure Whether the wrapper JAR could not be read or the releases could not be fetched.
 * @property reason Why no step is reported where none is, or what failed.
 */
class GradleWrapperUpdateResult(
  val enabled: Boolean = false,
  val checksum: String = "",
  val current: GradleWrapperRange? = null,
  val patch: GradleWrapperRange? = null,
  val minor: GradleWrapperRange? = null,
  val latest: GradleWrapperRange? = null,
  val releaseCandidate: GradleWrapperRange? = null,
  val nightly: GradleWrapperRange? = null,
  val isFailure: Boolean = false,
  val reason: String = "update check disabled",
) {
  // A property with a backing field, as Moshi writes no other to the JSON report.
  var isUpdateAvailable: Boolean = laterSteps().isNotEmpty()
    private set

  /** Returns the steps after [current] that are present, from the nearest to the newest. */
  fun laterSteps(): List<GradleWrapperRange> = listOfNotNull(patch, minor, latest, releaseCandidate, nightly)
}
