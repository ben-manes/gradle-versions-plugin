package com.github.benmanes.gradle.versions.updates.gradle

/**
 * Wrapper holder class for gradle update results of all release channel (including the running
 * version). Used for reporting & serialization to JSON/XML
 */
class GradleUpdateResults(
  val enabled: Boolean = false,
  val running: GradleUpdateResult,
  val current: GradleUpdateResult,
  val releaseCandidate: GradleUpdateResult,
  val nightly: GradleUpdateResult,
) {
  /**
   * The result of the check for a newer wrapper JAR, which is enabled apart from [enabled]. Set
   * after construction rather than through a constructor parameter, which would replace the
   * constructor that a custom formatter may call.
   */
  var wrapper: GradleWrapperUpdateResult = GradleWrapperUpdateResult()
    internal set
}
