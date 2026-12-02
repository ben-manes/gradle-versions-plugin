package com.github.benmanes.gradle.versions

import static com.github.benmanes.gradle.versions.reporter.AbstractReporterKt.wrapperBreadcrumb

import com.github.benmanes.gradle.versions.updates.gradle.GradleWrapperUpdateChecker
import com.github.benmanes.gradle.versions.updates.gradle.GradleWrapperUpdateResult
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import groovy.json.JsonOutput
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import spock.lang.Issue
import spock.lang.Specification
import spock.lang.Unroll

/**
 * Drives the wrapper check against a versions API served in process, so that no spec depends on the
 * releases Gradle has published. Each JAR is a few bytes named by a letter, and each release lists
 * the checksum of one of them.
 */
@Issue('https://github.com/ben-manes/gradle-versions-plugin/issues/448')
final class GradleWrapperUpdateCheckerSpec extends Specification {
  @Rule final TemporaryFolder folder = new TemporaryFolder()
  private final ExecutorService executor = Executors.newCachedThreadPool()
  private final AtomicInteger requests = new AtomicInteger()
  private HttpServer server

  def 'setup'() {
    server = HttpServer.create(new InetSocketAddress(InetAddress.loopbackAddress, 0), 0)
    server.executor = executor
    server.start()
  }

  def 'cleanup'() {
    server.stop(0)
    executor.shutdownNow()
  }

  /** Releases in the order the API lists them, newest first, each with the JAR it ships. */
  private static final List<Map<String, Object>> RELEASES = [
    nightly('9.10-20260913000000+0000', 'F'),
    candidate('9.9.0-rc-1', '9.9.0', 'E'),
    release('9.8.2', 'D'),
    release('9.8.1', 'D'),
    release('9.8.0', 'D'),
    candidate('9.8.0-rc-1', '9.8.0', 'D'),
    release('7.6.6', 'C'),
    release('7.6.2', 'C'),
    release('7.6.1', 'X'),
    release('7.0.9', 'B'),
    release('7.0.8', 'B'),
    release('7.0.7', 'A'),
    release('7.0.4', 'A'),
    [version: '7.0.3', broken: true, snapshot: false, rcFor: '', milestoneFor: '', wrapperChecksum: checksum('Y')],
    [version: '4.10', broken: false, snapshot: false, rcFor: '', milestoneFor: ''],
  ]

  private static Map<String, Object> release(String version, String jar) {
    return [version: version, snapshot: false, broken: false, rcFor: '', milestoneFor: '',
            wrapperChecksum: checksum(jar)]
  }

  private static Map<String, Object> candidate(String version, String rcFor, String jar) {
    return release(version, jar) + [rcFor: rcFor]
  }

  private static Map<String, Object> nightly(String version, String jar) {
    return release(version, jar) + [snapshot: true]
  }

  private static String checksum(String jar) {
    return MessageDigest.getInstance('SHA-256').digest(jar.getBytes('UTF-8')).encodeHex().toString()
  }

  private void serve(List<Map<String, Object>> releases) {
    server.createContext('/all') { HttpExchange exchange ->
      requests.incrementAndGet()
      def bytes = JsonOutput.toJson(releases).getBytes('UTF-8')
      exchange.sendResponseHeaders(200, bytes.length)
      exchange.responseBody.withStream { it.write(bytes) }
    }
  }

  private File wrapperJar(String name) {
    def file = new File(folder.root, 'gradle-wrapper.jar')
    file.bytes = name.getBytes('UTF-8')
    return file
  }

  private GradleWrapperUpdateResult check(File jar, String channel, boolean enabled = true) {
    def baseUrl = "http://${server.address.hostString}:${server.address.port}/"
    return new GradleWrapperUpdateChecker(enabled, jar, baseUrl, 1_000).result(channel)
  }

  private static String breadcrumb(GradleWrapperUpdateResult result) {
    return wrapperBreadcrumb(result, { it } as kotlin.jvm.functions.Function1)
  }

