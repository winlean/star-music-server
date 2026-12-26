package com.zxhhyj.starmusic.rules

import com.zxhhyj.level.api.LevelRulePack
import com.zxhhyj.level.api.LevelRuleSetProvider
import com.zxhhyj.level.api.Severity
import com.zxhhyj.level.api.alreadyRethrowsBefore
import com.zxhhyj.level.api.calls
import com.zxhhyj.level.api.canCatch
import com.zxhhyj.level.api.exitsByThrowing
import com.zxhhyj.level.api.isTypeOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KFunction1

/**
 * 服务端协程规范规则 / Server coroutine cancellation rules.
 */
object ServerCoroutineRules : LevelRulePack() {

    private val runCatchingFn: KFunction1<() -> Any?, Result<Any?>> = ::runCatching

    val noSwallowCancellation by flowRule(defaultSeverity = Severity.ERROR) {
        where { fn.isSuspend }

        onTryCatch { tryCatch ->
            if (!tryCatch.tryBlock.hasSuspendCall) return@onTryCatch

            for (clause in tryCatch.catches) {
                if (!clause.canCatch<CancellationException>()) continue
                if (tryCatch.alreadyRethrowsBefore<CancellationException>(clause)) break

                val safe = clause.forAllExitPaths(
                    assume = clause.exception?.isTypeOf(CancellationException::class)
                ) { path ->
                    path.exitsByThrowing(clause.exception) ||
                        path.exitsByThrowing<CancellationException>() ||
                        path.calls(CoroutineContext::ensureActive) ||
                        path.calls(CoroutineScope::ensureActive)
                }

                if (!safe) {
                    report(
                        at = clause.element,
                        message = "Catch block may swallow CancellationException; rethrow it or call ensureActive()."
                    )
                }
            }
        }

        onCallAllOverloads(runCatchingFn) { call ->
            if (call.lambdaArg?.hasSuspendCall == true) {
                report(
                    at = call.element,
                    message = "runCatching swallows CancellationException inside suspend functions."
                )
            }
        }
    }
}

/**
 * 服务端数值安全与契约规则 / Server numeric safety and contract rules.
 */
object ServerSafetyRules : LevelRulePack() {

    val noDivByZero by symbolicRule(defaultSeverity = Severity.ERROR) {
        reportUnknown(false)
        onDivOrRem { event ->
            prove(
                goal = event.divisor neq 0L,
                at = event.element,
                message = "Divisor '${event.divisor.toPrettyString()}' may be zero",
                kind = if (event.isRemainder) "ModByZero" else "DivByZero"
            )
        }
    }

    val requireAndCheck by symbolicRule(defaultSeverity = Severity.ERROR) {
        reportUnknown(false)
        onStdlibCheck { event ->
            prove(
                goal = event.condition,
                at = event.element,
                message = "check(${event.condition.toPrettyString()}) may fail",
                kind = "Check"
            )
        }

        onCalleePrecondition { event ->
            prove(
                goal = event.requiredFormula,
                at = event.element,
                message = "Call to ${event.calleeName} requires '${event.requiredFormula.toPrettyString()}'",
                kind = "CallRequires"
            )
        }
    }
}

class ServerRuleProvider : LevelRuleSetProvider(
    ServerCoroutineRules,
    ServerSafetyRules
)
