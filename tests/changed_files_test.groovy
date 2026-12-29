// Unit tests for getChangedFilesList() and buildImage(config, image) in
// Matrix.groovy, which decide whether an image with a `file:` key is rebuilt
// (docs/RUNS_ON_DOCKERS.md). Each case runs the function's own git commands in
// a temporary clone, then the image decision with recording docker calls. A
// branch that is behind its target must not rebuild for the target's changes,
// a change it makes must still rebuild, and a PR whose changes cannot be known
// must not guess. A failed step leaves the changes unknown, and an abort still
// stops the build.
// Run with scripts/run_groovy_tests.sh, or with any Groovy 2.4+ and git from
// the repository root:
//   groovy tests/changed_files_test.groovy [path/to/Matrix.groovy]

import java.nio.file.Files
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.customizers.ImportCustomizer

class BuildFailure extends RuntimeException {
    BuildFailure(String msg) { super(msg) }
}

List exec(File dir, List cmd) {
    def proc = new ProcessBuilder(cmd.collect { it.toString() }).directory(dir).start()
    def out = new StringBuilder()
    def err = new StringBuilder()
    proc.waitForProcessOutput(out, err)
    return [proc.exitValue(), out.toString(), err.toString()]
}

String git(File dir, String... argv) {
    List cmd = ['git', '-c', 'user.name=ci-demo-test', '-c', 'user.email=ci-demo-test@example.com',
                '-c', 'init.defaultBranch=master', '-c', 'advice.detachedHead=false']
    cmd.addAll(argv.toList())
    def r = exec(dir, cmd)
    if (r[0] != 0) {
        throw new IllegalStateException("git ${argv.join(' ')} failed in ${dir}: ${r[2]}")
    }
    return r[1].trim()
}

String commit(File repo, Map files, String msg) {
    files.each { path, text ->
        def f = new File(repo, path)
        f.parentFile.mkdirs()
        f.text = text
        git(repo, 'add', path)
    }
    git(repo, 'commit', '-q', '-m', msg)
    return git(repo, 'rev-parse', 'HEAD')
}

String matrixPath = args.length > 0 ? args[0] : 'src/com/mellanox/cicd/Matrix.groovy'

