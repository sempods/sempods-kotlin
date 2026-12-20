package org.sempods.commons.guice

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal class GuiceAppTestProxyTest {

  interface Greeter {
    fun greet(name: String): String
  }

  private class Refusing(private val reason: String) : Greeter {
    override fun greet(name: String): String = throw IllegalStateException(reason)
  }

  @Test
  fun `what the default implementation throws reaches the caller as it was thrown`() {
    val proxy = GuiceAppTestProxy(type = Greeter::class, globalDefaultBehavior = Refusing("no default"))

    val failure = assertFailsWith<IllegalStateException> { proxy.injectableProxy.greet("pod") }

    assertEquals("no default", failure.message)
  }

  @Test
  fun `what a delegate that answers throws reaches the caller as it was thrown`() {
    val proxy = GuiceAppTestProxy(type = Greeter::class, globalDefaultBehavior = Refusing("no default"))

    val failure = proxy.observe(delegate = Refusing("no delegate"), useDelegateResult = true) {
      assertFailsWith<IllegalStateException> { proxy.injectableProxy.greet("pod") }
    }

    assertEquals("no delegate", failure.message)
  }
}
