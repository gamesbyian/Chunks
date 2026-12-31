package io.github.gamesbyian.chunks.rpc

import java.io.IOException

/** The client asked for a login or refused one. Callers act on the type, because the text may be in any language. */
internal open class SignInProblem(message: String) : IOException(message)

/** The Deluge daemon behind its Web UI is missing, ambiguous or not usable. */
internal open class DaemonProblem(message: String) : IOException(message)
