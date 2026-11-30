package com.tom.rv2ide.language.services.java

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jetbrains.kotlin.com.intellij.codeInspection.deadCode.DeprecatedEntryPoint
import org.jetbrains.kotlin.org.jdom.Element
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JavaEntryPointSerializationInstrumentationTest {

  @Test
  fun restoresNonDefaultEntryPointSelectionOnAndroid() {
    val source = DeprecatedEntryPoint()
    source.setSelected(false)
    val element = Element("root")
    source.writeExternal(element)

    val restored = DeprecatedEntryPoint()
    assertTrue(restored.isSelected)
    restored.readExternal(element)
    assertFalse(restored.isSelected)
  }
}
