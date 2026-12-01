package com.tom.rv2ide.language.services.kotlin.backend.analysis.live

import org.jetbrains.kotlin.lexer.KtSingleValueToken
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtWhenConditionInRange
import org.jetbrains.kotlin.types.expressions.OperatorConventions
import org.jetbrains.kotlin.util.OperatorNameConventions

internal object KotlinSymbolicOperators {
  const val INDEXED_ACCESS_KEY = "[]"
  const val INVOKE_KEY = "()"
  const val ITERATION_KEY = "for"
  const val DESTRUCTURING_KEY = "destructuring"
  const val DELEGATION_KEY = "by"
  private const val COMPONENT_PREFIX = "component"

  val destructuringKeys = listOf(DESTRUCTURING_KEY)
  val keysByMethodName: Map<String, List<String>> = buildMap {
    val indexedAccess = listOf(INDEXED_ACCESS_KEY)
    put(OperatorNameConventions.GET.asString(), indexedAccess)
    put(OperatorNameConventions.SET.asString(), indexedAccess)
    put(OperatorNameConventions.INVOKE.asString(), listOf(INVOKE_KEY))
    val iteration = listOf(ITERATION_KEY)
    put(OperatorNameConventions.ITERATOR.asString(), iteration)
    put(OperatorNameConventions.HAS_NEXT.asString(), iteration)
    put(OperatorNameConventions.NEXT.asString(), iteration)
    val delegation = listOf(DELEGATION_KEY)
    put(OperatorNameConventions.GET_VALUE.asString(), delegation)
    put(OperatorNameConventions.SET_VALUE.asString(), delegation)
    put(OperatorNameConventions.PROVIDE_DELEGATE.asString(), delegation)
    val compareTo = OperatorNameConventions.COMPARE_TO.asString()
    put(compareTo, listOf(compareTo))
    val equals = OperatorNameConventions.EQUALS.asString()
    put(equals, listOf(equals))
    val contains = OperatorNameConventions.CONTAINS.asString()
    put(contains, listOf(contains))
    for (name in OperatorConventions.UNARY_OPERATION_NAMES.values + OperatorConventions.ASSIGNMENT_OPERATIONS.values) {
      val key = name.asString()
      put(key, listOf(key))
    }
    for ((token, name) in OperatorConventions.BINARY_OPERATION_NAMES) {
      val key = name.asString()
      val assignmentToken = OperatorConventions.ASSIGNMENT_OPERATION_COUNTERPARTS.inverse()[token]
      val assignmentKey = assignmentToken?.let { OperatorConventions.ASSIGNMENT_OPERATIONS.getValue(it).asString() }
      put(key, listOfNotNull(key, assignmentKey))
    }
  }

  fun componentIndex(name: String): Int? {
    val start = COMPONENT_PREFIX.length
    if (name.length <= start || !name.startsWith(COMPONENT_PREFIX) || name[start] !in '1'..'9') return null
    val digits = name.substring(start)
    return if (digits.all { it in '0'..'9' }) digits.toIntOrNull() else null
  }

  fun invokeOffset(call: KtCallExpression): Int? =
      call.valueArgumentList?.textOffset ?: call.lambdaArguments.firstOrNull()?.textOffset

  fun indexKey(operation: KtOperationReferenceExpression): String? {
    val token = operation.getReferencedNameElementType() as? KtSingleValueToken ?: return null
    return when (val parent = operation.parent) {
      is KtUnaryExpression -> OperatorConventions.UNARY_OPERATION_NAMES[token]
      is KtBinaryExpression -> when (token) {
        in OperatorConventions.COMPARISON_OPERATIONS -> OperatorNameConventions.COMPARE_TO
        in OperatorConventions.EQUALS_OPERATIONS -> OperatorNameConventions.EQUALS.takeUnless {
          parent.left?.let(KtPsiUtil::isNullConstant) == true || parent.right?.let(KtPsiUtil::isNullConstant) == true
        }
        in OperatorConventions.IN_OPERATIONS -> OperatorNameConventions.CONTAINS
        else -> OperatorConventions.BINARY_OPERATION_NAMES[token] ?: OperatorConventions.ASSIGNMENT_OPERATIONS[token]
      }
      is KtWhenConditionInRange -> OperatorNameConventions.CONTAINS.takeIf { token in OperatorConventions.IN_OPERATIONS }
      else -> null
    }?.asString()
  }
}
