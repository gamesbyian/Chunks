package io.github.gamesbyian.chunks;

import androidx.compose.runtime.internal.ComposableLambdaImpl;

/**
 * The number the Compose compiler gives to one piece of button content in the source. It is a constant of the build, so
 * it is the same on every device, in every session and in every state of that button. Java, because the class is public
 * in the runtime but not in its Kotlin API; a runtime without it fails to compile here instead of changing any shape.
 */
final class ButtonUse {
    private ButtonUse() {}

    static int of(Object content) {
        return content instanceof ComposableLambdaImpl ? ((ComposableLambdaImpl) content).getKey() : 0;
    }
}
