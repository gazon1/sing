package com.singularity.todo.detekt

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.RuleName
import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtValueArgumentList

/**
 * A component whose two failure paths are chosen independently can send them to two different
 * places — and nothing notices.
 *
 * ## The invariant
 *
 * A ViewModel reports the failures it handles through its own `crashReporter`. It also owns a
 * coroutine scope, and an unhandled failure in that scope is reported by the scope's own failure
 * policy. `MviViewModel` derives the default scope from the reporter, so the common case has one
 * destination. Supply the scope instead of accepting the derived one, and the two become separate
 * arguments that nothing correlates.
 *
 * Both currently resolve the same singleton, so **no failure is going anywhere unexpected today**.
 * That is the reason this is a rule rather than a bug report: the two are equal by how the
 * binding happens to be written, not by anything that checks.
 *
 * ## Why the other two rules in this set cannot see it
 *
 * `NoUnreportedFailurePath` asks whether a class has a reporter. `NoUnwiredReporterInBinding`
 * asks whether a binding passes one. Neither asks whether the scope on the adjacent line points
 * at the *same* one — and comparing two `get()` calls for identity is a type-resolution
 * question, which a detekt rule does not have.
 *
 * So the rule does not compare the two. It removes the possibility: if the only way to obtain a
 * scope is to derive it from the reporter, there is no second argument to correlate and no
 * comparison to be unable to make. What is left to check is whether that is still true, which is
 * the second finding below.
 *
 * ## The two findings
 *
 * 1. **The constructor.** A ViewModel declaring both `crashReporter` and `scope` must give
 *    `scope` a default that references `crashReporter`. A `scope` with no default forces every
 *    binding to supply one, which is the situation this rule exists to end.
 * 2. **The binding.** A `viewModel` binding must not pass *both* a named `crashReporter` and a
 *    `scope` argument. This is separate from the constructor finding on purpose: a class can
 *    have the correct default and a binding can still override it. `SettingsViewModel` did
 *    exactly that — its constructor derived the scope, and its binding replaced the derivation
 *    with a graph-supplied one, so a constructor-only check would have passed it forever.
 * 3. **The super-call.** A ViewModel that declares `crashReporter` must hand its base class a
 *    `diagnostics` derived from it. Since the MVI runtime moved to `:mvi` (#3270) the base no
 *    longer knows a crash reporter exists, so the argument is what connects the two: omit it and
 *    the base falls back to a silent default, losing both the `AppError` grouping and the
 *    user-facing message, quietly. Same defect shape, one layer deeper.
 *
 * @see NoUnreportedFailurePathPolicy for the shared ViewModel name list.
 * @see NoUnwiredReporterInBindingRule for the rule this is the sibling of.
 */
class NoDivergentScopeAndReporterRule(config: Config) : Rule(config, "", null) {
    override fun visitClass(klass: KtClass) {
        super.visitClass(klass)
        if (!NoUnreportedFailurePathPolicy.isViewModelName(klass.name)) return

        // No reporter at all means there are no two paths to diverge, and nothing for the base
        // class to receive — that component reports through its scope's own handler.
        if (!NoDivergentScopeAndReporterPolicy.hasReporterParameter(klass)) return

        val scope = NoDivergentScopeAndReporterPolicy.scopeParameter(klass)
        if (scope != null && !NoDivergentScopeAndReporterPolicy.defaultReferencesReporter(scope)) {
            report(
                Finding(
                    entity = Entity.from(scope),
                    message = NoDivergentScopeAndReporterPolicy.constructorMessage(klass.name),
                    references = emptyList(),
                    suppressReasons = emptyList(),
                ),
            )
        }

        // Only a direct `MviViewModel` super-call is checked: an intermediate base that itself
        // takes `crashReporter` (`DraftMviViewModel`) builds the adapter once, for all its
        // subclasses. Demanding the argument there would demand it twice.
        val superCall = NoDivergentScopeAndReporterPolicy.baseCall(klass) ?: return
        if (!NoDivergentScopeAndReporterPolicy.isMviViewModelCall(superCall)) return
        if (NoDivergentScopeAndReporterPolicy.diagnosticsDerivedFromReporter(superCall)) return

        report(
            Finding(
                entity = Entity.from(superCall),
                message = NoDivergentScopeAndReporterPolicy.superCallMessage(klass.name),
                references = emptyList(),
                suppressReasons = emptyList(),
            ),
        )
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (!NoUnwiredReporterInBindingPolicy.isViewModelBinding(expression)) return

        val constructed = NoUnwiredReporterInBindingPolicy.constructedIn(expression) ?: return
        val type = constructed.calleeExpression?.text ?: return
        if (!NoUnreportedFailurePathPolicy.isViewModelName(type)) return

        val arguments = constructed.valueArgumentList ?: return
        if (!NoUnwiredReporterInBindingPolicy.hasReporterArgument(arguments)) return
        if (!NoDivergentScopeAndReporterPolicy.hasScopeArgument(arguments)) return

        report(
            Finding(
                entity = Entity.from(expression),
                message = NoDivergentScopeAndReporterPolicy.bindingMessage(type),
                references = emptyList(),
                suppressReasons = emptyList(),
            ),
        )
    }
}

