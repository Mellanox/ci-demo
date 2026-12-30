// Exercise push retries through startPipeline with recording Jenkins and Docker steps.
// Run with scripts/run_groovy_tests.sh or groovy tests/image_push_test.groovy [Matrix.groovy].
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.customizers.ImportCustomizer

class FakeEnv extends LinkedHashMap {
    Map getEnvironment() { new LinkedHashMap(this) }
}

String matrixPath = args ? args[0] : 'src/com/mellanox/cicd/Matrix.groovy'
def loader = new GroovyClassLoader(this.class.classLoader)
loader.parseClass('package com.cloudbees.groovy.cps\n@interface NonCPS {}')
loader.parseClass('package jenkins.model\nclass Jenkins {}')
// isBuildAbort identifies Jenkins interruptions and their causes by class name.
loader.parseClass('package jenkins.model\nclass CauseOfInterruption { static class UserInterruption {} }')
def interruption = loader.parseClass('''
    package org.jenkinsci.plugins.workflow.steps
    class FlowInterruptedException extends InterruptedException {
        boolean actual = true
        boolean isActualInterruption() { actual }
        def causes = [new jenkins.model.CauseOfInterruption.UserInterruption()]
    }
''')
def cc = new CompilerConfiguration()
cc.addCompilationCustomizers(new ImportCustomizer().addImports('com.cloudbees.groovy.cps.NonCPS'))

String url = 'team/build:ci'
def runPipeline = { List pushErrors ->
    def events = []
    def env = new FakeEnv(BUILD_NUMBER: '1', conf_file: 'offline.yaml')
    def hook = { name -> [run: 'probe-' + name, containerSelector: "{name: 'builder'}"] }
    def config = [job: 'offline', kubernetes: [cloud: 'offline'],
                  runs_on_dockers: [[name: 'builder', arch: 'x86_64', file: 'Dockerfile', url: url]],
                  pipeline_start: hook('start'), pipeline_stop: hook('stop'),
                  steps: ['build', 'test'].collect { [name: it, stage: it, run: 'probe-' + it] }]
    def docker = new Expando()
    int attempt = 0
    docker.build = { name, opts ->
        events << 'build ' + name
        new Expando(push: { ->
            events << 'push'
            if (attempt < pushErrors.size()) {
                throw pushErrors[attempt++]
            }
        })
    }

    def ctx = new Binding([env: env, docker: docker, currentBuild: [:], scm: 'offline', POD_LABEL: 'pod',
                           pwd: { '/offline' }, fileExists: { true }, checkout: { [:] }, stash: {}, unstash: {},
                           echo: {}, merge: {}, kubernetesAgent: {}, nonresumable: {}, containerTemplate: { it },
                           error: { msg -> throw new IllegalStateException(msg.toString()) },
                           sleep: { opts -> events << "wait ${opts.time} ${opts.unit}".toString() }])
    ['node', 'stage', 'timestamps', 'timeout', 'retry', 'container', 'withEnv', 'withCredentials'].each {
        ctx.setVariable(it, { Object[] a -> a[-1].call() })
    }
    def podImage
    ctx.setVariable('podTemplate', { Map spec, Closure body ->
        podImage = spec.containers.find { it.name != 'jnlp' }.image
        try {
            body()
        } finally {
            podImage = null
        }
    })
    // Observe the original error before startPipeline converts it to a pipeline failure.
    def branchError = null
    ctx.setVariable('parallel', { Map branches ->
        try {
            branches.values().findAll { it instanceof Closure }.each { it.call() }
        } catch (Exception e) {
            branchError = e
            throw e
        }
    })
    ctx.setVariable('sh', { a ->
        if (a instanceof Map && a.label == 'Detect shell') return '#!/bin/sh'
        def cmd = (a instanceof Map ? a.script : a).toString()
        if (cmd.startsWith('test -x ')) return 1
        if (cmd.startsWith('#!/bin/sh\nprobe-')) {
            assert podImage == url
            events << cmd.readLines().last().substring('probe-'.length())
        }
        return 0
    })
    def matrix = new GroovyShell(loader, ctx, cc).parse(new File(matrixPath))
    matrix.metaClass.loadConfigFile = { path, log -> config }
    matrix.metaClass.getChangedFilesList = { cfg -> ['Dockerfile'] }
    def failure = null
    try {
        matrix.startPipeline('offline')
    } catch (IllegalStateException e) {
        failure = e.message
    }
    [events: events, status: config.env.pipeline_status, failure: failure, branchError: branchError]
}

def userAbort = interruption.newInstance()
def scriptAbort = interruption.newInstance()
scriptAbort.causes = []
def upstreamAbort = interruption.newInstance()
upstreamAbort.causes = [loader.parseClass('''
    package org.jenkinsci.plugins.workflow.support.steps.build
    class BuildTriggerCancelledCause {}
''').newInstance()]
def nonAbort = interruption.newInstance()
nonAbort.actual = false
def otherCause = interruption.newInstance()
otherCause.causes = [new Object()]
def ordinary = new IOException('registry unavailable')
def retryPush = ['wait 10 SECONDS', 'push']
def first = ['build ' + url, 'push']
def completed = ['start', 'build', 'test', 'stop']
int passed = 0
int failed = 0
def check = { String label, List errors, List expected, Closure verify ->
    def result = runPipeline(errors)
    if (result.events == expected && verify(result)) {
        println 'PASS ' + label
        passed++
    } else {
        println "FAIL ${label}: expected ${expected}, got ${result}"
        failed++
    }
}
def success = { !it.failure && it.status == 'SUCCESS' }
def cancelled = { reason ->
    return { result -> result.branchError.is(reason) && result.failure && result.status == 'FAILURE' }
}

check('first push succeeds', [], first + completed, success)
check('ordinary error retries once', [ordinary], first + retryPush + completed, success)
check('third push succeeds after two errors', [ordinary] * 2, first + retryPush * 2 + completed, success)
check('ordinary errors exhaust retries', [ordinary] * 3, first + retryPush * 2 + ['stop']) {
    it.status == 'FAILURE' && it.failure?.contains("Failed to push '${url}' after 3 attempts")
}
check('interruption with isActualInterruption=false still retries', [nonAbort], first + retryPush + completed, success)
check('interruption with another cause still retries', [otherCause], first + retryPush + completed, success)
check('user cancellation stops the first push', [userAbort], first + ['stop'], cancelled(userAbort))
check('script cancellation without a cause stops the first push', [scriptAbort], first + ['stop'], cancelled(scriptAbort))
check('upstream cancellation stops a retry', [ordinary, upstreamAbort], first + retryPush + ['stop'], cancelled(upstreamAbort))
check('user cancellation on the last attempt escapes unchanged',
      [ordinary, ordinary, userAbort], first + retryPush * 2 + ['stop'], cancelled(userAbort))

println "\n${passed} passed, ${failed} failed"
if (failed || passed == 0) {
    System.exit(1)
}
