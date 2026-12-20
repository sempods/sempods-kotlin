package org.sempods.admin

import com.google.inject.Binder
import org.sempods.commons.guice.GuiceAppTestProxy

/**
 * The [AdminAuthorizer] the suite binds: a [StaticCredentialAdminAuthorizer] that knows
 * [TEST_ADMIN_SECRET], with an [AdminAuthorizerTestImpl] in front of it for the trace that asks for
 * one.
 *
 * The production binding reads `SEMPODS_ADMIN_CLIENTS` at boot, and the suite's injector is built
 * once, so a case such as the unconfigured authority (fail closed, 503) is reachable over HTTP only
 * through this observer.
 */
class AdminAuthorizerObserver private constructor(
  real: AdminAuthorizer,
) : GuiceAppTestProxy<AdminAuthorizer>(
  type = AdminAuthorizer::class,
  globalDefaultBehavior = real,
) {

  /** Runs [block] with a fresh [AdminAuthorizerTestImpl] answering this trace's requests. */
  fun <R> observeWithTestImpl(block: (delegate: AdminAuthorizerTestImpl) -> R): R = observe(
    delegate = AdminAuthorizerTestImpl(real = globalDefaultBehavior),
    useDelegateResult = true,
    block = block,
  )

  companion object {

    /** The bearer secret every admin HTTP test presents. */
    const val TEST_ADMIN_SECRET = "sc_test-admin-secret"

    /** The client id [TEST_ADMIN_SECRET] resolves to. */
    const val TEST_ADMIN_CLIENT_ID = "test-admin"

    /** The authority the suite binds, knowing [TEST_ADMIN_SECRET]; a unit test puts it behind its own [AdminAuthorizerTestImpl]. */
    fun suiteAuthorizer(): AdminAuthorizer = StaticCredentialAdminAuthorizer(mapOf(TEST_ADMIN_CLIENT_ID to TEST_ADMIN_SECRET))

    @JvmStatic
    fun bindTestProxy(binder: Binder) {
      val observer = AdminAuthorizerObserver(real = suiteAuthorizer())
      binder.bind(AdminAuthorizer::class.java).toInstance(observer.injectableProxy)
      binder.bind(AdminAuthorizerObserver::class.java).toInstance(observer)
    }
  }
}
