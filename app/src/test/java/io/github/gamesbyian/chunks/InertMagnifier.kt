package io.github.gamesbyian.chunks

import android.widget.Magnifier
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Robolectric gives the platform text magnifier no surface, so dismissing one throws. It is an
 * operating-system overlay that no test reads; tests that reach it replace it with nothing.
 */
@Implements(Magnifier::class)
class InertMagnifier {
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float) = Unit
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float, centerX: Float, centerY: Float) = Unit
    @Implementation fun update() = Unit
    @Implementation fun dismiss() = Unit
}
