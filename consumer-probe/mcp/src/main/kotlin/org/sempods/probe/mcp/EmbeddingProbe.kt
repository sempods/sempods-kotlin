package org.sempods.probe.mcp

import com.google.inject.Guice
import com.google.inject.Injector
import org.sempods.commons.lifecycle.AsyncWork
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.mcp.SempodsMcpConfig
import org.sempods.mcp.SempodsMcpModule
import org.sempods.mcp.pods.TokenRefreshScheduler

/**
 * The embedding contract of `:sempods-mcp`, compiled the way a stranger would compile it.
 * `org.sempods.probe.auth.embedSempodsAuth` says why this check exists, what it catches that
 * `buildHealth` cannot, and where its limit is.
 */
@Suppress("unused")
internal fun embedSempodsMcp(config: SempodsMcpConfig): Injector =
  Guice.createInjector(SempodsMcpModule(config))

/** What an embedder does after it: start the token refresh, which ends when the lifecycle stops. */
@Suppress("unused")
internal fun startTokenRefresh(injector: Injector) {
  injector.getInstance(TokenRefreshScheduler::class.java)
    .start(injector.getInstance(AsyncWork::class.java), injector.getInstance(ServiceLifecycle::class.java))
}
