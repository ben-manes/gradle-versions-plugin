package com.github.benmanes.gradle.versions

import static org.gradle.testkit.runner.TaskOutcome.SUCCESS

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.xml.XmlParser
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import spock.lang.IgnoreIf
import spock.lang.Issue
import spock.lang.Specification
import spock.lang.Unroll

/**
 * A specification for the wrapper line of the report, against a versions API served in process so
 * that no spec depends on the releases Gradle has published.
 */
@Issue('https://github.com/ben-manes/gradle-versions-plugin/issues/448')
final class GradleWrapperUpdateSpec extends Specification {
  @Rule final TemporaryFolder testProjectDir = new TemporaryFolder()
  private final AtomicInteger requests = new AtomicInteger()
  private HttpServer server

  def 'setup'() {
    def releases = [
      release('9.9.0-rc-1', 'C', [rcFor: '9.9.0']),
      release('9.8.2', 'B'),
      release('9.8.1', 'B'),
      release('9.8.0', 'A'),
      release('9.7.1', 'A'),
    ]
    server = HttpServer.create(new InetSocketAddress(InetAddress.loopbackAddress, 0), 0)
    server.createContext('/all') { HttpExchange exchange ->
      requests.incrementAndGet()
      def bytes = JsonOutput.toJson(releases).getBytes('UTF-8')
      exchange.sendResponseHeaders(200, bytes.length)
      exchange.responseBody.withStream { it.write(bytes) }
    }
    server.start()
  }

  def 'cleanup'() {
    server?.stop(0)
  }

  private static Map<String, Object> release(String version, String jar, Map<String, Object> overrides = [:]) {
    return [version: version, snapshot: false, broken: false, rcFor: '', milestoneFor: '',
            wrapperChecksum: checksum(jar)] + overrides
  }

  private static String checksum(String jar) {
    return MessageDigest.getInstance('SHA-256').digest(jar.getBytes('UTF-8')).encodeHex().toString()
  }

  /** Writes the wrapper JAR where the `wrapper` task does, under the root project. */
  private void writeWrapperJar(String jar) {
    def file = new File(testProjectDir.root, 'gradle/wrapper/gradle-wrapper.jar')
    file.parentFile.mkdirs()
    file.bytes = jar.getBytes('UTF-8')
  }

  private void writeBuild(String configured = '') {
    testProjectDir.newFile('settings.gradle') << "rootProject.name = 'wrapped'"
    testProjectDir.newFile('build.gradle') <<
      """
        plugins {
          id 'io.github.ben-manes.versions'
        }

        dependencyUpdates {
          checkForGradleUpdate = false
          gradleVersionsApiBaseUrl = 'http://${server.address.hostString}:${server.address.port}/'
          ${configured}
        }
      """.stripIndent()
  }

  private def run(String... arguments) {
    return TestKitRunner.create()
      .withProjectDir(testProjectDir.root)
      .withArguments(arguments)
      .withPluginClasspath()
      .build()
  }

  @Unroll
  def 'The wrapper is reported on the #channel channel as #expected'() {
    given:
    writeWrapperJar('A')
    writeBuild(configured)

    when:
    def result = run('dependencyUpdates')

    then:
    result.task(':dependencyUpdates').outcome == SUCCESS
    result.output.contains("""Gradle ${channel} updates:
      | - Wrapper: ${expected}
      |""".stripMargin().replace('\r', '').replace('\n', System.lineSeparator()))
    !result.output.contains(' - Gradle:')
    requests.get() == 1

    where: 'the channel follows gradleReleaseChannel, and so rejectPreReleases where that is not set'
    channel             | configured                                  || expected
    'release-candidate' | ''                                          || '[[9.7.1, 9.8.0] -> [9.8.1, 9.8.2] -> 9.9.0-rc-1]'
    'current'           | 'rejectPreReleases = true'                  || '[[9.7.1, 9.8.0] -> [9.8.1, 9.8.2]]'
    'current'           | "gradleReleaseChannel = 'current'"          || '[[9.7.1, 9.8.0] -> [9.8.1, 9.8.2]]'
    'nightly'           | "gradleReleaseChannel = 'nightly'"          || '[[9.7.1, 9.8.0] -> [9.8.1, 9.8.2] -> 9.9.0-rc-1]'
  }

  def 'A wrapper JAR of the newest release is up to date'() {
    given:
    writeWrapperJar('B')
    writeBuild("gradleReleaseChannel = 'current'")

    when:
    def result = run('dependencyUpdates')

    then:
    result.output.contains(' - Wrapper: [[9.8.1, 9.8.2]: UP-TO-DATE]')
  }

