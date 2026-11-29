package org.jetbrains.kotlin.com.intellij.codeInspection.bytecodeAnalysis

internal fun HMember.ownerHash(): Long = myClass

internal fun bytecodeOwnerHash(internalName: String): Long = HMember.classHash(internalName)
