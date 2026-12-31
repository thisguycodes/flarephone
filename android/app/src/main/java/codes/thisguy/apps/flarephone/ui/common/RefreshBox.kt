package codes.thisguy.apps.flarephone.ui.common

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.BackendException
import kotlinx.coroutines.launch

/** Pull to read the change feed. [content] must scroll, or there is nothing to drag. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RefreshBox(onNotice: (Int) -> Unit, modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    val changeSync = LocalContext.current.appContainer.changeSync
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            refreshing = true
            scope.launch {
                try {
                    changeSync.sync()
                } catch (e: BackendException) {
                    onNotice(R.string.error_sync)
                } finally {
                    refreshing = false
                }
            }
        },
        modifier = modifier,
        content = content,
    )
}
