package org.sempods.pods.management

import com.google.inject.multibindings.OptionalBinder
import org.sempods.SempodsModule
import org.sempods.commons.guice.BaseModule
import org.sempods.commons.jaxrs.JaxRsApplicationModule
import org.sempods.pods.grants.PodManagementInstalled

/**
 * Installs the owner's administration of the server's grant model beside `SempodsModule`: the grant
 * and service-client routes, and the marker that tells the server it serves them. With the marker
 * the server offers `service-clients:manage` and a service's lasting authority to manage the pod
 * (`grants:manage`, and `contexts:manage` where context management is installed too); without it,
 * none of them (`ServedModules`).
 *
 * The routes go on the connector `SempodsModule` serves the pods on (`SempodsModule.config`), so the
 * marker and the routes cannot name different ones. An `object`, so Guice deduplicates it where more
 * than one composition installs it.
 */
object PodManagementModule : BaseModule() {

  override fun configure() {
    OptionalBinder.newOptionalBinder(binder(), PodManagementInstalled::class.java)
      .setBinding()
      .toInstance(Installed)
    JaxRsApplicationModule.bindEndpoints(
      binder(),
      SempodsModule.config.httpPort,
      PodGrantsEndpoint::class.java,
      PodServiceClientsEndpoint::class.java,
    )
  }

  private object Installed : PodManagementInstalled
}
