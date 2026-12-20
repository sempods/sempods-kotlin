package org.sempods.admin

/**
 * The [AdminAuthorizer] one `withSetup { }` block's requests reach: [real] until a test says
 * otherwise through [answerWith] or [unconfigured].
 */
class AdminAuthorizerTestImpl(private val real: AdminAuthorizer) : AdminAuthorizer {

  @Volatile
  private var answer: AdminAuthorizer = real

  /** Lets [authorizer] decide every request from now on. */
  fun answerWith(authorizer: AdminAuthorizer) {
    answer = authorizer
  }

  /** Answers as a deployment with no admin credentials at all: [AdminAuthorization.NotConfigured]. */
  fun unconfigured() = answerWith(StaticCredentialAdminAuthorizer(emptyMap()))

  override fun authorize(authorizationHeader: String?): AdminAuthorization = answer.authorize(authorizationHeader)
}
