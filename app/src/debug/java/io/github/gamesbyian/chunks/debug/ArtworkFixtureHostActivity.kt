package io.github.gamesbyian.chunks.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.Keep
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider

/** Non-exported host for the real artwork composables used by installed tests. */
@Keep
class ArtworkFixtureHostActivity : ComponentActivity() {
    @Keep
    class FixtureContent : ViewModel() {
        val content = mutableStateOf<(@Composable () -> Unit)?>(null)
    }

    private val fixture by lazy { ViewModelProvider(this)[FixtureContent::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { fixture.content.value?.invoke() }
    }

    fun installFixture(content: @Composable () -> Unit) {
        fixture.content.value = content
    }
}
