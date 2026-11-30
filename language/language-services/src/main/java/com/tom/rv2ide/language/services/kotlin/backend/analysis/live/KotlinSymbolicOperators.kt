package com.tom.rv2ide.language.services.kotlin.backend.analysis.live

import org.jetbrains.kotlin.lexer.KtSingleValueToken
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.types.expressions.OperatorConventions

internal object KotlinSymbolicOperators {
  val keysByMethodName: Map<String, List<String>> = buildMap {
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

  fun indexKey(operation: KtOperationReferenceExpression): String? {
    val token = operation.getReferencedNameElementType() as? KtSingleValueToken ?: return null
    return when (operation.parent) {
      is KtUnaryExpression -> OperatorConventions.UNARY_OPERATION_NAMES[token]
      is KtBinaryExpression -> OperatorConventions.BINARY_OPERATION_NAMES[token] ?: OperatorConventions.ASSIGNMENT_OPERATIONS[token]
      else -> null
    }?.asString()
  }
}
