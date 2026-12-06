import groovy.json.JsonOutput
import groovy.json.JsonSlurper

// The README's precedence rule: a value written in the POM's <configuration> wins over a -D user property.
// test.properties passes -Ddak.failOnUnused=true and -Ddak.outputDirectory=probe-override; the POM sets
// <failOnUnused>false</failOnUnused> and <outputDirectory>audit-results</outputDirectory>.
// The same project fails in the fail-on-unused IT, where the POM says true.
def reportFile = new File(basedir, 'audit-results/report.json')
assert reportFile.isFile() : "report.json not in the POM's literal outputDirectory: ${reportFile}"
assert !new File(basedir, 'probe-override/report.json').exists() : 'the -D outputDirectory beat the POM literal'
def report = new JsonSlurper().parse(reportFile)
def pretty = JsonOutput.prettyPrint(reportFile.text)

def d = report.dependencies.find { it.dependency == 'commons-io:commons-io' }
assert d != null : "commons-io not in report:\n${pretty}"
assert d.verdict == 'UNUSED_CANDIDATE' : "commons-io: expected UNUSED_CANDIDATE but was ${d.verdict}\n${pretty}"

// The probe directory has no POM literal, so the probe and the goal both follow -Ddak.outputDirectory.
def probes = new File(basedir, 'probe-override').listFiles({ dir, name -> name.startsWith('context-') && name.endsWith('.json') } as FilenameFilter)
assert probes != null && probes.length > 0 : 'no probe files under the -D outputDirectory'
assert !new File(basedir, 'target/dependency-analyze-kit').exists() : 'probe files went to the default directory'
// dak.enabled=true comes from the same test.properties: probe evidence read from probe-override proves it applied.
assert report.probeReports > 0 : "the goal read no probe evidence from the -D directory:\n${pretty}"

def log = new File(basedir, 'build.log')
assert log.isFile() : "build.log not found: ${log}"
assert !log.text.contains('unused dependency candidate(s)') : "the gate ran although the POM disabled it"
assert log.text.contains('BUILD SUCCESS') : 'build did not succeed'

return true
