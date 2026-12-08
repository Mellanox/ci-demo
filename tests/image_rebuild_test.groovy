// Unit tests for the rebuild decision of buildImage(config, image) in
// Matrix.groovy (docs/RUNS_ON_DOCKERS.md, "Rebuild logic"). When nothing
// forces a rebuild, an image is still built if the registry does not have it,
// with or without `deps:`; a similarly named tag does not count. A forced
// rebuild skips the registry check.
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
// `docker pull` find only those. `podman search` lists the tags in `listing`,
// and the command's own filter runs on that list in bash. Registry checks and
// docker calls are recorded in `calls`, in order.
Map env = [:]
Set registry = [] as Set
List listing = []
List calls = []
def binding = new Binding()
binding.setVariable('env', env)
binding.setVariable('currentBuild', [result: null])
binding.setVariable('error', { msg -> throw new IllegalStateException(msg.toString()) })
binding.setVariable('sh', { Map a ->
    String script = a.script.toString()
    def manifest = script =~ /^docker manifest inspect '([^']*)'$/
    if (manifest.matches()) {
        calls << 'manifest ' + manifest.group(1)
        return registry.contains(manifest.group(1)) ? 0 : 1
    }
    def search = script =~ /^podman search .* '([^']*)' 2> \/dev\/null (\| .*)$/
    if (search.matches()) {
        calls << 'search ' + search.group(1)
        def tags = "printf '%s\\n' " + listing.collect { "'" + it + "'" }.join(' ')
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
            throw new IllegalStateException('no such image ' + img)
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
logger.warn = { m -> }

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
String DOTTED = 'registry.example/x86_64/ub24:24.04'
// The calls for an image that the registry check did not find, then built.
def checkedAndBuiltOf = { String img ->
    ['manifest ' + img, 'search ' + img.split(':')[0], 'pull ' + img, 'build ' + img, 'push ' + img]
}
List reused = ['manifest ' + IMG]
List reusedAfterSearch = ['manifest ' + IMG, 'search registry.example/x86_64/ub24']
List checkedAndBuilt = checkedAndBuiltOf(IMG)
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
    listing.clear()
    listing.addAll(opts.listing ?: [])
    calls.clear()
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
       decide(deps: deps, changed: ['src/app.c'], listing: ['20261208-other', '120261208']), checkedAndBuilt)
expect('deps:, nothing changed, the registry lists the exact tag: reused',
       decide(deps: deps, changed: ['src/app.c'], listing: ['20261208-other', '20261208']), reusedAfterSearch)
expect('deps:, nothing changed, the registry lists 24x04 for 24.04: built',
       decide(deps: deps, changed: ['src/app.c'], url: DOTTED, listing: ['24x04']), checkedAndBuiltOf(DOTTED))

println "\n${passed} passed, ${failed} failed"
if (failed || passed == 0) {
    System.exit(1)
}
