// Unit tests for the rebuild decision of buildImage(config, image) in
// Matrix.groovy (docs/RUNS_ON_DOCKERS.md, "Rebuild logic"). When nothing
// forces a rebuild, an image is still built if the registry does not have it,
// with or without `deps:`. A similarly named tag does not count, nor does a
// tag of another repository: the tag list is read only for a reference that
// names its registry, port included. A forced rebuild skips the registry check.
// When the last check, `docker pull`, fails, a warning names the image and the
// exit code that Jenkins reports, or a fixed category when there is none; no
// other exception text reaches the log.
// Run with scripts/run_groovy_tests.sh, or with any Groovy 2.4+ from the
// repository root (bash and grep on PATH):
//   groovy tests/image_rebuild_test.groovy [path/to/Matrix.groovy]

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

// The registry holds the images in `registry`: `docker manifest inspect` and
// `docker pull` find only those. `podman search <term>` lists the tags in
// `listings[term]`, and the command's own filter runs on that list in bash.
// With `faults.manifest`, `docker manifest inspect` finds nothing. A pull of
// an image the registry lacks throws `faults.pullError`, by default what
// Jenkins throws when a command exits nonzero. Registry checks and docker
// calls are recorded in `calls`, in order, and logged warnings in `warnings`.
Map env = [:]
Set registry = [] as Set
Map listings = [:]
Map faults = [:]
List calls = []
List warnings = []
def binding = new Binding()
binding.setVariable('env', env)
binding.setVariable('currentBuild', [result: null])
binding.setVariable('error', { msg -> throw new IllegalStateException(msg.toString()) })
binding.setVariable('sh', { Map a ->
    String script = a.script.toString()
    def manifest = script =~ /^docker manifest inspect '([^']*)'$/
    if (manifest.matches()) {
        calls << 'manifest ' + manifest.group(1)
        return !faults.manifest && registry.contains(manifest.group(1)) ? 0 : 1
    }
    def search = script =~ /^podman search .* '([^']*)' 2> \/dev\/null (\| .*)$/
    if (search.matches()) {
        calls << 'search ' + search.group(1)
        def tags = "printf '%s\\n' " + (listings[search.group(1)] ?: []).collect { "'" + it + "'" }.join(' ')
        def proc = new ProcessBuilder(['bash', '-c', tags + ' ' + search.group(2)]).start()
        proc.waitForProcessOutput(new StringBuilder(), new StringBuilder())
        return proc.exitValue()
    }
    calls << 'sh ' + script
    return 1
})
def docker = new Expando()
docker.build = { img, buildArgs ->
    calls << 'build ' + img
    def built = new Expando()
    built.push = { ->
        calls << 'push ' + img
        registry << img.toString()
    }
    return built
}
docker.image = { img ->
    def pulled = new Expando()
    pulled.pull = { ->
        calls << 'pull ' + img
        if (!registry.contains(img.toString())) {
            throw faults.pullError ?: new IOException('script returned exit code 1')
        }
    }
    return pulled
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

String REPO = 'registry.example/x86_64/ub24'
String IMG = REPO + ':20261208'
String DOTTED = REPO + ':24.04'
String PORT_REPO = 'registry:5000/team/build'
String PORTED = PORT_REPO + ':ci'
// The calls for an image that the registry check did not find, then built;
// `repo` is the repository whose tags podman search lists, or null for none.
def checkedAndBuiltOf = { String img, String repo ->
    ['manifest ' + img] + (repo ? ['search ' + repo] : []) + ['pull ' + img, 'build ' + img, 'push ' + img]
}
List reused = ['manifest ' + IMG]
List reusedAfterSearch = ['manifest ' + IMG, 'search ' + REPO]
List checkedAndBuilt = checkedAndBuiltOf(IMG, REPO)
List builtUnchecked = ['build ' + IMG, 'push ' + IMG]
List deps = ['.ci/install.sh']

// One buildImage(config, image) call for an image of .ci/Dockerfile; returns
// the calls it made.
def decide = { Map opts ->
    env.clear()
    env.putAll(opts.env ?: [:])
    String url = opts.url ?: IMG
    registry.clear()
    if (opts.inRegistry) {
        registry << url
    }
    listings.clear()
    listings.putAll(opts.listings ?: [:])
    faults.clear()
    faults.manifest = opts.manifestDown ?: false
    faults.pullError = opts.pullError
    calls.clear()
    warnings.clear()
    Map image = [name: 'ub24', filename: '.ci/Dockerfile', build_args: '', url: url, deps: opts.deps]
    try {
        matrix.buildImage([logger: logger, cFiles: opts.changed ?: []], image)
    } catch (Throwable t) {
        return calls + ['threw ' + t.getClass().name + ': ' + t.message]
    }
    return new ArrayList(calls)
}
def expect = { String label, List got, List want ->
    check(label, got == want, "expected ${want}, got ${got}")
}

expect('deps:, nothing changed, image in the registry: reused',
       decide(deps: deps, changed: ['src/app.c'], inRegistry: true), reused)
expect('deps:, nothing changed, image missing from the registry: built',
       decide(deps: deps, changed: ['src/app.c'], inRegistry: false), checkedAndBuilt)
expect('deps:, a dependency changed: built without a registry check',
       decide(deps: deps, changed: ['.ci/install.sh'], inRegistry: true), builtUnchecked)
expect('deps:, the Dockerfile changed: built without a registry check',
       decide(deps: deps, changed: ['.ci/Dockerfile'], inRegistry: true), builtUnchecked)
expect('deps:, build_dockers=true: built without a registry check',
       decide(deps: deps, env: [build_dockers: 'true'], inRegistry: true), builtUnchecked)
expect('no deps:, nothing changed, image in the registry: reused',
       decide(changed: ['src/app.c'], inRegistry: true), reused)
expect('no deps:, nothing changed, image missing from the registry: built',
       decide(changed: ['src/app.c'], inRegistry: false), checkedAndBuilt)
expect('deps:, nothing changed, the registry lists only similar tags: built',
       decide(deps: deps, changed: ['src/app.c'], listings: [(REPO): ['20261208-other', '120261208']]), checkedAndBuilt)
expect('deps:, nothing changed, the registry lists the exact tag: reused',
       decide(deps: deps, changed: ['src/app.c'], listings: [(REPO): ['20261208-other', '20261208']]), reusedAfterSearch)
expect('deps:, nothing changed, the registry lists 24x04 for 24.04: built',
       decide(deps: deps, changed: ['src/app.c'], url: DOTTED, listings: [(REPO): ['24x04']]), checkedAndBuiltOf(DOTTED, REPO))
expect('deps:, nothing changed, registry port, only an unrelated registry:latest: built',
       decide(deps: deps, changed: ['src/app.c'], url: PORTED, listings: ['registry': ['latest'], (PORT_REPO): ['ci-old']]),
       checkedAndBuiltOf(PORTED, PORT_REPO))
expect('deps:, nothing changed, registry port, the repository lists the tag: reused',
       decide(deps: deps, changed: ['src/app.c'], url: PORTED, listings: [(PORT_REPO): ['ci']]),
       ['manifest ' + PORTED, 'search ' + PORT_REPO])
expect('deps:, nothing changed, registry port and no tag, the repository lists latest: reused',
       decide(deps: deps, changed: ['src/app.c'], url: PORT_REPO, listings: [(PORT_REPO): ['latest']]),
       ['manifest ' + PORT_REPO, 'search ' + PORT_REPO])
expect('deps:, nothing changed, no registry host in the reference: built without a tag search',
       decide(deps: deps, changed: ['src/app.c'], url: 'team/build:ci', listings: ['team/build': ['ci']]),
       checkedAndBuiltOf('team/build:ci', null))
expect('deps:, nothing changed, a bare name: built without a tag search',
       decide(deps: deps, changed: ['src/app.c'], url: 'ub24:20261208', listings: ['ub24': ['20261208']]),
       checkedAndBuiltOf('ub24:20261208', null))
expect('deps:, nothing changed, no manifest, the exact pull finds the image: reused',
       decide(deps: deps, changed: ['src/app.c'], inRegistry: true, manifestDown: true),
       ['manifest ' + IMG, 'search ' + REPO, 'pull ' + IMG])
check('deps:, nothing changed, the exact pull finds the image: no warning', warnings.isEmpty(), "got ${warnings}")
// A failed pull still builds the image. Its one warning gives the exit code
// only when the message is exactly Jenkins's; any other text, such as these
// multiline, credential-like dummy values, gives the fixed category.
String NO_EXIT_CODE = 'error without an exit code'
List pullFailures = [
    ['a nonzero exit', new IOException('script returned exit code 1'), 'exit code 1'],
    ['a negative exit code', new IOException('script returned exit code -2'), 'exit code -2'],
    ['an exit code, then credential-like lines',
     new IOException('script returned exit code 1\nAuthorization: Bearer DUMMY\npassword=DUMMY'), NO_EXIT_CODE],
    ['an exit code too long for an int', new IOException('script returned exit code 12345678901'), NO_EXIT_CODE],
    ['no message', new InterruptedException(), NO_EXIT_CODE],
]
pullFailures.each { String what, Throwable error, String reason ->
    List got = decide(deps: deps, changed: ['src/app.c'], inRegistry: false, pullError: error)
    check("deps:, nothing changed, the pull fails with ${what}: built, warning '${reason}'",
          got == checkedAndBuilt && warnings == ['docker pull failed for ' + IMG + ': ' + reason],
          "got ${got} and ${warnings}")
}

println "\n${passed} passed, ${failed} failed"
if (failed || passed == 0) {
    System.exit(1)
}
