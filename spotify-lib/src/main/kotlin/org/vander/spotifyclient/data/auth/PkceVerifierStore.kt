package org.vander.spotifyclient.data.auth

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Carries the PKCE code verifier from the moment the login is launched to the moment its code
 * is exchanged.
 *
 * The two ends live in different objects with different lifetimes: [SpotifyAuthorizationContract]
 * is created per ViewModel, the token exchange runs in a singleton. Hence a `@Singleton` holder.
 * It is in memory only: if the process dies while the user is on the login page, the verifier is
 * gone and the exchange fails cleanly, so the user signs in again. Writing it to disk would
 * outlive the login it belongs to, for no real gain.
 */
@Singleton
internal class PkceVerifierStore
    @Inject
    constructor() {
        @Volatile
        private var verifier: String? = null

        /** Replaces any verifier left by a login that was abandoned. */
        fun remember(codeVerifier: String) {
            verifier = codeVerifier
        }

        /** Returns the verifier once: a code, and so its verifier, can only be exchanged once. */
        @Synchronized
        fun take(): String? = verifier.also { verifier = null }
    }