  def 'The wrapper is written to the JSON, XML and HTML reports'() {
    given:
    writeWrapperJar('A')
    writeBuild("gradleReleaseChannel = 'current'\n  outputFormatter = 'json,xml,html'")
    def reports = new File(testProjectDir.root, 'build/dependencyUpdates')

    when:
    def result = run('dependencyUpdates')
    def json = new JsonSlurper().parse(new File(reports, 'report.json')).gradle.wrapper
    def xml = new XmlParser().parse(new File(reports, 'report.xml')).gradle.wrapper[0]
    def html = new File(reports, 'report.html').text

    then:
    result.task(':dependencyUpdates').outcome == SUCCESS
    json == [
      enabled: true,
      checksum: checksum('A'),
      current: [first: '9.7.1', last: '9.8.0'],
      patch: null,
      minor: null,
      latest: [first: '9.8.1', last: '9.8.2'],
      releaseCandidate: null,
      nightly: null,
      isUpdateAvailable: true,
      isFailure: false,
      reason: '',
    ]

    and: 'an absent step is left out of the XML report'
    xml.enabled.text() == 'true'
    xml.checksum.text() == checksum('A')
    xml.current.first.text() == '9.7.1'
    xml.current.last.text() == '9.8.0'
    xml.latest.first.text() == '9.8.1'
    xml.latest.last.text() == '9.8.2'
    xml.patch.isEmpty()
    xml.isUpdateAvailable.text() == 'true'
    xml.isFailure.text() == 'false'

    and:
    html.contains('<h2>Gradle current updates</h2>')
    html.contains('<p>Wrapper: [[<a target="_blank" href="https://docs.gradle.org/9.7.1/release-notes.html">9.7.1</a>, ')
  }

  @Unroll
  def 'The check makes no request where it is turned off #description'() {
    given:
    writeWrapperJar('A')
    writeBuild(configured)

    when:
    def result = run(['dependencyUpdates'] + arguments as String[])

    then:
    result.task(':dependencyUpdates').outcome == SUCCESS
    !result.output.contains('Wrapper:')
    !result.output.contains('updates:')
    requests.get() == 0

    where:
    description              | configured                            | arguments
    'in the build script'    | 'checkForGradleWrapperUpdate = false' | []
    'on the command line'    | ''                                    | ['--no-check-for-gradle-wrapper-update']
  }

  def 'The command line option turns on a check that the build script turns off'() {
    given:
    writeWrapperJar('A')
    writeBuild("checkForGradleWrapperUpdate = false\n  gradleReleaseChannel = 'current'")

    when:
    def result = run('dependencyUpdates', '--check-for-gradle-wrapper-update')

    then:
    result.output.contains(' - Wrapper: [[9.7.1, 9.8.0] -> [9.8.1, 9.8.2]]')
  }

  def 'The check makes no request where the build has no wrapper JAR'() {
    given:
    writeBuild()

    when:
    def result = run('dependencyUpdates')

    then:
    result.task(':dependencyUpdates').outcome == SUCCESS
    !result.output.contains('Wrapper:')
    requests.get() == 0
  }

  def 'The wrapper JAR is read under the root project when the report is asked for from it'() {
    given: 'a subproject, which the wrapper JAR is not under'
    writeWrapperJar('A')
    writeBuild("gradleReleaseChannel = 'current'")
    new File(testProjectDir.root, 'settings.gradle') << "\ninclude 'app'"
    new File(testProjectDir.root, 'app').mkdirs()
    new File(testProjectDir.root, 'app/build.gradle') << "apply plugin: 'java'"

    when:
    def result = run('dependencyUpdates')

    then:
    result.output.contains(' - Wrapper: [[9.7.1, 9.8.0] -> [9.8.1, 9.8.2]]')
  }

  def 'The report reads the wrapper again from a configuration cache entry'() {
    given:
    writeWrapperJar('A')
    writeBuild("gradleReleaseChannel = 'current'")

    when: 'the build runs twice, the JAR replaced in between'
    def first = run('dependencyUpdates', '--configuration-cache')
    writeWrapperJar('B')
    def second = run('dependencyUpdates', '--configuration-cache')

    then:
    first.output.contains(' - Wrapper: [[9.7.1, 9.8.0] -> [9.8.1, 9.8.2]]')
    second.output.contains('Configuration cache entry reused.')
    second.output.contains(' - Wrapper: [[9.8.1, 9.8.2]: UP-TO-DATE]')
  }

  @IgnoreIf({ !GradleVersions.drivenBy(GradleVersions.CURRENT) })
  def 'A newer wrapper JAR is reported as a problem'() {
    given:
    writeWrapperJar('A')
    writeBuild("gradleReleaseChannel = 'release-candidate'\n  outputFormatter = 'problems'")

    when:
    def result = TestKitRunner.create()
      .withGradleVersion(GradleVersions.CURRENT)
      .withProjectDir(testProjectDir.root)
      .withArguments('dependencyUpdates', '--warning-mode', 'all')
      .withPluginClasspath()
      .build()

    then:
    result.task(':dependencyUpdates').outcome == SUCCESS
    result.output.contains(
      """Problem found: Outdated Gradle wrapper (id: dependency-updates:gradle-wrapper)
      |  Gradle wrapper [[9.7.1, 9.8.0] -> [9.8.1, 9.8.2] -> 9.9.0-rc-1]
      |    Possible solutions:
      |      1. Upgrade the Gradle wrapper to [9.8.1, 9.8.2], the latest release.
      |      2. Upgrade the Gradle wrapper to 9.9.0-rc-1, the latest release candidate.""".stripMargin().replace('\r', '').replace('\n', System.lineSeparator()))
  }
}
