// Unit tests for isBuildAbort(e) in Matrix.groovy and for what buildImage()
// does with its answer when `docker pull` fails. Jenkins runs this library in
// the Groovy sandbox, which throws a SecurityException for a call that is not
// on its allowlist. The compiler customizer below does the same for the calls
// in `rejected`, so a check fails if the code depends on one of them.
// Run with scripts/run_groovy_tests.sh, or with any Groovy 2.4+ from the
// repository root (bash and grep on PATH):
//   groovy tests/build_abort_test.groovy [path/to/Matrix.groovy]

import org.codehaus.groovy.ast.ClassCodeExpressionTransformer
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.classgen.GeneratorContext
import org.codehaus.groovy.control.CompilePhase
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.customizers.CompilationCustomizer
import org.codehaus.groovy.control.customizers.ImportCustomizer

// Replaces `x.name(...)` and `x.name` with `sandboxCall(x, 'name')` for the guarded names.
class SandboxCustomizer extends CompilationCustomizer {
    static final Set GUARDED = ['getSuperclass', 'isActualInterruption', 'causes', 'getCauses'] as Set

    SandboxCustomizer() {
        super(CompilePhase.CANONICALIZATION)
    }

    void call(SourceUnit unit, GeneratorContext context, ClassNode node) {
        new ClassCodeExpressionTransformer() {
            protected SourceUnit getSourceUnit() { unit }

            Expression transform(Expression exp) {
                if (exp instanceof ClosureExpression) {
                    exp.code.visit(this)
                }
                if ((exp instanceof MethodCallExpression && GUARDED.contains(exp.methodAsString)) ||
                        (exp instanceof PropertyExpression && GUARDED.contains(exp.propertyAsString))) {
                    def name = exp instanceof MethodCallExpression ? exp.methodAsString : exp.propertyAsString
                    return new MethodCallExpression(new VariableExpression('this'), 'sandboxCall',
                        new ArgumentListExpression(transform(exp.objectExpression), new ConstantExpression(name)))
                }
                return super.transform(exp)
            }
        }.visitClass(node)
    }
}

String matrixPath = args.length > 0 ? args[0] : 'src/com/mellanox/cicd/Matrix.groovy'

// Stubs for the Jenkins classes that the library compiles against or matches by name.
def gcl = new GroovyClassLoader(this.class.classLoader)
gcl.parseClass('package com.cloudbees.groovy.cps\nimport java.lang.annotation.*\n@Retention(RetentionPolicy.RUNTIME) @interface NonCPS {}')
gcl.parseClass('package jenkins.model\nclass Jenkins {}')
def interruption = gcl.parseClass('''package org.jenkinsci.plugins.workflow.steps
final class FlowInterruptedException extends InterruptedException {
    boolean actual = true
    List causes = []
    boolean isActualInterruption() { actual }
}''')
gcl.parseClass('package jenkins.model\nabstract class CauseOfInterruption { static class UserInterruption extends CauseOfInterruption {} }')
def user = gcl.loadClass('jenkins.model.CauseOfInterruption$UserInterruption')
def upstream = gcl.parseClass('package org.jenkinsci.plugins.workflow.support.steps.build\nclass BuildTriggerCancelledCause {}')
def timeout = gcl.parseClass('package org.jenkinsci.plugins.workflow.steps\nclass ExceededTimeout {}')

Set rejected = [] as Set
List calls = []
List warnings = []
Throwable pullError = null
def binding = new Binding()
binding.setVariable('env', [:])
binding.setVariable('currentBuild', [result: null])
binding.setVariable('error', { msg -> throw new IllegalStateException(msg.toString()) })
binding.setVariable('sh', { Map a -> 1 })
binding.setVariable('sandboxCall', { target, String name ->
    if (rejected.contains(name)) {
        throw new SecurityException('Scripts not permitted to use ' + name)
    }
    return name == 'causes' ? target.getCauses() : target."${name}"()
})
def docker = new Expando()
docker.build = { img, buildArgs ->
    calls << 'build'
    return new Expando(push: { -> calls << 'push' })
}
docker.image = { img -> new Expando(pull: { -> calls << 'pull'; throw pullError }) }
binding.setVariable('docker', docker)

