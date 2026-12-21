package io.github.ninbyo02.lami.geniex

import java.io.Closeable

/** A released JNI handle must be detached even if the native destructor fails. */
internal fun closeGenieXSession(
    session: Closeable,
    primaryFailure: Throwable?,
    detach: () -> Unit,
    reportFailure: (Throwable) -> Unit,
): Boolean {
    detach()
    return try {
        session.close()
        true
    } catch (failure: Throwable) {
        if (primaryFailure != null && primaryFailure !== failure) primaryFailure.addSuppressed(failure)
        reportFailure(failure)
        false
    }
}