// Stubs for the Jenkins classes that Matrix.groovy needs at compile time, and
// for the exception that a user's abort throws into the running step.
def gcl = new GroovyClassLoader(this.class.classLoader)
[
    'com.cloudbees.groovy.cps.NonCPS': 'package com.cloudbees.groovy.cps\nimport java.lang.annotation.*\n@Retention(RetentionPolicy.RUNTIME) @interface NonCPS {}',
    'jenkins.model.Jenkins': 'package jenkins.model\nclass Jenkins {}',
    'jenkins.model.CauseOfInterruption': 'package jenkins.model\nclass CauseOfInterruption {\n static class UserInterruption {}\n}',
    'org.jenkinsci.plugins.workflow.steps.FlowInterruptedException': 'package org.jenkinsci.plugins.workflow.steps\nclass FlowInterruptedException extends InterruptedException {\n List causes = [new jenkins.model.CauseOfInterruption.UserInterruption()]\n boolean isActualInterruption() { true }\n}',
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

// The `sh` step runs its script with bash in the current case's clone; the
// registry checks answer from `registryHasImage`. `docker` records its calls.
// With `fault` set, a script that starts with `fault.prefix` throws instead:
// in each call (kind `step`), only when its output is read (`read`), or as a
// user's abort (`abort`).
File cwd = null
List commands = []
Map env = [:]
boolean registryHasImage = true
Map fault = null
List dockerCalls = []
def binding = new Binding()
binding.setVariable('env', env)
binding.setVariable('currentBuild', [result: null])
binding.setVariable('error', { msg -> throw new BuildFailure(msg.toString()) })
binding.setVariable('sh', { Map a ->
    String script = a.script.toString()
    commands << script
    if (fault != null && script.startsWith(fault.prefix) && (fault.kind != 'read' || a.returnStdout)) {
        if (fault.kind == 'abort') {
            throw gcl.loadClass('org.jenkinsci.plugins.workflow.steps.FlowInterruptedException').newInstance()
        }
        throw new IllegalStateException('step failed: ' + script)
    }
    if (script.startsWith('docker manifest inspect')) {
        return registryHasImage ? 0 : 1
    }
    if (script.startsWith('podman search')) {
        return 1
    }
    def r = exec(cwd, ['bash', '-c', script])
    if (a.returnStatus) {
        return r[0]
    }
    if (r[0] != 0) {
        throw new IllegalStateException("script returned exit code ${r[0]}")
    }
    return a.returnStdout ? r[1] : null
})
def docker = new Expando()
docker.build = { img, buildArgs ->
    dockerCalls << 'build ' + img
    def built = new Expando()
    built.push = { -> dockerCalls << 'push ' + img }
    return built
}
docker.image = { img ->
    def pulled = new Expando()
    pulled.pull = { ->
        if (!registryHasImage) {
            throw new IllegalStateException('no such image')
        }
        dockerCalls << 'pull ' + img
    }
    return pulled
}
binding.setVariable('docker', docker)
def matrix = new GroovyShell(gcl, binding, cc).parse(new File(matrixPath))

List warnings = []
def logger = new Expando()
logger.debug = { String m -> }
logger.info = { String m -> }
logger.trace = { level, m -> }
logger.warn = { String m -> warnings << m }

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

// Runs buildImage(config, image) for an image of `.ci/Dockerfile`: `exists`
// and `missing` say whether the registry has it, `deps` adds a dependency on
// `.ci/install.sh`, `forced` sets build_dockers=true. Returns the outcome:
// build, none or reject.
def build = { List cFiles, Map vars, String how ->
    env.clear()
    env.putAll(vars)
    if (how == 'forced') {
        env.build_dockers = 'true'
    }
    registryHasImage = how != 'missing'
    dockerCalls.clear()
    Map image = [name: 'test', filename: '.ci/Dockerfile', build_args: '', url: 'registry.example/test:1',
                 deps: how == 'deps' ? ['.ci/install.sh'] : null]
    String outcome
    String message = ''
    try {
        matrix.buildImage([logger: logger, cFiles: cFiles], image)
        if (dockerCalls.contains('build ' + image.url) && dockerCalls.contains('push ' + image.url)) {
            outcome = 'build'
        } else {
            outcome = dockerCalls.any { it.startsWith('build ') || it.startsWith('push ') } ? 'partial' : 'none'
        }
    } catch (BuildFailure e) {
        message = e.message
        boolean ours = message.contains('Unable to tell whether this PR changes .ci/Dockerfile')
        outcome = dockerCalls.any { it.startsWith('build ') } || !ours ? 'other failure' : 'reject'
    } catch (Throwable t) {
        outcome = 'error'
        message = t.getClass().name + ': ' + t.message
    }
    return [outcome: outcome, calls: new ArrayList(dockerCalls), message: message]
}

println 'Using ' + exec(new File('.'), ['git', '--version'])[1].trim()
File root = Files.createTempDirectory('ci-demo-changed-files').toFile()
try {
    // History: master has B then T (T changes the image files). Each other
    // branch is named after what it models.
    File up = new File(root, 'upstream')
    up.mkdirs()
    git(up, 'init', '-q')
    String B = commit(up, ['.ci/Dockerfile': 'FROM ubuntu:22.04\n', '.ci/install.sh': 'echo v1\n',
                           'src/app.c': 'int main(void) { return 0; }\n'], 'base')
    String T = commit(up, ['.ci/Dockerfile': 'FROM ubuntu:24.04\n', '.ci/install.sh': 'echo v2\n'],
                      'target: newer image')
    git(up, 'checkout', '-q', '-b', 'pr-code', B)
    String P1 = commit(up, ['src/app.c': 'int main(void) { return 1; }\n'], 'stale PR: code change')
    git(up, 'checkout', '-q', '-b', 'pr-update', P1)
    String P1b = commit(up, ['.ci/Dockerfile': 'FROM ubuntu:22.04\nRUN true\n'], 'stale PR: later image change')
    git(up, 'checkout', '-q', '-b', 'pr-revert', P1b)
    String P1c = commit(up, ['.ci/Dockerfile': 'FROM ubuntu:22.04\n'], 'branch: revert the image change')
    git(up, 'checkout', '-q', '-b', 'pr-docker', B)
    String P2 = commit(up, ['.ci/Dockerfile': 'FROM ubuntu:22.04\nRUN true\n'], 'stale PR: image change')
    git(up, 'checkout', '-q', '-b', 'pr-docker-more', P2)
    String P2b = commit(up, ['src/app.c': 'int main(void) { return 2; }\n'], 'stale PR: code change after its image change')
    git(up, 'checkout', '-q', '-b', 'pr-fresh', T)
    String P3 = commit(up, ['src/app.c': 'int main(void) { return 3; }\n'], 'current PR: code change')
    git(up, 'checkout', '-q', '-b', 'pr-rebased', T)
    git(up, 'cherry-pick', P1)
    String P1r = git(up, 'rev-parse', 'HEAD')
    git(up, 'checkout', '-q', '-b', 'pr-merge', T)
    git(up, 'merge', '-q', '--no-ff', '-m', 'merge stale PR into the target', 'pr-code')
    String M = git(up, 'rev-parse', 'HEAD')
    git(up, 'checkout', '-q', 'master')

    File full = new File(root, 'full')
    git(root, 'clone', '-q', up.absolutePath, full.absolutePath)
    // A clone without the target's remote-tracking ref, as a refspec that
    // fetches only PR refs leaves it.
    File noTarget = new File(root, 'no-target')
    git(root, 'clone', '-q', up.absolutePath, noTarget.absolutePath)
    git(noTarget, 'update-ref', '-d', 'refs/remotes/origin/master')
    // A clone after the target branch was moved back from T to B.
    File rewound = new File(root, 'rewound')
    git(root, 'clone', '-q', up.absolutePath, rewound.absolutePath)
    git(rewound, 'update-ref', 'refs/remotes/origin/master', B)
    // A clone too shallow to reach the merge base of the target and the PR.
    File shallow = new File(root, 'shallow')
    git(root, 'clone', '-q', '--depth', '1', '--no-single-branch', 'file://' + up.absolutePath, shallow.absolutePath)
    // Two commits deep on one PR branch and on the target: the PR's previous
    // commit is in the clone, its merge base with the target is not.
    File shallow2 = new File(root, 'shallow2')
    git(root, 'clone', '-q', '--depth', '2', '--single-branch', '--branch', 'pr-docker-more',
        'file://' + up.absolutePath, shallow2.absolutePath)
    git(shallow2, 'fetch', '-q', '--depth', '2', 'origin', '+refs/heads/master:refs/remotes/origin/master')

    // Checks the list (null: unknown, with a warning), then each named image
    // decision against its expected outcome.
    def scenario = { String label, File clone, String rev, Map vars, List expected, Map builds ->
        git(clone, 'checkout', '-q', '--detach', rev)
        cwd = clone
        env.clear()
        env.putAll(vars)
        commands.clear()
        warnings.clear()
        def result
        try {
            result = matrix.getChangedFilesList([logger: logger])
        } catch (Throwable t) {
            result = t.getClass().name + ': ' + t.message
        }
        boolean ok
        if (expected == null) {
            ok = result == null && !warnings.isEmpty()
        } else {
            ok = result instanceof List && result.collect { it.toString() }.sort() == expected.sort()
        }
        check(label + (expected == null ? ': unknown' : ': ' + expected), ok,
              "got ${result.inspect()}; commands ${commands}; warnings ${warnings}")
        builds.each { how, want ->
            def r = build(result instanceof List ? result : null, vars, how)
            check("${label}: ${how} image -> ${want}", r.outcome == want, r.toString())
        }
    }
    Map pr = [ghprbTargetBranch: 'master']
    String gone = '0123456789abcdef0123456789abcdef01234567'

    // PRs with full history: only the PR's own changes count.
    scenario('stale PR head', full, P1,
             pr + [ghprbActualCommit: P1], ['src/app.c'], [exists: 'none', deps: 'none'])
    scenario('stale PR built from its merge commit', full, M,
             pr + [ghprbActualCommit: P1], ['src/app.c'], [deps: 'none'])
    scenario('stale PR that changes the Dockerfile', full, P2,
             pr + [ghprbActualCommit: P2], ['.ci/Dockerfile'], [exists: 'build', deps: 'build'])
    scenario('up-to-date PR', full, P3,
             pr + [ghprbActualCommit: P3], ['src/app.c'], [exists: 'none'])

    // PRs without the target ref fall back to their previous build.
    scenario('no target ref, PR gained an image change since its last build', noTarget, P1b,
             pr + [ghprbActualCommit: P1b, GIT_COMMIT: P1b, GIT_PREV_COMMIT: P1], ['.ci/Dockerfile'],
             [exists: 'build'])
    scenario('no target ref, PR moved back to an older base', noTarget, P1,
             pr + [ghprbActualCommit: P1, GIT_COMMIT: P1, GIT_PREV_COMMIT: P1r], ['src/app.c'],
             [exists: 'none'])
    scenario('no target ref and no previous build, as before', noTarget, P1,
             pr + [ghprbActualCommit: P1], [], [exists: 'none', deps: 'none'])
    scenario('no target ref, previous commit not in the clone, as before', noTarget, P1,
             pr + [ghprbActualCommit: P1, GIT_COMMIT: P1, GIT_PREV_COMMIT: gone], [], [exists: 'none', deps: 'none'])

    // PRs whose clone does not reach a merge base: unknown, so no guess.
    scenario('shallow clone, stale PR', shallow, P1,
             pr + [ghprbActualCommit: P1], null,
             [exists: 'reject', deps: 'reject', missing: 'build', forced: 'build'])
    scenario('shallow clone, PR that changes the Dockerfile', shallow, P2,
             pr + [ghprbActualCommit: P2], null, [exists: 'reject', deps: 'reject', forced: 'build'])
    scenario('shallow clone, PR that changes the Dockerfile, previous build on the target', shallow, P2,
             pr + [ghprbActualCommit: P2, GIT_COMMIT: P2, GIT_PREV_COMMIT: T], null, [deps: 'reject'])
    scenario('shallow clone, repeated build of a PR that changes the Dockerfile', shallow, P2,
             pr + [ghprbActualCommit: P2, GIT_COMMIT: P2, GIT_PREV_COMMIT: P2], null, [exists: 'reject'])
    scenario('shallow clone, PR built one commit after its image change', shallow2, P2b,
             pr + [ghprbActualCommit: P2b, GIT_COMMIT: P2b, GIT_PREV_COMMIT: P2], null, [exists: 'reject'])

    // Branch builds: changes against the target plus those since the previous build.
    scenario('branch build behind the target, no previous build', full, P1,
             [:], ['src/app.c'], [exists: 'none'])
    scenario('branch build one commit after its image change', full, P2b,
             [GIT_COMMIT: P2b, GIT_PREV_COMMIT: P2], ['.ci/Dockerfile', 'src/app.c'], [exists: 'build'])
    scenario('build of the target tip', full, T,
             [GIT_COMMIT: T, GIT_PREV_COMMIT: B], ['.ci/Dockerfile', '.ci/install.sh'], [exists: 'build'])
    scenario('build after the target branch was moved back', rewound, B,
             [GIT_COMMIT: B, GIT_PREV_COMMIT: T], ['.ci/Dockerfile', '.ci/install.sh'], [exists: 'build'])
    scenario('build after another branch was moved back', full, P1,
             [GIT_COMMIT: P1, GIT_PREV_COMMIT: P1b], ['.ci/Dockerfile', 'src/app.c'], [exists: 'build'])
    scenario('build after a commit reverted the image change', full, P1c,
             [GIT_COMMIT: P1c, GIT_PREV_COMMIT: P1b], ['.ci/Dockerfile', 'src/app.c'], [deps: 'build'])
    scenario('build whose previous commit is not in the clone', full, P1,
             [GIT_COMMIT: P1, GIT_PREV_COMMIT: gone], null, [exists: 'build'])
    scenario('shallow clone, branch build without a previous build', shallow, P1,
             [:], null, [exists: 'build'])
    scenario('shallow clone, branch build one commit after its image change', shallow2, P2b,
             [GIT_COMMIT: P2b, GIT_PREV_COMMIT: P2], null, [exists: 'build'])
    scenario('shallow clone, repeated branch build after its image change', shallow2, P2b,
             [GIT_COMMIT: P2b, GIT_PREV_COMMIT: P2b], null, [exists: 'build'])
    scenario('no target ref, branch build after an image change', noTarget, P1b,
             [GIT_COMMIT: P1b, GIT_PREV_COMMIT: P1], ['.ci/Dockerfile'], [exists: 'build'])

    // GitHub-style PR refs: master has G[0] to G[12], and G[1] and G[11]
    // change the image. PR 1 forks at G[0]; PR 2 forks at G[0] and merges
    // G[6]; PR 3 forks at G[10] and makes G[11]'s image change; PR 5 forks at
    // G[0] and changes the image's dependency.
    File pulls = new File(root, 'pulls')
    pulls.mkdirs()
    git(pulls, 'init', '-q')
    List G = [commit(pulls, ['.ci/Dockerfile': 'FROM ubuntu:22.04\n', '.ci/install.sh': 'echo v1\n',
                             'src/app.c': 'int main(void) { return 0; }\n',
                             'src/lib.c': 'int lib(void) { return 0; }\n'], 'base')]
    def advance = { int to ->
        git(pulls, 'checkout', '-q', 'master')
        while (G.size() <= to) {
            int i = G.size()
            Map change = i == 1 ? ['.ci/Dockerfile': 'FROM ubuntu:24.04\n'] :
                         i == 11 ? ['.ci/Dockerfile': 'FROM ubuntu:24.04\nRUN true\n'] :
                         ['src/lib.c': "int lib(void) { return ${i}; }\n".toString()]
            G << commit(pulls, change, "target ${i}".toString())
        }
    }
    git(pulls, 'checkout', '-q', '-b', 'pr1', G[0])
    String F1 = commit(pulls, ['src/app.c': 'int main(void) { return 1; }\n'], 'PR 1: code change')
    git(pulls, 'checkout', '-q', '-b', 'pr2', G[0])
    commit(pulls, ['src/app.c': 'int main(void) { return 2; }\n'], 'PR 2: code change')
    advance(6)
    git(pulls, 'checkout', '-q', 'pr2')
    git(pulls, 'merge', '-q', '--no-ff', '-m', 'PR 2: merge the target', G[6])
    String S2 = git(pulls, 'rev-parse', 'HEAD')
    advance(10)
    git(pulls, 'checkout', '-q', '-b', 'pr3', G[10])
    String D1 = commit(pulls, ['.ci/Dockerfile': 'FROM ubuntu:24.04\nRUN true\n'], 'PR 3: image change')
    advance(12)
    git(pulls, 'checkout', '-q', '-b', 'pr5', G[0])
    String F5 = commit(pulls, ['.ci/install.sh': 'echo v5\n'], 'PR 5: dependency change')
    // refs/pull/N/merge: the target's tip merged with the PR head.
    Map merges = [:]
    [1: F1, 2: S2, 3: D1, 5: F5].each { n, h ->
        git(pulls, 'checkout', '-q', '--detach', G[12])
        git(pulls, 'merge', '-q', '--no-ff', '-m', "Merge PR ${n}".toString(), h)
        merges[n] = git(pulls, 'rev-parse', 'HEAD')
        git(pulls, 'update-ref', "refs/pull/${n}/head".toString(), h)
        git(pulls, 'update-ref', "refs/pull/${n}/merge".toString(), merges[n])
    }
    // PR 4, rebased onto G[6] since a build of its head on G[0] (F1), changes
    // src/app.c and reverts it: it changes nothing of its own.
    git(pulls, 'checkout', '-q', '-b', 'pr4', G[6])
    commit(pulls, ['src/app.c': 'int main(void) { return 4; }\n'], 'PR 4: code change')
    String E4 = commit(pulls, ['src/app.c': 'int main(void) { return 0; }\n'], 'PR 4: revert the code change')
    // PR 6 forks at G[0] and changes the image's dependency; its merge ref is
    // still the one made on G[6].
    git(pulls, 'checkout', '-q', '-b', 'pr6', G[0])
    String F6 = commit(pulls, ['.ci/install.sh': 'echo v6\n'], 'PR 6: dependency change')
    git(pulls, 'checkout', '-q', '--detach', G[6])
    git(pulls, 'merge', '-q', '--no-ff', '-m', 'Merge PR 6', F6)
    String M6 = git(pulls, 'rev-parse', 'HEAD')
    git(pulls, 'update-ref', 'refs/pull/6/head', F6)
    git(pulls, 'update-ref', 'refs/pull/6/merge', M6)
    git(pulls, 'checkout', '-q', 'master')

    // A PR builder job's clone: one fetch of its refspecs at a depth.
    def prClone = { String name, int depth, List refspecs ->
        File dir = new File(root, name)
        dir.mkdirs()
        git(dir, 'init', '-q')
        git(dir, 'remote', 'add', 'origin', 'file://' + pulls.absolutePath)
        git(dir, (['fetch', '-q', '--depth', depth.toString(), 'origin'] + refspecs) as String[])
        return dir
    }
    def withTarget = { int n ->
        ["+refs/pull/${n}/*:refs/remotes/origin/pr/${n}/*".toString(), '+refs/heads/master:refs/remotes/origin/master']
    }

    // PR builds of the merge commit list what it changes in the target, its
    // first parent, with or without a merge base in the clone.
    scenario('PR builder clone, merge commit of a PR 12 commits behind its target', prClone('pr1-depth10', 10, withTarget(1)),
             merges[1], pr + [ghprbActualCommit: F1], ['src/app.c'], [exists: 'none', deps: 'none'])
    scenario('PR builder clone, PR head that merges the target', prClone('pr2-depth10', 10, withTarget(2)),
             S2, pr + [ghprbActualCommit: S2], ['src/app.c'], [exists: 'none'])
    scenario('PR builder clone of depth 1, merge commit', prClone('pr1-depth1', 1, withTarget(1)),
             merges[1], pr + [ghprbActualCommit: F1], null, [exists: 'reject', missing: 'build'])
    scenario('PR builder clone, merge commit of a PR whose image change the target has', prClone('pr3-depth10', 10, withTarget(3)),
             merges[3], pr + [ghprbActualCommit: D1], [], [exists: 'none'])
    // .ci/proj_jjb.yaml fetches PR refs only, without the target.
    File prRefs = prClone('pr-refs-depth10', 10, ['+refs/pull/*:refs/remotes/origin/pr/*'])
    scenario('PR refs only, merge commit', prRefs,
             merges[1], pr + [ghprbActualCommit: F1], ['src/app.c'], [exists: 'none'])
    scenario('PR refs only, merge commit of a PR that changes a dependency', prRefs,
             merges[5], pr + [ghprbActualCommit: F5], ['.ci/install.sh'], [deps: 'build'])
    scenario('PR builder clone, merge commit of a PR 12 commits behind that changes a dependency', prClone('pr5-depth10', 10, withTarget(5)),
             merges[5], pr + [ghprbActualCommit: F5], ['.ci/install.sh'], [deps: 'build', exists: 'none'])
    // Without a merge base in the clone, the list is still what the merge
    // commit changes in its own first parent: not G[11]'s image change.
    scenario('PR builder clone of depth 5, merge commit made on G[6]', prClone('pr6-depth5', 5, withTarget(6)),
             M6, pr + [ghprbActualCommit: F6], ['.ci/install.sh'], [deps: 'build', exists: 'none'])

    // An empty PR diff is final: the delta since the previous build holds
    // G[1]'s image change, older than the target's G[11] image.
    File pullsFull = new File(root, 'pulls-full')
    git(root, 'clone', '-q', pulls.absolutePath, pullsFull.absolutePath)
    git(pullsFull, 'fetch', '-q', 'origin', '+refs/pull/*:refs/remotes/origin/pr/*')
    scenario('PR head with no changes of its own, previous build before a rebase', pullsFull, E4,
             pr + [ghprbActualCommit: E4, GIT_COMMIT: E4, GIT_PREV_COMMIT: F1], [], [exists: 'none', deps: 'none'])

    // Only a PR build lists what its merge commit changes: a branch build of
    // the same commit keeps G[11]'s image change since its previous build.
    scenario('branch build of a PR merge commit, PR head variable set', pullsFull, merges[1],
             [ghprbActualCommit: F1, GIT_COMMIT: merges[1], GIT_PREV_COMMIT: G[10]],
             ['.ci/Dockerfile', 'src/app.c', 'src/lib.c'], [exists: 'build'])

    // A step that fails gives no list: the changes are unknown, not none.
    def faulty = { Map f, String label, File clone, String rev, Map vars, List expected, Map builds ->
        fault = f
        try {
            scenario(label, clone, rev, vars, expected, builds)
        } finally {
            fault = null
        }
    }
    faulty([prefix: 'git diff --name-only origin/master...', kind: 'read'],
           'PR diff unreadable, previous build before its image change', full, P1b,
           pr + [ghprbActualCommit: P1b, GIT_COMMIT: P1b, GIT_PREV_COMMIT: P1], null, [exists: 'reject'])
    faulty([prefix: 'git diff', kind: 'read'], 'PR diff unreadable, no previous build', full, P1,
           pr + [ghprbActualCommit: P1], null, [exists: 'reject'])
    faulty([prefix: 'git diff --name-only origin/master...', kind: 'step'], 'PR diff step fails', full, P1,
           pr + [ghprbActualCommit: P1], null, [exists: 'reject'])
    faulty([prefix: 'git diff --name-only HEAD^1', kind: 'read'], 'merge commit diff unreadable', pullsFull, merges[1],
           pr + [ghprbActualCommit: F1], null, [exists: 'reject'])
    faulty([prefix: 'git diff', kind: 'read'], 'branch build, diff unreadable', full, T,
           [GIT_COMMIT: T, GIT_PREV_COMMIT: B], null, [exists: 'build'])
    // The same for the checks that choose which diff to run.
    faulty([prefix: 'git merge-base origin/master ', kind: 'step'],
           'merge base check fails, shallow clone, PR that changes the Dockerfile', shallow, P2,
           pr + [ghprbActualCommit: P2], null, [exists: 'reject'])
    faulty([prefix: 'git merge-base origin/master ', kind: 'step'],
           'merge base check fails, PR built one commit after its image change', shallow2, P2b,
           pr + [ghprbActualCommit: P2b, GIT_COMMIT: P2b, GIT_PREV_COMMIT: P2], null, [exists: 'reject'])
    faulty([prefix: 'p2=$(', kind: 'step'], 'merge commit check fails, PR refs only', prRefs, merges[5],
           pr + [ghprbActualCommit: F5], null, [deps: 'reject'])
    faulty([prefix: 'git ls-remote ', kind: 'step'], 'branch name check fails, branch build after an image change',
           full, P2b, [GIT_COMMIT: P2b, GIT_PREV_COMMIT: P2], null, [exists: 'build'])

    // An abort during a diff stops the build.
    git(full, 'checkout', '-q', '--detach', P1)
    cwd = full
    env.clear()
    env.putAll(pr + [ghprbActualCommit: P1])
    def aborted
    fault = [prefix: 'git diff', kind: 'abort']
    try {
        aborted = matrix.getChangedFilesList([logger: logger])
    } catch (Throwable t) {
        aborted = t
    } finally {
        fault = null
    }
    check('abort during the PR diff: thrown', aborted?.getClass()?.simpleName == 'FlowInterruptedException',
          "got ${aborted.inspect()}")
} finally {
    root.deleteDir()
}

println "\n${passed} passed, ${failed} failed"
if (failed || passed == 0) {
    System.exit(1)
}