/**
 * The decisions [NoDivergentScopeAndReporterRule] makes, over PSI.
 *
 * Split out so every branch has a test that does not need a detekt harness.
 */
internal object NoDivergentScopeAndReporterPolicy {
    /** The primary constructor's parameter named `scope`, or null when there is none. */
    fun scopeParameter(klass: KtClass): KtParameter? =
        klass.primaryConstructorParameters.firstOrNull { it.name == "scope" }

    fun hasReporterParameter(klass: KtClass): Boolean =
        klass.primaryConstructorParameters.any { it.name == "crashReporter" }

    /**
     * True when the scope parameter's default expression mentions `crashReporter`.
     *
     * A reference check rather than a structural one, and deliberately so: the rule is not
     * asking whether the default builds the *right* scope, only whether the reporter is what
     * the scope is derived from. Anything stricter would need type resolution to tell a
     * derivation from a coincidence, and a rule that cannot make that distinction is the
     * artefact this repository keeps finding.
     */
    fun defaultReferencesReporter(parameter: KtParameter): Boolean =
        parameter.defaultValue?.text?.contains("crashReporter") == true

    /**
     * Whether the base-constructor call constructs `MviViewModel` itself.
     *
     * Read from the type reference, not the callee: a `KtSuperTypeCallEntry`'s callee is the
     * type reference, and its text carries the generic arguments (`MviViewModel<S, I, E>`), so
     * the raw name is the prefix before `<` — the same convention the sibling rules use.
     */
    fun isMviViewModelCall(superCall: KtSuperTypeCallEntry): Boolean =
        superCall.typeReference?.text?.substringBefore('<') == "MviViewModel"

    /** The class's base-constructor call, when it has one that passes arguments. */
    fun baseCall(klass: KtClass): KtSuperTypeCallEntry? =
        klass.superTypeListEntries
            .filterIsInstance<KtSuperTypeCallEntry>()
            .firstOrNull { it.valueArgumentList?.arguments?.isNotEmpty() == true }

    /**
     * True when the base-constructor call hands over `AppMviDiagnostics(crashReporter)`.
     *
     * ## Why the shape is checked, not the presence of a name
     *
     * An earlier version accepted any expression whose *text* contained `crashReporter`, which
     * accepts this:
     *
     * ```
     * diagnostics = NoOpMviDiagnostics.also { println(crashReporter) }
     * ```
     *
     * The reporter is named, nothing is reported, and the rule stays green. A substring match is
     * not a check of a dependency — it is a check of a spelling.
     *
     * ## The contract this pins
     *
     * The supported syntax is exactly the call that does the right thing: a constructor or
     * factory call whose name contains `MviDiagnostics`, with the reporter among its arguments,
     * named (`crashReporter = crashReporter`) or positional. That is the one-line form every
     * ViewModel in the tree uses, and it is deliberately narrow: a cleverer adapter is a legal
     * implementation of the port but not something a textual rule can verify, so the rule refuses
     * it and says what to write. Wrong-loud beats wrong-quiet, and the alternative — a rule that
     * accepts anything mentioning the reporter — is the artefact this repository keeps finding.
     */
    fun diagnosticsDerivedFromReporter(superCall: KtSuperTypeCallEntry): Boolean {
        val argument =
            superCall.valueArgumentList
                ?.arguments
                ?.firstOrNull { it.getArgumentName()?.asName?.identifier == "diagnostics" }
                ?: return false
        val expression = argument.getArgumentExpression() as? KtCallExpression ?: return false

        val callee = expression.calleeExpression?.text ?: return false
        if (!callee.contains("MviDiagnostics")) return false

        return expression.valueArguments.any { passed ->
            val text = passed.getArgumentExpression()?.text
            text == "crashReporter"
        }
    }

