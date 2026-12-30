// Unit tests for the image push retry of buildImage(img, filename, extra_args,
// config, image) in Matrix.groovy. A failed push is retried 10 seconds later,
// for at most 3 attempts in all, and then the build fails. The retry warning
// and the failure message name the image and the exit code that Jenkins
// reports, or a fixed category when there is none; no other exception text
// reaches the log.
// Run with scripts/run_groovy_tests.sh, or with any Groovy 2.4+ from the
// repository root:
//   groovy tests/image_push_retry_test.groovy [path/to/Matrix.groovy]

import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.customizers.ImportCustomizer

String matrixPath = args.length > 0 ? args[0] : 'src/com/mellanox/cicd/Matrix.groovy'

// Stubs for the Jenkins classes that Matrix.groovy needs at compile time.
def gcl = new GroovyClassLoader(this.class.classLoader)
[
    'com.cloudbees.groovy.cps.NonCPS': 'package com.cloudbees.groovy.cps\nimport java.lang.annotation.*\n@Retention(RetentionPolicy.RUNTIME) @interface NonCPS {}',
    'jenkins.model.Jenkins': 'package jenkins.model\nclass Jenkins {}',
].each { name, src ->
    try {
        gcl.loadClass(name)
    } catch (ClassNotFoundException e) {
        gcl.parseClass(src)
    }
}
def cc = new CompilerConfiguration()
def imports = new ImportCustomizer()
imports.addImports('com.cloudbees.groovy.cps.NonCPS')
cc.addCompilationCustomizers(imports)

// Push attempt n throws pushErrors[n - 1], and succeeds once the list runs
// out. The build, pushes, sleeps and error() are recorded in `calls`, in
// order, and logged warnings in `warnings`.
List pushErrors = []
List calls = []
List warnings = []
Map build = [result: null]
def binding = new Binding()
binding.setVariable('env', [:])
binding.setVariable('currentBuild', build)
binding.setVariable('error', { msg ->
    calls << 'error ' + msg
    throw new IllegalStateException(msg.toString())
})
binding.setVariable('sleep', { Map a -> calls << 'sleep ' + a.time + ' ' + a.unit })
def docker = new Expando()
docker.build = { img, buildArgs ->
    calls << 'build ' + img
    int pushCount = 0
    def built = new Expando()
    built.push = { ->
        calls << 'push ' + img
        pushCount++
        if (pushCount <= pushErrors.size()) {
            throw pushErrors[pushCount - 1]
        }
    }
    return built
}
binding.setVariable('docker', docker)
def matrix = new GroovyShell(gcl, binding, cc).parse(new File(matrixPath))

def logger = new Expando()
logger.debug = { m -> }
logger.info = { m -> }
logger.trace = { level, m -> }
logger.warn = { m -> warnings << m.toString() }

int passed = 0
int failed = 0
def check = { String label, ok, detail = '' ->
    if (ok) {
        passed++
        println 'PASS ' + label
    } else {
        failed++
        println 'FAIL ' + label + (detail ? ' -- ' + detail : '')
    }
}

String IMG = 'registry.example/x86_64/ub24:20261208'
String NO_EXIT_CODE = 'error without an exit code'

// One buildImage call whose push attempts throw `errors` in turn.
def buildAndPush = { List errors ->
    pushErrors.clear()
    pushErrors.addAll(errors)
    calls.clear()
    warnings.clear()
    build.result = null
    Map image = [name: 'ub24', filename: '.ci/Dockerfile', build_args: '', url: IMG]
    try {
        matrix.buildImage(IMG, '.ci/Dockerfile', '', [logger: logger], image)
    } catch (IllegalStateException e) {
        // error() failed the build, as recorded in `calls`.
    } catch (Throwable t) {
        calls << 'threw ' + t.getClass().name + ': ' + t.message
    }
    return [calls: calls.collect { it.toString() }, warnings: new ArrayList(warnings), result: build.result]
}
// What Jenkins's sh step throws when the command exits nonzero.
def exited = { code -> new IOException('script returned exit code ' + code) }
// The calls for `n` push attempts, 10 seconds apart, after the build.
def attemptCalls = { int n ->
    ['build ' + IMG] + (1..n).collect { i -> (i > 1 ? ['sleep 10 SECONDS'] : []) + ['push ' + IMG] }.flatten()
}
def retrying = { int attempt, String reason ->
    "Docker push attempt ${attempt}/3 failed for ${IMG}: ${reason}. Retrying...".toString()
}
def failure = { String reason ->
    "error docker push failed with msg: Failed to push '${IMG}' after 3 attempts. Last error: ${reason}".toString()
}
def expect = { String label, Map got, Map want ->
    check(label, got == want, "expected ${want}, got ${got}")
}

expect('the first push succeeds: one attempt, no warning',
       buildAndPush([]), [calls: attemptCalls(1), warnings: [], result: null])
expect('the first push exits 1: retried, warning "exit code 1"',
       buildAndPush([exited(1)]), [calls: attemptCalls(2), warnings: [retrying(1, 'exit code 1')], result: null])
expect('the first two pushes fail: the third attempt pushes',
       buildAndPush([exited(1), exited(2)]),
       [calls: attemptCalls(3), warnings: [retrying(1, 'exit code 1'), retrying(2, 'exit code 2')], result: null])
expect('every push fails: 3 attempts, then the build fails with the last exit code',
       buildAndPush([exited(1), exited(2), exited(3), exited(4)]),
       [calls: attemptCalls(3) + [failure('exit code 3')],
        warnings: [retrying(1, 'exit code 1'), retrying(2, 'exit code 2')], result: 'FAILURE'])

// Each push fails with the same error. The warnings and the failure give the
// exit code only when the message is exactly Jenkins's; any other text, such
// as these multiline, credential-like dummy values, gives the fixed category.
List pushFailures = [
    ['a negative exit code', exited(-2), 'exit code -2'],
    ['an exit code as long as an int', exited(-1073741819), 'exit code -1073741819'],
    ['an exit code too long for an int', exited(12345678901), NO_EXIT_CODE],
    ['an exit code, then credential-like lines',
     new IOException('script returned exit code 1\nAuthorization: Bearer DUMMY\npassword=DUMMY'), NO_EXIT_CODE],
    ['text before an exit code', new IOException('ERROR: script returned exit code 1'), NO_EXIT_CODE],
    ['no message', new IOException(), NO_EXIT_CODE],
]
pushFailures.each { String what, Throwable thrown, String reason ->
    expect("every push fails with ${what}: warnings and failure say '${reason}'",
           buildAndPush([thrown, thrown, thrown]),
           [calls: attemptCalls(3) + [failure(reason)],
            warnings: [retrying(1, reason), retrying(2, reason)], result: 'FAILURE'])
}
Map leaked = buildAndPush([new IOException('script returned exit code 1\nAuthorization: Bearer DUMMY\npassword=DUMMY')] * 3)
check('no credential-like dummy text reaches a warning or the failure',
      !(leaked.calls + leaked.warnings).any { it.contains('DUMMY') }, "got ${leaked}")

println "\n${passed} passed, ${failed} failed"
if (failed || passed == 0) {
    System.exit(1)
}
