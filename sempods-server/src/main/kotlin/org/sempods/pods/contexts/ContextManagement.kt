package org.sempods.pods.contexts

import org.sempods.ExperimentalSempodsServerApi

/**
 * Bound by the module that serves context creation and deletion, the spec's `context-management`
 * module (`:sempods-context-management`). Its presence is the whole signal: this server holds no
 * route for the lifecycle itself. What follows from it is [org.sempods.pods.ServedModules].
 */
@ExperimentalSempodsServerApi
interface ContextManagementInstalled
