package com.circaso.identity.domain.support

import com.circaso.identity.api.Principal
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.ports.AccessClaims

/*
 * How ending an account's sign-ins reaches an `onboarding` token. It lives 15 minutes and has no session row, so
 * neither revoking sessions nor the deny-list can stop it; it carries the account's session version instead. Whatever
 * ends every sign-in moves the version on, and every route that takes an onboarding token refuses an older one with
 * `identity.session_revoked`: early, before any vendor call, and again under the account's lock where it writes.
 */

/** The account with every sign-in token issued so far ended; written with the change that ends them. */
fun Account.withSignInsEnded(): Account = copy(sessionVersion = sessionVersion + 1)

/** False when this token was issued before the [account]'s sign-ins were last ended. */
fun Principal.isCurrentFor(account: Account): Boolean = sessionVersion == account.sessionVersion

fun AccessClaims.toPrincipal(): Principal = Principal(userId, deviceId, sessionId, scope, sessionVersion)