  @Unroll
  def 'The JAR of #jar on the #channel channel is reported as #expected'() {
    given:
    serve(RELEASES)

    when:
    def result = check(wrapperJar(jar), channel)

    then:
    result.enabled
    !result.failure
    result.checksum == checksum(jar)
    breadcrumb(result) == expected
    result.updateAvailable == !expected.endsWith('UP-TO-DATE]')

    where:
    jar | channel             || expected
    'A' | 'current'           || '[[7.0.4, 7.0.7] -> [7.0.8, 7.0.9] -> [7.6.2, 7.6.6] -> [9.8.0, 9.8.2]]'
    'A' | 'release-candidate' || '[[7.0.4, 7.0.7] -> [7.0.8, 7.0.9] -> [7.6.2, 7.6.6] -> [9.8.0, 9.8.2] -> 9.9.0-rc-1]'
    'A' | 'nightly'           ||
      '[[7.0.4, 7.0.7] -> [7.0.8, 7.0.9] -> [7.6.2, 7.6.6] -> [9.8.0, 9.8.2] -> 9.9.0-rc-1 -> 9.10-20260913000000+0000]'
    'B' | 'current'           || '[[7.0.8, 7.0.9] -> [7.6.2, 7.6.6] -> [9.8.0, 9.8.2]]'
    'X' | 'current'           || '[7.6.1 -> [7.6.2, 7.6.6] -> [9.8.0, 9.8.2]]'
    'C' | 'current'           || '[[7.6.2, 7.6.6] -> [9.8.0, 9.8.2]]'
    'D' | 'current'           || '[[9.8.0, 9.8.2]: UP-TO-DATE]'
    'D' | 'release-candidate' || '[[9.8.0, 9.8.2] -> 9.9.0-rc-1]'
    'E' | 'current'           || '[9.9.0-rc-1: UP-TO-DATE]'
    'E' | 'nightly'           || '[9.9.0-rc-1 -> 9.10-20260913000000+0000]'
  }

  def 'Each later step is reported at its tier, and a JAR shared by tiers at the latest of them'() {
    given:
    serve(RELEASES)

    when:
    def a = check(wrapperJar('A'), 'current')
    def x = check(wrapperJar('X'), 'current')

    then:
    [a.current, a.patch, a.minor, a.latest]*.toString() ==
      ['[7.0.4, 7.0.7]', '[7.0.8, 7.0.9]', '[7.6.2, 7.6.6]', '[9.8.0, 9.8.2]']
    a.releaseCandidate == null
    a.nightly == null

    and: 'the newest 7.6 release is also the newest 7 release, so it is the minor step alone'
    x.current.first == '7.6.1'
    x.current.last == '7.6.1'
    x.patch == null
    x.minor.toString() == '[7.6.2, 7.6.6]'
  }

  def 'A release candidate that ships the JAR of a release adds no step'() {
    given:
    serve([candidate('9.9.0-rc-1', '9.9.0', 'D')] + RELEASES.findAll { it.version != '9.9.0-rc-1' })

    expect:
    breadcrumb(check(wrapperJar('D'), 'release-candidate')) == '[[9.8.0, 9.8.2]: UP-TO-DATE]'
  }

  def 'The range of a JAR that a release ships starts at that release, not at its release candidate'() {
    given:
    serve(RELEASES)

    when:
    def result = check(wrapperJar('D'), 'release-candidate')

    then:
    result.current.first == '9.8.0'
    result.current.last == '9.8.2'
  }

  def 'A broken release and a release without a wrapper checksum are left out'() {
    given:
    serve(RELEASES)

    when:
    def result = check(wrapperJar('Y'), 'current')

    then:
    result.current == null
    result.reason == 'the wrapper JAR matches no Gradle release'
    breadcrumb(result) == '[unknown -> [9.8.0, 9.8.2]]'
  }

  def 'A JAR that matches no release is reported as unknown, with the newest JAR as the step after it'() {
    given:
    serve(RELEASES)

    when:
    def result = check(wrapperJar('a JAR of our own'), 'current')

    then:
    result.enabled
    !result.failure
    result.current == null
    result.latest.toString() == '[9.8.0, 9.8.2]'
    result.updateAvailable
    breadcrumb(result) == '[unknown -> [9.8.0, 9.8.2]]'
  }

  def 'The check makes no request where it is turned off'() {
    given:
    serve(RELEASES)

    when:
    def result = check(wrapperJar('A'), 'current', false)

    then:
    requests.get() == 0
    !result.enabled
    result.reason == 'update check disabled'
    breadcrumb(result) == null
  }

  def 'The check makes no request where the build has no wrapper JAR'() {
    given:
    serve(RELEASES)

    when:
    def result = check(new File(folder.root, 'absent.jar'), 'current')

    then:
    requests.get() == 0
    !result.enabled
    result.reason == 'no wrapper JAR at gradle/wrapper/gradle-wrapper.jar'
    breadcrumb(result) == null
  }

  def 'A versions API that answers with an error is a failure'() {
    given:
    server.createContext('/all') { HttpExchange exchange ->
      exchange.sendResponseHeaders(503, -1)
      exchange.close()
    }

    when:
    def result = check(wrapperJar('A'), 'current')

    then:
    result.enabled
    result.failure
    !result.reason.empty
    result.checksum == checksum('A')
    !result.updateAvailable
    breadcrumb(result) == null
  }
}
