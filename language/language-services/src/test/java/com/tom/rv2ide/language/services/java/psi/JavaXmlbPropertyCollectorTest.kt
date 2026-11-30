package com.tom.rv2ide.language.services.java.psi

import org.jetbrains.kotlin.com.intellij.serialization.PropertyAccessor
import org.jetbrains.kotlin.com.intellij.serialization.PropertyCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JavaXmlbPropertyCollectorTest {
  class Rectangle {
    var bounds: Int = 0
  }

  @Test
  fun skipsAccessorsOnlyForTheAwtRectangle() {
    val config = PropertyCollector.Configuration(true, false, false)
    val bean = PropertyCollector.doCollect(Rectangle::class.java, config, null).single()
    assertEquals("bounds", bean.name)
    assertTrue(bean is PropertyAccessor)

    val awtClass = Class.forName("java.awt.Rectangle", false, javaClass.classLoader)
    val awt = PropertyCollector.doCollect(awtClass, config, null)
    assertEquals(setOf("x", "y", "width", "height"), awt.map { it.name }.toSet())
    assertTrue(awt.none { it is PropertyAccessor })
  }
}
