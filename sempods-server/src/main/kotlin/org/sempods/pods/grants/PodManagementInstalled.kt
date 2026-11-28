package org.sempods.pods.grants

import org.sempods.ExperimentalSempodsServerApi

/**
 * Bound by the module that administers this server's grant model, `:sempods-pod-management`: the
 * owner's grant and service-client routes, and the lasting authority a service holds to manage the
 * pod. Its presence is the whole signal; what follows from it is [org.sempods.pods.ServedModules].
 */
@ExperimentalSempodsServerApi
interface PodManagementInstalled