def cc = new CompilerConfiguration()
def imports = new ImportCustomizer()
imports.addImports('com.cloudbees.groovy.cps.NonCPS')
cc.addCompilationCustomizers(imports, new SandboxCustomizer())
def matrix = new GroovyShell(gcl, binding, cc).parse(new File(matrixPath))

def logger = new Expando()
logger.debug = { m -> }
logger.info = { m -> }
logger.trace = { level, m -> }
logger.warn = { m -> warnings << m.toString() }

int passed = 0
int failed = 0
def check = { String label, got, want ->
    if (got == want) {
        passed++
        println 'PASS ' + label
    } else {
        failed++
        println "FAIL ${label} -- expected ${want}, got ${got}"
    }
}

// What buildImage() does when the pull throws `error`.
def pullFails = { Throwable error ->
    pullError = error
    calls.clear()
    warnings.clear()
    Map image = [name: 'ub24', filename: '.ci/Dockerfile', build_args: '', url: 'registry.example/ub24:1']
    try {
        matrix.buildImage([logger: logger, cFiles: []], image)
    } catch (Throwable t) {
        return calls + [t.is(error) ? 'rethrown' : 'threw ' + t]
    }
    return new ArrayList(calls)
}
def interrupted = { List causes, boolean actual = true -> interruption.newInstance(causes: causes, actual: actual) }
List built = ['pull', 'build', 'push']
List stopped = ['pull', 'rethrown']

// The sandbox's own allowlist has none of the guarded calls.
rejected.addAll(SandboxCustomizer.GUARDED)
check('default sandbox, the pull exits nonzero: built', pullFails(new IOException('script returned exit code 125')), built)
check('default sandbox, the pull exits nonzero: one warning', warnings, ['docker pull failed for registry.example/ub24:1: exit code 125'])
check('default sandbox, an exception with a superclass chain: built', pullFails(new FileNotFoundException('x')), built)
check('default sandbox, aborted by a user: stopped', pullFails(interrupted([user.newInstance()])), stopped)
check('default sandbox, upstream build cancelled: stopped', pullFails(interrupted([upstream.newInstance()])), stopped)
check('default sandbox, timeout, the cause cannot be read: stopped', pullFails(interrupted([timeout.newInstance()])), stopped)
check('default sandbox, no exception: not an abort', matrix.isBuildAbort(null), false)

// An administrator approved isActualInterruption(), but not getCauses().
rejected.remove('isActualInterruption')
check('causes rejected, the pull exits nonzero: built', pullFails(new IOException('script returned exit code 125')), built)
check('causes rejected, aborted by a user: stopped', pullFails(interrupted([user.newInstance()])), stopped)
check('causes rejected, upstream build cancelled: stopped', pullFails(interrupted([upstream.newInstance()])), stopped)
check('causes rejected, not an actual interruption: built', pullFails(interrupted([user.newInstance()], false)), built)

// An administrator approved the two calls that read the interruption.
rejected.clear()
rejected << 'getSuperclass'
check('approved calls, the pull exits nonzero: built', pullFails(new IOException('script returned exit code 125')), built)
check('approved calls, aborted by a user: stopped', pullFails(interrupted([user.newInstance()])), stopped)
check('approved calls, upstream build cancelled: stopped', pullFails(interrupted([upstream.newInstance()])), stopped)
check('approved calls, aborted by a script with no cause: stopped', pullFails(interrupted([])), stopped)
check('approved calls, timeout: built', pullFails(interrupted([timeout.newInstance()])), built)
check('approved calls, a user abort and a timeout: built', pullFails(interrupted([user.newInstance(), timeout.newInstance()])), built)
check('approved calls, not an actual interruption: built', pullFails(interrupted([user.newInstance()], false)), built)

println "\n${passed} passed, ${failed} failed"
if (failed || passed == 0) {
    System.exit(1)
}
