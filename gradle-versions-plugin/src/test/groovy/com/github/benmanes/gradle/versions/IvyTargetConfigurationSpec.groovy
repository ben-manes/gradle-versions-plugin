package com.github.benmanes.gradle.versions

import static org.gradle.testkit.runner.TaskOutcome.SUCCESS

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import spock.lang.Issue
import spock.lang.Specification

final class IvyTargetConfigurationSpec extends Specification {
  @Rule final TemporaryFolder testProjectDir = new TemporaryFolder()

  @Issue('https://github.com/ben-manes/gradle-versions-plugin/issues/573')
  def 'Query an Ivy module through the configuration the dependency targets'() {
    given:
    def ivyRepoUrl = getClass().getResource('/ivy/').toURI()
    testProjectDir.newFile('build.gradle') <<
      """
        plugins {
          id 'java-library'
          id 'io.github.ben-manes.versions'
        }

        repositories {
          ivy {
            url '${ivyRepoUrl}'
            patternLayout {
              ivy '[organisation]/[module]/[revision]/ivy.xml'
              artifact '[organisation]/[module]/[revision]/[artifact]-[revision].[ext]'
            }
          }
        }

        dependencies {
          implementation('com.example:ivy-widget:1.0') {
            targetConfiguration = 'compile'
          }
        }
      """.stripIndent()

    when:
    def result = TestKitRunner.create()
      .withProjectDir(testProjectDir.root)
      .withArguments('dependencyUpdates')
      .withPluginClasspath()
      .build()

    then:
    // The module declares no `default` configuration, so a query that dropped the target
    // configuration would fail to resolve rather than find the later version.
    result.output.contains('com.example:ivy-widget [1.0 -> 2.0]')
    !result.output.contains('Failed to determine the latest version')
    result.task(':dependencyUpdates').outcome == SUCCESS
  }
}
