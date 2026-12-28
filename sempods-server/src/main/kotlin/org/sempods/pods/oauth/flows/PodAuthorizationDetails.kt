package org.sempods.pods.oauth.flows

/**
 * What a request's `authorization_details` asks for, as the protocol adapter read it: the context
 * grants it names, or why it is refused with `invalid_authorization_details`.
 */
internal sealed interface PodAuthorizationDetails {

  /**
   * The grants named, from all objects together. Each is well formed for this pod; whether its
   * context exists, and who may delegate it, is not asked.
   */
  data class Requested(val grants: Set<String>) : PodAuthorizationDetails

  data class Malformed(val description: String) : PodAuthorizationDetails
}
