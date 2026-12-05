import groovy.json.JsonSlurper

def report = new JsonSlurper().parse(new File(basedir, 'target/dependency-analyze-kit/report.json'))
assert report.probeReports > 0 : report
def migration = report.dependencies.find { it.dependency == 'org.liquibase:liquibase-core' }
assert migration.verdict == 'IGNORED' : migration
assert migration.summary.contains('startup migrations') : migration
// no project bean uses the DataSource: only the migration does, and that keeps the JDBC starter
def jdbc = report.dependencies.find { it.dependency == 'org.springframework.boot:spring-boot-starter-jdbc' }
assert jdbc.verdict == 'USED_BEAN' : jdbc
assert jdbc.summary.contains("used by startup bean 'liquibase'") : jdbc
assert report.analysis.status == 'COMPLETE' : report.analysis
return true