    fun superCallMessage(className: String?): String =
        "$className declares `crashReporter` but does not pass it to its base class as " +
            "`diagnostics`. The MVI runtime does not know what a crash reporter is, so that " +
            "argument is the only thing connecting the two: without it the base falls back to a " +
            "silent default and every handled failure loses its grouping key and its user-facing " +
            "message, quietly. Pass `diagnostics = AppMviDiagnostics(crashReporter)`. The rule " +
            "checks that shape: an adapter call naming `MviDiagnostics` with the reporter as an " +
            "argument. A different adapter is legal at runtime but not verifiable here, so it " +
            "must be spelled in a way this rule can read, or the rule should be taught it."

    fun hasScopeArgument(arguments: KtValueArgumentList): Boolean =
        arguments.arguments.any { it.getArgumentName()?.asName?.identifier == "scope" }

    fun constructorMessage(className: String?): String =
        "$className declares both `crashReporter` and `scope`, and `scope` has no default " +
            "derived from the reporter. That forces every binding to supply a scope " +
            "independently, so the failures this ViewModel handles and the failures that escape " +
            "its background work are chosen separately and nothing keeps them in the same place. " +
            "Give `scope` the default `reportingScope(crashReporter)` and drop the argument from " +
            "the binding. If a test needs its own scope, passing one is still supported — the " +
            "default is what production inherits."

    fun bindingMessage(constructed: String): String =
        "This binding passes both `crashReporter` and `scope` to $constructed. The two are " +
            "chosen independently, so the failures the ViewModel handles reach one place and the " +
            "failures that escape its background work can reach another — the same symptom under " +
            "two unrelated keys, with nothing to correlate them. Drop the `scope` argument: the " +
            "ViewModel derives it from `crashReporter`. If it genuinely needs a scope from the " +
            "graph, that is a real decision and belongs in a comment saying why — not a default " +
            "the next binding will copy."
}

/**
 * Registers [NoDivergentScopeAndReporterRule] in the `no-unreported-failure-path` rule set.
 */
class NoDivergentScopeAndReporterProvider : RuleSetProvider {
    override val ruleSetId: RuleSetId = RuleSetId("no-unreported-failure-path")

    /**
     * Three rules, one invariant: a failure the component can produce reaches the place the
     * component chose for it.
     *
     *   1. the class has somewhere to report — [NoUnreportedFailurePathRule]
     *   2. the binding lets it — [NoUnwiredReporterInBindingRule]
     *   3. both of its paths lead to the same place — [NoDivergentScopeAndReporterRule]
     *
     * The third shipped after the first two proved insufficient twice: once for a binding that
     * passed no reporter at all, and once for a class whose scope could be pointed somewhere
     * else entirely. Each was found by reading code, not by a gate.
     */
    override fun instance(): RuleSet =
        RuleSet(
            ruleSetId,
            mapOf<RuleName, (Config) -> Rule>(
                RuleName("NoUnreportedFailurePath") to { cfg: Config ->
                    NoUnreportedFailurePathRule(cfg)
                },
                RuleName("NoUnwiredReporterInBinding") to { cfg: Config ->
                    NoUnwiredReporterInBindingRule(cfg)
                },
                RuleName("NoDivergentScopeAndReporter") to { cfg: Config ->
                    NoDivergentScopeAndReporterRule(cfg)
                },
            ),
        )
}
