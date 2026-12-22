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
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression

/** Reports literal size constraints below 48.dp on interactive modifier chains without a preceding expansion. */
class SmallTouchTargetRule(config: Config) : Rule(config, "", null) {
    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        inspectChain(expression)
    }

    override fun visitSafeQualifiedExpression(expression: KtSafeQualifiedExpression) {
        super.visitSafeQualifiedExpression(expression)
        inspectChain(expression)
    }

    private fun inspectChain(expression: KtQualifiedExpression) {
        val outer = generateSequence<KtExpression>(expression) { it.parent as? KtParenthesizedExpression }.last()
        val parent = outer.parent as? KtQualifiedExpression
        if (parent?.receiverExpression == outer) return

        val calls =
            generateSequence(expression) { KtPsiUtil.deparenthesize(it.receiverExpression) as? KtQualifiedExpression }
                .mapNotNull { it.selectorExpression as? KtCallExpression }
                .toList()
                .asReversed()
        if (calls.none { it.calleeExpression?.text in INTERACTIVE }) return

        for (call in calls) {
            val name = call.calleeExpression?.text
            if (name in EXPANSION) break
            val size = if (name in SIZES) literalDp(call) else null
            if (size != null && size < MIN_DP) {
                report(
                    Finding(
                        Entity.from(call),
                        "$name(${size}dp) is below the 48dp minimum; expand the target before constraining its size.",
                    ),
                )
            }
        }
    }

    private fun literalDp(call: KtCallExpression): Double? {
        val argument = call.valueArguments.singleOrNull() ?: return null
        if (argument.isNamed()) return null
        val value = argument.getArgumentExpression() as? KtDotQualifiedExpression ?: return null
        if (value.selectorExpression?.text != "dp") return null
        val number = value.receiverExpression.text
        return number.takeIf { LEGACY_LITERAL.matches(it) }?.toDoubleOrNull()
    }

    private companion object {
        const val MIN_DP = 48.0
        val SIZES = setOf("size", "width", "height", "requiredSize", "requiredWidth", "requiredHeight")
        val INTERACTIVE = setOf("clickable", "toggleable", "combinedClickable", "selectable")
        val EXPANSION = setOf("touchTarget", "minimumInteractiveComponentSize")
        val LEGACY_LITERAL = Regex("[0-9]+(?:\\.[0-9]+)?")
    }
}

/** Registers the touch-target PSI pilot. */
class SmallTouchTargetProvider : RuleSetProvider {
    override val ruleSetId = RuleSetId("small-touch-target")

    override fun instance(): RuleSet =
        RuleSet(
            ruleSetId,
            mapOf(RuleName("SmallTouchTarget") to { cfg: Config -> SmallTouchTargetRule(cfg) }),
        )
}
